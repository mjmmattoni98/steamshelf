package dev.steamshelf.session

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure, deterministic process-to-rule matcher. Never matches directory parts of executable paths and
 * never inspects full command lines (so secret arguments in argv are neither matched nor reported).
 */
object ProcessRuleMatcher {
    private const val MAX_REGEX_INPUT_CHARS = 255
    private val compiledRegexes = ConcurrentHashMap<String, Regex>()

    /**
     * Executable basename lowercased with [Locale.ROOT], with any `/` or `\` directory prefix removed.
     * Falls back to the first token of [ProcessSample.commandLine] only when [ProcessSample.name] is blank.
     */
    fun basenameOf(sample: ProcessSample): String {
        val fromName = extractBasename(sample.name)
        if (fromName.isNotEmpty()) return fromName
        val cmd = sample.commandLine.trim()
        if (cmd.isEmpty()) return ""
        val firstToken = if (cmd.startsWith("\"")) {
            val end = cmd.indexOf('"', 1)
            if (end > 1) cmd.substring(1, end) else cmd.substring(1)
        } else {
            cmd.takeWhile { !it.isWhitespace() }
        }
        return extractBasename(firstToken)
    }

    private fun extractBasename(raw: String): String {
        var s = raw.trim()
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length - 1)
        val slash = maxOf(s.lastIndexOf('/'), s.lastIndexOf('\\'))
        val base = if (slash >= 0) s.substring(slash + 1) else s
        return base.trim().trim('"').lowercase(Locale.ROOT)
    }

    fun matches(sample: ProcessSample, rule: WatchedProcessRule): Boolean {
        val base = basenameOf(sample)
        if (base.isEmpty()) return false
        val pattern = rule.match.trim().lowercase(Locale.ROOT)
        if (pattern.isEmpty()) return false
        return when (rule.mode) {
            MatchMode.NAME -> base == pattern || stripExeSuffix(base) == stripExeSuffix(pattern)
            MatchMode.EXACT_NAME -> base == pattern
            MatchMode.REGEX -> {
                val regex = cachedRegex(rule.match) ?: return false
                regex.containsMatchIn(base.take(MAX_REGEX_INPUT_CHARS))
            }
        }
    }

    private fun stripExeSuffix(value: String): String = if (value.endsWith(".exe")) value.dropLast(4) else value

    private fun cachedRegex(pattern: String): Regex? {
        compiledRegexes[pattern]?.let { return it }
        val compiled = try {
            Regex(pattern)
        } catch (_: Exception) {
            return null
        }
        if (compiledRegexes.size < 1_000) compiledRegexes[pattern] = compiled
        return compiled
    }

    /** Matching rules in config order, deduplicated by [WatchedProcessRule.id]. */
    fun matchingRules(sample: ProcessSample, rules: List<WatchedProcessRule>): List<WatchedProcessRule> {
        if (rules.isEmpty()) return emptyList()
        val seenIds = HashSet<String>()
        val result = ArrayList<WatchedProcessRule>()
        for (rule in rules) {
            if (rule.id !in seenIds && matches(sample, rule)) {
                seenIds.add(rule.id)
                result.add(rule)
            }
        }
        return result
    }

    /** The first matching rule in config order — a process is never counted under two targets at once. */
    fun firstMatchingRule(sample: ProcessSample, rules: List<WatchedProcessRule>): WatchedProcessRule? {
        for (rule in rules) {
            if (matches(sample, rule)) return rule
        }
        return null
    }
}
