package dev.steamshelf.media

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.log10
import kotlin.math.sqrt

@Serializable
enum class Relation { SAGA, CREATOR, SIMILAR }

/** Titles that go with a work or a search. [name] is the saga or the creator; [positions] the volume number by key. */
@Serializable
data class Related(
    val relation: Relation, val name: String = "", val works: List<Work> = emptyList(),
    val positions: Map<String, String> = emptyMap(),
)

fun Related.heading(locale: MediaLocale): String {
    val en = locale == MediaLocale.EN
    return when (relation) {
        Relation.SAGA -> if (name.isEmpty()) "Saga" else "Saga · $name"
        Relation.CREATOR -> if (en) "More by $name" else "Más de $name"
        Relation.SIMILAR -> when (works.firstOrNull()?.kind) {
            Kind.BOOK -> if (en) "Similar books" else "Libros parecidos"
            Kind.MOVIE -> if (en) "Similar movies" else "Películas parecidas"
            Kind.SERIES -> if (en) "Similar series" else "Series parecidas"
            Kind.ANIME -> if (en) "Similar anime" else "Anime parecido"
            Kind.GAME -> if (en) "Similar games" else "Juegos parecidos"
            null -> if (en) "Similar titles" else "Títulos parecidos"
        }
    }
}

/** Non-game works added by hand have no catalog id; games always try IGDB/Wikidata (and Steam overlay when linked). */
val Work.canHaveRelated: Boolean get() = kind == Kind.GAME || !key.startsWith("manual-")

private const val MAX_SAGA = 40
private const val MAX_OTHERS = 12
private const val SAGA_TIMEOUT_MS = 8_000L

// TVmaze answers one show at a time and allows 20 requests every 10 seconds.
private const val MAX_SHOWS = 10

/** Sagas named by the query, one per category. */
internal suspend fun Sources.sagas(input: Lookup): Results = attempt("Wikidata") {
    val kinds = Kind.entries.filter { (input.kind == null || input.kind == it) && it != Kind.ANIME }
    val language = input.language.ifEmpty { "es" }
    val found = sagasNamed(input.query.trim(), kinds)
    coroutineScope {
        found.map { (kind, saga) ->
            async {
                // A slow catalog loses its own row, not everybody's.
                withTimeoutOrNull(SAGA_TIMEOUT_MS) {
                    attempt(kind.label) {
                        Results(related = listOfNotNull(when (kind) {
                            Kind.BOOK -> bookSaga(saga, emptyList(), language)
                            Kind.MOVIE -> filmSaga(saga, language)
                            Kind.SERIES -> showSaga(saga, language)
                            Kind.GAME -> gameSaga(saga, language)
                            Kind.ANIME -> null
                        }))
                    }
                } ?: Results(warnings = listOf(ProviderWarning.UNAVAILABLE.text(kind.label)))
            }
        }.awaitAll().fold(Results(), Results::plus)
    }
}

/** The saga first, then more by the same author, director or studio, then titles like it. */
internal suspend fun Sources.related(work: Work, preferred: String): Results {
    if (!work.canHaveRelated) return Results()
    val language = preferred.ifEmpty { work.language }.ifEmpty { "es" }
    val found = when {
        work.kind == Kind.BOOK -> relatedBooks(work, language)
        work.kind == Kind.ANIME -> relatedAnime(work)
        work.kind == Kind.GAME && work.steamId == null -> nonSteamRelated(work, language)
        work.kind == Kind.GAME -> relatedGames(work, language)
        work.key.startsWith("tmdb") && config.tmdb.isBlank() -> Results()
        work.key.startsWith("tmdbmovie-") -> relatedTmdbFilms(work, language)
        work.kind == Kind.MOVIE -> relatedFilms(work, language)
        else -> relatedShows(work, language)
    }
    // Each title appears once, in the group that says most about it. The saga keeps the open title to show its place.
    val shown = mutableSetOf(work.key)
    val groups = found.related.joinSameSagas().sortedBy { it.relation }.mapNotNull { group ->
        val saga = group.relation == Relation.SAGA
        // A game opened from the library has its own key; the store lists the same game under the store's.
        val works = group.works.map { if (work.steamId != null && it.steamId == work.steamId) work else it }
            .filter { it.kind == work.kind && (it.key !in shown || saga && it.key == work.key) }
            .distinctBy { it.key }.take(if (saga) MAX_SAGA else MAX_OTHERS)
        val others = works.filter { it.key != work.key }
        // A wider universe with nothing new to say about this title is only a repetition.
        if (others.isEmpty()) return@mapNotNull null
        shown += works.map { it.key }
        val positions = group.positions.mapKeys { (key, _) -> if (key == "steam-${work.steamId}") work.key else key }
        group.copy(works = works, positions = positions.filterKeys { key -> works.any { it.key == key } })
    }
    return Results(related = groups, warnings = found.warnings.distinct())
}

/** The first of [work]'s sagas its catalog can open, with the work itself among its titles. */
internal suspend fun Sources.closestSaga(work: Work, language: String): Related? {
    val saga = when {
        work.kind == Kind.ANIME -> animeSaga(work)
        work.kind == Kind.BOOK -> sagasOf(work).take(2).firstNotNullOfOrNull { bookSaga(it, emptyList(), language, work.key) }
        work.kind == Kind.GAME && work.steamId == null -> nonSteamRelated(work, language).related
            .firstOrNull { it.relation == Relation.SAGA }
        work.kind == Kind.GAME -> sagasOf(work).take(2).firstNotNullOfOrNull { gameSaga(it, language) }
        work.key.startsWith("tmdb") && config.tmdb.isBlank() -> null
        work.key.startsWith("tmdbmovie-") -> tmdbGet("movie/${work.key.substringAfter('-')}").obj("belongs_to_collection").num("id")
            ?.let { collection(it, language) }
        work.kind == Kind.MOVIE -> filmPage(work).first?.let { id -> sagasOf(work, id).take(2).firstNotNullOfOrNull { filmSaga(it, language, tmdb = false) } }
        else -> {
            val sagas = sagasOf(work).take(2)
            sagas.firstNotNullOfOrNull { showSaga(it, language, tmdb = work.key.startsWith("tmdbtv-")) }
                // Shows are fetched one by one and a failed one only goes missing. That isn't the answer "no saga".
                ?: if (sagas.isEmpty()) null else throw java.io.IOException("The saga's shows aren't available.")
        }
    } ?: return null
    // The store's key for a game that is in the library under its own.
    val own = "steam-${work.steamId}"
    return saga.copy(works = saga.works.map { if (work.steamId != null && it.key == own) work else it },
        positions = saga.positions.mapKeys { (key, _) -> if (key == own) work.key else key })
}

/** A game series and the franchise around it often share a name; readers see one saga. */
private fun List<Related>.joinSameSagas(): List<Related> {
    val (sagas, others) = partition { it.relation == Relation.SAGA }
    return sagas.groupBy { it.name }.values.map { same ->
        val positions = same.asReversed().fold(emptyMap<String, String>()) { all, group -> all + group.positions }
        val works = same.flatMap { it.works }.distinctBy { it.key }
        same.first().copy(positions = positions, works = if (same.size == 1) works
            else works.sortedWith(compareBy({ positions[it.key]?.toDouble() ?: Double.MAX_VALUE }, { it.year ?: Int.MAX_VALUE })))
    } + others
}

private fun saga(name: String, works: List<Pair<Work, String?>>): Related? {
    val unique = works.distinctBy { it.first.key }.take(MAX_SAGA)
    if (unique.size < 2) return null
    return Related(Relation.SAGA, name, unique.map { it.first },
        unique.mapNotNull { (work, position) -> position?.let { work.key to it } }.toMap())
}

/** Runs independent sources side by side. One that fails takes away its own group only. */
private suspend fun Sources.collect(vararg parts: Pair<String, suspend () -> List<Related?>>): Results = coroutineScope {
    parts.map { (name, load) -> async { attempt(name) { Results(related = load().filterNotNull()) } } }
        .awaitAll().fold(Results(), Results::plus)
}

// ---- Books: sagas from Wikidata (or Open Library's own series), the rest from Open Library ----

private const val BOOK_FIELDS = "key,title,author_name,first_publish_year,number_of_pages_median,isbn,subject,cover_i," +
    "ratings_count,ratings_average,readinglog_count,series_key,series_name,series_position,editions,editions.key," +
    "editions.title,editions.cover_i,editions.language,editions.isbn,editions.number_of_pages"
private val BOX_SET = Regex("\\b(box(ed)? ?set|books? set|estuche|pack|omnibus|collection set|\\d+ books?|trilog[iy]a?)\\b", RegexOption.IGNORE_CASE)
private val LATIN = Regex("\\p{IsLatin}")
private val WORK_ID = Regex("OL[0-9]+W")

// Shelf labels, awards and translations of "fiction" say nothing about what a book is like.
private val PLAIN_SUBJECT = Regex("(fiction|ficcion|novela|novelas|general|adult|adulto|books|libros|literature|literatura|" +
    "fiction general|long now.*|.*best ?sellers?.*|.*award.*|large type.*|accessible book|protected daisy|in library|" +
    ".*staff picks|translations? .*|.*romans nouvelles.*|open syllabus.*|reading level.*|juvenile fiction)")

private data class Book(val work: Work, val row: JsonObject, val names: Set<String>, val readers: Int)

private fun book(row: JsonObject, language: String): Book? {
    val id = row.str("key")?.substringAfterLast('/')?.takeIf { it.matches(WORK_ID) } ?: return null
    val original = row.str("title").orEmpty()
    val editions = row.obj("editions").rows("docs").filter { it.str("title") != null }
    val edition = editions.firstOrNull { it.language() == language }
        ?: editions.firstOrNull { it.language() == "en" && !original.contains(LATIN) }
    // "Reina de Sombras / Queen of Shadows": keep the half that isn't the original title.
    fun String.half(): String {
        val parts = split(" / ").takeIf { halves -> halves.all { it.count('('::equals) == it.count(')'::equals) } }.orEmpty()
        return if (parts.size == 2) parts.firstOrNull { it.titleWords() != original.titleWords() } ?: parts[0] else this
    }
    val name = (edition?.editionTitle()?.half() ?: original).ifBlank { return null }
        .let { if (' ' in it && it.none(Char::isLowerCase)) it.lowercase().replaceFirstChar(Char::titlecase) else it }
    return Book(bookWork(id, name, row, edition), row,
        (editions.flatMap { listOf(it.editionTitle(), it.editionTitle().half()) } + original).map { it.titleWords() }.toSet(),
        row.num("readinglog_count") ?: 0)
}

private suspend fun Sources.bookRows(query: String, language: String, limit: Int, sort: String? = null): List<Book> {
    val params = listOfNotNull("q" to query, "lang" to language, "fields" to BOOK_FIELDS, "limit" to limit, sort?.let { "sort" to it })
    return openLibrary("search.json", *params.toTypedArray()).rows("docs").mapNotNull { book(it, language) }
}

private fun String.quoted() = "\"" + replace(Regex("[\\\\\"]"), " ").trim() + "\""

private suspend fun Sources.booksBy(author: String, language: String, limit: Int = 50) =
    bookRows("author_name:${author.quoted()}", language, limit, "readinglog")

/**
 * Wikidata may point at a work Open Library has since merged into another, so a volume is also recognised by its
 * title among the author's books, [authored] or fetched when a numbered volume is missing. [current] wins over
 * duplicates, then the record most readers use.
 */
private suspend fun Sources.bookSaga(saga: Saga, authored: List<Book>, language: String, current: String = ""): Related? {
    fun find(pool: List<Book>, member: SagaMember): Book? {
        val names = member.names.values.map { it.titleWords() }.toSet()
        return pool.filter { it.work.key.removePrefix("ol-") in member.books || it.names.any(names::contains) }
            .maxWithOrNull(compareBy({ it.work.key == current }, { it.readers }))
    }
    val missing = saga.members.filter { find(authored, it) == null }.flatMap { it.books }.filter { it.matches(WORK_ID) }.distinct().take(MAX_SAGA)
    var pool = if (missing.isEmpty()) authored else
        authored + bookRows("key:(${missing.joinToString(" OR ") { "/works/$it" }})", language, missing.size)
    if (authored.isEmpty() && saga.members.any { it.position != null && find(pool, it) == null }) {
        val author = saga.members.mapNotNull { it.author }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        if (author != null) pool = pool + booksBy(author, language, 25)
    }
    return saga(saga.name(language), saga.members.mapNotNull { member ->
        val found = find(pool, member) ?: return@mapNotNull null
        // The saga knows each volume's name in the reader's language even when Open Library has no such edition.
        val name = if (found.work.key == current) found.work.title
            else member.names[language] ?: found.work.title.takeIf { found.work.language == language } ?: member.name(language)
        found.work.copy(title = name.take(300)) to member.position
    })
}

private suspend fun Sources.relatedBooks(work: Work, language: String): Results = coroutineScope {
    val author = work.author()
    var failure = Results()
    val authored = async {
        var books = emptyList<Book>()
        if (author.isNotEmpty()) failure = attempt("Open Library") {
            books = booksBy(author, language)
            Results()
        }
        books
    }
    var volumeNames = emptySet<String>()
    val sagas = async {
        attempt("Wikidata") {
            val found = sagasOf(work).take(2)
            volumeNames = found.firstOrNull()?.members.orEmpty().flatMap { it.names.values }.map { it.titleWords() }.toSet()
            Results(related = found.mapNotNull { bookSaga(it, authored.await(), language, work.key) })
        }
    }
    val similar = async {
        attempt("Open Library") {
            // A search result keeps a dozen subjects; the catalog's own record has them all.
            val subjects = authored.await().firstOrNull { it.work.key == work.key }?.row?.strings("subject") ?: work.genres
            Results(related = listOfNotNull(similarBooks(subjects.telling(), author, language)))
        }
    }
    val saga = sagas.await()
    val books = authored.await()
    val series = if (saga.related.isEmpty()) listOfNotNull(openLibrarySeries(work, books)) else emptyList()
    val volumes = (saga.related + series).flatMap { it.works }
    val seen = (volumes + work).map { it.title.titleWords() }.toMutableSet().apply { addAll(volumeNames + (saga.related + series).map { it.name.titleWords() }) }
    volumes.forEach { volume -> books.find { it.work.key == volume.key }?.let { seen += it.names } }
    // Records almost nobody uses are stray editions, chapters or splits of the author's real books.
    val fewReaders = (books.maxOfOrNull { it.readers } ?: 0) * 3 / 100
    fun shown(name: String) = seen.any { name == it || ' ' in it && " $it " in " $name " }
    val others = books.filter { book ->
        volumes.none { it.key == book.work.key } && book.readers >= fewReaders && book.work.image != null &&
            !book.work.title.contains(BOX_SET) && book.names.none(::shown) &&
            seen.add(book.work.title.titleWords())
    }.map { it.work }
    val creator = if (others.isEmpty()) Results() else Results(related = listOf(Related(Relation.CREATOR, author, others)))
    saga + Results(related = series) + creator + similar.await() + failure
}

private fun List<String>.telling() = filter { subject ->
    ':' !in subject && '=' !in subject && subject.length in 3..50 && !subject.titleWords().matches(PLAIN_SUBJECT)
}.distinctBy { it.titleWords() }

/** Open Library tags some series itself. It only knows a few, but they are always openable. */
private fun openLibrarySeries(work: Work, books: List<Book>): Related? {
    val series = books.firstOrNull { it.work.key == work.key }?.row ?: return null
    val key = series.strings("series_key").firstOrNull() ?: return null
    fun JsonObject.position() = strings("series_key").indexOf(key).let { strings("series_position").getOrNull(it) }
        ?.takeIf { it.toDoubleOrNull() != null }
    return saga(series.strings("series_name").firstOrNull().orEmpty(), books.filter { key in it.row.strings("series_key") }
        .map { it.work to it.row.position() }
        .sortedWith(compareBy({ it.second?.toDouble() ?: Double.MAX_VALUE }, { it.first.year ?: Int.MAX_VALUE })))
}

/**
 * Books shelved under the same subjects. The more they share the closer they are, and between equals the more read
 * wins. Each author appears once, with their best known match, so one long series can't fill the row.
 */
private suspend fun Sources.similarBooks(subjects: List<String>, author: String, language: String): Related? {
    if (subjects.isEmpty()) return null
    val query = "subject:(${subjects.take(14).joinToString(" OR ") { it.quoted() }}) readinglog_count:[100 TO *]" +
        if (author.isEmpty()) "" else " -author_name:${author.quoted()}"
    val wanted = subjects.map { it.titleWords() }.toSet()
    fun closeness(book: Book): Double {
        val theirs = book.row.strings("subject").map { it.titleWords() }.toSet()
        return theirs.count { it in wanted } / sqrt(theirs.size + 8.0) * (1 + log10(book.readers.coerceAtLeast(1).toDouble()) / 4)
    }
    val works = bookRows(query, language, 80)
        .filter { it.work.image != null && it.work.author() != author && !it.work.title.contains(BOX_SET) }
        .groupBy { it.work.author() }.values.sortedByDescending { books -> books.maxOf(::closeness) }
        .map { books -> books.maxBy { it.readers }.work }
    return Related(Relation.SIMILAR, works = works)
}

// ---- Films and series on TMDB ----

private suspend fun Sources.collection(id: Int, language: String): Related? {
    val data = tmdbGet("collection/$id", "language" to tmdbLocale(language))
    val parts = data.rows("parts").sortedBy { it.str("release_date") ?: "9999" }
    return saga(data.str("name").orEmpty().collectionName(), parts.mapNotNull { tmdbWork(it, Kind.MOVIE, language) }.map { it to null })
}

private fun tmdbLocale(language: String) = if (language == "en") "en-US" else "es-ES"
private fun String.collectionName() = replace(Regex("(?i) - colección$| \\(?colección\\)?$| collection$|^colección "), "")

private suspend fun Sources.relatedTmdbFilms(work: Work, language: String): Results {
    var details = JsonObject(emptyMap())
    val base = attempt("TMDB") {
        details = tmdbGet("movie/${work.key.substringAfter('-')}", "language" to tmdbLocale(language),
            "append_to_response" to "credits,recommendations")
        Results(related = listOf(tmdbRecommendations(details, Kind.MOVIE, language)))
    }
    return base + collect(
        "TMDB" to { listOf(details.obj("belongs_to_collection").num("id")?.let { collection(it, language) }) },
        "TMDB" to {
            val director = details.obj("credits").rows("crew").firstOrNull { it.str("job") == "Director" }
            val films = director?.num("id")?.let { tmdbGet("person/$it/movie_credits", "language" to tmdbLocale(language)) }
                ?.rows("crew").orEmpty().filter { it.str("job") == "Director" }.sortedByDescending { it.num("vote_count") ?: 0 }
            listOf(Related(Relation.CREATOR, director?.str("name").orEmpty(), films.mapNotNull { tmdbWork(it, Kind.MOVIE, language) }))
        },
    )
}

private fun Sources.tmdbRecommendations(details: JsonObject, kind: Kind, language: String) = Related(Relation.SIMILAR,
    works = details.obj("recommendations").rows("results").mapNotNull { tmdbWork(it, kind, language) })

private suspend fun Sources.tmdbShows(ids: List<String>, language: String): List<Work> = coroutineScope {
    ids.take(MAX_SAGA).map { id -> async {
        optionalTranslation { tmdbWork(tmdbGet("tv/$id", "language" to tmdbLocale(language)), Kind.SERIES, language) }
    } }.awaitAll().filterNotNull()
}

// ---- Films on Wikipedia and series on TVmaze, for servers without a TMDB key ----

/**
 * Film articles as the search returns them: the Spanish page's key when there is one, so a title keeps its record
 * whatever the language. English pages supply the artwork, which Spanish Wikipedia seldom hosts.
 */
internal suspend fun Sources.filmWorks(films: List<Pages>, language: String): Map<String, Work> = coroutineScope {
    fun load(code: String, titles: List<String>) = titles.distinct().chunked(20).map { async { articlesNamed(code, it) } }
    val spanish = load("es", films.mapNotNull { it.spanish })
    val english = load("en", films.mapNotNull { it.english })
    val es = spanish.awaitAll().flatten().filter { it.entity != null }.associateBy { it.entity }
    val en = english.awaitAll().flatten().filter { it.entity != null }.associateBy { it.entity }
    films.mapNotNull { film ->
        val local = es[film.entity]
        val foreign = en[film.entity]
        val page = (if (language == "en") foreign ?: local else local ?: foreign) ?: return@mapNotNull null
        film.entity to page.filmWork(local?.id, page.image ?: foreign?.image ?: local?.image)
    }.toMap()
}

private suspend fun Sources.filmSaga(saga: Saga, language: String, tmdb: Boolean = config.tmdb.isNotBlank()): Related? {
    if (tmdb) {
        val ids = saga.members.mapNotNull { member -> member.films.firstOrNull()?.let { it to member.position } }.take(MAX_SAGA)
        return coroutineScope {
            saga(saga.name(language), ids.map { (id, position) -> async {
                optionalTranslation { tmdbWork(tmdbGet("movie/$id", "language" to tmdbLocale(language)), Kind.MOVIE, language) }
                    ?.let { it to position }
            } }.awaitAll().filterNotNull())
        }
    }
    val members = saga.members.filter { it.films.isNotEmpty() }.take(MAX_SAGA)
    val works = filmWorks(members.map { Pages(it.entity, it.spanishPage, it.englishPage) }, language)
    return saga(saga.name(language), members.mapNotNull { member -> works[member.entity]?.let { it to member.position } })
}

/** The Wikidata entity and the English title of a film saved from Wikipedia. */
private suspend fun Sources.filmPage(work: Work): Pair<String?, String?> {
    val wiki = if (work.key.startsWith("wikien-")) "en" else "es"
    val data = request("https://$wiki.wikipedia.org/w/api.php", "action" to "query", "pageids" to work.key.substringAfter('-'),
        "prop" to "pageprops|langlinks", "ppprop" to "wikibase_item", "lllang" to "en", "format" to "json", "formatversion" to 2)
        .obj().obj("query").rows("pages").firstOrNull() ?: JsonObject(emptyMap())
    return data.obj("pageprops").str("wikibase_item")?.takeIf { it.matches(Regex("Q[0-9]+")) } to
        if (wiki == "en") data.str("title") else data.rows("langlinks").firstOrNull()?.str("title")
}

private suspend fun Sources.relatedFilms(work: Work, language: String): Results {
    var entity: String? = null
    var english: String? = null
    val page = attempt("Wikipedia") {
        filmPage(work).let { (id, title) -> entity = id; english = title }
        Results()
    }
    val id = entity ?: return page
    return page + collect(
        // The search doesn't use TMDB keys for these works, so neither do their companions.
        "Wikidata" to { sagasOf(work, id).take(2).map { filmSaga(it, language, tmdb = false) } },
        "Wikidata" to {
            val (director, films) = filmsBySameDirector(id)
            listOf(Related(Relation.CREATOR, director, filmWorks(films, language).values.toList()))
        },
        "Wikipedia" to {
            val similar = english?.let { title ->
                articles("en", "morelikethis:${title.quoted()} hastemplate:\"Infobox film\"", 20).filter { it.isFilm && it.entity != null }
            }.orEmpty()
            // Films without a year were never made.
            listOf(Related(Relation.SIMILAR, works = filmWorks(similar.map { Pages(it.entity!!, it.other, it.title) }, language)
                .values.filter { it.year != null }))
        },
    )
}

private suspend fun Sources.mazeShows(ids: List<String>): List<Work> = coroutineScope {
    ids.distinct().take(MAX_SHOWS).map { id -> async {
        optionalTranslation { mazeWork(request("https://api.tvmaze.com/shows/$id").obj()) }
    } }.awaitAll().filterNotNull()
}

private suspend fun Sources.showSaga(saga: Saga, language: String, tmdb: Boolean = config.tmdb.isNotBlank()): Related? {
    val members = saga.members.mapNotNull { member ->
        (if (tmdb) member.tv else member.shows).firstOrNull()?.let { it to member.position }
    }
    val works = (if (tmdb) tmdbShows(members.map { it.first }, language) else mazeShows(members.map { it.first }))
        .associateBy { it.key.substringAfter('-') }
    return saga(saga.name(language), members.mapNotNull { (id, position) -> works[id]?.let { it to position } })
}

private suspend fun Sources.relatedShows(work: Work, language: String): Results {
    val tmdb = work.key.startsWith("tmdbtv-")
    return collect(
        "Wikidata" to { sagasOf(work).take(2).map { showSaga(it, language, tmdb) } },
        (if (tmdb) "TMDB" else "Wikipedia") to {
            listOf(if (tmdb) {
                tmdbRecommendations(tmdbGet("tv/${work.key.substringAfter('-')}", "language" to tmdbLocale(language),
                    "append_to_response" to "recommendations"), Kind.SERIES, language)
            } else {
                val similar = showArticle(work)?.let { title ->
                    // Companion shows and episodes carry the show's own name.
                    articles("en", "morelikethis:${title.quoted()} hastemplate:\"Infobox television\" -intitle:${work.title.quoted()}", 16)
                }.orEmpty()
                Related(Relation.SIMILAR, works = mazeShows(mazeIds(similar.mapNotNull { it.entity })))
            })
        },
    )
}

// ---- Anime: Kitsu links seasons to each other, AniList has viewers' recommendations ----

private val SEASONS = setOf("sequel", "prequel")
private val SIDE_STORIES = setOf("side_story", "parent_story", "full_story", "spinoff", "alternative_version")
private const val MAX_SEASON_HOPS = 8

/** Kitsu only links each season to its neighbours, so walk outwards until the story ends on both sides. */
private suspend fun Sources.animeSaga(work: Work): Related? {
    val seasons = mutableMapOf<String, Pair<Work, String>>()
    val extras = mutableMapOf<String, Pair<Work, String>>()
    var frontier = listOf(work.key.substringAfter('-'))
    val visited = frontier.toMutableSet()
    var hops = 0
    while (frontier.isNotEmpty() && hops++ < MAX_SEASON_HOPS && visited.size <= MAX_SAGA) {
        val pages = coroutineScope {
            frontier.map { id -> async {
                request("https://kitsu.app/api/edge/anime/$id/media-relationships", "include" to "destination", "page[limit]" to 20).obj()
            } }.awaitAll()
        }
        val next = mutableListOf<String>()
        for (page in pages) {
            val included = page.rows("included").filter { it.str("type") == "anime" }.associateBy { it.str("id") }
            for (link in page.rows("data")) {
                val role = link.obj("attributes").str("role")
                val target = included[link.obj("relationships").obj("destination").obj("data").str("id")] ?: continue
                val id = target.str("id") ?: continue
                val item = animeWork(target)?.let { it to target.obj("attributes").str("startDate").orEmpty().ifEmpty { "9999" } } ?: continue
                if (role in SEASONS) {
                    seasons[id] = item
                    if (visited.add(id)) next += id
                } else if (hops == 1 && role in SIDE_STORIES) extras[id] = item
            }
        }
        frontier = next
    }
    // Neighbours link back, which brings the open season's date. Without neighbours only side stories remain.
    val own = seasons.remove(work.key.substringAfter('-'))?.second ?: work.year?.toString() ?: "9999"
    val ordered = (seasons.values + (work to own)).sortedBy { it.second } + (extras - seasons.keys).values.sortedBy { it.second }
    return saga("", ordered.map { it.first to null })
}

private suspend fun Sources.similarAnime(work: Work): Related? {
    val mal = request("https://kitsu.app/api/edge/anime/${work.key.substringAfter('-')}/mappings", "page[limit]" to 20).obj()
        .rows("data").map { it.obj("attributes") }.firstOrNull { it.str("externalSite") == "myanimelist/anime" }?.num("externalId") ?: return null
    val body = buildJsonObject {
        put("query", "query(\$id:Int){Media(idMal:\$id,type:ANIME){recommendations(sort:RATING_DESC,perPage:18){nodes{rating mediaRecommendation{idMal type}}}}}")
        putJsonObject("variables") { put("id", mal) }
    }
    val ids = request("https://graphql.anilist.co", body = body.toString()).obj().obj("data").obj("Media").obj("recommendations").rows("nodes")
        .filter { (it.num("rating") ?: 0) > 0 }.map { it.obj("mediaRecommendation") }.filter { it.str("type") == "ANIME" }
        .mapNotNull { it.num("idMal") }.distinct()
    if (ids.isEmpty()) return null
    val page = request("https://kitsu.app/api/edge/mappings", "filter[externalSite]" to "myanimelist/anime",
        "filter[externalId]" to ids.joinToString(","), "include" to "item", "page[limit]" to 20).obj()
    val anime = page.rows("included").filter { it.str("type") == "anime" }.associateBy { it.str("id") }
    val byMal = page.rows("data").associate {
        it.obj("attributes").num("externalId") to anime[it.obj("relationships").obj("item").obj("data").str("id")]
    }
    return Related(Relation.SIMILAR, works = ids.mapNotNull { byMal[it]?.let { row -> animeWork(row) } })
}

private suspend fun Sources.relatedAnime(work: Work) = collect(
    "Kitsu" to { listOf(animeSaga(work)) },
    "AniList" to { listOf(similarAnime(work)) },
)

// ---- Games: sagas from Wikidata, the studio's catalog and look-alikes from the Steam store ----

private val STORE_APP = Regex("data-ds-appid=\"([0-9]+)\"")
private val LOGO_APP = Regex("/apps/([0-9]+)/")

private suspend fun Sources.games(ids: List<Int>, language: String): List<Work> =
    steam.getStoreGames(ids.distinct().take(50), storeCountry(), clock(), storeLanguage().ifEmpty { if (language == "en") "english" else "spanish" })
        .map { it.asWork() }

private suspend fun Sources.gameSaga(saga: Saga, language: String): Related? {
    // Editions of one game share a store page: the numbered entry stands for it.
    val members = saga.members.mapNotNull { member -> member.games.firstOrNull()?.let { it to member.position } }.distinctBy { it.first }
    val works = games(members.map { it.first }, language).associateBy { it.steamId }
    return saga(saga.name(language), members.mapNotNull { (id, position) -> works[id]?.let { it to position } })
}

private suspend fun Sources.relatedGames(work: Work, language: String): Results {
    val appId = requireNotNull(work.steamId)
    return collect(
        "Wikidata" to { sagasOf(work).take(2).map { gameSaga(it, language) } },
        "Steam" to {
            val studio = steam.getStoreGames(listOf(appId), storeCountry(), clock(), storeLanguage()).firstOrNull()?.store?.developers?.firstOrNull()
            val ids = studio?.let {
                request("https://store.steampowered.com/search/results/", "developer" to it, "category1" to 998, "json" to 1, "ndl" to 1)
                    .obj().rows("items").mapNotNull { row -> LOGO_APP.find(row.str("logo").orEmpty())?.groupValues?.get(1)?.toIntOrNull() }
            }.orEmpty()
            listOf(studio?.let { Related(Relation.CREATOR, it, games(ids.filter { id -> id != appId }.take(MAX_SAGA), language)) })
        },
        "Steam" to {
            // The page's last section has the look-alikes people buy; the first one, any obscure game with the same tags.
            val sections = requestText("https://store.steampowered.com/recommended/morelike/app/$appId/").split("morelike_section_divider")
            val ids = (sections.last() + sections.getOrElse(1) { "" }).let { STORE_APP.findAll(it) }
                .mapNotNull { it.groupValues[1].toIntOrNull() }.filter { it != appId }.toList()
            listOf(Related(Relation.SIMILAR, works = games(ids, language)))
        },
    )
}
