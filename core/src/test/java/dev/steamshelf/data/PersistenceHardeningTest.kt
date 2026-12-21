package dev.steamshelf.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.media.Change
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.manual
import dev.steamshelf.model.Account
import dev.steamshelf.model.PlayStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PersistenceHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var settings: SettingsStore

    @Before
    fun setUp() {
        cacheDir = tmp.newFolder()
        server = MockWebServer()
        server.start()
        http = OkHttpClient()
        settings = SettingsStore(
            PreferenceDataStoreFactory.create(scope = dataStoreScope) { tmp.root.resolve("settings.preferences_pb") },
            testJson,
        )
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        server.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    @Test
    fun `CacheStore quarantines corrupt file, restores backup atomically, and preserves valid backup on next write`() = runTest {
        val store = CacheStore(cacheDir, testJson)
        val serializer = MapSerializer(String.serializer(), Int.serializer())
        store.write("test.json", serializer, mapOf("v" to 1))
        store.write("test.json", serializer, mapOf("v" to 2)) // rotates v1 into test.json.bak

        // Corrupt primary file.
        File(cacheDir, "test.json").writeText("{not valid json")

        val result = store.readResult("test.json", serializer, quarantine = true)
        assertTrue(result is CacheReadResult.Ok)
        val ok = result as CacheReadResult.Ok
        assertTrue(ok.recoveredFromBackup)
        assertEquals(mapOf("v" to 1), ok.value)
        assertTrue(cacheDir.listFiles().orEmpty().any { it.name.startsWith("test.json.corrupt-") })

        // Writing after recovery must rotate the restored v1 (NOT corrupt bytes) into .bak.
        store.write("test.json", serializer, mapOf("v" to 3))
        val bakDecoded = testJson.decodeFromString(serializer, File(cacheDir, "test.json.bak").readText())
        assertEquals(mapOf("v" to 1), bakDecoded)
        val primaryDecoded = testJson.decodeFromString(serializer, File(cacheDir, "test.json").readText())
        assertEquals(mapOf("v" to 3), primaryDecoded)

        // Missing primary + corrupt backup must report Corrupt (not Missing).
        File(cacheDir, "onlybak.json.bak").writeText("{broken backup")
        val corruptBak = store.readResult("onlybak.json", serializer, quarantine = true)
        assertTrue(corruptBak is CacheReadResult.Corrupt)
    }

    @Test
    fun `LibraryRepository quarantines corrupt user data, warns user, and refuses to overwrite`() = runTest {
        File(cacheDir, "media.json").writeText("{corrupted media payload")
        File(cacheDir, "statuses.json").writeText("{corrupted statuses payload")
        val repo = newRepository()
        repo.awaitLoaded()

        assertNotNull(repo.persistenceWarning.value)
        assertTrue(cacheDir.listFiles().orEmpty().any { it.name.startsWith("media.json.corrupt-") })
        assertTrue(cacheDir.listFiles().orEmpty().any { it.name.startsWith("statuses.json.corrupt-") })

        val book = manual(Kind.BOOK, "Dune", "1965", "")
        val mediaErr = runCatching {
            repo.changeShelf(Change(Operation.SAVE, book.key, Entry(book), revision = 0))
        }.exceptionOrNull()
        assertTrue(mediaErr is IllegalStateException)

        val statusErr = runCatching {
            repo.setPlayStatus(620, dev.steamshelf.model.PlayStatus.FINISHED)
        }.exceptionOrNull()
        assertTrue(statusErr is IllegalStateException)

        // Dismiss cannot clear the warning while quarantined user files remain read-only.
        repo.dismissPersistenceWarning()
        assertNotNull(repo.persistenceWarning.value)
    }

    @Test
    fun `edits made after clearAll are still persisted periodically`() = runBlocking {
        val realScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val repo = newRepository(realScope)
            repo.awaitLoaded()
            repo.clearAll()

            repo.setPlayStatus(620, dev.steamshelf.model.PlayStatus.FINISHED)
            // Wait up to 5s for the 3s periodic writer to persist statuses.json without calling flush().
            val statusesFile = File(cacheDir, "statuses.json")
            val deadline = System.currentTimeMillis() + 5_000L
            while ((!statusesFile.exists() || !statusesFile.readText().contains("620")) && System.currentTimeMillis() < deadline) {
                delay(50)
            }
            assertTrue(statusesFile.exists())
            assertTrue(statusesFile.readText().contains("FINISHED"))
        } finally {
            realScope.cancel()
        }
    }

    @Test
    fun `requestSyncHandle waits for queued forced pass and preserves force queued before worker start`() = runBlocking {
        val ownedCalls = AtomicInteger(0)
        val storeEntered = CountDownLatch(1)
        val releaseStore = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path == "/IPlayerService/GetOwnedGames/v1/" -> {
                        ownedCalls.incrementAndGet()
                        MockResponse(
                            code = 200,
                            body = """{"response":{"game_count":1,"games":[{"appid":620,"name":"Portal 2","playtime_forever":120}]}}""",
                        )
                    }
                    path == "/IStoreBrowseService/GetItems/v1/" -> {
                        if (ownedCalls.get() == 1) {
                            storeEntered.countDown()
                            releaseStore.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse(code = 200, body = """{"response":{"store_items":[{"appid":620,"name":"Portal 2"}]}}""")
                    }
                    path == "/IStoreService/GetTagList/v1/" ->
                        MockResponse(code = 200, body = """{"response":{"tags":[{"tagid":19,"name":"Action"}]}}""")
                    else -> MockResponse(code = 404)
                }
            }
        }
        settings.saveAccount(Account("76561198000000001", "A".repeat(32), "Tester", null, null))
        settings.setAutoProtonDb(false)
        settings.setAutoHltb(false)

        val realScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val repo = newRepository(realScope)
            repo.awaitLoaded()
            val first = repo.requestSyncHandle(force = false)
            assertEquals(SyncRequestResult.STARTED, first.result)
            // Wait until pass 1 has finished its library phase and is inside store enrichment.
            assertTrue(storeEntered.await(5, TimeUnit.SECONDS))
            assertTrue(repo.waitForLibraryPhase(first.libraryPhase, 1_000L))
            assertEquals(1, ownedCalls.get())

            // Queue a forced sync while pass 1 is already past its library phase.
            val queued = repo.requestSyncHandle(force = true)
            assertEquals(SyncRequestResult.QUEUED, queued.result)
            // Its libraryPhase deferred must NOT complete before pass 2 runs!
            assertTrue(!queued.libraryPhase.isCompleted)

            releaseStore.countDown()
            assertTrue(repo.waitForLibraryPhase(queued.libraryPhase, 5_000L))
            assertEquals(2, ownedCalls.get())
            assertEquals(1, repo.items.first().size)
        } finally {
            realScope.cancel()
        }
    }

    @Test
    fun `hard-linked rolling backup remains intact if primary file is corrupted in place`() = runBlocking {
        val store = CacheStore(cacheDir, testJson)
        val serializer = MapSerializer(Int.serializer(), PlayStatus.serializer())
        store.write("statuses.json", serializer, mapOf(10 to PlayStatus.PLAYING))
        store.write("statuses.json", serializer, mapOf(10 to PlayStatus.FINISHED))

        val primary = File(cacheDir, "statuses.json")
        val backup = File(cacheDir, "statuses.json.bak")
        assertTrue(primary.isFile && backup.isFile)

        // Corrupt primary in place; the rolling backup must hold the prior version untouched.
        primary.writeText("{broken-json")
        val result = store.readResult("statuses.json", serializer)
        assertTrue(result is CacheReadResult.Ok)
        val ok = result as CacheReadResult.Ok
        assertTrue(ok.recoveredFromBackup)
        assertEquals(mapOf(10 to PlayStatus.PLAYING), ok.value)
    }

    private fun TestScope.newRepository(): LibraryRepository = newRepository(backgroundScope)

    private fun newRepository(repoScope: CoroutineScope): LibraryRepository = LibraryRepository(
        steam = SteamApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        protonDb = ProtonDbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        hltb = HltbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        cache = CacheStore(cacheDir, testJson),
        settings = settings,
        scope = repoScope,
        clock = { 1_700_000_000_000L },
        launcher = null,
    )
}
