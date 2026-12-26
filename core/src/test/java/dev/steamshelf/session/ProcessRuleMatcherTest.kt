package dev.steamshelf.session

import dev.steamshelf.media.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ProcessRuleMatcherTest {
    private val baseRule = WatchedProcessRule(
        id = "r1",
        match = "Game.exe",
        title = "Game",
        steamAppId = 1245620,
    )

    @Test
    fun `NAME matches basename with and without exe ignoring case but never substrings`() {
        val rule = baseRule.copy(mode = MatchMode.NAME, match = "Game.exe")
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "Game.exe", startedAtEpochMs = 1), rule))
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "game", startedAtEpochMs = 1), rule))
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "C:\\Games\\GAME.EXE", startedAtEpochMs = 1), rule))
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "/opt/games/Game", startedAtEpochMs = 1), rule))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "GameLauncher.exe", startedAtEpochMs = 1), rule))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "Game-Launcher.exe", startedAtEpochMs = 1), rule))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "MyGame.exe", startedAtEpochMs = 1), rule))
    }

    @Test
    fun `EXACT_NAME is stricter about the exe suffix`() {
        val withExe = baseRule.copy(mode = MatchMode.EXACT_NAME, match = "game.exe")
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "GAME.exe"), withExe))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "game"), withExe))

        val withoutExe = withExe.copy(match = "game")
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "game"), withoutExe))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "game.exe"), withoutExe))
    }

    @Test
    fun `REGEX runs against basename only and never command line arguments`() {
        val rule = baseRule.copy(mode = MatchMode.REGEX, match = "^game\\.(exe|bin)$")
        assertTrue(ProcessRuleMatcher.matches(ProcessSample(1, "/srv/secret-dir/game.exe"), rule))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "/srv/game.exe/subdir"), rule))
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "/srv/game.exe.bak"), rule))

        // A pattern containing '/' cannot match a basename.
        val pathRegex = rule.copy(match = "^/srv/")
        assertFalse(ProcessRuleMatcher.matches(ProcessSample(1, "/srv/game.exe"), pathRegex))

        // Command line args (which might contain tokens) are never matched nor reported.
        val secretArgRule = rule.copy(match = "supersecretarg")
        assertFalse(
            ProcessRuleMatcher.matches(
                ProcessSample(1, "game.exe", commandLine = "game.exe --token supersecretarg", startedAtEpochMs = 10),
                secretArgRule,
            ),
        )
    }

    @Test
    fun `basenameOf strips unix and windows paths and uses Locale ROOT`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertEquals("i.exe", ProcessRuleMatcher.basenameOf(ProcessSample(1, "C:\\Tools\\I.EXE")))
        } finally {
            Locale.setDefault(previous)
        }
        assertEquals("eldenring.exe", ProcessRuleMatcher.basenameOf(ProcessSample(1, "C:/Games\\ELDENRING.exe")))
        assertEquals("game", ProcessRuleMatcher.basenameOf(ProcessSample(1, "", commandLine = "\"/opt/my games/game\" --flag 1")))
    }

    @Test
    fun `matchingRules returns config order deduped by id and firstMatchingRule wins`() {
        val first = baseRule.copy(id = "a", match = "game.exe", title = "First")
        val second = baseRule.copy(id = "b", match = "game", title = "Second")
        val rules = listOf(first, second, first.copy(title = "Duplicate id variant"))
        val sample = ProcessSample(1, "Game.exe")

        assertEquals(listOf("a", "b"), ProcessRuleMatcher.matchingRules(sample, rules).map { it.id })
        assertEquals("a", ProcessRuleMatcher.firstMatchingRule(sample, rules)?.id)
        assertNull(ProcessRuleMatcher.firstMatchingRule(ProcessSample(2, "other.exe"), rules))
    }

    @Test
    fun `rule validation rejects catastrophic regexes, syntax errors, bad ids and missing targets`() {
        val regexBase = baseRule.copy(mode = MatchMode.REGEX, targetKey = "manual-123")
        for (bad in listOf("(.+)+", "(.*)*", "(a+)+b", "([a-z]+)*+", "(a+){2,3}", "[", "\\1", "a".repeat(121))) {
            assertThrows("Expected unsafe regex rejected: $bad", IllegalArgumentException::class.java) {
                validateWatchedProcessRules(listOf(regexBase.copy(match = bad)))
            }
        }
        // Normal regexes pass.
        validateWatchedProcessRules(listOf(regexBase.copy(match = "^(elden|dark).*\\.exe$")))

        assertThrows(IllegalArgumentException::class.java) {
            validateWatchedProcessRules(listOf(baseRule, baseRule)) // duplicate id
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateWatchedProcessRules(listOf(baseRule.copy(id = "bad id!")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateWatchedProcessRules(emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateWatchedProcessRules(listOf(baseRule.copy(targetKey = "", steamAppId = null)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateWatchedProcessRules(listOf(baseRule.copy(steamAppId = -5, targetKey = "")))
        }
    }

    @Test
    fun `resolvedTargetKey prefers explicit targetKey then owned steamAppId`() {
        assertEquals("owned-1245620", baseRule.resolvedTargetKey())
        assertEquals("manual-abc", baseRule.copy(targetKey = "manual-abc").resolvedTargetKey())
    }

    @Test
    fun `session report and batch validation enforce protocol limits`() {
        val now = 1_800_000_000_000L
        val valid = SessionReport(
            id = "123e4567-e89b-42d3-a456-426614174000",
            targetKey = "owned-1245620",
            title = "ELDEN RING",
            kind = Kind.GAME,
            steamAppId = 1245620,
            processName = "eldenring.exe",
            startedAt = now - 60_000L,
            endedAt = now,
            durationSeconds = 60L,
        )
        validateSessionReport(valid, now)
        assertTrue(valid.isValid(now))

        val invalidReports = listOf(
            valid.copy(id = "not-a-uuid"),
            valid.copy(id = "1-1-1-1-1"), // UUID.fromString would accept this; regex must not
            valid.copy(durationSeconds = 21_601L, endedAt = valid.startedAt + 21_601_000L), // > 6h
            valid.copy(durationSeconds = 0L),
            valid.copy(durationSeconds = -3L, endedAt = valid.startedAt - 3_000L),
            valid.copy(durationSeconds = 75L), // mismatch with 60s span
            valid.copy(endedAt = valid.startedAt), // zero span
            valid.copy(startedAt = -1L),
            valid.copy(startedAt = now + 10 * 60_000L, endedAt = now + 11 * 60_000L), // beyond 5min skew
            valid.copy(startedAt = now - 40L * 86_400_000L, endedAt = now - 40L * 86_400_000L + 60_000L), // older than 30 days
            valid.copy(processName = "/usr/bin/eldenring.exe"),
            valid.copy(processName = "C:\\Games\\eldenring.exe"),
            valid.copy(processName = "game\u0000.exe"),
            valid.copy(title = ""),
            valid.copy(targetKey = "", steamAppId = null),
        )
        for (bad in invalidReports) {
            assertThrows("Expected invalid report rejected: $bad", IllegalArgumentException::class.java) {
                validateSessionReport(bad, now)
            }
            assertFalse(bad.isValid(now))
        }

        val batch = SessionReportBatch(agentId = "pc-agent_1", deviceLabel = "Desktop", reports = listOf(valid))
        assertTrue(batch.isValid(now))
        assertFalse(batch.copy(agentId = "bad agent!").isValid(now))
        assertFalse(batch.copy(reports = emptyList()).isValid(now))
        assertFalse(batch.copy(reports = List(101) { valid.copy(id = java.util.UUID.randomUUID().toString()) }).isValid(now))
        assertFalse(batch.copy(deviceLabel = "x".repeat(81)).isValid(now))
    }
}
