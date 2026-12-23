package dev.steamshelf.media

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.*

// Cross-language page links identify the same article even when its titles share no words.
internal data class Article(
    val id: Int, val title: String, val other: String?, val entity: String?, val subject: String,
    val intro: String, val image: String?, val language: String,
) {
    val name get() = title.withoutQualifier()
    val isFilm get() = if (language == "es") subject.contains("película", true) || title.contains("(película")
        else (film.containsMatchIn(subject) || title.contains("film)")) && !subject.contains("film series", true)
    val url get() = "https://$language.wikipedia.org/?curid=$id"
}

private val film = Regex("\\bfilm\\b", RegexOption.IGNORE_CASE)
private val year = Regex("\\b(18|19|20)[0-9]{2}\\b")
private val qualifier = Regex(" \\((?:película|serie de televisión|anime|manga|film|TV series|[0-9]{4} film)[^)]*\\)$")
private fun String.withoutQualifier() = replace(qualifier, "")

internal suspend fun Sources.articles(language: String, search: String, limit: Int): List<Article> =
    articles(language, limit, "generator" to "search", "gsrsearch" to search, "gsrlimit" to limit)

/** At most 20 [titles]: Wikipedia returns no more summaries at once. */
internal suspend fun Sources.articlesNamed(language: String, titles: List<String>): List<Article> =
    if (titles.isEmpty()) emptyList() else articles(language, 20, "titles" to titles.joinToString("|"))

private suspend fun Sources.articles(language: String, limit: Int, vararg selection: Pair<String, Any>): List<Article> {
    val data = request("https://$language.wikipedia.org/w/api.php",
        "action" to "query", "format" to "json", "formatversion" to 2, *selection,
        "prop" to "langlinks|pageprops|pageterms|extracts|pageimages", "ppprop" to "wikibase_item",
        "wbptterms" to "description", "lllang" to if (language == "es") "en" else "es", "lllimit" to limit,
        "explaintext" to 1, "exintro" to 1, "exchars" to 900, "exlimit" to limit,
        "pithumbsize" to 320, "pilimit" to limit, "pilicense" to "any").obj()
    check("error" !in data)
    return data.obj("query").rows("pages").sortedBy { it.num("index") }.mapNotNull { page ->
        Article(page.num("pageid") ?: return@mapNotNull null, page.str("title") ?: return@mapNotNull null,
            page.rows("langlinks").firstOrNull()?.str("title"), page.obj("pageprops").str("wikibase_item"),
            page.obj("terms").strings("description").firstOrNull().orEmpty(), page.str("extract").orEmpty().clean(),
            page.obj("thumbnail").str("source")?.takeIf { it.startsWith("https://") }, language)
    }
}

/** [spanishId] is the same film's Spanish page, whose key every language shares. */
internal fun Article.filmWork(spanishId: Int?, artwork: String?, localized: String? = null) =
    Work(if (spanishId != null) "wiki-$spanishId" else "wikien-$id", Kind.MOVIE, (localized ?: name).take(300),
        year.find("$subject $title")?.value?.toIntOrNull(), by = subject.take(250), link = url, description = intro,
        image = artwork, language = language)

private data class PageReference(val id: Int, val image: String?)

// A single batch links the other edition's artwork and the existing Spanish library keys.
// Match Wikidata ids, not similar titles (remakes frequently share a title).
private suspend fun Sources.counterparts(pages: List<Article>, language: String): Map<String, PageReference> {
    val names = pages.mapNotNull { it.other }.distinct()
    if (names.isEmpty()) return emptyMap()
    return request("https://$language.wikipedia.org/w/api.php", "action" to "query", "format" to "json",
        "formatversion" to 2, "titles" to names.joinToString("|"), "prop" to "pageprops|pageimages",
        "pithumbsize" to 320, "pilimit" to names.size, "pilicense" to "any",
        "ppprop" to "wikibase_item").obj().obj("query").rows("pages").mapNotNull {
        val entity = it.obj("pageprops").str("wikibase_item") ?: return@mapNotNull null
        val id = it.num("pageid") ?: return@mapNotNull null
        entity to PageReference(id, it.obj("thumbnail").str("source")?.takeIf { url -> url.startsWith("https://") })
    }.toMap()
}

internal suspend fun Sources.movies(query: TitleQuery): Results {
    val preferred = query.hint.ifBlank { "es" }
    val pages = mutableListOf<Article>()
    val warnings = mutableListOf<String>()
    for (lang in listOf(preferred, if (preferred == "es") "en" else "es")) {
        val suffix = if (lang == "es") "película" else "film"
        val response = attempt("Wikipedia ${lang.uppercase()}") {
            pages += articles(lang, "${query.text} $suffix", 10).filter { it.isFilm }
            Results()
        }
        warnings += response.warnings
        if (pages.any { it.documentedTitle(query) != null || query.exact(it.name) &&
                !(lang == "es" && query.hint.isEmpty() && it.intro.take(150).contains(spanishRelease)) }) break
    }
    val spanish = pages.filter { it.language == "es" && it.entity != null }.associateBy { it.entity }
    val missing = pages.filter { it.language == "en" && it.entity !in spanish && it.other != null }
    val linked = optionalTranslation { counterparts(missing, "es") }.orEmpty()
    val missingCovers = pages.filter { it.language == "es" && it.image == null && it.other != null }
    val covers = if (pages.firstOrNull() in missingCovers)
        optionalTranslation { counterparts(missingCovers, "en") }.orEmpty() else emptyMap()
    val works = pages.map { page ->
        val counterpart = spanish[page.entity]
        val id = counterpart?.id ?: linked[page.entity]?.id ?: page.id.takeIf { page.language == "es" }
        val localized = page.documentedTitle(query)
        page.filmWork(id, page.image ?: counterpart?.image ?: linked[page.entity]?.image ?: covers[page.entity]?.image, localized)
    }
    val preferEnglish = query.hint.isEmpty() && pages.any {
        it.language == "es" && query.exact(it.name) && it.intro.take(150).contains(spanishRelease)
    }
    val ordered = if (preferEnglish) works.sortedByDescending { it.language == "en" } else works
    return Results(matches = query.ranked(ordered).take(15), warnings = if (works.isEmpty()) warnings else emptyList())
}

private data class Alias(val local: String, val other: String, val article: Article? = null, val language: String = "es")

// Only use an alternate name documented by the source, never echo arbitrary search text as a title.
private fun Article.alias(query: TitleQuery, kind: Kind): Alias? {
    val translated = other?.withoutQualifier() ?: return null
    val isShow = subject.contains("serie", true) || subject.contains("televisión", true)
    if (kind == Kind.SERIES && (!isShow || subject.contains("manga", true))) return null
    if (kind == Kind.ANIME && !(isFilm || subject.contains("manga", true) || subject.contains("anime", true)
            || subject.contains("animación", true))) return null
    if (query.exact(name)) return Alias(name, translated, this)
    if (query.exact(translated)) return Alias(translated, name, language = "en")
    return documentedTitle(query)?.let { Alias(it, translated, this) }
}

private val spanishRelease = Regex("titulad[ao]|en España|en Hispanoamérica", RegexOption.IGNORE_CASE)
private val aliasMarker = Regex("como |titulad[ao]:? |en (?:España|Hispanoamérica|español),? |título de ", RegexOption.IGNORE_CASE)

// A release title in the article lead must have a title marker and a boundary at both ends.
// A prefix of a sequel's longer title is not an alias for that sequel.
private fun Article.documentedTitle(query: TitleQuery): String? {
    if (language != "es" || query.words.isEmpty()) return null
    val lead = intro.take(350)
    val start = lead.indexOf(query.text, ignoreCase = true)
    if (start <= 0 || lead[start - 1].isLetterOrDigit() || !lead.take(start).takeLast(70).contains(aliasMarker)) return null
    val end = start + query.text.length
    val rest = lead.drop(end).trimStart('\u200b', ' ')
    if (rest.isNotEmpty() && rest.first() !in ",;.)(»" && !rest.startsWith("en ") && !rest.startsWith("y ")) return null
    return lead.substring(start, end)
}

private suspend fun Sources.alternateName(query: TitleQuery, kind: Kind): Alias? {
    val suffix = if (kind == Kind.ANIME) "anime" else "serie de televisión"
    val pages = optionalTranslation { articles("es", "${query.text} $suffix", 5) }.orEmpty()
    pages.firstNotNullOfOrNull { it.alias(query, kind) }?.let { return it }
    // Some releases have a Spanish alias but no separate Wikipedia article.
    val rows = request("https://www.wikidata.org/w/api.php", "action" to "wbsearchentities",
        "search" to query.text, "language" to "es", "uselang" to "en", "format" to "json", "limit" to 8).obj()
    return rows.rows("search").firstNotNullOfOrNull {
        val description = it.str("description").orEmpty().lowercase()
        val compatible = if (kind == Kind.ANIME) "anime" in description || "manga" in description ||
            ("japanese" in description && "film" in description)
        else "television series" in description || "tv series" in description || "web series" in description
        val local = it.obj("match").str("text") ?: return@firstNotNullOfOrNull null
        val other = it.str("label") ?: return@firstNotNullOfOrNull null
        if (compatible && query.exact(local) && !query.exact(other)) Alias(local, other) else null
    }
}

private suspend fun Sources.tvAliases(query: TitleQuery, works: List<Work>) = coroutineScope {
    works.take(2).map { work -> async {
        val id = work.key.substringAfter('-')
        optionalTranslation {
            val names = request("https://api.tvmaze.com/shows/$id/akas") as? JsonArray
            val match = names?.firstOrNull { query.exact(it.obj().str("name").orEmpty()) }?.obj()
            match?.str("name")?.let { name ->
                val country = match.obj("country").str("code")
                work.copy(title = name, language = when (country) {
                    "ES", "AR", "MX" -> "es"
                    "US", "GB" -> "en"
                    else -> query.hint
                })
            }
        }
    } }.firstNotNullOfOrNull { it.await() }
}

internal suspend fun Sources.shows(query: TitleQuery, kind: Kind, genre: Genre?): List<Work> {
    suspend fun find(title: String) = if (kind == Kind.SERIES) series(title) else anime(title, genre)
    val initial = find(query.text)
    val direct = initial.firstOrNull { query.exact(it.title) }
    if (genre != null || (direct != null && direct.language != "es" && query.hint != "es")) return query.ranked(initial)
    val alias = optionalTranslation { alternateName(query, kind) }
    if (alias != null) {
        val other = TitleQuery(alias.other)
        fun matching(hits: List<Work>) = hits.firstOrNull {
            other.exact(it.title) || (kind == Kind.ANIME && other.exact(it.by))
        }
        val known = direct ?: matching(initial)
        val extra = if (known == null) optionalTranslation { find(alias.other) }.orEmpty() else emptyList()
        val hit = known ?: matching(extra)
        if (hit != null) {
            val translated = hit.copy(title = alias.local, language = alias.language,
                by = if (kind == Kind.ANIME && hit.title != alias.local) hit.title else hit.by,
                description = alias.article?.intro?.ifBlank { null } ?: hit.description,
                image = hit.image ?: alias.article?.image, article = alias.article?.url)
            return query.ranked(listOf(translated) + extra + initial).take(10)
        }
        if (extra.isNotEmpty()) return query.ranked(extra + initial).take(10)
    }
    val localized = if (kind == Kind.SERIES && direct == null) tvAliases(query, initial) else null
    return query.ranked(listOfNotNull(localized) + initial)
}
