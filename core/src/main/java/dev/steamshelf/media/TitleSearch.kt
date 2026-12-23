package dev.steamshelf.media

import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

private val marks = Regex("\\p{M}+")
private val punctuation = Regex("[^\\p{L}\\p{N}]+")
internal fun String.titleWords(): String = Normalizer.normalize(lowercase(), Normalizer.Form.NFD)
    .replace(marks, "").replace(punctuation, " ").trim()

private val spanish = setOf("el", "la", "los", "las", "de", "del", "al", "un", "una", "mi", "en", "y", "con", "sin", "por", "para", "que", "es")
private val english = setOf("the", "of", "an", "and", "in", "on", "at", "to", "with", "without", "from", "for", "my", "is", "it", "you")
internal val FILLER_WORDS = spanish + english

/** The title itself outranks any language guess, including for one-word and romanized titles. */
internal class TitleQuery(val text: String) {
    val words = text.titleWords()
    private val tokens = words.split(' ').filter(String::isNotEmpty).toSet()
    val hint = when {
        text.lowercase().any { it in "áéíóúñü¿¡" } || tokens.count { it in spanish } > tokens.count { it in english } -> "es"
        tokens.any { it in english } -> "en"
        else -> ""
    }

    fun exact(title: String) = words.isNotEmpty() && words == title.titleWords()

    fun match(title: String): Int {
        val candidate = title.titleWords()
        if (words.isEmpty() || candidate.isEmpty()) return 0
        if (words == candidate) return 100
        if (candidate.startsWith("$words ")) return 90
        if (" $candidate ".contains(" $words ")) return 80
        if (words.startsWith("$candidate ")) return 70
        return candidate.split(' ').toSet().count { it in tokens } * 60 / tokens.size
    }

    // Promote titles and phrases. Keep the provider's ranking for other queries (authors, ISBNs, etc.).
    fun ranked(works: List<Work>) = works.sortedByDescending { match(it.title).coerceAtLeast(70) }.distinctBy { it.key }
}

/** An unavailable translation must not hide a successful result from the source catalog. */
internal suspend fun <T> optionalTranslation(load: suspend () -> T): T? = try {
    withTimeoutOrNull(4500) { load() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
