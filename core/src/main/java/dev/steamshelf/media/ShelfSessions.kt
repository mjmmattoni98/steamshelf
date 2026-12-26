package dev.steamshelf.media

import kotlinx.serialization.Serializable
import java.nio.charset.StandardCharsets
import java.util.UUID

const val DEFAULT_SESSION_CAP_SECONDS = 14_400L
const val SESSION_EXTEND_SECONDS = 7_200L
const val MAX_SESSION_CAP_SECONDS = 86_400L
const val MAX_ACTIVE_SESSIONS = 32
const val MAX_SESSION_HISTORY = 5_000

private const val MAX_SESSION_DATE = 32_503_680_000_000L // Year 3000.

internal val SAFE_ID_CHARS = Regex("[A-Za-z0-9._:-]+")

val SESSION_OPERATIONS: Set<Operation> = setOf(
    Operation.SESSION_START, Operation.SESSION_PAUSE, Operation.SESSION_RESUME,
    Operation.SESSION_EXTEND, Operation.SESSION_STOP,
)

fun isSessionOperation(op: Operation): Boolean = op in SESSION_OPERATIONS

/** Deterministic session id derived from an operation id so retries share the same session identity. */
fun deterministicSessionId(opId: String): String =
    if (opId.isBlank()) "" else UUID.nameUUIDFromBytes("steamshelf-session:$opId".toByteArray(StandardCharsets.UTF_8)).toString()

@Serializable
enum class SessionPhase { RUNNING, PAUSED }

@Serializable
data class ActiveSession(
    val id: String,
    val targetKey: String,
    val title: String,
    val kind: Kind,
    val deviceId: String,
    val startedAt: Long,
    val activeSeconds: Long = 0,
    val runningSince: Long? = null,
    val capSeconds: Long = DEFAULT_SESSION_CAP_SECONDS,
    val needsConfirmation: Boolean = false,
    val updatedAt: Long = 0,
) {
    val phase: SessionPhase get() = if (runningSince != null) SessionPhase.RUNNING else SessionPhase.PAUSED

    /**
     * Freezes elapsed whole seconds into [activeSeconds]. Reaching [capSeconds] pauses the clock
     * (`runningSince = null`, `needsConfirmation = true`) until extended, resumed or stopped.
     */
    fun settled(now: Long): ActiveSession {
        val since = runningSince ?: return copy(needsConfirmation = activeSeconds >= capSeconds)
        val delta = if (now <= since) 0L else (now - since) / 1_000L
        val remaining = (capSeconds - activeSeconds).coerceAtLeast(0L)
        return if (delta >= remaining) {
            copy(activeSeconds = capSeconds, runningSince = null, needsConfirmation = true)
        } else {
            copy(activeSeconds = activeSeconds + delta, runningSince = now, needsConfirmation = false)
        }
    }

    /** Exact whole seconds shown right now without mutating this session. */
    fun displaySeconds(now: Long): Long {
        val since = runningSince ?: return activeSeconds.coerceAtMost(capSeconds)
        if (now <= since) return activeSeconds
        val delta = (now - since) / 1_000L
        val remaining = (capSeconds - activeSeconds).coerceAtLeast(0L)
        return if (delta >= remaining) capSeconds else activeSeconds + delta
    }

    fun validate() {
        require(id.isNotBlank() && id.length <= 80 && id.matches(SAFE_ID_CHARS)) { "Invalid session identifier." }
        require(targetKey.isNotBlank() && targetKey.length <= 64 && targetKey.matches(SAFE_ID_CHARS)) { "Invalid session target." }
        require(title.isNotBlank() && title.length <= 300) { "Session title must be 1–300 characters." }
        require(deviceId.isNotBlank() && deviceId.length <= 64 && deviceId.matches(SAFE_ID_CHARS)) { "Invalid session device." }
        require(startedAt in 0..MAX_SESSION_DATE && (runningSince == null || runningSince in 0..MAX_SESSION_DATE)) {
            "Session date out of range."
        }
        require(updatedAt >= 0) { "Session update date out of range." }
        require(capSeconds in 1L..MAX_SESSION_CAP_SECONDS && activeSeconds in 0L..capSeconds) { "Session duration out of range." }
    }
}

@Serializable
data class SessionRecord(
    val id: String,
    val targetKey: String,
    val title: String,
    val kind: Kind,
    val startedAt: Long,
    val endedAt: Long,
    val durationSeconds: Long,
    val deviceId: String = "",
    val source: String = "timer",
    val externalRef: String = "",
) {
    /** Public validation shared by timer closes and desktop agent ingestion (`source = "agent"`). */
    fun validate() {
        require(id.isNotBlank() && id.length <= 80 && id.matches(SAFE_ID_CHARS)) { "Invalid session record identifier." }
        require(targetKey.isNotBlank() && targetKey.length <= 64 && targetKey.matches(SAFE_ID_CHARS)) { "Invalid session target." }
        require(title.isNotBlank() && title.length <= 300) { "Session title must be 1–300 characters." }
        require(deviceId.isEmpty() || (deviceId.length <= 64 && deviceId.matches(SAFE_ID_CHARS))) { "Invalid session device." }
        require(startedAt in 0..MAX_SESSION_DATE && endedAt in 0..MAX_SESSION_DATE && endedAt >= startedAt) {
            "Session date out of range."
        }
        require(durationSeconds in 1L..MAX_SESSION_CAP_SECONDS) { "Session duration must be 1 second to 24 hours." }
        require(source == "timer" || source == "agent") { "Unknown session source." }
        require(externalRef.length <= 200 && externalRef.none(Char::isISOControl)) { "Invalid session reference." }
    }
}

fun validateSessionRecord(record: SessionRecord): SessionRecord = record.also { it.validate() }

/** Adds an already-completed session (for example from a desktop agent) deduped by id, newest first, capped. */
fun Shelf.withSessionRecord(record: SessionRecord): Shelf {
    record.validate()
    if (sessionHistory.any { it.id == record.id }) return this
    val merged = (listOf(record) + sessionHistory).sortedByDescending { it.endedAt }.take(MAX_SESSION_HISTORY)
    return copy(sessionHistory = merged, revision = revision + 1)
}

private fun closedRecord(session: ActiveSession, durationSeconds: Long, endedAt: Long): SessionRecord = SessionRecord(
    id = session.id,
    targetKey = session.targetKey,
    title = session.title,
    kind = session.kind,
    startedAt = session.startedAt,
    endedAt = endedAt.coerceAtLeast(session.startedAt),
    durationSeconds = durationSeconds.coerceIn(1L, MAX_SESSION_CAP_SECONDS),
    deviceId = session.deviceId,
    source = "timer",
).also { it.validate() }

internal fun Shelf.applySessionChange(change: Change, now: Long, games: Set<String> = emptySet()): Shelf {
    val effectiveTime = (change.at ?: now).coerceIn(0L, now + 60_000L)
    val nextRev = revision + 1

    fun finish(next: Shelf, bump: Boolean = true): Shelf = next.copy(
        revision = if (bump) nextRev else revision,
        appliedOperationIds = recordAppliedOperation(appliedOperationIds, change.opId),
    )

    fun replaceActive(updated: ActiveSession): List<ActiveSession> {
        updated.validate()
        return activeSessions.map { if (it.id == updated.id) updated else it }
    }

    if (change.op == Operation.SESSION_START) {
        val key = change.key
        require(key.isNotBlank() && key.length <= 64 && (key in games || key in entries)) { "Title not found for session." }
        val device = change.deviceId.ifBlank { "default" }
        val title = change.name.ifBlank { entries[key]?.work?.title.orEmpty() }.trim()
        require(title.isNotBlank() && title.length <= 300) { "Session title must be 1–300 characters." }
        val kind = entries[key]?.work?.kind ?: change.sessionKind
        val id = deterministicSessionId(change.opId).ifBlank { UUID.randomUUID().toString() }
        if (activeSessions.any { it.id == id } || sessionHistory.any { it.id == id }) return this

        val otherDevices = activeSessions.filterNot { it.deviceId == device }
        require(otherDevices.size < MAX_ACTIVE_SESSIONS) { "Too many active sessions (max $MAX_ACTIVE_SESSIONS)." }

        var nextHistory = sessionHistory
        var nextEntries = entries
        var nextEntryRevisions = entryRevisions

        // Close any earlier session on this device before starting the new one.
        for (previous in activeSessions.filter { it.deviceId == device }) {
            val settled = previous.settled(effectiveTime)
            if (settled.activeSeconds <= 0L) continue
            val record = closedRecord(previous, settled.activeSeconds, effectiveTime)
            nextHistory = (listOf(record) + nextHistory.filterNot { it.id == record.id }).take(MAX_SESSION_HISTORY)
            val entry = nextEntries[record.targetKey]
            if (record.kind == Kind.GAME && entry != null) {
                var minutes = (record.durationSeconds / 60L).toInt()
                if (record.durationSeconds >= 30L && minutes == 0) minutes = 1
                val updated = entry.copy(
                    progress = (entry.progress.toLong() + minutes).coerceIn(0L, 10_000_000L).toInt(),
                    stage = if (entry.stage == Stage.DONE) Stage.DONE else Stage.ACTIVE,
                    changed = effectiveTime,
                )
                updated.validate()
                nextEntries = nextEntries + (record.targetKey to updated)
                nextEntryRevisions = nextEntryRevisions + (record.targetKey to nextRev)
            }
        }

        val started = ActiveSession(
            id = id, targetKey = key, title = title, kind = kind, deviceId = device,
            startedAt = effectiveTime, activeSeconds = 0, runningSince = effectiveTime,
            capSeconds = DEFAULT_SESSION_CAP_SECONDS, needsConfirmation = false, updatedAt = effectiveTime,
        ).also { it.validate() }

        return finish(
            copy(
                activeSessions = (otherDevices + started).take(MAX_ACTIVE_SESSIONS),
                sessionHistory = nextHistory,
                entries = nextEntries,
                entryRevisions = nextEntryRevisions,
            ),
        )
    }

    val lookupId = change.sessionId.ifBlank { change.list }
    val session = activeSessions.firstOrNull { it.id == lookupId }
        ?: if (lookupId.isBlank() && change.deviceId.isNotBlank()) activeSessions.firstOrNull { it.deviceId == change.deviceId } else null

    // Unknown or already-closed session: idempotent no-op, never an exception or duplicate record.
    if (session == null) return this

    return when (change.op) {
        Operation.SESSION_PAUSE -> {
            val s = session.settled(effectiveTime)
            if (session.runningSince == null && s.needsConfirmation == session.needsConfirmation) return this
            val paused = s.copy(
                runningSince = null,
                needsConfirmation = s.activeSeconds >= s.capSeconds,
                updatedAt = effectiveTime,
            )
            finish(copy(activeSessions = replaceActive(paused)))
        }
        Operation.SESSION_RESUME -> {
            val s = session.settled(effectiveTime)
            val resumed = if (s.needsConfirmation || s.activeSeconds >= s.capSeconds) {
                val cap = (s.capSeconds + SESSION_EXTEND_SECONDS).coerceAtMost(MAX_SESSION_CAP_SECONDS)
                s.copy(
                    capSeconds = cap,
                    runningSince = if (s.activeSeconds < cap) effectiveTime else null,
                    needsConfirmation = s.activeSeconds >= cap,
                    updatedAt = effectiveTime,
                )
            } else {
                s.copy(runningSince = effectiveTime, needsConfirmation = false, updatedAt = effectiveTime)
            }
            if (resumed == session) return this
            finish(copy(activeSessions = replaceActive(resumed)))
        }
        Operation.SESSION_EXTEND -> {
            val s = session.settled(effectiveTime)
            val cap = (s.capSeconds + SESSION_EXTEND_SECONDS).coerceAtMost(MAX_SESSION_CAP_SECONDS)
            val run = change.value != 0 && s.activeSeconds < cap
            val extended = s.copy(
                capSeconds = cap,
                runningSince = if (run) effectiveTime else null,
                needsConfirmation = s.activeSeconds >= cap,
                updatedAt = effectiveTime,
            )
            if (extended == session) return this
            finish(copy(activeSessions = replaceActive(extended)))
        }
        Operation.SESSION_STOP -> {
            val minutes = change.durationMinutes
            val durationSeconds = if (minutes != null) {
                require(minutes in 1..1_440) { "Session duration must be between 1 and 1,440 minutes." }
                minutes.toLong() * 60L
            } else {
                session.settled(effectiveTime).activeSeconds
            }
            var nextHistory = sessionHistory
            var nextEntries = entries
            var nextEntryRevisions = entryRevisions
            if (durationSeconds > 0L) {
                val record = closedRecord(session, durationSeconds, effectiveTime)
                nextHistory = (listOf(record) + nextHistory.filterNot { it.id == record.id }).take(MAX_SESSION_HISTORY)
                val entry = nextEntries[record.targetKey]
                // Owned games (`owned-<id>`) keep Steam's playtime in gameLogs untouched; saved entries track minutes.
                if (record.kind == Kind.GAME && entry != null) {
                    var addedMinutes = (record.durationSeconds / 60L).toInt()
                    if (record.durationSeconds >= 30L && addedMinutes == 0) addedMinutes = 1
                    val updated = entry.copy(
                        progress = (entry.progress.toLong() + addedMinutes).coerceIn(0L, 10_000_000L).toInt(),
                        stage = if (entry.stage == Stage.DONE) Stage.DONE else Stage.ACTIVE,
                        changed = effectiveTime,
                    )
                    updated.validate()
                    nextEntries = nextEntries + (record.targetKey to updated)
                    nextEntryRevisions = nextEntryRevisions + (record.targetKey to nextRev)
                }
            }
            finish(
                copy(
                    activeSessions = activeSessions.filterNot { it.id == session.id },
                    sessionHistory = nextHistory,
                    entries = nextEntries,
                    entryRevisions = nextEntryRevisions,
                ),
            )
        }
        else -> throw IllegalArgumentException("Not a session operation.")
    }
}
