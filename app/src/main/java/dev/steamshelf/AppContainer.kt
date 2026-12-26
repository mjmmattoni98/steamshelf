package dev.steamshelf

import kotlinx.coroutines.delay
import dev.steamshelf.sync.PendingEditsWorker
import dev.steamshelf.media.HistoryImporter
import dev.steamshelf.media.CatalogKeeper
import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import dev.steamshelf.media.MediaHub
import dev.steamshelf.media.ArtworkStore
import dev.steamshelf.media.Sources
import dev.steamshelf.data.CacheStore
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamAchievementsApi
import dev.steamshelf.data.SyncPrefs
import dev.steamshelf.data.achievements.AchievementTracker
import dev.steamshelf.data.achievements.LocalAchievementSource
import dev.steamshelf.data.achievements.RemoteAchievementSource
import dev.steamshelf.data.achievements.AchievementSource
import dev.steamshelf.media.ArtworkOverrideManager
import dev.steamshelf.media.ImageBlobStore
import dev.steamshelf.media.NonSteamCatalog
import dev.steamshelf.media.storeInfoFor
import dev.steamshelf.media.SteamGridDbApi
import dev.steamshelf.media.ReviewTranslator
import dev.steamshelf.media.SgdbAsset
import dev.steamshelf.media.SgdbAssetType
import dev.steamshelf.media.Review
import dev.steamshelf.media.ReviewTranslation
import dev.steamshelf.media.ReviewTranslateStatus
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.ReviewTranslateRequest
import dev.steamshelf.media.stableReviewId
import dev.steamshelf.data.steam.SteamLanguage
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import dev.steamshelf.sync.WorkManagerSyncLauncher
import dev.steamshelf.ui.shelf.ShelfSource
import dev.steamshelf.ui.shelf.ShelfViewStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

private val Context.settingsDataStore by preferencesDataStore(name = "settings")
private val Context.shelfViewDataStore by preferencesDataStore(name = "shelf_view")

private fun deviceStoreCountry(): String =
    Locale.getDefault().country.takeIf { it.length == 2 }?.uppercase(Locale.ROOT) ?: "US"

private fun deviceStoreLanguage(): String = when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
    "es" -> if (Locale.getDefault().country.uppercase(Locale.ROOT) == "ES") "spanish" else "latam"
    "fr" -> "french"
    "de" -> "german"
    "it" -> "italian"
    "pt" -> if (Locale.getDefault().country.uppercase(Locale.ROOT) == "BR") "brazilian" else "portuguese"
    "ja" -> "japanese"
    "ko" -> "koreana"
    "zh" -> "schinese"
    else -> "english"
}

/** Hand-rolled dependency graph; the app is small enough not to need a DI framework. */
class AppContainer(context: Context) {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 12 })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .cache(Cache(File(context.cacheDir, "http"), 20L * 1024 * 1024))
        .build()

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settings = SettingsStore(context.applicationContext.settingsDataStore, json)
    val steamApi = SteamApi(httpClient, json)
    private val protonDbApi = ProtonDbApi(httpClient, json)
    private val hltbApi = HltbApi(httpClient, json)
    val serverApi = ServerApi(httpClient, json)
    private val libraryDir = File(context.filesDir, "library-cache")
    val artwork = ArtworkStore(File(libraryDir, "artwork"), httpClient, appScope) { reference ->
        settings.serverConnection.first()?.let { serverApi.artworkRequest(it, reference) }
    }
    val artworkOverrides = ArtworkOverrideManager(artwork, CacheStore(libraryDir, json))
    val imageBlobs = ImageBlobStore(File(libraryDir, "souvenirs"))
    val syncPrefsState = settings.syncPrefs.stateIn(appScope, SharingStarted.Eagerly, SyncPrefs())
    private val nonSteamCatalog = NonSteamCatalog(httpClient)

    init {
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { artworkOverrides.load() }
    }

    suspend fun achievementGames(): List<dev.steamshelf.model.OwnedGame> = repository.currentItems().map { item ->
        val sid = item.steamAppId
        if (sid != null && sid > 0) item.game.copy(externalIds = item.game.externalIds + mapOf("steam" to sid.toString()))
        else item.game
    }

    private val achievementTracker = AchievementTracker(
        SteamAchievementsApi(httpClient, json),
        CacheStore(libraryDir, json),
        appScope,
        apiKey = { settings.account.first()?.apiKey.orEmpty() },
        steamId = { settings.account.first()?.steamId.orEmpty() },
        language = { SteamLanguage.forLocale(Locale.getDefault()) },
        milestonesEnabled = { syncPrefsState.value.achievementMilestones },
    )

    private val localAchievements: AchievementSource = LocalAchievementSource(
        achievementTracker, games = { achievementGames() }, autoEnabled = { syncPrefsState.value.autoAchievements },
    )
    private val remoteAchievements: AchievementSource = RemoteAchievementSource(
        connection = { settings.serverConnection.first() }, api = serverApi, cache = CacheStore(libraryDir, json),
    )

    fun achievementSource(linked: Boolean): AchievementSource = if (linked) remoteAchievements else localAchievements

    val repository = LibraryRepository(
        steam = steamApi,
        protonDb = protonDbApi,
        hltb = hltbApi,
        cache = CacheStore(libraryDir, json),
        artwork = artwork,
        settings = settings,
        scope = appScope,
        launcher = WorkManagerSyncLauncher(context.applicationContext),
        serverApi = serverApi,
        onEditWaiting = { PendingEditsWorker.schedule(context.applicationContext) },
        installId = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString(),
        nonSteamStoreProvider = { game ->
            nonSteamCatalog.storeInfoFor(game, SteamLanguage.forLocale(Locale.getDefault()))
        },
        artworkOverridesManager = artworkOverrides,
        imageBlobs = imageBlobs,
        onLibrarySynced = {
            if (settings.serverConnection.first() == null && syncPrefsState.value.autoAchievements) {
                achievementTracker.sync(achievementGames())
            }
        },
    )
    val steamGridDb = SteamGridDbApi(httpClient, json)
    val reviewTranslator = ReviewTranslator(httpClient, json)

    suspend fun searchSteamGridDbFor(appId: Int, type: SgdbAssetType): List<SgdbAsset> {
        val server = settings.serverConnection.first()
        if (server != null) return serverApi.searchSteamGridDb(server, appId, type)
        val key = settings.steamGridDbKeyNow()
        require(key.isNotBlank()) { "SteamGridDB API key is not configured on this device." }
        return steamGridDb.search(key, appId, type)
    }

    suspend fun translateReviewFor(workKey: String, review: Review, target: MediaLocale): ReviewTranslation {
        val server = settings.serverConnection.first()
        if (server != null) {
            val response = serverApi.translateReview(server, ReviewTranslateRequest(workKey, review.stableReviewId(), target.name.lowercase()))
            val status = runCatching { ReviewTranslateStatus.valueOf(response.status) }.getOrDefault(ReviewTranslateStatus.FAILED)
            return ReviewTranslation(status, response.text, response.fromCache, error = response.error)
        }
        return reviewTranslator.translate(
            review.stableReviewId(), review.text, review.source, target,
            sources.aiRuntimeConfig(), emptySet(), target,
        )
    }

    private val sources = Sources(
        httpClient,
        catalog = repository.catalog,
        storeCountry = ::deviceStoreCountry,
        storeLanguage = ::deviceStoreLanguage,
    )
    val media = MediaHub(repository, settings, sources, serverApi)

    /** Imports a history on this phone; a paired one leaves that to its server. */
    val importer = HistoryImporter(repository, sources, CacheStore(libraryDir, json), appScope)
    private val catalogKeeper = CatalogKeeper(repository, sources)

    /** Lengths, episodes and sagas of saved titles, when no server looks after them. */
    suspend fun refreshCatalog() {
        repository.awaitLoaded()
        if (settings.serverConnection.first() == null && settings.account.first() != null) while (catalogKeeper.refresh()) delay(5_000)
    }

    /** The unified library (games and saved titles) that Home and Library read. */
    val shelfSource = ShelfSource(repository, appScope)
    val shelfView = ShelfViewStore(context.applicationContext.shelfViewDataStore, json)
}
