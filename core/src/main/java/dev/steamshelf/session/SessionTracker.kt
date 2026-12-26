package dev.steamshelf.session

import dev.steamshelf.media.Kind
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Pure (no Android, no OS APIs) session interval state machine.
 *
 * Tracking key is `(pid, effectiveStartMs)` so a reused PID is never merged into an older process instance:
 * - [ProcessSample.startedAtEpochMs] `> 0` and `<= nowMs + 60s` is used directly as the start key.
 * - [ProcessSample.startedAtEpochMs] `<= 0` (OS didn't expose a start time) uses the first-observed timestamp for that
 *   PID while the PID stays continuously present in ticks; once the PID disappears from samples, the mapping is forgotten.
 * - [ProcessSample.startedAtEpochMs] `> nowMs + 60s` is absurd (clock/corruption) and the sample is ignored.
 *
 * Time accounting:
 * - A newly seen process starts its cursor at first-observed `nowMs` (never backfills before first observation).
 * - Running ticks emit complete `min(flushIntervalMs, maxSegmentMs)` chunks up to `nowMs`, leaving any smaller
 *   remainder open (`cursorMs` advances by each emitted interval, so intervals are contiguous and never overlap).
 * - Process exit/disappearance (and [flushAll]) closes remaining open time up to `lastSeenMs` (never beyond the last
 *   confirmation that the process was alive), emitting chunks `<= maxSegmentMs` and discarding a trailing sub-second tail.
 * - Sleep / long-pause guard: if `nowMs - lastSeenMs > sleepGapMs`, the open segment is closed at `lastSeenMs` and the
 *   cursor jumps straight to `nowMs` WITHOUT emitting `[lastSeenMs, nowMs)` — hours spent asleep or suspended are not
 *   credited to the game. Tracking resumes fresh from `nowMs` in the same group (ordinal keeps increasing).
 * - Rule change for the same `(pid, startKey)` closes the old rule at `lastSeenMs` and starts the new rule at `nowMs`.
 *
 * Deterministic IDs: each tracked run gets a name-based UUID `sessionGroupId` and monotonically increasing ordinals;
 * report `id` = `UUID.nameUUIDFromBytes("$sessionGroupId:$ordinal")`. Once emitted into the offline spool, a retry
 * re-sends the exact same report object/id, so server-side dedupe by `id` gives exactly-once effect.
 */
class SessionTracker(
    private val flushIntervalMs: Long = 120_000L,
    private val maxSegmentMs: Long = 3_600_000L,
    private val sleepGapMs: Long = 300_000L,
    private val defaultRules: List<WatchedProcessRule> = emptyList(),
) {
    init {
        require(flushIntervalMs in 1_000L..(MAX_REPORT_DURATION_SECONDS * 1_000L)) {
            "flushIntervalMs must be in 1000..${MAX_REPORT_DURATION_SECONDS * 1_000L}"
        }
        require(maxSegmentMs in flushIntervalMs..(MAX_REPORT_DURATION_SECONDS * 1_000L)) {
            "maxSegmentMs must be >= flushIntervalMs and <= ${MAX_REPORT_DURATION_SECONDS * 1_000L} (6h)"
        }
        require(sleepGapMs >= 0L) { "sleepGapMs must be >= 0" }
    }

    private data class ProcessKey(val pid: Long, val startKeyMs: Long)

    private class TrackedState(
        val key: ProcessKey,
        val ruleId: String,
        val targetKey: String,
        val title: String,
        val kind: Kind,
        val steamAppId: Int?,
        val processName: String,
        val sessionGroupId: String,
        var cursorMs: Long,
        var lastSeenMs: Long,
        var nextOrdinal: Int = 0,
    )

    private class Matched(val sample: ProcessSample, val rule: WatchedProcessRule)

    private val states = LinkedHashMap<ProcessKey, TrackedState>()
    private val unknownStartByPid = HashMap<Long, Long>()
    private var stateCreationSequence = 0L

    /** Number of currently tracked process instances (mainly for diagnostics/tests). */
    fun trackedCount(): Int = states.size

    fun tick(samples: Collection<ProcessSample>, nowMs: Long): List<SessionReport> = tick(samples, nowMs, defaultRules)

    fun onSample(samples: Collection<ProcessSample>, nowMs: Long, rules: List<WatchedProcessRule>): List<SessionReport> =
        tick(samples, nowMs, rules)

    fun tick(samples: Collection<ProcessSample>, nowMs: Long, rules: List<WatchedProcessRule>): List<SessionReport> {
        require(nowMs >= 0L) { "nowMs must be >= 0" }
        val validSamples = samples.filter { it.startedAtEpochMs <= nowMs + FUTURE_START_TOLERANCE_MS }
        val presentPids = validSamples.mapTo(HashSet()) { it.pid }
        unknownStartByPid.keys.retainAll(presentPids)

        val current = LinkedHashMap<ProcessKey, Matched>()
        for (sample in validSamples) {
            val startKey = if (sample.startedAtEpochMs > 0L) {
                sample.startedAtEpochMs
            } else {
                unknownStartByPid.getOrPut(sample.pid) { nowMs }
            }
            val key = ProcessKey(sample.pid, startKey)
            if (key in current) continue
            val rule = ProcessRuleMatcher.firstMatchingRule(sample, rules) ?: continue
            current[key] = Matched(sample, rule)
        }

        val out = ArrayList<SessionReport>()
        val snapshot = ArrayList<Pair<ProcessKey, TrackedState>>(states.size)
        for (entry in states) snapshot.add(entry.key to entry.value)
        for ((key, state) in snapshot) {
            val match = current[key]
            if (match == null) {
                // Process disappeared (or no longer matches any rule): flush observed active time up to lastSeenMs only.
                val end = state.lastSeenMs.coerceAtMost(nowMs).coerceAtLeast(state.cursorMs)
                drainClosing(state, end, out)
                states.remove(key)
                continue
            }
            val rule = match.rule
            val target = rule.resolvedTargetKey()
            if (rule.id != state.ruleId || target != state.targetKey) {
                val end = state.lastSeenMs.coerceAtMost(nowMs).coerceAtLeast(state.cursorMs)
                drainClosing(state, end, out)
                states[key] = newState(key, match, nowMs)
                continue
            }
            if (nowMs - state.lastSeenMs > sleepGapMs) {
                // PC sleep or long agent pause: flush what was observed BEFORE the gap, then jump cursor to nowMs.
                // Never emit [lastSeenMs, nowMs) — those hours were not observed active runtime.
                drainClosing(state, state.lastSeenMs, out)
                state.cursorMs = state.cursorMs.coerceAtLeast(nowMs)
                state.lastSeenMs = nowMs
                continue
            }
            state.lastSeenMs = maxOf(state.lastSeenMs, nowMs)
            drainRunning(state, minOf(nowMs, state.lastSeenMs), out)
        }

        for ((key, match) in current) {
            if (key !in states) {
                states[key] = newState(key, match, nowMs)
            }
        }
        return out.sortedWith(compareBy<SessionReport> { it.startedAt }.thenBy { it.id })
    }

    /**
     * Closes and removes ALL tracked states at `min(nowMs, lastSeenMs)` (never counts time after last process confirmation).
     * Remaining intervals >= 1s are emitted in chunks <= maxSegmentMs; sub-second remainders are discarded.
     */
    fun flushAll(nowMs: Long): List<SessionReport> {
        val out = ArrayList<SessionReport>()
        for (state in states.values.sortedWith(compareBy<TrackedState> { it.cursorMs }.thenBy { it.key.pid })) {
            val end = state.lastSeenMs.coerceAtMost(nowMs).coerceAtLeast(state.cursorMs)
            drainClosing(state, end, out)
        }
        states.clear()
        unknownStartByPid.clear()
        return out.sortedWith(compareBy<SessionReport> { it.startedAt }.thenBy { it.id })
    }

    private fun newState(key: ProcessKey, match: Matched, nowMs: Long): TrackedState {
        val seq = stateCreationSequence++
        val groupSeed = "steamshelf-session-group:${match.rule.id}:${key.pid}:${key.startKeyMs}:$nowMs:$seq"
        val groupId = UUID.nameUUIDFromBytes(groupSeed.toByteArray(StandardCharsets.UTF_8)).toString()
        val cleanName = ProcessRuleMatcher.basenameOf(match.sample)
            .replace("/", "")
            .replace("\\", "")
            .take(120)
            .ifBlank { "process" }
        return TrackedState(
            key = key,
            ruleId = match.rule.id,
            targetKey = match.rule.resolvedTargetKey(),
            title = match.rule.title.take(300),
            kind = match.rule.kind,
            steamAppId = match.rule.steamAppId,
            processName = cleanName,
            sessionGroupId = groupId,
            cursorMs = nowMs,
            lastSeenMs = nowMs,
        )
    }

    private fun drainRunning(state: TrackedState, limitMs: Long, out: MutableList<SessionReport>) {
        val chunkMs = minOf(flushIntervalMs, maxSegmentMs)
        val limit = limitMs.coerceAtLeast(state.cursorMs)
        while (state.cursorMs + chunkMs <= limit) {
            val end = state.cursorMs + chunkMs
            out += buildReport(state, state.cursorMs, end)
            state.cursorMs = end
        }
    }

    private fun drainClosing(state: TrackedState, endMs: Long, out: MutableList<SessionReport>) {
        val chunkMs = minOf(flushIntervalMs, maxSegmentMs)
        val limit = endMs.coerceAtLeast(state.cursorMs)
        while (state.cursorMs < limit) {
            val next = minOf(state.cursorMs + chunkMs, limit)
            if (next - state.cursorMs < 1_000L) break
            out += buildReport(state, state.cursorMs, next)
            state.cursorMs = next
        }
        state.cursorMs = limit
    }

    private fun buildReport(state: TrackedState, startMs: Long, endMs: Long): SessionReport {
        val ordinal = state.nextOrdinal++
        val id = UUID.nameUUIDFromBytes("${state.sessionGroupId}:$ordinal".toByteArray(StandardCharsets.UTF_8)).toString()
        return SessionReport(
            id = id,
            targetKey = state.targetKey,
            title = state.title,
            kind = state.kind,
            steamAppId = state.steamAppId,
            processName = state.processName,
            startedAt = startMs,
            endedAt = endMs,
            durationSeconds = (endMs - startMs) / 1_000L,
        )
    }

    companion object {
        private const val FUTURE_START_TOLERANCE_MS = 60_000L
        const val DEFAULT_FLUSH_INTERVAL_MS = 120_000L
        const val DEFAULT_MAX_SEGMENT_MS = 3_600_000L
        const val DEFAULT_SLEEP_GAP_MS = 300_000L
    }
}
