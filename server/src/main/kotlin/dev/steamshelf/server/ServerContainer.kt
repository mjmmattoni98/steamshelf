package dev.steamshelf.server

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.media.*
import dev.steamshelf.data.CacheStore
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamAchievementsApi
import dev.steamshelf.data.achievements.AchievementTracker
import dev.steamshelf.data.SyncPrefs
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.LibraryPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The server's dependency graph, the counterpart of the app's AppContainer. */
class ServerContainer(
    val config: ServerConfig,
    /** Tests pass a client that sends every request to a fake backend. */
    httpClient: OkHttpClient? = null,
    val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val http: OkHttpClient = httpClient ?: OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 12 })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .cache(Cache(File(config.dataDir, "http-cache"), 20L * 1024 * 1024))
        .build()

    val settings = SettingsStore(
        PreferenceDataStoreFactory.create(scope = ioScope) { File(config.dataDir, "settings.preferences_pb") },
        json,
    )

    val serverSettings: ServerSettings = runBlocking {
        ServerSettings.open(
            PreferenceDataStoreFactory.create(scope = ioScope) { File(config.dataDir, "server.preferences_pb") },
            scope,
        )
    }

    val steam = SteamApi(http, json)
    private val libraryDir = File(config.dataDir, "library-cache")
    val artwork = ArtworkStore(File(libraryDir, "artwork"), http, scope, clock = clock)
    val artworkOverrides = ArtworkOverrideManager(artwork, CacheStore(libraryDir, json), clock)
    val imageBlobs = ImageBlobStore(File(libraryDir, "souvenirs"))
    val syncPrefsState = settings.syncPrefs.stateIn(scope, SharingStarted.Eagerly, SyncPrefs())
    private val nonSteamCatalog = NonSteamCatalog(
        http,
        clock = clock,
        credentials = {
            val id = config.sources.twitchId.trim()
            val secret = config.sources.twitchSecret.trim()
            if (id.isNotBlank() && secret.isNotBlank()) id to secret else null
        },
    )
    val steamGridDb = SteamGridDbApi(http, json, clock = clock)
    val achievements = AchievementTracker(
        SteamAchievementsApi(http, json),
        CacheStore(libraryDir, json),
        scope,
        apiKey = { settings.account.first()?.apiKey.orEmpty() },
        steamId = { settings.account.first()?.steamId.orEmpty() },
        language = { serverSettings.prefs.value.storeLanguage },
        milestonesEnabled = { syncPrefsState.value.achievementMilestones },
        clock = clock,
    )

    init {
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            artworkOverrides.load()
            achievements.load()
        }
    }

    suspend fun achievementGames(): List<OwnedGame> = repository.currentItems().map { item ->
        val sid = item.steamAppId
        if (sid != null && sid > 0) item.game.copy(externalIds = item.game.externalIds + mapOf("steam" to sid.toString()))
        else item.game
    }

    val repository = LibraryRepository(
        steam = steam,
        protonDb = ProtonDbApi(http, json),
        hltb = HltbApi(http, json),
        cache = CacheStore(libraryDir, json),
        artwork = artwork,
        settings = settings,
        scope = scope,
        clock = clock,
        storeLanguage = { serverSettings.prefs.value.storeLanguage },
        storeCountry = { serverSettings.prefs.value.storeCountry },
        nonSteamStoreProvider = { game ->
            nonSteamCatalog.storeInfoFor(game, serverSettings.prefs.value.storeLanguage, nowMs = clock())
        },
        artworkOverridesManager = artworkOverrides,
        imageBlobs = imageBlobs,
        onLibrarySynced = {
            if (syncPrefsState.value.autoAchievements) achievements.sync(achievementGames())
        },
    )

    val integrations = Integrations(
        serverSettings,
        settings,
        config,
        http,
        clock,
        repository.catalog,
        storeCountry = { serverSettings.prefs.value.storeCountry },
        storeLanguage = { serverSettings.prefs.value.storeLanguage },
    )
    val media = MediaHub(repository, settings, integrations, clock = clock)

    /** The unified library (games and media together) for the direction C pages. */
    val shelf = dev.steamshelf.server.library.ShelfService(repository)

    val undo = dev.steamshelf.server.routes.UndoLog(clock)
    val importer = HistoryImporter(repository, integrations, CacheStore(libraryDir, json), scope)
    private val catalogKeeper = CatalogKeeper(repository, integrations, clock)

    /** AI answers kept briefly for the page that shows them. */
    val aiResults = AiResults(clock)

    val details = GameDetails(repository, scope, clock)

    private val oneTimeLock = Any()
    private var oneTimeAgentToken: Pair<String, String>? = null

    fun putOneTimeAgentToken(label: String, token: String) = synchronized(oneTimeLock) {
        oneTimeAgentToken = label to token
    }

    /** Reads and clears the once-only token so it never travels in URLs or browser history. */
    fun takeOneTimeAgentToken(): Pair<String, String>? = synchronized(oneTimeLock) {
        val value = oneTimeAgentToken
        oneTimeAgentToken = null
        value
    }

    data class TranslationFlash(val reviewId: String, val sourceLabel: String, val text: String, val expiresAt: Long)

    private val flashMapLock = Any()
    private val translationFlash = LinkedHashMap<String, TranslationFlash>()
    private val finishPrompts = LinkedHashMap<String, Pair<String, Long>>() // targetKey -> title to expiry

    fun putTranslationFlash(reviewId: String, sourceLabel: String, text: String): String = synchronized(flashMapLock) {
        val now = clock()
        translationFlash.entries.removeIf { it.value.expiresAt <= now }
        while (translationFlash.size >= 50) translationFlash.remove(translationFlash.keys.first())
        val token = java.util.UUID.randomUUID().toString()
        translationFlash[token] = TranslationFlash(reviewId, sourceLabel, text.take(12_000), now + 10 * 60_000L)
        token
    }

    fun peekTranslationFlash(token: String?): TranslationFlash? {
        if (token.isNullOrBlank()) return null
        return synchronized(flashMapLock) {
            val entry = translationFlash[token] ?: return@synchronized null
            if (entry.expiresAt <= clock()) { translationFlash.remove(token); null } else entry
        }
    }

    fun setFinishPrompt(targetKey: String, title: String) = synchronized(flashMapLock) {
        val now = clock()
        finishPrompts.entries.removeIf { it.value.second <= now }
        while (finishPrompts.size >= 10) finishPrompts.remove(finishPrompts.keys.first())
        finishPrompts[targetKey] = title.take(200) to (now + 15 * 60_000L)
    }

    fun dismissFinishPrompt(targetKey: String) = synchronized(flashMapLock) { finishPrompts.remove(targetKey) }

    fun activeFinishPrompts(): List<Pair<String, String>> = synchronized(flashMapLock) {
        val now = clock()
        finishPrompts.entries.removeIf { it.value.second <= now }
        finishPrompts.entries.map { (key, pair) -> key to pair.first }
    }

    private val libraryPrefsLock = Any()
    private val prefsPersistLock = Mutex()
    @Volatile private var latestLibraryPrefs: LibraryPrefs? = null
    @Volatile private var persistedLibraryPrefs: LibraryPrefs? = null
    @Volatile private var pendingPrefsJob: Job? = null

    suspend fun currentLibraryPrefs(): LibraryPrefs {
        latestLibraryPrefs?.let { return it }
        val loaded = settings.libraryPrefs.first()
        synchronized(libraryPrefsLock) {
            return latestLibraryPrefs ?: loaded.also {
                latestLibraryPrefs = it
                persistedLibraryPrefs = it
            }
        }
    }

    /** Updates remembered library view immediately in memory and coalesces DataStore disk writes in the background. */
    fun rememberLibraryPrefs(prefs: LibraryPrefs) {
        synchronized(libraryPrefsLock) {
            if (latestLibraryPrefs == prefs) return
            latestLibraryPrefs = prefs
            pendingPrefsJob?.cancel()
            pendingPrefsJob = scope.launch {
                delay(PREFS_SAVE_DEBOUNCE_MS)
                flushLibraryPrefs()
            }
        }
    }

    private suspend fun flushLibraryPrefs() {
        prefsPersistLock.withLock {
            val snapshot = latestLibraryPrefs ?: return
            if (snapshot == persistedLibraryPrefs) return
            runCatching {
                settings.saveLibraryPrefs(snapshot)
                persistedLibraryPrefs = snapshot
            }
        }
    }

    /**
     * Refreshes the library on the same schedule as the app (more than six hours since the last sync, or the
     * store language changed), checking every few minutes, whether or not a browser is open.
     */
    fun startAutoSync(checkEveryMillis: Long = AUTO_SYNC_CHECK_MS): Job = scope.launch {
        while (isActive) {
            try {
                if (repository.shouldAutoSync()) repository.sync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Auto-sync check failed", e)
            }
            delay(checkEveryMillis)
        }
    }

    /**
     * Keeps lengths, episodes and sagas of saved titles current: a moment after a title is saved, and then every so
     * often. Goes on with an import a restart interrupted.
     */
    fun startCatalogUpdates(checkEveryMillis: Long = CATALOG_CHECK_MS): Job = scope.launch {
        repository.awaitLoaded()
        importer.restore()
        while (isActive) {
            // Taken before looking, so what is saved in the meantime counts as new.
            val seen = repository.shelf.value
            val more = try {
                catalogKeeper.refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Catalog update failed", e)
                false
            }
            // A new title, or progress on one, is worth a look at once.
            if (more) delay(CATALOG_PAUSE_MS)
            else withTimeoutOrNull(checkEveryMillis) {
                repository.shelf.first { it.entries.keys != seen.entries.keys || it.history.firstOrNull() != seen.history.firstOrNull() }
            }
        }
    }

    /** Writes pending cache changes, stops background work and lets go of the files, so they can be opened again. */
    override fun close() {
        pendingPrefsJob?.cancel()
        runBlocking {
            flushLibraryPrefs()
            repository.flush()
            // The stores go last: until then, work that is still stopping may use them.
            val stopped = withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                scope.cancelAndAwait()
                ioScope.cancelAndAwait()
            }
            if (stopped == null) log.warn("Background work was still running {} ms after closing", CLOSE_TIMEOUT_MS)
        }
        // Does nothing unless the wait above ran out of time.
        ioScope.cancel()
    }

    /**
     * Like cancelling and joining the scope's job, but also waits for its completion handlers, which is where DataStore
     * lets go of its file. They run in the order they were added, so this one, added now, comes after DataStore's.
     */
    private suspend fun CoroutineScope.cancelAndAwait() {
        val done = CompletableDeferred<Unit>()
        coroutineContext.job.invokeOnCompletion { done.complete(Unit) }
        cancel()
        done.await()
    }

    companion object {
        private val log = LoggerFactory.getLogger(ServerContainer::class.java)
        const val AUTO_SYNC_CHECK_MS = 10 * 60 * 1000L
        const val CATALOG_CHECK_MS = 30 * 60 * 1000L
        private const val CATALOG_PAUSE_MS = 5_000L
        private const val PREFS_SAVE_DEBOUNCE_MS = 1_000L

        /** Short enough that `docker stop`, which kills the server after 10 seconds, never has to. */
        private const val CLOSE_TIMEOUT_MS = 2_000L
    }
}

/**
 * What the game page needs beyond the library: fetching missing details in the background (the page polls
 * while that runs) and remembering HowLongToBeat search results, so a pick only has to send the HLTB id.
 */
class GameDetails(
    private val repository: LibraryRepository,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    private class Fetch(val job: Job, val startedAt: Long)

    private val fetches = ConcurrentHashMap<Int, Fetch>()
    private val searchResultsLock = Any()
    private val searchResults = object : LinkedHashMap<Int, HltbGame>(MAX_REMEMBERED, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Int, HltbGame>): Boolean = size > MAX_REMEMBERED
    }
    private val steamSearchResults = object : LinkedHashMap<Int, SteamStoreMatch>(MAX_REMEMBERED, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Int, SteamStoreMatch>): Boolean = size > MAX_REMEMBERED
    }

    /**
     * Starts fetching whatever [item] is missing (store data, ProtonDB, HLTB) unless that was tried in the
     * last minute. True while a fetch for it is running.
     */
    fun loading(item: GameItem): Boolean {
        val store = item.store
        val hltb = item.hltb
        val missing = hltb == null ||
            store == null ||
            (item.steamAppId != null && item.proton == null) ||
            (!item.source.isSteam && !store.found && hltb.found && hltb.imageUrl == null)
        val fetch = if (!missing) {
            fetches[item.appId]
        } else {
            val now = clock()
            if (fetches.size > MAX_FETCH_ENTRIES) {
                fetches.entries.removeIf { !it.value.job.isActive && now - it.value.startedAt >= RETRY_AFTER_MS }
            }
            fetches.compute(item.appId) { _, current ->
                if (current != null && (current.job.isActive || now - current.startedAt < RETRY_AFTER_MS)) current
                else Fetch(scope.launch { repository.ensureDetails(item.appId) }, now)
            }
        }
        return fetch?.job?.isActive == true
    }

    suspend fun search(query: String): List<HltbGame> {
        val results = repository.searchHltb(query)
        synchronized(searchResultsLock) {
            results.forEach { searchResults[it.id] = it }
        }
        return results
    }

    fun searchResult(hltbId: Int): HltbGame? = synchronized(searchResultsLock) { searchResults[hltbId] }

    suspend fun searchSteam(query: String): List<SteamStoreMatch> {
        val results = repository.searchSteam(query)
        synchronized(searchResultsLock) {
            results.forEach { steamSearchResults[it.appId] = it }
        }
        return results
    }

    fun steamSearchResult(steamAppId: Int): SteamStoreMatch? = synchronized(searchResultsLock) { steamSearchResults[steamAppId] }

    suspend fun item(appId: Int): GameItem? = repository.item(appId)

    private companion object {
        const val RETRY_AFTER_MS = 60_000L
        const val MAX_FETCH_ENTRIES = 64
        const val MAX_REMEMBERED = 500
    }
}
