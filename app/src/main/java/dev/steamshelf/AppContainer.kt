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
    )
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
