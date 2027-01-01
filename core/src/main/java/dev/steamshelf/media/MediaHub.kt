package dev.steamshelf.media

import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class Browse(
    val section: Section = Section.HOME, val query: String = "", val kind: Kind? = null,
    val stage: Stage? = null, val key: String = "", val list: String = "", val page: Int = 0, val topic: Boolean = false,
) {
    /** Whether the search could be the name of a saga, which [MediaHub.related] looks up. */
    val namesSaga: Boolean get() = section == Section.SEARCH && key.isBlank() && query.isNotBlank() && !topic
}

data class View(
    val browse: Browse, val library: Discovery, val groups: List<Group> = emptyList(),
    val detail: Pick? = null, val results: Results = Results(), val more: Boolean = false,
    val loadingOpinions: Boolean = false, val searchId: String = "",
    val offline: Boolean = false,
) {
    val shelf get() = library.shelf
    val current get() = library.entries[detail?.work?.key ?: browse.key]
    /** A search result opens the edition it shows; a title suggested in a [group] opens the saved one. */
    fun openKey(work: Work, group: Group? = null): String {
        val id = group?.previewId?.ifEmpty { null } ?: searchId
        val saved = group?.relation != null && work.key in library.entries
        return if (id.isEmpty() || work.gameId != null || saved) work.key else "${work.key}~$id"
    }
    val selectedList get() = shelf.lists.find { it.id == browse.list }
    val heading get() = detail?.work?.title ?: browse.section.label
    fun heading(locale: MediaLocale) = detail?.work?.title ?: browse.section.label(locale)
}

class MediaHub(
    private val repo: LibraryRepository, private val settings: SettingsStore, private val sources: MediaProvider,
    private val remote: ServerApi? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // Previews are transient. Only an explicit save writes metadata to the library.
    private val previews = object : LinkedHashMap<String, Work>(1024, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Work>) = size > 1024
    }

    private class CachedOwnedEntries(
        val games: List<GameItem>,
        val tags: Map<Int, String>,
        val entries: Map<String, Entry>,
        val ownedTags: ConcurrentHashMap<String, Set<String>>,
    )

    private class CachedDiscovery(
        val shelf: Shelf,
        val games: List<GameItem>,
        val tags: Map<Int, String>,
        val discovery: Discovery,
    )

    @Volatile private var cachedOwned: CachedOwnedEntries? = null
    @Volatile private var cachedDiscovery: CachedDiscovery? = null

    private data class CachedStatus(val connectionUrl: String?, val expires: Long, val results: Results)
    @Volatile private var cachedStatus: CachedStatus? = null

    /** Invalidates cached provider status (call after integration credentials change). */
    fun invalidateProviderStatus() {
        cachedStatus = null
    }

    private fun discoveryFor(shelf: Shelf, games: List<GameItem>, tags: Map<Int, String>): Discovery {
        val cur = cachedDiscovery
        if (cur != null && cur.shelf === shelf && cur.games === games && cur.tags === tags) {
            return cur.discovery
        }
        val owned = cachedOwned?.takeIf { it.games === games && it.tags === tags } ?: run {
            val builtOwned = buildOwnedGameEntries(games, tags)
            CachedOwnedEntries(games, tags, builtOwned, ConcurrentHashMap()).also { cachedOwned = it }
        }
        val built = Discovery(shelf, owned.entries, owned.ownedTags)
        cachedDiscovery = CachedDiscovery(shelf, games, tags, built)
        return built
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
            Results(warnings = listOf(ProviderWarning.SERVER_UNREACHABLE.text()))
        }
    }

    private suspend fun providerStatus(): Results {
        val connection = settings.serverConnection.first()
        val now = clock()
        // On local server (no remote hop), Sources.lookup(Lookup()) is instant in-memory so read live.
        if (connection == null) return sources.lookup(Lookup())
        val cached = cachedStatus
        if (cached != null && cached.connectionUrl == connection.url && cached.expires > now) {
            return cached.results
        }
        val fresh = lookup(Lookup())
        if (fresh.warnings.isEmpty()) {
            cachedStatus = CachedStatus(connection.url, now + STATUS_CACHE_TTL_MS, fresh)
        }
        return fresh
    }

    suspend fun page(
        b: Browse,
        analyze: Boolean = false,
        cachedOnly: Boolean = false,
        deferOpinions: Boolean = false,
        locale: MediaLocale = MediaLocale.ES,
    ): View = pageOf(b, analyze, cachedOnly, deferOpinions, locale).let { it.copy(results = it.results.localized(locale)) }

    private suspend fun pageOf(
        b: Browse,
        analyze: Boolean,
        cachedOnly: Boolean,
        deferOpinions: Boolean,
        locale: MediaLocale,
    ): View = withContext(Dispatchers.Default) {
        require(b.query.length <= 160 && b.page in 0..10000) { "Invalid browse query or page number." }
        val games = repo.currentItems()
        val discovery = discoveryFor(repo.shelf.value, games, repo.tagNames.value)
        val entries = discovery.entries
        val shelf = discovery.shelf
        if (b.key.isNotBlank()) {
            val item = entries[b.key]?.work ?: resolve(b.key) ?: throw NoSuchElementException()
            val connected = settings.serverConnection.first() != null
            // Always defer opinions when requested (for both saved works and search previews) so detail pages paint immediately.
            val shouldDefer = deferOpinions && (connected || sources.needsFetch(item))
            if (cachedOnly || shouldDefer) {
                val status = if (cachedOnly) Results() else providerStatus()
                return@withContext View(
                    b,
                    discovery,
                    detail = discovery.pick(item, locale),
                    results = status.copy(scores = listOfNotNull(item.score, item.criticScore)),
                    loadingOpinions = !cachedOnly && shouldDefer,
                    offline = cachedOnly,
                )
            }
            val results = lookup(Lookup(work = item, analyze = analyze,
                interests = if (analyze) discovery.interests else emptyList()))
            val enriched = results.matches.find { it.key == item.key } ?: item
            if ('~' in b.key) remember(b.key, enriched)
            return@withContext View(b, discovery, detail = discovery.pick(enriched, locale), results = results)
        }
        when (b.section) {
            Section.HOME -> {
                val groups = discovery.home(b.query, b.kind, locale)
                val candidates = groups.last().picks.map { pick ->
                    val w = pick.work
                    listOfNotNull(w.title, w.subtitle(locale), w.genres.take(4).joinToString(),
                        w.score?.let { "Community · ${it.source} ${it.label(locale)}" },
                        w.criticScore?.let { "Critics · ${it.source} ${it.label(locale)}" }).joinToString(" · ").take(480)
                }
                val results = if (cachedOnly) Results()
                else if (analyze && candidates.isNotEmpty()) lookup(Lookup(query = b.query,
                    analyze = true, interests = discovery.interests, candidates = candidates)) else providerStatus()
                View(b, discovery, groups, results = results, offline = cachedOnly)
            }
            Section.SEARCH -> {
                val results = lookup(Lookup(query = b.query, kind = b.kind, topic = b.topic))
                val owned = entries.values.map { it.work }.filter { it.steamId != null }.associateBy { it.steamId }
                val hits = results.matches.mapNotNull { found ->
                    val work = found.steamId?.let { owned[it] } ?: found
                    work.takeIf { runCatching { it.validate() }.isSuccess }
                }.distinctBy { it.key }.filterNot { b.topic && it.key in entries }
                val groups = hits.groupBy { it.kind }.map { (kind, works) ->
                    val picks = works.map { discovery.pick(it, locale) }
                    Group(kind.label(locale), if (b.topic) picks.sortedByDescending { it.fit } else picks)
                }
                val view = View(b, discovery, groups, results = results, searchId = UUID.randomUUID().toString())
                for (work in hits) if (work.gameId == null) remember(view.openKey(work), work)
                view
            }
            Section.SHELF -> {
                val pool = if (b.kind == Kind.GAME) entries.values else shelf.entries.values
                val queryNorm = plainText(b.query)
                val filtered = pool.filter {
                    (b.kind == null || b.kind == it.work.kind) && (b.stage == null || b.stage == it.stage) &&
                        (queryNorm.isEmpty() || plainText(it.work.title).contains(queryNorm) || plainText(it.work.by).contains(queryNorm))
                }.sortedWith(compareByDescending<Entry> { it.changed }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.work.title })
                val start = (40 * b.page).coerceAtMost(filtered.size)
                val end = (start + 40).coerceAtMost(filtered.size)
                val picks = filtered.subList(start, end).map { discovery.pick(it.work, locale) }
                val label = if (locale == MediaLocale.EN) {
                    "${filtered.size} ${if (filtered.size == 1) "work" else "works"}"
                } else {
                    "${filtered.size} ${if (filtered.size == 1) "obra" else "obras"}"
                }
                View(b, discovery, listOf(Group(label, picks)), more = filtered.size > 40 * (b.page + 1), offline = cachedOnly)
            }
            Section.LISTS -> {
                val list = shelf.lists.find { it.id == b.list }
                View(b, discovery, listOfNotNull(list?.let {
                    Group(it.name, it.keys.mapNotNull { key -> entries[key]?.work?.let { w -> discovery.pick(w, locale) } })
                }), offline = cachedOnly)
            }
            Section.STATS -> View(b, discovery, offline = cachedOnly)
        }
    }

    /**
     * What goes with the page [b] is on: the saga, more by the same creator and look-alikes of an open title, or the
     * sagas a search names. Pages load it apart, because these catalogs take longer than the page itself.
     */
    suspend fun related(b: Browse, locale: MediaLocale = MediaLocale.ES): View = withContext(Dispatchers.Default) {
        require(b.query.length <= 160) { "Invalid browse query or page number." }
        val work = if (b.key.isBlank()) null else resolve(b.key) ?: throw NoSuchElementException()
        repo.awaitLoaded()
        val discovery = discoveryFor(repo.shelf.value, repo.currentItems(), repo.tagNames.value)
        val language = locale.name.lowercase()
        val results = when {
            work != null -> if (work.canHaveRelated) lookup(Lookup(work = work, related = true, language = language)) else Results()
            b.namesSaga -> lookup(Lookup(query = b.query, kind = b.kind, related = true, language = language))
            else -> Results()
        }
        // The same page always gets the same id, so reopening it doesn't push other previews out.
        val previewId = UUID.nameUUIDFromBytes("related:${b.key}:${b.kind}:${b.query}".toByteArray()).toString()
        View(b, discovery, relatedGroups(results.related, discovery, locale, previewId, nameKind = work == null && b.kind == null),
            detail = work?.let { discovery.pick(it, locale) }, results = results.localized(locale))
    }

    private fun relatedGroups(
        related: List<Related>, discovery: Discovery, locale: MediaLocale, previewId: String, nameKind: Boolean,
    ): List<Group> {
        if (related.isEmpty()) return emptyList()
        val byGame = discovery.entries.values.filter { it.work.steamId != null }.associateBy { it.work.steamId }
        // The same film can be saved from TMDB and suggested by Wikipedia: its name and year say it's the same.
        fun Work.identity() = Triple(kind, plainText(title), year)
        val byName = discovery.shelf.entries.values.associateBy { it.work.identity() }
        return related.mapNotNull { group ->
            val keys = mutableMapOf<String, String>()
            val works = group.works.filter { runCatching { it.validate() }.isSuccess }.map { found ->
                val saved = discovery.entries[found.key] ?: found.steamId?.let { byGame[it] }
                    ?: found.takeIf { it.year != null }?.let { byName[it.identity()] }
                (saved?.work ?: found).also {
                    keys[found.key] = it.key
                    if (saved == null) remember("${it.key}~$previewId", it)
                }
            }.distinctBy { it.key }
            if (works.isEmpty()) return@mapNotNull null
            val title = group.heading(locale) + if (nameKind) " · ${works.first().kind.label(locale)}" else ""
            Group(title, works.map { discovery.pick(it, locale) }, group.relation, group.positions.mapKeys { keys[it.key] ?: it.key }, previewId)
        }
    }

    private companion object {
        const val STATUS_CACHE_TTL_MS = 60_000L
    }
}

fun manual(kind: Kind, title: String, year: String, genres: String): Work {
    require(year.isBlank() || year.toIntOrNull() != null) { "Invalid year." }
    return Work("manual-${UUID.randomUUID()}", kind, title.trim(), year.toIntOrNull(),
        genres = genres.split(',').map(String::trim).filter(String::isNotBlank)).also { it.validate() }
}

fun tracking(work: Work, stage: Stage, progress: String, season: String, rating: String, notes: String, percent: Boolean = false): Entry {
    fun count(raw: String, fallback: Int) = if (raw.isBlank()) fallback else requireNotNull(raw.toIntOrNull()) { "Enter a whole number." }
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
            Kind.BOOK -> {
                put("Goodreads", "https://www.goodreads.com/search?q=$q")
                put("Hardcover", "https://hardcover.app/search?q=$q")
            }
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
