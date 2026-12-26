package dev.steamshelf.session

import dev.steamshelf.media.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTrackerTest {
    private val base = 1_800_000_000_000L

    private val eldenRule = WatchedProcessRule(
        id = "elden",
        match = "eldenring.exe",
        mode = MatchMode.NAME,
        targetKey = "",
        title = "ELDEN RING",
        kind = Kind.GAME,
        steamAppId = 1245620,
    )

    private fun sample(pid: Long = 10, name: String = "C:\\Games\\eldenring.exe", start: Long = base) =
        ProcessSample(pid = pid, name = name, startedAtEpochMs = start)

    private fun assertContiguous(reports: List<SessionReport>) {
        val sorted = reports.sortedBy { it.startedAt }
        for (i in 0 until sorted.size) {
            val r = sorted[i]
            assertTrue("duration >= 1s: $r", r.durationSeconds >= 1L)
            assertEquals((r.endedAt - r.startedAt) / 1_000L, r.durationSeconds)
            assertFalse("processName must be basename only", r.processName.contains("/") || r.processName.contains("\\"))
            assertTrue("id is UUID", r.id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
            if (i > 0) {
                assertEquals("contiguous non-overlapping intervals", sorted[i - 1].endedAt, r.startedAt)
            }
        }
    }

    @Test
    fun `segments are contiguous bounded and IDs are deterministic across identical runs`() {
        fun runOnce(): List<SessionReport> {
            val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 300_000L)
            val emitted = mutableListOf<SessionReport>()
            val ticks = listOf(0L, 30_000L, 60_000L, 90_000L, 200_000L, 260_000L, 300_000L)
            var lastNow = base
            for (offset in ticks) {
                lastNow = base + offset
                emitted += tracker.tick(listOf(sample()), lastNow, listOf(eldenRule))
            }
            emitted += tracker.flushAll(lastNow)
            assertEquals(0, tracker.trackedCount())
            return emitted
        }

        val first = runOnce()
        val second = runOnce()
        assertEquals("identical tick sequences yield identical report IDs", first.map { it.id }, second.map { it.id })
        assertEquals(first, second)

        assertContiguous(first)
        // All 300s between first observation and last confirmation are reported once (no double counting).
        assertEquals(300L, first.sumOf { it.durationSeconds })
        assertEquals(base, first.minOf { it.startedAt })
        assertEquals(base + 300_000L, first.maxOf { it.endedAt })
        assertTrue(first.all { it.endedAt - it.startedAt <= 300_000L })
        assertTrue(first.all { it.targetKey == "owned-1245620" && it.processName == "eldenring.exe" })
        for (r in first) validateSessionReport(r, base + 300_000L)

        // Retry of the same report object keeps the exact same ID (offline spool preserves object).
        assertEquals(first.first().id, first.first().copy().id)
    }

    @Test
    fun `large gap below sleep threshold is emitted in flush chunks capped by maxSegmentMs`() {
        val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 120_000L, sleepGapMs = 600_000L)
        val rules = listOf(eldenRule)
        assertTrue(tracker.tick(listOf(sample()), base, rules).isEmpty())
        // 200s elapsed (< 600s sleepGap), complete 60s chunks emitted: 3 chunks of 60s, 20s remainder open.
        val emitted = tracker.tick(listOf(sample()), base + 200_000L, rules)
        assertEquals(3, emitted.size)
        assertEquals(listOf(60L, 60L, 60L), emitted.map { it.durationSeconds })
        assertContiguous(emitted)
        // Exit closes remainder up to lastSeenMs (20s) in a chunk <= maxSegmentMs and >= 1s.
        val closed = tracker.tick(emptyList(), base + 250_000L, rules)
        assertEquals(1, closed.size)
        assertEquals(20L, closed.single().durationSeconds)
        assertEquals(base + 180_000L, closed.single().startedAt)
        assertEquals(base + 200_000L, closed.single().endedAt) // lastSeen, NOT the 250s observation time
    }

    @Test
    fun `process disappearance closes at lastSeenMs and discards sub-second tail`() {
        val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 3_600_000L)
        val rules = listOf(eldenRule)
        tracker.tick(listOf(sample()), base, rules)
        tracker.tick(listOf(sample()), base + 20_000L, rules) // lastSeen = +20s
        val closed = tracker.tick(emptyList(), base + 55_000L, rules)
        assertEquals(1, closed.size)
        assertEquals(base, closed.single().startedAt)
        assertEquals(base + 20_000L, closed.single().endedAt)
        assertEquals(20L, closed.single().durationSeconds)

        // Sub-second remainder discarded cleanly, no zero-duration report ever emitted.
        val t2 = base + 1_000_000L
        val tracker2 = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 3_600_000L)
        tracker2.tick(listOf(sample(start = t2)), t2, rules)
        tracker2.tick(listOf(sample(start = t2)), t2 + 400L, rules) // 400ms tail only
        assertTrue(tracker2.flushAll(t2 + 400L).isEmpty())
    }

    @Test
    fun `sleep gap over 5 minutes is never counted and resumes fresh cursor`() {
        val tracker = SessionTracker(flushIntervalMs = 120_000L, maxSegmentMs = 3_600_000L)
        val rules = listOf(eldenRule)
        val fourHours = 4L * 60L * 60L * 1_000L

        assertTrue(tracker.tick(listOf(sample()), base, rules).isEmpty())
        // 10:00 -> 14:00 directly: nothing reported for the 4h sleep, cursor resumes at 14:00.
        assertTrue(tracker.tick(listOf(sample()), base + fourHours, rules).isEmpty())
        val afterWake = tracker.tick(listOf(sample()), base + fourHours + 120_000L, rules)
        assertEquals(1, afterWake.size)
        assertEquals(base + fourHours, afterWake.single().startedAt)
        assertEquals(120L, afterWake.single().durationSeconds)

        // Also with an unflushed partial active tail before sleep: only the active tail is emitted.
        val t2 = base + 10_000_000L
        val tracker2 = SessionTracker(flushIntervalMs = 120_000L, maxSegmentMs = 3_600_000L)
        tracker2.tick(listOf(sample()), t2, rules)
        tracker2.tick(listOf(sample()), t2 + 30_000L, rules) // 30s active, unflushed
        val closedBeforeSleep = tracker2.tick(listOf(sample()), t2 + fourHours, rules)
        assertEquals(1, closedBeforeSleep.size)
        assertEquals(30L, closedBeforeSleep.single().durationSeconds)
        assertEquals(t2 + 30_000L, closedBeforeSleep.single().endedAt)
    }

    @Test
    fun `PID reuse with new startedAt creates separate groups without merging`() {
        val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 3_600_000L)
        val rules = listOf(eldenRule)
        val s1 = base - 10_000L
        val s2 = base + 120_000L

        tracker.tick(listOf(sample(pid = 42, start = s1)), base, rules)
        val firstGroup = tracker.tick(listOf(sample(pid = 42, start = s1)), base + 60_000L, rules)
        assertEquals(1, firstGroup.size)

        // PID 42 reappears with a brand-new OS start instant, even without an intermediate empty tick.
        val secondGroup = tracker.tick(listOf(sample(pid = 42, start = s2)), base + 120_000L, rules)
        assertTrue(secondGroup.isEmpty()) // fresh cursor at nowMs (120s), never backfills s1
        val secondEmitted = tracker.tick(listOf(sample(pid = 42, start = s2)), base + 180_000L, rules)
        assertEquals(1, secondEmitted.size)
        assertEquals(base + 120_000L, secondEmitted.single().startedAt)
        assertEquals(base + 180_000L, secondEmitted.single().endedAt)
        assertEquals(60L, secondEmitted.single().durationSeconds)
        assertFalse(firstGroup.single().id == secondEmitted.single().id)
        assertEquals(1, tracker.trackedCount())
        assertEquals(0, tracker.flushAll(base + 180_000L).size)
        assertEquals(0, tracker.trackedCount())
    }

    @Test
    fun `overlapping rules only credit first matching rule and never double count`() {
        val ruleA = eldenRule.copy(id = "first", targetKey = "owned-111", steamAppId = 111)
        val ruleB = eldenRule.copy(id = "second", targetKey = "owned-222", steamAppId = 222)
        val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 3_600_000L)
        val rules = listOf(ruleA, ruleB)
        val out = mutableListOf<SessionReport>()
        out += tracker.tick(listOf(sample()), base, rules)
        out += tracker.tick(listOf(sample()), base + 60_000L, rules)
        out += tracker.tick(emptyList(), base + 70_000L, rules)

        assertEquals(1, out.size)
        assertEquals("owned-111", out.single().targetKey)
        assertEquals(60L, out.sumOf { it.durationSeconds })
    }

    @Test
    fun `rule change for same process flushes old rule and starts new rule at now`() {
        val tracker = SessionTracker(flushIntervalMs = 120_000L, maxSegmentMs = 3_600_000L)
        val otherRule = WatchedProcessRule(
            id = "other",
            match = "eldenring", // also matches eldenring.exe via NAME
            title = "Other mapping",
            targetKey = "manual-other",
        )
        tracker.tick(listOf(sample()), base, listOf(eldenRule))
        tracker.tick(listOf(sample()), base + 30_000L, listOf(eldenRule)) // lastSeen = 30s
        // Config edited: now only otherRule applies to this process.
        val switched = tracker.tick(listOf(sample()), base + 90_000L, listOf(otherRule))
        assertEquals(1, switched.size)
        assertEquals("owned-1245620", switched.single().targetKey)
        assertEquals(base + 30_000L, switched.single().endedAt)
        assertEquals(30L, switched.single().durationSeconds)

        val later = tracker.tick(listOf(sample()), base + 210_000L, listOf(otherRule))
        assertEquals(1, later.size)
        assertEquals("manual-other", later.single().targetKey)
        assertEquals(base + 90_000L, later.single().startedAt)
        assertEquals(base + 210_000L, later.single().endedAt)
    }

    @Test
    fun `unknown startedAt uses first observed pid key and absurd future start is ignored`() {
        val tracker = SessionTracker(flushIntervalMs = 60_000L, maxSegmentMs = 3_600_000L)
        val rules = listOf(eldenRule)
        val zeroStart = sample(pid = 5, start = 0L)
        assertTrue(tracker.tick(listOf(zeroStart), base, rules).isEmpty())
        assertEquals(1, tracker.trackedCount())
        val emitted = tracker.tick(listOf(zeroStart), base + 60_000L, rules)
        assertEquals(1, emitted.size)
        assertEquals(base, emitted.single().startedAt)
        assertEquals(60L, emitted.single().durationSeconds)

        // Absurd future start (> now + 60s) ignored entirely.
        val absurd = sample(pid = 99, start = base + 10 * 60_000L)
        tracker.tick(listOf(absurd), base + 120_000L, rules)
        assertFalse(tracker.tick(listOf(absurd), base + 120_000L, rules).any { it.startedAt == base + 120_000L })
    }
}
