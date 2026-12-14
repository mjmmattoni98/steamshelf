package dev.steamshelf.media

import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.model.GameRating
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

@Serializable
data class Browse(
    val section: Section = Section.HOME, val query: String = "", val kind: Kind? = null,
    val stage: Stage? = null, val key: String = "", val list: String = "", val page: Int = 0, val topic: Boolean = false,
)

data class View(
    val browse: Browse, val library: Discovery, val groups: List<Group> = emptyList(),
    val detail: Pick? = null, val results: Results = Results(), val more: Boolean = false,
    val loadingOpinions: Boolean = false, val searchId: String = "",
) {
    val shelf get() = library.shelf
    val current get() = library.entries[detail?.work?.key ?: browse.key]
    fun openKey(work: Work) = if (searchId.isEmpty() || work.gameId != null) work.key else "${work.key}~$searchId"
    val selectedList get() = shelf.lists.find { it.id == browse.list }
    val heading get() = detail?.work?.title ?: browse.section.label
}

class MediaHub(
    private val repo: LibraryRepository, private val settings: SettingsStore, private val sources: MediaProvider,
    private val remote: ServerApi? = null,
) {
    // Previews are transient. Only an explicit save writes metadata to the library.
    private val previews = object : LinkedHashMap<String, Work>(512, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Work>) = size > 512
    }
    // A user can open two editions in separate tabs. The search id is never part of a saved key.
    private fun remember(openKey: String, work: Work) = synchronized(previews) { previews[openKey] = work }
    suspend fun resolve(key: String): Work? {
        repo.awaitLoaded()
        if (key.startsWith("owned-")) return key.removePrefix("owned-").toIntOrNull()?.let { repo.item(it) }
            ?.asEntry(repo.tagNames.value)?.work
        return repo.shelf.value.entries[key]?.work ?: synchronized(previews) { previews[key] }
    }

    private suspend fun lookup(input: Lookup): Results {
        val connection = settings.serverConnection.first()
        return try {
            if (connection != null) requireNotNull(remote).media(connection, input) else sources.lookup(input)
        } catch (_: IOException) {
            Results(warnings = listOf("No se pudo consultar el servidor. Comprueba la conexión y la versión de OmniShelf."))
        }
    }

    suspend fun page(b: Browse, analyze: Boolean = false, cachedOnly: Boolean = false,
                     deferOpinions: Boolean = false): View = withContext(Dispatchers.Default) {
        require(b.query.length <= 160 && b.page in 0..10000)
        val games = repo.currentItems()
        val discovery = Discovery(repo.shelf.value, games, repo.tagNames.value)
        val entries = discovery.entries
        val shelf = discovery.shelf
        if (b.key.isNotBlank()) {
            val item = entries[b.key]?.work ?: resolve(b.key) ?: throw NoSuchElementException()
            // A saved work is already readable. External opinions can arrive after the initial render.
            if (cachedOnly || (deferOpinions && item.key in entries && sources.needsFetch(item))) {
                val status = if (cachedOnly) Results() else lookup(Lookup())
                return@withContext View(b, discovery, detail = discovery.pick(item),
                    results = status.copy(scores = listOfNotNull(item.score, item.criticScore)), loadingOpinions = deferOpinions)
            }
            val results = lookup(Lookup(work = item, analyze = analyze,
                interests = if (analyze) discovery.interests else emptyList()))
            val enriched = results.matches.find { it.key == item.key } ?: item
            if ('~' in b.key) remember(b.key, enriched)
            return@withContext View(b, discovery, detail = discovery.pick(enriched), results = results)
        }
        when (b.section) {
            Section.HOME -> {
                val groups = discovery.home(b.query, b.kind)
                val candidates = groups.last().picks.map { pick ->
                    val w = pick.work
                    listOfNotNull(w.title, w.subtitle, w.genres.take(4).joinToString(),
                        w.score?.let { "Comunidad · ${it.source} ${it.label}" },
                        w.criticScore?.let { "Crítica · ${it.source} ${it.label}" }).joinToString(" · ").take(480)
                }
                val results = if (cachedOnly) Results()
                else if (analyze && candidates.isNotEmpty()) lookup(Lookup(query = b.query,
                    analyze = true, interests = discovery.interests, candidates = candidates)) else lookup(Lookup())
                View(b, discovery, groups, results = results)
            }
            Section.SEARCH -> {
                val results = lookup(Lookup(query = b.query, kind = b.kind, topic = b.topic))
                val owned = entries.values.map { it.work }.filter { it.steamId != null }.associateBy { it.steamId }
                val hits = results.matches.mapNotNull { found ->
                    val work = found.steamId?.let { owned[it] } ?: found
                    work.takeIf { runCatching { it.validate() }.isSuccess }
                }.distinctBy { it.key }.filterNot { b.topic && it.key in entries }
                val groups = hits.groupBy { it.kind }.map { (kind, works) ->
                    val picks = works.map { discovery.pick(it) }
                    Group(kind.label, if (b.topic) picks.sortedByDescending { it.fit } else picks)
                }
                val view = View(b, discovery, groups, results = results, searchId = UUID.randomUUID().toString())
                for (work in hits) if (work.gameId == null) remember(view.openKey(work), work)
                view
            }
            Section.SHELF -> {
                val filtered = entries.values.filter {
                    (b.kind == null || b.kind == it.work.kind) && (b.stage == null || b.stage == it.stage) &&
                        (it.work.title.contains(b.query, true) || it.work.by.contains(b.query, true))
                }.sortedWith(compareByDescending<Entry> { it.changed }.thenBy { it.work.title.lowercase() })
                val picks = filtered.drop(40 * b.page).take(40).map { discovery.pick(it.work) }
                View(b, discovery, listOf(Group("${filtered.size} obras", picks)), more = filtered.size > 40 * (b.page + 1))
            }
            Section.LISTS -> {
                val list = shelf.lists.find { it.id == b.list }
                View(b, discovery, listOfNotNull(list?.let {
                    Group(it.name, it.keys.mapNotNull { key -> entries[key]?.work?.let(discovery::pick) })
                }))
            }
            Section.STATS -> View(b, discovery)
        }
    }
}

fun manual(kind: Kind, title: String, year: String, genres: String): Work {
    require(year.isBlank() || year.toIntOrNull() != null) { "Año no válido." }
    return Work("manual-${UUID.randomUUID()}", kind, title.trim(), year.toIntOrNull(),
        genres = genres.split(',').map(String::trim).filter(String::isNotBlank)).also { it.validate() }
}

fun tracking(work: Work, stage: Stage, progress: String, season: String, rating: String, notes: String, percent: Boolean = false): Entry {
    fun count(raw: String, fallback: Int) = if (raw.isBlank()) fallback else requireNotNull(raw.toIntOrNull()) { "Introduce un número entero." }
    return Entry(work, stage, count(progress, 0), count(season, 1), GameRating.parse(rating), notes.trim(), percent = percent).also { it.validate() }
}

fun Work.links(): Map<String, String> {
    val q = URLEncoder.encode(title, "UTF-8")
    return buildMap {
        link?.takeIf { it.startsWith("https://") }?.let {
            put(when (key.substringBefore('-')) {
                "ol" -> "Open Library"; "maze" -> "TVmaze"; "wiki", "wikien" -> "Wikipedia"; "kitsu" -> "Kitsu"
                "tmdbmovie", "tmdbtv" -> "TMDB"; else -> "Steam"
            }, it)
        }
        article?.takeIf { it.startsWith("https://es.wikipedia.org/") }?.let { put("Wikipedia", it) }
        when (kind) {
            Kind.GAME -> {
                put("OpenCritic", "https://opencritic.com/search?q=$q")
                put("Metacritic", "https://www.metacritic.com/search/$q/")
            }
            Kind.BOOK -> put("Goodreads", "https://www.goodreads.com/search?q=$q")
            Kind.ANIME -> {
                put("MyAnimeList", "https://myanimelist.net/anime.php?q=$q")
                put("AniList", "https://anilist.co/search/anime?search=$q")
            }
            Kind.MOVIE, Kind.SERIES -> {
                put("FilmAffinity", "https://www.filmaffinity.com/es/search.php?stext=$q")
                if (kind == Kind.MOVIE) put("Letterboxd", "https://letterboxd.com/search/$q/")
                put("IMDb", imdb?.let { "https://www.imdb.com/title/$it/" } ?: "https://www.imdb.com/find/?q=$q")
            }
        }
    }
}
