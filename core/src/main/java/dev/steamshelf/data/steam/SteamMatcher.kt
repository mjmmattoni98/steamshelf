package dev.steamshelf.data.steam

import dev.steamshelf.data.hltb.HltbMatcher
import java.text.Normalizer
import java.util.Locale

/**
 * Matches imported non-Steam game titles against Steam store search candidates. Strict about numbers,
 * sequels and version qualifiers (Legacy, Enhanced, Remastered, Definitive, etc.) so separate editions,
 * exclusives or delisted games aren't attached to the wrong Steam app.
 */
object SteamMatcher {
    /** High bar for automatic matching so unrelated titles aren't attached; misses can be matched manually or use HLTB artwork. */
    const val MIN_SIMILARITY = 0.85

    private val trademarks = Regex("[™®©]")
    private val combiningMarks = Regex("\\p{M}+")
    private val possessive = Regex("(?<=\\p{L})['’]s\\b", RegexOption.IGNORE_CASE)
    private val nonAlphaNum = Regex("[^\\p{L}\\p{N}]+")
    private val spaces = Regex("\\s+")

    /**
     * Packaging/DLC bundle suffixes that map to the same base game on Steam. Version qualifiers that
     * frequently identify separate Steam apps (Legacy, Enhanced, Remastered, Definitive, Special,
     * Legendary, Anniversary, Director's Cut) are intentionally preserved.
     */
    private val retailEdition = Regex(
        "(?i)[\\s:–—-]*\\b(" +
            "game of the year|goty|complete|deluxe|digital deluxe|gold|" +
            "ultimate|collector'?s|premium|standard|royal|super deluxe" +
            ")( edition)?\\s*$",
    )

    private val romanNumerals = mapOf(
        "ii" to "2",
        "iii" to "3",
        "iv" to "4",
        "v" to "5",
        "vi" to "6",
        "vii" to "7",
        "viii" to "8",
        "ix" to "9",
        "x" to "10",
    )

    /** Ordered search queries to try on Steam: exact cleaned title first, then packaging-stripped fallbacks. */
    fun searchQueries(title: String): List<String> {
        val cleaned = title.replace(trademarks, "").replace(spaces, " ").trim()
        val stripped = stripRetailEdition(cleaned)
        val spacedUnderscores = stripped.replace('_', ' ').replace(spaces, " ").trim()
        val seen = HashSet<String>()
        return listOf(cleaned, stripped, spacedUnderscores)
            .filter { it.isNotEmpty() && seen.add(it.lowercase(Locale.ROOT)) }
    }

    /** Picks the highest-scoring Steam candidate meeting [MIN_SIMILARITY], breaking ties by Steam's order. */
    fun bestMatch(importedTitle: String, candidates: List<SteamStoreMatch>): SteamStoreMatch? =
        candidates
            .map { candidate -> candidate to score(importedTitle, candidate.name) }
            .filter { (_, score) -> score >= MIN_SIMILARITY }
            .maxByOrNull { (_, score) -> score }
            ?.first

    /** Similarity in 0..1 between an imported title and a Steam store title, or 0 if sequel numbers conflict. */
    fun score(importedTitle: String, candidateTitle: String): Double {
        val fullImported = normalize(importedTitle)
        val fullCandidate = normalize(candidateTitle)
        if (fullImported.isEmpty() || fullCandidate.isEmpty()) return 0.0
        if (fullImported == fullCandidate) return 1.0
        if (dropLeadingThe(fullImported) == dropLeadingThe(fullCandidate)) return 0.98

        val strippedImported = normalize(stripRetailEdition(importedTitle))
        val strippedCandidate = normalize(stripRetailEdition(candidateTitle))

        return maxOf(
            pairScore(fullImported, fullCandidate, penalty = 0.0),
            pairScore(strippedImported, strippedCandidate, penalty = 0.03),
        )
    }

    private fun pairScore(a: String, b: String, penalty: Double): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (numbers(a) != numbers(b)) return 0.0
        var s = HltbMatcher.nameScore(a, b)
        if (dropLeadingThe(a) == dropLeadingThe(b)) s = maxOf(s, 0.97)
        return (s - penalty).coerceAtLeast(0.0)
    }

    private fun stripRetailEdition(title: String): String {
        var current = title.replace(trademarks, "")
        repeat(2) { current = current.replace(retailEdition, "") }
        current = current.replace(spaces, " ").trim().trimEnd(':', '-', '–', '—').trim()
        return current.ifEmpty { title.replace(trademarks, "").trim() }
    }

    internal fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(text.replace(trademarks, ""), Normalizer.Form.NFD)
        val folded = combiningMarks.replace(decomposed, "")
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
            .replace(possessive, "s")
            .replace('_', ' ')
            .replace(nonAlphaNum, " ")
            .trim()
        if (folded.isEmpty()) return ""
        return folded.split(spaces).joinToString(" ") { token -> romanNumerals[token] ?: token }
    }

    private fun numbers(normalized: String): List<String> =
        normalized.split(' ').filter { token -> token.isNotEmpty() && token.all(Char::isDigit) }

    private fun dropLeadingThe(normalized: String): String =
        if (normalized.startsWith("the ") && normalized.length > 4) normalized.removePrefix("the ") else normalized
}
