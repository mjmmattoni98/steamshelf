package dev.steamshelf.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.model.Account
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.StoreInfo
import dev.steamshelf.model.SyncPhase
import dev.steamshelf.model.SyncProblem
import dev.steamshelf.model.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The repository against fake Steam, ProtonDB and HowLongToBeat servers. Syncs are run with [runSync]
 * directly (a recording launcher stands in for WorkManager); file writes and delays use virtual time.
 */
class LibraryRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val backend = FakeBackend()
    private val http = OkHttpClient()
    private val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var settings: SettingsStore
    private lateinit var cacheDir: File
    private val launcher = RecordingLauncher()
    private val now = 1_800_000_000_000L
    private var language = "english"

    @Before
    fun setUp() {
        server.dispatcher = backend
        server.start()
        cacheDir = tmp.root.resolve("library-cache")
        settings = SettingsStore(
            PreferenceDataStoreFactory.create(scope = dataStoreScope) { tmp.root.resolve("settings.preferences_pb") },
            testJson,
        )
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        server.close()
    }

    // region expiry rules

    @Test
    fun `refetches only what is missing or expired`() = runTest {
        seedThreeGames()
        val repository = newRepository()

        repository.runSync(force = false)

        assertEquals(setOf(2, 3), backend.storeRequests.toSet())
        assertEquals(setOf(2, 3), backend.protonRequests.toSet())
        // 1 is fresh, 3 was picked by hand: only the expired "not on HLTB" entry is looked up again.
        assertEquals(listOf("Game Two"), backend.hltbSearches)
        assertEquals(SyncStatus(), repository.sync.value)
        val items = repository.items.first().associateBy { it.appId }
        assertEquals(now, items.getValue(2).store!!.fetchedAt)
        assertEquals(36_000L, items.getValue(2).hltb!!.mainSeconds)
    }

    @Test
    fun `platform games match Steam for store info and ProtonDB, and fall back to HLTB art when not on Steam`() = runTest {
        seedThreeGames()
        backend.storeCatalog = listOf(
            552520 to "Far Cry 5",
            2344520 to "Diablo IV",
        )
        val repository = newRepository()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "Far Cry 5\t150")
        repository.importLibrary(LibrarySource.BATTLE_NET, "Diablo IV")
        repository.importLibrary(LibrarySource.PLAYSTATION, "Astro Bot")
        repository.importLibrary(LibrarySource.EA, "Star Wars Exclusive")
        repository.runSync(force = false)

        // Never query Steam GetItems or ProtonDB using negative local IDs; matched imported games use their Steam AppID.
        assertEquals(setOf(2, 3), backend.storeRequests.toSet())
        assertTrue(backend.protonRequests.none { it < 0 })
        assertEquals(setOf(2, 3, 552520, 2344520), backend.protonRequests.toSet())
        assertTrue("Far Cry 5" in backend.storeSearches)
        assertTrue("Diablo IV" in backend.storeSearches)
        assertTrue("Astro Bot" in backend.storeSearches)

        val reloaded = newRepository()
        reloaded.awaitLoaded()
        val byName = reloaded.items.first().associateBy { it.name }

        val farCry = byName.getValue("Far Cry 5")
        assertTrue(farCry.appId < 0)
        assertEquals(552520, farCry.steamAppId)
        assertEquals(150, farCry.game.playtimeForever)
        assertEquals(true, farCry.store?.found)
        assertEquals(true, farCry.linuxNative)
        assertEquals(dev.steamshelf.model.ProtonTier.GOLD, farCry.protonTier)
        assertEquals(36_000L, farCry.hltb?.mainSeconds)
        assertTrue(farCry.headerUrls.first().contains("/552520/header.jpg"))
        assertTrue(farCry.capsuleUrls.first().contains("/552520/library_capsule.jpg"))

        val diablo = byName.getValue("Diablo IV")
        assertEquals(LibrarySource.BATTLE_NET, diablo.source)
        assertEquals(2344520, diablo.steamAppId)
        assertEquals(dev.steamshelf.model.ProtonTier.GOLD, diablo.protonTier)

        val astro = byName.getValue("Astro Bot")
        assertEquals(LibrarySource.PLAYSTATION, astro.source)
        assertEquals(null, astro.steamAppId)
        assertEquals(false, astro.store?.found)
        assertEquals(null, astro.proton)
        assertEquals(listOf("https://howlongtobeat.com/games/astro_bot.jpg"), astro.headerUrls)
        assertEquals(listOf("https://howlongtobeat.com/games/astro_bot.jpg"), astro.capsuleUrls)

        // Language change refreshes already-matched imported games via batched GetItems without re-searching Steam.
        backend.clearRequests()
        language = "german"
        reloaded.runSync(force = false)
        assertTrue(setOf(1, 2, 3, 552520, 2344520).all { it in backend.storeRequests })
        assertTrue(backend.storeSearches.isEmpty())
        assertEquals("german", reloaded.items.first().single { it.name == "Far Cry 5" }.store?.language)
    }

    @Test
    fun `pre-upgrade imported games trigger auto-sync and backfill missing HLTB cover art, including manual matches`() = runTest {
        seedThreeGames()
        cacheDir.resolve("tags.json").writeText("""{"19":"Action"}""")
        settings.setLastLibrarySync(now - 60_000)
        val repository = newRepository()
        repository.importLibrary(LibrarySource.NINTENDO_SWITCH, "Super Mario Odyssey\nMetroid Dread")
        val byName = repository.items.first().filter { it.source == LibrarySource.NINTENDO_SWITCH }.associateBy { it.name }
        val marioId = byName.getValue("Super Mario Odyssey").appId
        val metroidId = byName.getValue("Metroid Dread").appId
        val metroidHltbId = "Metroid Dread".hashCode() and 0xffff
        // Simulate pre-upgrade HLTB cache entries (imageUrl == null), one automatic and one manually confirmed/picked.
        write(
            "hltb.json",
            ListSerializer(HltbInfo.serializer()),
            listOf(
                HltbInfo(1, fetchedAt = now - 86_400_000L, hltbId = 100, name = "Game One", mainSeconds = 3600, similarity = 1.0),
                HltbInfo(marioId, fetchedAt = now - 86_400_000L, hltbId = 200, name = "Super Mario Odyssey", mainSeconds = 45_000, similarity = 1.0),
                HltbInfo(metroidId, fetchedAt = 1_000L, hltbId = metroidHltbId, name = "Metroid Dread", mainSeconds = 12_345, similarity = 1.0, manual = true),
            ),
        )
        val upgraded = newRepository()
        assertTrue(upgraded.shouldAutoSync())

        upgraded.runSync(force = false)

        val updated = upgraded.items.first().associateBy { it.name }
        val mario = updated.getValue("Super Mario Odyssey")
        assertEquals(false, mario.store?.found)
        assertEquals(listOf("https://howlongtobeat.com/games/super_mario_odyssey.jpg"), mario.headerUrls)

        val metroid = updated.getValue("Metroid Dread")
        assertEquals(false, metroid.store?.found)
        assertEquals(listOf("https://howlongtobeat.com/games/metroid_dread.jpg"), metroid.headerUrls)
        // Manual match metadata and times must be preserved when backfilling imageUrl.
        val metroidHltb = metroid.hltb!!
        assertTrue(metroidHltb.manual)
        assertEquals(metroidHltbId, metroidHltb.hltbId)
        assertEquals(12_345L, metroidHltb.mainSeconds)
        assertFalse(upgraded.shouldAutoSync())
    }

    @Test
    fun `non-English store search falls back to English for matching and fetches localized store metadata`() = runTest {
        seedThreeGames()
        language = "russian"
        backend.storeCatalog = listOf(292030 to "The Witcher 3: Wild Hunt")
        backend.localizedStoreNames = mapOf(("russian" to 292030) to "Ведьмак 3: Дикая Охота")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.GOG, "The Witcher 3: Wild Hunt")

        repository.runSync(force = false)

        val witcher = repository.items.first().single { it.source == LibrarySource.GOG }
        assertEquals(292030, witcher.steamAppId)
        assertEquals(true, witcher.store?.found)
        assertEquals("russian", witcher.store?.language)
        assertEquals(dev.steamshelf.model.ProtonTier.GOLD, witcher.protonTier)
        assertTrue(292030 in backend.storeRequests)
        assertTrue(292030 in backend.protonRequests)
    }

    @Test
    fun `ensureDetails enriches an imported game with Steam store, ProtonDB and HLTB on demand`() = runTest {
        seedThreeGames()
        backend.storeCatalog = listOf(447040 to "Watch_Dogs® 2")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "WATCH_DOGS 2")
        val importedId = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }.appId

        repository.ensureDetails(importedId)

        val item = repository.item(importedId)!!
        assertEquals(447040, item.steamAppId)
        assertEquals(dev.steamshelf.model.ProtonTier.GOLD, item.protonTier)
        assertEquals(36_000L, item.hltb?.mainSeconds)
        assertTrue(item.headerUrls.first().contains("/447040/header.jpg"))
    }

    @Test
    fun `a forced refresh refetches everything but keeps hand-picked matches`() = runTest {
        seedThreeGames()
        val repository = newRepository()

        repository.runSync(force = true)

        assertEquals(setOf(1, 2, 3), backend.storeRequests.toSet())
        assertEquals(setOf(1, 2, 3), backend.protonRequests.toSet())
        assertEquals(setOf("Game One", "Game Two"), backend.hltbSearches.toSet())
        assertEquals(MANUAL_MATCH, repository.items.first().first { it.appId == 3 }.hltb)
    }

    @Test
    fun `a forced refresh that is stopped and run again carries on where it stopped`() = runTest {
        backend.games = (1..30).map { it to "Game $it" }
        signIn()
        var time = now
        val repository = newRepository(clock = { time })
        repository.runSync(force = false)
        backend.clearRequests()

        // "Refresh everything" an hour later, stopped partway through the HLTB phase.
        time += 3_600_000
        val requestedAt = time
        time += 1_000
        val job = launch { repository.runSync(refreshBefore = requestedAt) }
        repository.sync.first { it.phase == SyncPhase.HLTB && it.done >= 5 }
        repository.cancelSync()
        job.join()
        assertEquals(30, backend.storeRequests.size)
        assertEquals(30, backend.protonRequests.size)
        backend.clearRequests()

        // The same request again, as when WorkManager reruns the worker after the process died.
        time += 1_000
        repository.runSync(refreshBefore = requestedAt)

        assertTrue(backend.storeRequests.isEmpty())
        assertTrue(backend.protonRequests.isEmpty())
        // Distinct, because the search that was under way when the sync stopped can still arrive after clearRequests().
        val searched = backend.hltbSearches.distinct().size
        assertTrue("searched $searched games again", searched <= 25)
        val stale = repository.items.first().filter { it.hltb!!.fetchedAt <= requestedAt }.map { it.name }
        assertEquals("not refreshed; searched ${backend.hltbSearches}", emptyList<String>(), stale)
    }

    @Test
    fun `clearing the cache keeps hand-picked matches and statuses, then syncs again`() = runTest {
        seedThreeGames()
        val repository = newRepository()
        repository.awaitLoaded()
        repository.setPlayStatus(1, PlayStatus.FINISHED)

        repository.clearEnrichment()

        val cleared = repository.items.first().associateBy { it.appId }
        assertTrue(cleared.values.all { it.store == null && it.proton == null })
        assertEquals(listOf(null, null, MANUAL_MATCH), listOf(1, 2, 3).map { cleared.getValue(it).hltb })
        assertEquals(PlayStatus.FINISHED, cleared.getValue(1).status)
        assertEquals(listOf(false), launcher.starts)
        assertTrue(repository.sync.value.running)

        repository.runSync(force = false)

        val synced = repository.items.first().associateBy { it.appId }
        assertEquals(MANUAL_MATCH, synced.getValue(3).hltb)
        assertTrue(synced.getValue(1).hltb!!.found && synced.getValue(2).hltb!!.found)
        assertEquals(PlayStatus.FINISHED, synced.getValue(1).status)
        assertFalse(repository.sync.value.running)
    }

    @Test
    fun `store data is fetched again when the device language changes`() = runTest {
        seedThreeGames()
        language = "german"
        val repository = newRepository()

        repository.runSync(force = false)

        // Game 1's store entry is fresh but English (written before the language field existed).
        assertEquals(setOf(1, 2, 3), backend.storeRequests.toSet())
        assertEquals(listOf("german"), backend.tagLanguages)
        assertTrue(repository.items.first().all { it.store!!.language == "german" })
        assertEquals("Aktion", repository.tagNames.value[19])
    }

    // endregion

    // region failures and cancelling

    @Test
    fun `a cancelled sync leaves a clean status and can be started again`() = runTest {
        backend.games = (1..30).map { it to "Game $it" }
        signIn()
        val repository = newRepository()

        val job = launch { repository.runSync(force = false) }
        repository.sync.first { it.phase == SyncPhase.HLTB }
        repository.cancelSync()
        job.join()

        assertEquals(SyncStatus(), repository.sync.value)
        assertTrue(backend.hltbSearches.size < 30)
        repository.sync()
        assertEquals(listOf(false), launcher.starts)
        assertTrue(repository.sync.value.running)
    }

    @Test
    fun `clearing the cache during a sync stops it and asks for a new one`() = runTest {
        backend.games = (1..30).map { it to "Game $it" }
        signIn()
        val repository = newRepository()

        val job = launch { repository.runSync(force = false) }
        repository.sync.first { it.phase == SyncPhase.HLTB }
        repository.clearEnrichment()

        assertTrue(backend.hltbSearches.size < 30)
        assertTrue(repository.items.first().all { it.store == null && it.proton == null && it.hltb == null })
        assertEquals(listOf(false), launcher.starts)
        // The request stays pending after the stopped sync has wound down completely.
        job.join()
        assertEquals(SyncStatus(running = true), repository.sync.value)
    }

    @Test
    fun `the HLTB phase gives up after 8 failures in a row and says so`() = runTest {
        backend.games = (1..20).map { it to "Game $it" }
        backend.hltbFails = true
        signIn()
        val repository = newRepository()

        repository.runSync(force = false)

        val status = repository.sync.value
        assertFalse(status.running)
        assertEquals(SyncProblem.HltbUnavailable, status.error)
        // Two lookups run at once, so one more may already be on its way when the eighth failure lands.
        assertTrue("searched ${backend.hltbSearches.size} times", backend.hltbSearches.size in 8..9)
    }

    @Test
    fun `when Steam is unreachable the cached library is used and the failure is reported`() = runTest {
        seedGames(listOf(OwnedGame(1, "Game One"), OwnedGame(2, "Game Two")))
        backend.steamDown = true
        signIn()
        val repository = newRepository()

        repository.runSync(force = false)

        val status = repository.sync.value
        assertTrue(status.error is SyncProblem.LibraryNotRefreshed)
        assertEquals(1L, status.errorId)
        assertEquals(listOf(1, 2), repository.items.first().map(GameItem::appId))
        // Ratings still refreshed for the cached games.
        assertEquals(setOf(1, 2), backend.protonRequests.toSet())
    }

    @Test
    fun `Steam Family games join the library, survive library syncs and can be removed`() = runTest {
        backend.games = listOf(1 to "Owned Game")
        backend.familyApps = listOf(1 to "Owned Game", 5 to "Family Game")
        signIn()
        val repository = newRepository()
        repository.runSync(force = false)

        val count = repository.importFamilyLibrary(testSignInToken("76561197960287930"))

        assertEquals(1, count)
        val afterImport = repository.items.first()
        assertEquals(listOf(5, 1), afterImport.map(GameItem::appId))
        assertEquals(listOf(true, false), afterImport.map(GameItem::familyShared))

        repository.runSync(force = false)
        assertEquals(listOf(5, 1), repository.items.first().map(GameItem::appId))
        // Family games get store details and ratings like owned ones.
        assertTrue(5 in backend.storeRequests)
        assertEquals(1, repository.familyGameCount.first())

        repository.removeFamilyLibrary()
        assertEquals(listOf(1), repository.items.first().map(GameItem::appId))
        repository.runSync(force = false)
        assertEquals(listOf(1), repository.items.first().map(GameItem::appId))
    }

    @Test
    fun `without a cached library a Steam failure fails the sync`() = runTest {
        backend.steamDown = true
        signIn()
        val repository = newRepository()

        repository.runSync(force = false)

        assertTrue(repository.sync.value.error is SyncProblem.Failed)
        assertTrue(backend.protonRequests.isEmpty())
    }

    // endregion

    // region settings changes

    @Test
    fun `turning a source on starts a sync`() = runTest {
        signIn()
        settings.setAutoHltb(false)
        val repository = newRepository()
        awaitPrefs(repository) { !it.autoHltb }

        settings.setAutoHltb(true)

        awaitReal { launcher.starts.isNotEmpty() }
        assertEquals(listOf(false), launcher.starts)
    }

    @Test
    fun `a source turned on during a sync is fetched in an extra pass`() = runTest {
        backend.games = listOf(1 to "Game One", 2 to "Game Two")
        signIn()
        settings.setAutoHltb(false)
        val repository = newRepository()
        val gate = CountDownLatch(1)
        backend.protonGate = gate

        val job = launch { repository.runSync(force = false) }
        repository.sync.first { it.phase == SyncPhase.PROTONDB }
        settings.setAutoHltb(true)
        awaitPrefs(repository) { it.autoHltb }
        gate.countDown()
        job.join()

        assertEquals(setOf("Game One", "Game Two"), backend.hltbSearches.toSet())
        assertTrue(launcher.starts.isEmpty())
        assertEquals(SyncStatus(), repository.sync.value)
    }

    @Test
    fun `a source turned off during its phase stops it`() = runTest {
        backend.games = (1..40).map { it to "Game $it" }
        signIn()
        val repository = newRepository()

        val job = launch { repository.runSync(force = false) }
        repository.sync.first { it.phase == SyncPhase.HLTB && it.done >= 2 }
        settings.setAutoHltb(false)
        job.join()

        assertTrue("searched ${backend.hltbSearches.size} times", backend.hltbSearches.size < 40)
        assertEquals(SyncStatus(), repository.sync.value)
    }

    // endregion

    // region auto-sync (checked each time the app comes to the foreground)

    @Test
    fun `auto-sync needs an account`() = runTest {
        assertFalse(newRepository().shouldAutoSync())
    }

    @Test
    fun `auto-sync runs when there is no library yet`() = runTest {
        signIn()
        settings.setLastLibrarySync(now)
        assertTrue(newRepository().shouldAutoSync())
    }

    @Test
    fun `auto-sync waits six hours after the last library sync`() = runTest {
        seedThreeGames()
        cacheDir.resolve("tags.json").writeText("""{"19":"Action"}""")
        settings.setLastLibrarySync(now - 60_000)
        assertFalse(newRepository().shouldAutoSync())

        settings.setLastLibrarySync(now - LibraryRepository.AUTO_SYNC_INTERVAL_MS - 1)
        assertTrue(newRepository().shouldAutoSync())
    }

    @Test
    fun `auto-sync runs when the device language changed`() = runTest {
        seedThreeGames()
        cacheDir.resolve("tags.json").writeText("""{"19":"Action"}""")
        settings.setLastLibrarySync(now - 60_000)
        language = "german"
        assertTrue(newRepository().shouldAutoSync())
    }

    // endregion

    // region saving

    @Test
    fun `a steady stream of updates doesn't starve saving`() = runTest {
        val repository = newRepository()
        repository.awaitLoaded()
        val file = cacheDir.resolve("statuses.json")

        // An update every 500 ms for 10 s, faster than the old 1.5 s debounce could ever settle.
        for (appId in 1..20) {
            repository.setPlayStatus(appId, PlayStatus.HIDDEN)
            advanceTimeBy(500)
        }

        assertTrue("saved ${readStatuses(file).size}", readStatuses(file).size >= 13)
        advanceTimeBy(LibraryRepository.PERSIST_INTERVAL_MS + 1)
        assertEquals((1..20).toSet(), readStatuses(file).keys)
    }

    @Test
    fun `flush writes pending changes immediately`() = runTest {
        val repository = newRepository()
        repository.awaitLoaded()
        repository.setPlayStatus(7, PlayStatus.DROPPED)
        assertFalse(cacheDir.resolve("statuses.json").exists())

        repository.flush()

        assertEquals(mapOf(7 to PlayStatus.DROPPED), readStatuses(cacheDir.resolve("statuses.json")))
    }

    @Test
    fun `nothing is written after sign-out`() = runTest {
        seedThreeGames()
        val repository = newRepository()
        repository.awaitLoaded()
        // Pending changes that the periodic writer hasn't saved yet.
        repository.setPlayStatus(1, PlayStatus.FINISHED)
        repository.setNoHltbMatch(2)

        repository.clearAll()
        advanceTimeBy(10 * LibraryRepository.PERSIST_INTERVAL_MS)
        repository.flush()

        assertTrue(cacheDir.listFiles().isNullOrEmpty())
        assertTrue(repository.items.first().isEmpty())
        assertTrue(repository.currentItems().isEmpty())
        assertEquals(null, repository.item(1))
    }

    @Test
    fun `item snapshots reuse unchanged GameItem instances across updates`() = runTest {
        seedThreeGames()
        val repository = newRepository()
        val before = repository.itemsById()
        assertTrue(before === repository.itemsById())
        assertTrue(before.getValue(1) === repository.item(1))

        repository.setPlayStatus(1, PlayStatus.FINISHED)

        val after = repository.itemsById()
        assertEquals(PlayStatus.FINISHED, after.getValue(1).status)
        assertFalse(before.getValue(1) === after.getValue(1))
        assertTrue(before.getValue(2) === after.getValue(2))
        assertTrue(before.getValue(3) === after.getValue(3))
    }

    @Test
    fun `files written by the previous version still load`() = runTest {
        // The JSON as the previous version wrote it: no language, no statuses file, no tag language.
        cacheDir.mkdirs()
        cacheDir.resolve("games.json").writeText("""[{"appId":10,"name":"Old","playtimeForever":60}]""")
        cacheDir.resolve("store.json").writeText("""[{"appId":10,"fetchedAt":$now,"found":true,"linux":true}]""")
        cacheDir.resolve("hltb.json").writeText(
            """[{"appId":10,"fetchedAt":$now,"hltbId":5,"name":"Old","mainSeconds":7200,"similarity":0.7,"manual":false}]""",
        )
        cacheDir.resolve("tags.json").writeText("""{"19":"Action"}""")
        val repository = newRepository()
        repository.awaitLoaded()

        val item = repository.items.first().single()
        assertEquals(null, item.store!!.language)
        assertTrue(item.hltbNeedsReview)
        assertEquals(null, item.status)
        assertEquals("Action", repository.tagNames.value[19])
    }

    @Test
    fun `imported games can have playtime set and cleared, and a reimport keeps it`() = runTest {
        signIn()
        val repository = newRepository()
        repository.importLibrary(LibrarySource.PLAYSTATION, "Shadow of the Colossus")
        val imported = repository.items.first().single { it.source == LibrarySource.PLAYSTATION }
        assertFalse(imported.game.playtimeKnown)

        repository.setImportedPlaytime(imported.appId, ManualPlaytime.parse("7", "30"))
        val saved = repository.items.first().single { it.appId == imported.appId }
        assertTrue(saved.game.playtimeKnown)
        assertEquals(450, saved.game.playtimeForever)
        assertEquals(7.5, saved.playtimeHours, 0.001)

        repository.importLibrary(LibrarySource.PLAYSTATION, "Shadow of the Colossus")
        val kept = repository.items.first().single { it.appId == imported.appId }
        assertEquals(450, kept.game.playtimeForever)
        assertTrue(kept.game.playtimeKnown)

        repository.setImportedPlaytime(imported.appId, null)
        val cleared = repository.items.first().single { it.appId == imported.appId }
        assertFalse(cleared.game.playtimeKnown)
        assertEquals(0, cleared.game.playtimeForever)

        repository.setPlayStatus(imported.appId, PlayStatus.PLAYING)
        assertEquals(PlayStatus.PLAYING, repository.items.first().single { it.appId == imported.appId }.status)
    }

    @Test
    fun `manual Steam match attaches artwork and ProtonDB and survives clearEnrichment and resync`() = runTest {
        signIn()
        settings.setAutoHltb(false)
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        repository.runSync(force = false)

        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }
        assertNull(imported.steamAppId)
        assertTrue(imported.headerUrls.isEmpty())

        val hits = repository.searchSteam("Avatar")
        assertEquals(listOf(2840770), hits.map { it.appId })

        backend.clearRequests()
        repository.setSteamMatch(imported.appId, hits.single())

        val matched = repository.items.first().single { it.appId == imported.appId }
        assertEquals(2840770, matched.steamAppId)
        assertTrue(matched.store?.manual == true)
        assertEquals(ProtonTier.GOLD, matched.protonTier)
        assertTrue(matched.headerUrls.any { it.contains("/2840770/header.jpg") })

        // clearEnrichment keeps the manual Steam binding and re-fetches store details via GetItems, not search.
        backend.clearRequests()
        repository.clearEnrichment()
        repository.runSync(force = false)

        val afterClear = repository.items.first().single { it.appId == imported.appId }
        assertEquals(2840770, afterClear.steamAppId)
        assertTrue(afterClear.store?.manual == true)
        assertTrue(2840770 in backend.storeRequests)
        assertTrue(backend.storeSearches.isEmpty())
    }

    @Test
    fun `marking imported game not on Steam clears ProtonDB and is not overwritten by sync`() = runTest {
        signIn()
        settings.setAutoHltb(false)
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "Avatar: Frontiers of Pandora")
        repository.runSync(force = false)

        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }
        assertEquals(2840770, imported.steamAppId)
        assertEquals(ProtonTier.GOLD, imported.protonTier)

        repository.setNoSteamMatch(imported.appId)
        val unmarked = repository.items.first().single { it.appId == imported.appId }
        assertNull(unmarked.steamAppId)
        assertNull(unmarked.proton)
        assertTrue(unmarked.store?.let { it.manual && !it.found } == true)

        // Forced sync does not re-search a game the user marked as not on Steam.
        backend.clearRequests()
        repository.runSync(force = true)
        assertTrue(backend.storeSearches.isEmpty())
        assertNull(repository.items.first().single { it.appId == imported.appId }.steamAppId)

        // Auto-match clears the manual override and matches Steam + ProtonDB again.
        repository.rematchSteam(imported.appId)
        val rematched = repository.items.first().single { it.appId == imported.appId }
        assertEquals(2840770, rematched.steamAppId)
        assertFalse(rematched.store?.manual == true)
        assertEquals(ProtonTier.GOLD, rematched.protonTier)
    }

    @Test
    fun `setting alternative title rematches Steam, ProtonDB and HLTB while preserving re-import identity`() = runTest {
        signIn()
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        repository.runSync(force = false)

        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }
        assertEquals("AFOP", imported.name)
        assertNull(imported.steamAppId)

        repository.setCustomTitle(imported.appId, "  Avatar: Frontiers of Pandora  ")

        val renamed = repository.items.first().single { it.appId == imported.appId }
        assertEquals("Avatar: Frontiers of Pandora", renamed.name)
        assertEquals("AFOP", renamed.originalName)
        assertEquals("Avatar: Frontiers of Pandora", renamed.customTitle)
        assertTrue(renamed.searchKey.contains("avatar frontiers of pandora"))
        assertTrue(renamed.searchKey.contains("afop"))
        assertEquals(2840770, renamed.steamAppId)
        assertEquals(ProtonTier.GOLD, renamed.protonTier)
        assertEquals("Avatar: Frontiers of Pandora", renamed.hltb?.name)
        assertTrue(renamed.headerUrls.any { it.contains("/2840770/header.jpg") })

        // Re-importing the original abbreviated title from Playnite preserves the negative ID and custom title.
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        val afterReimport = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }
        assertEquals(imported.appId, afterReimport.appId)
        assertEquals("Avatar: Frontiers of Pandora", afterReimport.name)

        // Survives flush + reload from disk.
        repository.flush()
        val reloaded = newRepository()
        reloaded.awaitLoaded()
        assertEquals("Avatar: Frontiers of Pandora", reloaded.items.first().single { it.appId == imported.appId }.name)

        // Resetting restores the original title and re-matches against it.
        repository.setCustomTitle(imported.appId, "   ")
        val reset = repository.items.first().single { it.appId == imported.appId }
        assertEquals("AFOP", reset.name)
        assertNull(reset.customTitle)
        assertNull(reset.steamAppId)
    }

    @Test
    fun `in-flight sync does not overwrite Steam or HLTB match from an alternative title edit`() = runTest {
        signIn()
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.awaitLoaded()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }

        // Pause the sync's Steam search for "AFOP" while the user saves the full alternative title.
        val searchEntered = CountDownLatch(1)
        val releaseSearch = CountDownLatch(1)
        backend.storeSearchGateTerm = "AFOP"
        backend.storeSearchEntered = searchEntered
        backend.storeSearchGate = releaseSearch

        val syncJob = launch { repository.runSync(force = false) }
        awaitReal { searchEntered.count == 0L }
        repository.setCustomTitle(imported.appId, "Avatar: Frontiers of Pandora")
        releaseSearch.countDown()
        syncJob.join()

        val afterSync = repository.items.first().single { it.appId == imported.appId }
        assertEquals("Avatar: Frontiers of Pandora", afterSync.name)
        assertEquals(2840770, afterSync.steamAppId)
        assertEquals(ProtonTier.GOLD, afterSync.protonTier)
        assertEquals("Avatar: Frontiers of Pandora", afterSync.hltb?.name)
    }

    @Test
    fun `parallel store batches fetch all games across multiple 50-game chunks`() = runTest {
        signIn()
        settings.setAutoProtonDb(false)
        settings.setAutoHltb(false)
        backend.games = (1..125).map { it to "Batch Game $it" }

        val repository = newRepository()
        repository.runSync(force = false)

        val items = repository.items.first()
        assertEquals(125, items.size)
        assertTrue(items.all { it.store?.found == true })
        assertEquals(125, backend.storeRequests.toSet().size)
    }

    @Test
    fun `proton and hltb sync deduplicate across cross-platform copies sharing Steam ID or title`() = runTest {
        signIn()
        backend.games = listOf(1145360 to "Hades")
        backend.storeCatalog = listOf(1145360 to "Hades")
        val repository = newRepository()
        repository.importLibrary(LibrarySource.GOG, "Hades")
        repository.importLibrary(LibrarySource.NINTENDO_SWITCH, "Super Mario Odyssey")
        repository.importLibrary(LibrarySource.PLAYSTATION, "Super Mario Odyssey")

        repository.runSync(force = false)

        val items = repository.items.first()
        val steamHades = items.single { it.appId == 1145360 }
        val gogHades = items.single { it.source == LibrarySource.GOG }
        assertEquals(ProtonTier.GOLD, steamHades.protonTier)
        assertEquals(ProtonTier.GOLD, gogHades.protonTier)
        // Only ONE ProtonDB request for 1145360 despite both Steam and GOG copies.
        assertEquals(1, backend.protonRequests.count { it == 1145360 })

        // Only ONE HLTB search for "Hades" and ONE for "Super Mario Odyssey" across all 4 entries.
        assertEquals(1, backend.hltbSearches.count { it.equals("hades", ignoreCase = true) })
        assertEquals(1, backend.hltbSearches.count { it.equals("super mario odyssey", ignoreCase = true) })
        assertTrue(items.all { it.hltb?.found == true })
    }

    @Test
    fun `in-flight ProtonDB sync does not restore old rating after Not on Steam`() = runTest {
        signIn()
        settings.setAutoHltb(false)
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.awaitLoaded()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "Avatar: Frontiers of Pandora")
        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }

        val protonEntered = CountDownLatch(1)
        val releaseProton = CountDownLatch(1)
        backend.protonGateAppId = 2840770
        backend.protonEntered = protonEntered
        backend.protonGate = releaseProton

        val syncJob = launch { repository.runSync(force = false) }
        awaitReal { protonEntered.count == 0L }
        repository.setNoSteamMatch(imported.appId)
        releaseProton.countDown()
        syncJob.join()

        val afterSync = repository.items.first().single { it.appId == imported.appId }
        assertNull(afterSync.steamAppId)
        assertNull(afterSync.proton)
    }

    @Test
    fun `failed rematch after title change does not delete a fresh match committed concurrently`() = runTest {
        signIn()
        settings.setAutoHltb(false)
        backend.games = listOf(1 to "Steam One")
        backend.storeCatalog = listOf(2840770 to "Avatar: Frontiers of Pandora")
        val repository = newRepository()
        repository.awaitLoaded()
        repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        val imported = repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT }

        // Pause and then fail only the first Steam search (from setCustomTitle), while a concurrent ensureDetails
        // commits a fresh match for the new title before the failed rematch completes.
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        backend.storeSearchGateTerm = "Avatar: Frontiers of Pandora"
        backend.storeSearchEntered = firstEntered
        backend.storeSearchGate = releaseFirst
        backend.storeSearchFailFirstGated = true

        val titleJob = launch { repository.setCustomTitle(imported.appId, "Avatar: Frontiers of Pandora") }
        awaitReal { firstEntered.count == 0L }
        repository.ensureDetails(imported.appId)
        assertEquals(2840770, repository.items.first().single { it.appId == imported.appId }.steamAppId)
        releaseFirst.countDown()
        titleJob.join()

        val finalItem = repository.items.first().single { it.appId == imported.appId }
        assertEquals("Avatar: Frontiers of Pandora", finalItem.name)
        assertEquals(2840770, finalItem.steamAppId)
        assertEquals(ProtonTier.GOLD, finalItem.protonTier)
    }

    // endregion

    private fun TestScope.newRepository(clock: () -> Long = { now }): LibraryRepository {
        val base = server.baseUrl
        return LibraryRepository(
            steam = SteamApi(http, testJson, base),
            protonDb = ProtonDbApi(http, testJson, base),
            hltb = HltbApi(http, testJson, baseUrl = base),
            cache = CacheStore(cacheDir, testJson, StandardTestDispatcher(testScheduler)),
            settings = settings,
            scope = backgroundScope,
            clock = clock,
            launcher = launcher,
            storeLanguage = { language },
        )
    }

    private suspend fun signIn() = settings.saveAccount(Account("76561197960287930", "KEY", "me", null, null))

    /** Waits, in real time, for something that happens on another thread. */
    private suspend fun awaitReal(condition: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (!condition()) delay(10) }
    }

    private suspend fun awaitPrefs(repository: LibraryRepository, condition: (SyncPrefs) -> Boolean) =
        awaitReal { repository.observedSyncPrefs.value?.let(condition) == true }

    /**
     * Game 1: everything fresh. Game 2: everything expired. Game 3: nothing cached except a match the user
     * picked by hand long ago.
     */
    private suspend fun seedThreeGames() {
        backend.games = listOf(1 to "Game One", 2 to "Game Two", 3 to "Game Three")
        signIn()
        seedGames(backend.games.map { (id, name) -> OwnedGame(id, name) })
        val day = 24 * 60 * 60 * 1000L
        write("store.json", ListSerializer(StoreInfo.serializer()), listOf(
            StoreInfo(1, fetchedAt = now - day),
            StoreInfo(2, fetchedAt = now - LibraryRepository.STORE_TTL_MS - day),
        ))
        write("protondb.json", ListSerializer(ProtonInfo.serializer()), listOf(
            ProtonInfo(1, fetchedAt = now - day),
            ProtonInfo(2, fetchedAt = now - LibraryRepository.PROTON_TTL_MS - day),
        ))
        write("hltb.json", ListSerializer(HltbInfo.serializer()), listOf(
            HltbInfo(1, fetchedAt = now - day, hltbId = 100, name = "Game One", mainSeconds = 3600, similarity = 1.0),
            HltbInfo(2, fetchedAt = now - LibraryRepository.HLTB_MISS_TTL_MS - day),
            MANUAL_MATCH,
        ))
    }

    private fun seedGames(games: List<OwnedGame>) = write("games.json", ListSerializer(OwnedGame.serializer()), games)

    private fun <T> write(name: String, serializer: kotlinx.serialization.KSerializer<T>, value: T) {
        cacheDir.mkdirs()
        cacheDir.resolve(name).writeText(testJson.encodeToString(serializer, value))
    }

    private fun readStatuses(file: File): Map<Int, PlayStatus> =
        if (!file.exists()) emptyMap()
        else testJson.decodeFromString(MapSerializer(Int.serializer(), PlayStatus.serializer()), file.readText())

    private class RecordingLauncher : SyncLauncher {
        val starts = CopyOnWriteArrayList<Boolean>()
        override fun start(force: Boolean) {
            starts += force
        }

        override fun stop() = Unit
    }

    /** Steam, ProtonDB and HLTB on one server; their paths don't overlap. */
    private class FakeBackend : Dispatcher() {
        @Volatile var games: List<Pair<Int, String>> = emptyList()
        @Volatile var familyApps: List<Pair<Int, String>> = emptyList()
        @Volatile var storeCatalog: List<Pair<Int, String>> = emptyList()
        @Volatile var localizedStoreNames: Map<Pair<String, Int>, String> = emptyMap()
        @Volatile var steamDown = false
        @Volatile var hltbFails = false
        @Volatile var storeSearchGateTerm: String? = null
        @Volatile var storeSearchEntered: CountDownLatch? = null
        @Volatile var storeSearchGate: CountDownLatch? = null
        @Volatile var storeSearchFailFirstGated = false
        private val storeSearchGatedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var protonGateAppId: Int? = null
        @Volatile var protonEntered: CountDownLatch? = null
        @Volatile var protonGate: CountDownLatch? = null
        val storeRequests = CopyOnWriteArrayList<Int>()
        val storeSearches = CopyOnWriteArrayList<String>()
        val protonRequests = CopyOnWriteArrayList<Int>()
        val hltbSearches = CopyOnWriteArrayList<String>()
        val tagLanguages = CopyOnWriteArrayList<String>()

        fun clearRequests() {
            storeRequests.clear()
            storeSearches.clear()
            protonRequests.clear()
            hltbSearches.clear()
        }

        private fun storeItemJson(id: Int, name: String): String =
            """{"item_type":0,"id":$id,"appid":$id,"name":"$name","type":0,"success":1,"tagids":[19],"platforms":{"steamos_linux":true,"steam_deck_compat_category":2},"assets":{"asset_url_format":"steam/apps/$id/${'$'}{FILENAME}","header":"header.jpg","library_capsule":"library_capsule.jpg"}}"""

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.url
            val path = url.encodedPath
            return when {
                path == "/IPlayerService/GetOwnedGames/v1/" ->
                    if (steamDown) MockResponse(code = 503)
                    else jsonResponse(
                        games.joinToString(",", """{"response":{"game_count":${games.size},"games":[""", "]}}") { (id, name) ->
                            """{"appid":$id,"name":"$name","playtime_forever":0}"""
                        },
                    )
                path == "/IFamilyGroupsService/GetFamilyGroupForUser/v1/" ->
                    jsonResponse("""{"response":{"family_groupid":"77"}}""")
                path == "/IFamilyGroupsService/GetSharedLibraryApps/v1/" -> jsonResponse(
                    familyApps.joinToString(",", """{"response":{"apps":[""", "]}}") { (id, name) ->
                        """{"appid":$id,"name":"$name","owner_steamids":["76561198000000001"],"exclude_reason":0}"""
                    },
                )
                path == "/IStoreBrowseService/GetItems/v1/" -> {
                    val input = testJson.parseToJsonElement(url.queryParameter("input_json")!!).jsonObject
                    val ids = input.getValue("ids").jsonArray.map { it.jsonObject.getValue("appid").jsonPrimitive.int }
                    storeRequests += ids
                    val names = (games + storeCatalog).toMap()
                    jsonResponse(
                        ids.joinToString(",", """{"response":{"store_items":[""", "]}}") { id ->
                            storeItemJson(id, names[id] ?: "App $id")
                        },
                    )
                }
                path == "/IStoreQueryService/SearchSuggestions/v1/" -> {
                    val input = testJson.parseToJsonElement(url.queryParameter("input_json")!!).jsonObject
                    val term = input.getValue("search_term").jsonPrimitive.content
                    val lang = input["context"]?.jsonObject?.get("language")?.jsonPrimitive?.content ?: "english"
                    storeSearches += term
                    if (storeSearchGateTerm == term && (!storeSearchFailFirstGated || storeSearchGatedOnce.compareAndSet(false, true))) {
                        storeSearchEntered?.countDown()
                        storeSearchGate?.await(5, TimeUnit.SECONDS)
                        if (storeSearchFailFirstGated) return MockResponse(code = 500)
                    }
                    val needle = dev.steamshelf.data.steam.SteamMatcher.normalize(term)
                    val hits = storeCatalog.filter { (_, name) ->
                        needle.isNotEmpty() && dev.steamshelf.data.steam.SteamMatcher.normalize(name).contains(needle)
                    }
                    jsonResponse(
                        hits.joinToString(",", """{"response":{"store_items":[""", "]}}") { (id, name) ->
                            storeItemJson(id, localizedStoreNames[lang to id] ?: name)
                        },
                    )
                }
                path == "/IStoreService/GetTagList/v1/" -> {
                    val language = url.queryParameter("language")!!
                    tagLanguages += language
                    val action = if (language == "german") "Aktion" else "Action"
                    jsonResponse("""{"response":{"tags":[{"tagid":19,"name":"$action"}]}}""")
                }
                path.startsWith("/api/v1/reports/summaries/") -> {
                    val requestedId = path.substringAfterLast('/').removeSuffix(".json").toInt()
                    protonRequests += requestedId
                    if (protonGateAppId == null || protonGateAppId == requestedId) {
                        protonEntered?.countDown()
                        protonGate?.await(5, TimeUnit.SECONDS)
                    }
                    jsonResponse("""{"tier":"gold","total":12,"confidence":"good"}""")
                }
                path == "/api/search/site/init" -> jsonResponse("""{"token":"t"}""")
                path == "/api/search/site" -> {
                    val body = testJson.parseToJsonElement(request.body!!.utf8()).jsonObject
                    val query = body.getValue("searchTerms").jsonArray.joinToString(" ") { it.jsonPrimitive.content }
                    hltbSearches += query
                    val slug = query.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                    if (hltbFails) MockResponse(code = 500)
                    else jsonResponse("""{"data":[{"game_id":${query.hashCode() and 0xffff},"game_name":"$query","game_image":"$slug.jpg","comp_main":36000}]}""")
                }
                else -> MockResponse(code = 404)
            }
        }
    }

    private companion object {
        val MANUAL_MATCH = HltbInfo(3, fetchedAt = 1_000L, hltbId = 333, name = "Picked by hand", mainSeconds = 7200, similarity = 1.0, manual = true)
    }
}
