package dev.steamshelf.media

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject

/** The Wikidata property that identifies a title of this kind in the catalog its key comes from. */
private enum class Catalog(val column: String, val property: String) {
    OPEN_LIBRARY("book", "P648"), TMDB_MOVIE("film", "P4947"), TMDB_TV("tv", "P4983"),
    TVMAZE("show", "P8600"), STEAM("game", "P1733"),
}

/**
 * One title of a saga as Wikidata describes it, with its ids in the catalogs OmniShelf can open. [names] go by
 * language, plus the "original" one.
 * [books] may hold editions (OL…M) and merged works too: they say the volume exists, not that the id opens.
 */
internal data class SagaMember(
    val entity: String, val names: Map<String, String>, val position: String?, val date: String?, val author: String?,
    val books: List<String>, val films: List<String>, val tv: List<String>, val shows: List<String>, val games: List<Int>,
    val spanishPage: String?, val englishPage: String?,
) {
    fun name(language: String) = names.localized(language)
}

/** [aliases] are the other names it's known by, for matching a search only. */
internal data class Saga(
    val entity: String, val names: Map<String, String>, val aliases: List<String>, val members: List<SagaMember>,
) {
    fun name(language: String) = names.localized(language)
}

/** Names of works are often filed once, under "mul", when every language uses the same one. */
private fun Map<String, String>.localized(language: String): String =
    this[language] ?: this["mul"] ?: this["en"] ?: values.firstOrNull().orEmpty()

private val SAGA_CLASSES = listOf(
    // Book, novel, children's, light novel and fiction series; novel sequence, literary cycle and duology to heptalogy.
    "Q277759", "Q1667921", "Q47068459", "Q104213567", "Q15980953", "Q2005755", "Q867335", "Q53843792", "Q13593966",
    "Q17710980", "Q17710986", "Q52269333", "Q614101",
    // Film series and franchise, animated series, duology and trilogy.
    "Q24856", "Q130371093", "Q56884562", "Q67655225", "Q13593818",
    // Video game series, franchise and trilogy; media franchise.
    "Q7058673", "Q141546978", "Q78705928", "Q196600",
)
private val ENTITY = Regex("Q[0-9]+")
private const val MAX_MEMBERS = 60

// The planner reorders these small lookups into multi-second scans, so every query runs in the order it is written.
private const val IN_ORDER = "hint:Query hint:optimizer \"None\"."

private fun String.literal() = "\"" + replace(Regex("[\\\\\"\\p{Cntrl}]"), " ").trim() + "\""

// The query service allows five queries at a time per address; past that it starts refusing them.
private val slots = Semaphore(3)

/** Its servers drop the odd query under load, which a second try nearly always answers. */
internal suspend fun Sources.wikidata(query: String): List<JsonObject> = slots.withPermit {
    suspend fun run() = request("https://query.wikidata.org/sparql", "query" to query, "format" to "json").obj().obj("results").rows("bindings")
    try {
        run()
    } catch (e: ProviderFailure) {
        if (e.code !in 500..599) throw e
        run()
    }
}

internal fun JsonObject.cell(name: String) = obj(name).str("value")
internal fun JsonObject.entity(name: String) = cell(name)?.substringAfterLast('/')?.takeIf { it.matches(ENTITY) }

private fun JsonObject.cells(name: String) = cell(name)?.split('|')?.filter(String::isNotBlank).orEmpty().distinct()
private fun JsonObject.names(name: String) = cells(name).filter { ':' in it }.associate { it.substringBefore(':') to it.substringAfter(':') }

/** Sagas selected by [source], a block that binds ?s, with the members that exist in one of [catalogs]. */
private suspend fun Sources.sagasFrom(source: String, catalogs: List<Catalog>): List<Saga> {
    fun labels(subject: String, name: String, path: String = "rdfs:label") =
        "$subject $path $name. FILTER(LANG($name) IN (\"es\",\"en\",\"mul\"))"
    fun list(name: String, value: String) = "(GROUP_CONCAT(DISTINCT $value; separator=\"|\") AS ?$name)"
    fun page(language: String) = "OPTIONAL { ?${language}Article schema:about ?w; schema:isPartOf <https://$language.wikipedia.org/>; schema:name ?$language. }"
    val rows = wikidata("""
        SELECT ?s ?w (SAMPLE(?o) AS ?position) (MIN(?d) AS ?date) (SAMPLE(?an) AS ?author) (SAMPLE(?ot) AS ?original) (SAMPLE(?es) AS ?esPage) (SAMPLE(?en) AS ?enPage)
          ${list("sagaNames", "CONCAT(LANG(?sl),\":\",?sl)")} ${list("aliases", "?sa")} ${list("names", "CONCAT(LANG(?wl),\":\",?wl)")}
          ${catalogs.joinToString(" ") { list(it.column, "?${it.column}Id") }}
        WHERE { $IN_ORDER
          { SELECT DISTINCT ?s WHERE { $IN_ORDER $source } LIMIT 20 }
          { ?w wdt:P179 ?s. } UNION { ?w wdt:P361 ?s. } UNION { ?s wdt:P31 wd:Q196600. ?w wdt:P8345 ?s. }
          ${catalogs.joinToString(" ") { "OPTIONAL { ?w wdt:${it.property} ?${it.column}Id. }" }}
          FILTER(${catalogs.joinToString(" || ") { "BOUND(?${it.column}Id)" }})
          OPTIONAL { ?w p:P179 ?m. ?m ps:P179 ?s; pq:P1545 ?o. }
          OPTIONAL { ?w wdt:P577|wdt:P580 ?d. FILTER(!ISBLANK(?d)) }
          OPTIONAL { ?w wdt:P1476 ?ot. }
          OPTIONAL { ?w wdt:P50 ?a. ?a rdfs:label ?an. FILTER(LANG(?an) IN ("en","mul")) }
          ${page("es")} ${page("en")}
          ${labels("?s", "?sl")} ${labels("?w", "?wl")} OPTIONAL { ${labels("?s", "?sa", "skos:altLabel")} }
        } GROUP BY ?s ?w LIMIT 600""".trimIndent())
    return rows.groupBy { it.entity("s") }.mapNotNull { (id, members) ->
        if (id == null) return@mapNotNull null
        Saga(id, members.first().names("sagaNames"), members.first().cells("aliases"), members.mapNotNull { row ->
            val entity = row.entity("w")?.takeIf { it != id } ?: return@mapNotNull null
            SagaMember(entity, row.names("names") + listOfNotNull(row.cell("original")?.let { "original" to it }), row.cell("position")?.takeIf { it.toDoubleOrNull() != null },
                row.cell("date")?.take(10), row.cell("author"),
                books = row.cells("book"), films = row.cells("film"), tv = row.cells("tv"),
                shows = row.cells("show"), games = row.cells("game").mapNotNull(String::toIntOrNull),
                spanishPage = row.cell("esPage"), englishPage = row.cell("enPage"))
        }.withMissingNumbers().sortedWith(compareBy<SagaMember> { it.position?.toDouble() ?: Double.MAX_VALUE }.thenBy { it.date ?: "9999" }))
    }
}

/** Volumes 6 and 8 with a single unnumbered book published between them: that book is the 7th. */
internal fun List<SagaMember>.withMissingNumbers(): List<SagaMember> {
    val dates = mapNotNull { member -> member.position?.toDouble()?.takeIf { it % 1 == 0.0 }?.let { it.toInt() to member.date } }.toMap()
    val gaps = (1..(dates.keys.maxOrNull() ?: 0)).filter { it !in dates && it - 1 in dates && it + 1 in dates }
    val numbered = gaps.mapNotNull { gap ->
        val from = dates[gap - 1] ?: return@mapNotNull null
        val to = dates[gap + 1] ?: return@mapNotNull null
        filter { it.position == null && it.date != null && it.date > from && it.date < to }.singleOrNull()?.let { it.entity to gap.toString() }
    }.toMap()
    return map { member -> numbered[member.entity]?.let { member.copy(position = it) } ?: member }
}

private val IN_SAGA = SAGA_CLASSES.joinToString(" ") { "wd:$it" }.let { classes -> """
    { ?b wdt:P179 ?s. } UNION { ?b wdt:P361 ?s. ?s wdt:P31 ?c. VALUES ?c { $classes } }
    UNION { ?b wdt:P8345 ?s. ?s wdt:P31 wd:Q196600. }
    UNION { ?b wdt:P31 ?c. VALUES ?c { $classes } BIND(?b AS ?s) }
    FILTER NOT EXISTS { ?s wdt:P31 wd:Q13406463. }""" } // "The 100 best films of…" is filed like a series too.

/**
 * Numbered sagas before the universes they belong to, then the narrowest, so a trilogy comes before the longer
 * series around it. Publishers' endless series are left out.
 */
private fun List<Saga>.closestFirst() = filter { it.members.size in 2..MAX_MEMBERS }
    .sortedWith(compareBy({ saga -> saga.members.none { it.position != null } }, { it.members.size }))

/** The sagas of [work], found by its catalog id or, for books filed under another id, by title and author. */
internal suspend fun Sources.sagasOf(work: Work, entity: String? = null): List<Saga> {
    val id = work.key.substringAfter('-')
    val catalog = when {
        work.kind == Kind.GAME -> Catalog.STEAM
        work.key.startsWith("ol-") -> Catalog.OPEN_LIBRARY
        work.key.startsWith("maze-") -> Catalog.TVMAZE
        work.key.startsWith("tmdbtv-") -> Catalog.TMDB_TV
        work.kind == Kind.MOVIE -> Catalog.TMDB_MOVIE
        else -> return emptyList()
    }
    val self = when {
        entity != null -> "VALUES ?b { wd:$entity }"
        work.kind == Kind.GAME -> "?b wdt:P1733 \"${work.steamId ?: return emptyList()}\"."
        work.imdb != null -> "{ ?b wdt:${catalog.property} ${id.literal()}. } UNION { ?b wdt:P345 ${work.imdb.literal()}. }"
        else -> "?b wdt:${catalog.property} ${id.literal()}."
    }
    val found = sagasFrom("$self $IN_SAGA", listOf(catalog)).closestFirst()
    val author = work.author()
    if (found.isNotEmpty() || work.kind != Kind.BOOK || author.isEmpty()) return found
    return sagasFrom("""
        SERVICE wikibase:mwapi { bd:serviceParam wikibase:endpoint "www.wikidata.org"; wikibase:api "EntitySearch";
          mwapi:search ${work.title.literal()}; mwapi:language "${work.language.ifEmpty { "es" }}". ?b wikibase:apiOutputItem mwapi:item. }
        ?b wdt:P50 ?a. ?a rdfs:label ?name. FILTER(LCASE(STR(?name)) = ${author.lowercase().literal()}) $IN_SAGA""", listOf(catalog))
        .closestFirst()
}

internal fun Work.author() = by.substringBefore(", ").trim()

private val SAGA_WORDS = setOf("saga", "sagas", "trilogia", "trilogy", "tetralogia", "tetralogy", "pentalogia", "serie", "series",
    "coleccion", "collection", "libros", "libro", "books", "book", "novelas", "novels", "peliculas", "pelis", "films", "movies",
    "juegos", "videojuegos", "games", "franquicia", "franchise", "completa", "complete")

/** What is left of a saga's name without "trilogía", "saga de", articles and the like. */
private fun String.sagaTokens() = titleWords().split(' ').filter { it.isNotEmpty() && it !in SAGA_WORDS && it !in FILLER_WORDS }

/** 0 when [name] is not what the query asks for. A single common word has to be a good part of the saga's name. */
private fun sagaMatch(query: String, name: String): Int {
    if (query.titleWords() == name.titleWords()) return 3
    val wanted = query.sagaTokens()
    val tokens = name.sagaTokens()
    return when {
        wanted.isEmpty() || !tokens.containsAll(wanted) -> 0
        tokens.size == wanted.size -> 2
        wanted.size > 1 || tokens.size <= 3 -> 1
        else -> 0
    }
}

/** For each kind, the saga that [query] names, whatever its books, films or games are called. */
internal suspend fun Sources.sagasNamed(query: String, kinds: List<Kind>): Map<Kind, Saga> {
    val words = query.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it.sagaTokens().isNotEmpty() }
    val catalogs = kinds.flatMap {
        when (it) {
            Kind.BOOK -> listOf(Catalog.OPEN_LIBRARY)
            Kind.MOVIE -> listOf(Catalog.TMDB_MOVIE)
            Kind.SERIES -> listOf(if (config.tmdb.isBlank()) Catalog.TVMAZE else Catalog.TMDB_TV)
            Kind.GAME -> listOf(Catalog.STEAM)
            Kind.ANIME -> emptyList()
        }
    }
    // A lone number or a letter or two matches half of Wikidata.
    if (catalogs.isEmpty() || words.none { it.length > 2 } || words.all { word -> word.all(Char::isDigit) }) return emptyMap()
    val search = words.joinToString(" ") + " haswbstatement:" + SAGA_CLASSES.joinToString("|") { "P31=$it" }
    val found = sagasFrom("""
        SERVICE wikibase:mwapi { bd:serviceParam wikibase:endpoint "www.wikidata.org"; wikibase:api "Search";
          mwapi:srsearch ${search.literal()}; mwapi:srlimit "20". ?s wikibase:apiOutputItem mwapi:title. }""", catalogs)
    return kinds.mapNotNull { kind ->
        fun SagaMember.available() = when (kind) {
            Kind.BOOK -> books.isNotEmpty()
            Kind.MOVIE -> films.isNotEmpty()
            Kind.SERIES -> tv.isNotEmpty() || shows.isNotEmpty()
            Kind.GAME -> games.isNotEmpty()
            Kind.ANIME -> false
        }
        found.map { it.copy(members = it.members.filter { member -> member.available() }) }
            .filter { it.members.size in 2..MAX_MEMBERS }
            .map { saga -> saga to (saga.names.values + saga.aliases).maxOf { sagaMatch(query, it) } }
            .filter { it.second > 0 }
            .maxWithOrNull(compareBy({ it.second }, { it.first.members.size }))?.let { kind to it.first }
    }.toMap()
}

/** Wikidata ids and TVmaze ids of the shows with these Wikipedia articles, in the same order. */
internal suspend fun Sources.mazeIds(entities: List<String>): List<String> {
    if (entities.isEmpty()) return emptyList()
    val rows = wikidata("SELECT ?w ?id WHERE { VALUES ?w { ${entities.joinToString(" ") { "wd:$it" }} } ?w wdt:P8600 ?id. }")
        .associate { it.entity("w") to it.cell("id") }
    return entities.mapNotNull { rows[it] }
}

internal data class Pages(val entity: String, val spanish: String?, val english: String?)

/** The other films of [entity]'s directors, best known first, and the first director's name. */
internal suspend fun Sources.filmsBySameDirector(entity: String): Pair<String, List<Pages>> {
    val rows = wikidata("""
        SELECT ?w ?n (SAMPLE(?name) AS ?director) (SAMPLE(?es) AS ?esPage) (SAMPLE(?en) AS ?enPage) WHERE { $IN_ORDER
          wd:$entity wdt:P57 ?dir. ?w wdt:P57 ?dir; wdt:P4947 ?id; wikibase:sitelinks ?n.
          ?dir rdfs:label ?name. FILTER(LANG(?name) IN ("en","mul"))
          OPTIONAL { ?e schema:about ?w; schema:isPartOf <https://es.wikipedia.org/>; schema:name ?es. }
          OPTIONAL { ?f schema:about ?w; schema:isPartOf <https://en.wikipedia.org/>; schema:name ?en. }
        } GROUP BY ?w ?n ORDER BY DESC(?n) LIMIT 24""".trimIndent())
    return rows.firstOrNull()?.cell("director").orEmpty() to rows.mapNotNull {
        val id = it.entity("w")?.takeIf { id -> id != entity } ?: return@mapNotNull null
        Pages(id, it.cell("esPage"), it.cell("enPage"))
    }
}

/** The English article of a show, which has the richest "more like this". */
internal suspend fun Sources.showArticle(work: Work): String? {
    val property = if (work.key.startsWith("maze-")) "P8600" else return null
    val byImdb = work.imdb?.let { " UNION { ?b wdt:P345 ${it.literal()}. }" }.orEmpty()
    return wikidata("""SELECT ?en WHERE { $IN_ORDER { ?b wdt:$property ${work.key.substringAfter('-').literal()}. }$byImdb
        ?a schema:about ?b; schema:isPartOf <https://en.wikipedia.org/>; schema:name ?en. } LIMIT 1""".trimIndent())
        .firstOrNull()?.cell("en")
}
