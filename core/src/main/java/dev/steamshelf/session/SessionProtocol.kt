package dev.steamshelf.session

import dev.steamshelf.media.Kind
import kotlinx.serialization.Serializable
import java.util.regex.PatternSyntaxException

/** Endpoint on the user's own OmniShelf/SteamShelf server that receives desktop session batches. */
const val SESSION_REPORT_PATH = "/api/v1/sessions/report"

const val MAX_SESSION_REPORTS_PER_BATCH = 100
const val MAX_REPORT_DURATION_SECONDS = 21_600L // 6 hours per reported interval
const val REPORT_CLOCK_SKEW_MS = 5L * 60_000L
const val MAX_REPORT_AGE_MS = 30L * 24L * 60L * 60L * 1_000L
const val MAX_REGEX_PATTERN_LENGTH = 120
const val MAX_MATCH_PATTERN_LENGTH = 200

private val RULE_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")
private val AGENT_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")
private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/**
 * A single process observation on the local machine. Only [name]'s basename is ever placed in reports;
 * [commandLine] is optional local-only context and is never serialized or uploaded.
 */
data class ProcessSample(
    val pid: Long,
    val name: String,
    val commandLine: String = "",
    val startedAtEpochMs: Long = 0L,
)

@Serializable
enum class MatchMode {
    /** Case-insensitive basename equality, ignoring a trailing `.exe` on either side (`game` matches `game.exe`, not `game-launcher.exe`). */
    NAME,

    /** Case-insensitive exact basename equality (`game.exe` requires `.exe`; `game` only matches `game`). */
    EXACT_NAME,

    /** Kotlin [Regex.containsMatchIn] applied to the lowercase executable basename. Pattern max length 120. */
    REGEX,
}

@Serializable
data class WatchedProcessRule(
    val id: String,
    val match: String,
    val mode: MatchMode = MatchMode.NAME,
    val targetKey: String = "",
    val title: String,
    val kind: Kind = Kind.GAME,
    val steamAppId: Int? = null,
)

/** Explicit [WatchedProcessRule.targetKey] when given, otherwise `owned-<steamAppId>` when a positive Steam app id is set. */
fun WatchedProcessRule.resolvedTargetKey(): String =
    targetKey.ifBlank { steamAppId?.let { "owned-$it" }.orEmpty() }

/**
 * A closed, validated interval of active process time.
 * [processName] is the executable basename ONLY (never a path or command-line arguments).
 * [durationSeconds] is `(endedAt - startedAt) / 1000` (floor); interval length must be whole-second clean within 2s tolerance.
 */
@Serializable
data class SessionReport(
    val id: String,
    val targetKey: String,
    val title: String,
    val kind: Kind = Kind.GAME,
    val steamAppId: Int? = null,
    val processName: String,
    val startedAt: Long,
    val endedAt: Long,
    val durationSeconds: Long,
)

@Serializable
data class SessionReportBatch(
    val agentId: String,
    val deviceLabel: String = "",
    val reports: List<SessionReport>,
)

/**
 * Server acknowledgement for `POST /api/v1/sessions/report` (HTTP 200).
 *
 * Contract shared with the server:
 * - [accepted]: number of newly ingested reports.
 * - [duplicate]: number of reports whose `id` was already stored (idempotent retry — still a success).
 * - [rejected]: number of reports permanently refused by per-item validation.
 * - [errors]: map of **permanently rejected report IDs** (from this batch) to short machine-safe reason codes/messages.
 *   Entries for IDs not in the sent batch are ignored by the client.
 *
 * On HTTP 2xx the agent removes ALL IDs it sent from its local spool: accepted and duplicate items are done,
 * and IDs listed in [errors] are permanently invalid and dropped to avoid an infinite poison-retry loop.
 * Servers should therefore prefer HTTP 200 + per-item `errors` over whole-batch HTTP 400 whenever only some items
 * are invalid. HTTP 400/422 is reserved for a malformed batch envelope (bad JSON, bad `agentId`, 0 or >100 reports);
 * the agent drops that rejected batch's sent IDs from its active spool to avoid retrying a poison batch forever.
 * 401/403 pauses uploads (token problem; spool kept); 429 and 5xx back off and retry (spool kept).
 */
@Serializable
data class SessionReportAck(
    val accepted: Int = 0,
    val duplicate: Int = 0,
    val rejected: Int = 0,
    val errors: Map<String, String> = emptyMap(),
)

fun isValidTargetKey(targetKey: String): Boolean =
    targetKey.isNotBlank() &&
        targetKey.length <= 64 &&
        targetKey == targetKey.trim() &&
        targetKey.none { it.isISOControl() || it.isWhitespace() }

fun isValidAgentId(agentId: String): Boolean = AGENT_ID_REGEX.matches(agentId)

fun isValidRuleId(id: String): Boolean = RULE_ID_REGEX.matches(id)

/**
 * Conservative ReDoS guard for user-configured regexes matched on basenames:
 * rejects overlong patterns, invalid syntax, numeric backreferences, and nested quantifiers such as
 * `(.+)+`, `(.*)*`, `(a+){2,}` or `([a-z]+)*+`.
 */
fun isSafeSessionRegex(pattern: String): Boolean {
    if (pattern.isBlank() || pattern.length > MAX_REGEX_PATTERN_LENGTH) return false
    if (pattern.any { it.isISOControl() }) return false
    try {
        Regex(pattern)
    } catch (_: PatternSyntaxException) {
        return false
    } catch (_: IllegalArgumentException) {
        return false
    }

    var inClass = false
    var i = 0
    val groupHasQuantifier = ArrayList<Boolean>()
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\\') {
            if (i + 1 >= pattern.length) return false
            val next = pattern[i + 1]
            if (!inClass && next in '1'..'9') return false // numeric backreference
            i += 2
            continue
        }
        if (inClass) {
            if (c == ']') inClass = false
            i++
            continue
        }
        when (c) {
            '[' -> inClass = true
            '(' -> groupHasQuantifier.add(false)
            ')' -> {
                if (groupHasQuantifier.isEmpty()) return false
                val innerQuantified = groupHasQuantifier.removeAt(groupHasQuantifier.lastIndex)
                // Propagate quantifier presence to enclosing group for outer closes.
                if (innerQuantified && groupHasQuantifier.isNotEmpty()) {
                    groupHasQuantifier[groupHasQuantifier.lastIndex] = true
                }
                var j = i + 1
                while (j < pattern.length && pattern[j] == ' ') j++
                if (j < pattern.length) {
                    val next = pattern[j]
                    if (innerQuantified && (next == '*' || next == '+' || (next == '{' && j + 1 < pattern.length && pattern[j + 1].isDigit()))) {
                        return false
                    }
                }
            }
            '*', '+' -> {
                if (groupHasQuantifier.isNotEmpty()) groupHasQuantifier[groupHasQuantifier.lastIndex] = true
            }
            '{' -> {
                if (i + 1 < pattern.length && pattern[i + 1].isDigit()) {
                    if (groupHasQuantifier.isNotEmpty()) groupHasQuantifier[groupHasQuantifier.lastIndex] = true
                }
            }
        }
        i++
    }
    return groupHasQuantifier.isEmpty() && !inClass
}

fun validateWatchedProcessRule(rule: WatchedProcessRule) {
    require(isValidRuleId(rule.id)) { "Invalid rule id '${rule.id}': must match [A-Za-z0-9_-]{1,64}" }
    val match = rule.match.trim()
    require(rule.match.isNotBlank() && rule.match.length <= MAX_MATCH_PATTERN_LENGTH && rule.match.none { it.isISOControl() }) {
        "Rule '${rule.id}' has invalid match pattern (must be non-blank, <=$MAX_MATCH_PATTERN_LENGTH chars, no control chars)"
    }
    if (rule.mode == MatchMode.REGEX) {
        require(isSafeSessionRegex(rule.match)) {
            "Rule '${rule.id}' has unsafe or invalid REGEX pattern (max $MAX_REGEX_PATTERN_LENGTH chars, nested quantifiers disallowed)"
        }
    } else {
        require('/' !in match && '\\' !in match) { "Rule '${rule.id}' match must be an executable name, not a path" }
    }
    require(rule.title.isNotBlank() && rule.title.length <= 300 && rule.title.none { it.isISOControl() }) {
        "Rule '${rule.id}' has invalid title (non-blank, <=300 chars, no control chars)"
    }
    require(rule.steamAppId == null || rule.steamAppId > 0) { "Rule '${rule.id}' steamAppId must be positive when set" }
    require(isValidTargetKey(rule.resolvedTargetKey())) {
        "Rule '${rule.id}' needs a valid targetKey (<=64 safe chars) or a positive steamAppId"
    }
}

fun validateWatchedProcessRules(rules: List<WatchedProcessRule>, maxRules: Int = 500) {
    require(rules.isNotEmpty()) { "At least one watched process rule is required" }
    require(rules.size <= maxRules) { "Too many rules (${rules.size}); max is $maxRules" }
    val ids = HashSet<String>(rules.size)
    for (rule in rules) {
        validateWatchedProcessRule(rule)
        require(ids.add(rule.id)) { "Duplicate rule id '${rule.id}'" }
    }
}

fun validateSessionReport(r: SessionReport, nowMs: Long) {
    require(UUID_REGEX.matches(r.id)) { "Report id is not a UUID" }
    val targetOk = isValidTargetKey(r.targetKey)
    val steamOk = r.steamAppId != null && r.steamAppId > 0
    require(targetOk || steamOk) { "Report targetKey or steamAppId is invalid" }
    require(r.targetKey.isEmpty() || isValidTargetKey(r.targetKey)) { "Report targetKey has unsafe characters" }
    require(r.steamAppId == null || r.steamAppId > 0) { "Report steamAppId must be positive" }
    require(r.title.isNotBlank() && r.title.length <= 300 && r.title.none { it.isISOControl() }) { "Report title invalid" }
    require(
        r.processName.isNotBlank() &&
            r.processName.length <= 120 &&
            '/' !in r.processName &&
            '\\' !in r.processName &&
            r.processName.none { it.isISOControl() },
    ) { "Report processName must be a plain executable basename (<=120 chars, no path separators)" }
    require(r.durationSeconds in 1L..MAX_REPORT_DURATION_SECONDS) { "Report durationSeconds out of range (1..$MAX_REPORT_DURATION_SECONDS)" }
    require(r.endedAt > r.startedAt) { "Report endedAt must be after startedAt" }
    val diffSeconds = kotlin.math.abs((r.endedAt - r.startedAt) / 1_000L - r.durationSeconds)
    require(diffSeconds <= 2L) { "Report durationSeconds does not match endedAt-startedAt" }
    require(r.startedAt >= 0L) { "Report startedAt must be >= 0" }
    require(r.endedAt <= nowMs + REPORT_CLOCK_SKEW_MS) { "Report endedAt is too far in the future" }
    require(nowMs - r.endedAt <= MAX_REPORT_AGE_MS) { "Report endedAt is older than 30 days" }
}

fun SessionReport.isValid(nowMs: Long): Boolean = try {
    validateSessionReport(this, nowMs)
    true
} catch (_: IllegalArgumentException) {
    false
}

fun validateSessionReportBatch(batch: SessionReportBatch, nowMs: Long) {
    require(isValidAgentId(batch.agentId)) { "Invalid agentId (must match [A-Za-z0-9_-]{1,64})" }
    require(batch.deviceLabel.length <= 80 && batch.deviceLabel.none { it.isISOControl() }) { "Invalid deviceLabel (<=80 chars, no control chars)" }
    require(batch.reports.size in 1..MAX_SESSION_REPORTS_PER_BATCH) { "reports must contain 1..$MAX_SESSION_REPORTS_PER_BATCH items" }
    for (report in batch.reports) validateSessionReport(report, nowMs)
}

fun SessionReportBatch.isValid(nowMs: Long): Boolean = try {
    validateSessionReportBatch(this, nowMs)
    true
} catch (_: IllegalArgumentException) {
    false
}
