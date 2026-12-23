package dev.steamshelf.media

import kotlin.math.abs

/** How many rows of each category one request can look up. */
internal fun Kind.matchBatch() = when (this) { Kind.BOOK, Kind.ANIME -> 20; else -> 4 }

internal suspend fun Sources.matchHistory(rows: List<HistoryRow>): List<HistoryMatch> = when (rows.firstOrNull()?.kind) {
    Kind.BOOK -> matchBooks(rows)
    Kind.MOVIE -> rows.map { matchFilm(it) }
    Kind.ANIME -> matchAnime(rows)
    else -> rows.map { HistoryMatch() }
}

private const val IMPORT_FIELDS = "key,title,author_name,first_publish_year,number_of_pages_median,isbn,subject,cover_i,ratings_count,ratings_average"

/** The surname, or what is sorted by, says enough: catalogs write the rest of a name in many ways. */
private fun sameAuthor(a: String, b: String): Boolean {
    val theirs = b.titleWords().split(' ').toSet()
    return a.isBlank() || b.isBlank() || a.titleWords().split(' ').filter { it.length > 1 }.let { names -> names.isNotEmpty() && names.last() in theirs }
}

/** By ISBN, all at once; what that doesn't find, by title and author, which only counts as sure when both are the same. */
private suspend fun Sources.matchBooks(rows: List<HistoryRow>): List<HistoryMatch> {
    val isbns = rows.mapNotNull { it.isbn }.distinct()
    val byIsbn = if (isbns.isEmpty()) emptyList() else openLibrary("search.json", "q" to "isbn:(${isbns.joinToString(" OR ")})",
        "fields" to IMPORT_FIELDS, "limit" to isbns.size * 2).rows("docs")
    return rows.map { row ->
        // The owner's own edition gives the title and the page numbers.
        fun work(doc: kotlinx.serialization.json.JsonObject): Work? {
            val id = doc.str("key")?.substringAfterLast('/')?.takeIf { it.matches(Regex("OL[0-9]+W")) } ?: return null
            val found = bookWork(id, row.title, doc, null)
            return found.copy(total = row.total ?: found.total, isbn = row.isbn ?: found.isbn, by = found.by.ifEmpty { row.author })
        }
        byIsbn.firstOrNull { row.isbn != null && row.isbn in it.strings("isbn") }?.let(::work)?.let { return@map HistoryMatch(it, true) }
        val short = row.title.substringBefore(':').trim()
        fun quoted(text: String) = "\"" + text.replace(Regex("[\\\\\"]"), " ").trim() + "\""
        val docs = openLibrary("search.json", "q" to "title:${quoted(short)}" + if (row.author.isBlank()) "" else " author:${quoted(row.author)}",
            "fields" to IMPORT_FIELDS, "limit" to 5).rows("docs")
        val best = docs.firstOrNull { sameAuthor(row.author, it.strings("author_name").joinToString(" ")) }
        val sure = best != null && row.author.isNotBlank() &&
            best.str("title").orEmpty().titleWords().let { it == row.title.titleWords() || it == short.titleWords() }
        HistoryMatch(best?.let(::work), sure)
    }
}

private suspend fun Sources.matchFilm(row: HistoryRow): HistoryMatch {
    val query = TitleQuery(row.title)
    fun near(work: Work) = row.year == null || work.year != null && abs(work.year - row.year) <= 1
    if (config.tmdb.isNotBlank()) {
        val hits = tmdbGet("search/movie", "query" to row.title, "language" to "es-ES", *listOfNotNull(row.year?.let { "year" to it as Any }).toTypedArray())
            .rows("results").take(8)
        val best = hits.firstOrNull { hit -> query.exact(hit.str("original_title").orEmpty()) || query.exact(hit.str("title").orEmpty()) }
        // Letterboxd's titles are English ones, which TMDB doesn't return next to the Spanish and the original title.
        val pick = best ?: hits.firstOrNull() ?: return HistoryMatch()
        val work = tmdbWork(pick, Kind.MOVIE, "es") ?: return HistoryMatch()
        return HistoryMatch(work, near(work) && (best != null || hits.size == 1))
    }
    val films = articles("en", "${row.title} ${row.year ?: ""} film", 8).filter { it.isFilm && it.entity != null }
    val pages = films.associateBy { it.entity!! }
    val works = filmWorks(films.map { Pages(it.entity!!, it.other, it.title) }, "es")
    fun named(entity: String) = query.exact(pages.getValue(entity).name)
    val best = works.entries.filter { near(it.value) }.let { near -> near.firstOrNull { named(it.key) } ?: near.firstOrNull() } ?: return HistoryMatch()
    return HistoryMatch(best.value, named(best.key) && row.year != null)
}

private suspend fun Sources.matchAnime(rows: List<HistoryRow>): List<HistoryMatch> {
    val ids = rows.mapNotNull { it.malId }.distinct()
    if (ids.isEmpty()) return rows.map { HistoryMatch() }
    val page = request("https://kitsu.app/api/edge/mappings", "filter[externalSite]" to "myanimelist/anime",
        "filter[externalId]" to ids.joinToString(","), "include" to "item", "page[limit]" to 20).obj()
    val anime = page.rows("included").filter { it.str("type") == "anime" }.associateBy { it.str("id") }
    val byMal = page.rows("data").associate {
        it.obj("attributes").num("externalId") to anime[it.obj("relationships").obj("item").obj("data").str("id")]
    }
    return rows.map { row -> (row.malId?.let { byMal[it] })?.let { animeWork(it) }.let { HistoryMatch(it, it != null) } }
}
