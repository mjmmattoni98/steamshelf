package dev.steamshelf.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.server.CustomTitleResponse
import dev.steamshelf.data.server.CustomTitleUpdate
import dev.steamshelf.data.server.GameDetailsResponse
import dev.steamshelf.data.server.HltbAction
import dev.steamshelf.data.server.HltbResponse
import dev.steamshelf.data.server.HltbUpdate
import dev.steamshelf.data.server.ImportedGameOverride
import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.PlayStatusUpdate
import dev.steamshelf.data.server.RatingUpdate
import dev.steamshelf.data.server.RemoteAccount
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.data.server.ServerUrl
import dev.steamshelf.data.server.SteamMatchAction
import dev.steamshelf.data.server.SteamMatchUpdate
import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.*
import dev.steamshelf.model.Account
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.StoreInfo
import dev.steamshelf.model.SyncProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

class ServerSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var settings: SettingsStore
    private lateinit var cacheDir: File
    private var now = 1_800_000_000_000L

    @Before
    fun setUp() {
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

    @Test
    fun `server URL normalization enforces HTTPS except for loopback`() {
        assertEquals("https://pi.tailnet.ts.net", ServerUrl.normalize("pi.tailnet.ts.net/"))
        assertEquals("https://pi.tailnet.ts.net:8443", ServerUrl.normalize("https://pi.tailnet.ts.net:8443/"))
        assertEquals("http://localhost:8080", ServerUrl.normalize("http://localhost:8080/"))
        assertEquals("http://127.0.0.1:8080", ServerUrl.normalize("http://127.0.0.1:8080"))
        assertNull(ServerUrl.normalize("http://pi.tailnet.ts.net"))
        assertNull(ServerUrl.normalize("https://user:pass@pi.tailnet.ts.net"))
        assertNull(ServerUrl.normalize("https://pi.tailnet.ts.net?foo=bar"))
        assertNull(ServerUrl.normalize("   "))
    }

    @Test
    fun `fresh server connect loads library, caches offline, and syncs mutations`() = runTest {
        val requests = CopyOnWriteArrayList<String>()
        var failNext = false
        val remoteSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiPlayer"),
            games = listOf(
                OwnedGame(appId = 10, name = "Hollow Knight", playtimeForever = 120),
                OwnedGame(appId = -1, name = "Alan Wake 2", playtimeForever = 0, source = LibrarySource.EPIC_GAMES, playtimeKnown = false),
            ),
            store = listOf(StoreInfo(appId = 10, fetchedAt = now, linux = true)),
            statuses = mapOf(10 to PlayStatus.FINISHED),
            tagNames = mapOf(1 to "Indie"),
            lastLibrarySync = now - 5_000,
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.target}"
                if (request.headers["Authorization"] != "Bearer secret-token") {
                    return MockResponse(code = 401)
                }
                if (failNext) return MockResponse(code = 503)
                return when {
                    request.method == "GET" && request.target == "/api/v1/library" ->
                        MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), remoteSnapshot))
                    request.method == "PUT" && request.target == "/api/v1/games/10/status" -> {
                        val update = testJson.decodeFromString(PlayStatusUpdate.serializer(), request.body!!.utf8())
                        assertEquals(PlayStatus.DROPPED, update.status)
                        MockResponse(code = 204)
                    }
                    request.method == "PUT" && request.target == "/api/v1/games/10/hltb" -> {
                        val update = testJson.decodeFromString(HltbUpdate.serializer(), request.body!!.utf8())
                        assertEquals(HltbAction.NONE, update.action)
                        val info = HltbInfo(appId = 10, fetchedAt = now, manual = true)
                        MockResponse(code = 200, body = testJson.encodeToString(HltbResponse.serializer(), HltbResponse(info)))
                    }
                    request.method == "GET" && request.target.startsWith("/api/v1/hltb/search") ->
                        MockResponse(code = 200, body = testJson.encodeToString(ListSerializer(HltbGame.serializer()), listOf(HltbGame(id = 42, name = "Hollow Knight"))))
                    request.method == "POST" && request.target == "/api/v1/games/-1/ensure-details" -> {
                        val info = HltbInfo(appId = -1, fetchedAt = now, hltbId = 99, name = "Alan Wake 2", mainSeconds = 60_000)
                        MockResponse(code = 200, body = testJson.encodeToString(GameDetailsResponse.serializer(), GameDetailsResponse(hltb = info)))
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }

        val repo = newRepository()
        val baseUrl = server.url("").toString().trimEnd('/')
        repo.connectToServer(baseUrl, "secret-token")

        assertEquals(baseUrl, settings.serverConnection.first()?.url)
        assertEquals("PiPlayer", settings.account.first()?.personaName)
        assertEquals("", settings.account.first()?.apiKey)
        assertEquals(2, repo.items.first().size)
        assertEquals(PlayStatus.FINISHED, repo.items.first().single { it.appId == 10 }.status)

        repo.setPlayStatus(10, PlayStatus.DROPPED)
        assertEquals(PlayStatus.DROPPED, repo.items.first().single { it.appId == 10 }.status)

        repo.setNoHltbMatch(10)
        assertTrue(repo.items.first().single { it.appId == 10 }.hltb?.manual == true)

        assertEquals(listOf(42), repo.searchHltb("Hollow").map { it.id })

        repo.ensureDetails(-1)
        assertEquals(99, repo.items.first().single { it.appId == -1 }.hltb?.hltbId)

        // When offline, refresh keeps cached library and reports LibraryNotRefreshed,
        // and a status change waits for the server.
        failNext = true
        repo.runSync(force = false)
        assertTrue(repo.sync.value.error is SyncProblem.LibraryNotRefreshed)
        assertEquals(2, repo.items.first().size)

        repo.setPlayStatus(10, PlayStatus.HIDDEN)
        assertEquals(PlayStatus.HIDDEN, repo.items.first().single { it.appId == 10 }.status)
        assertEquals(PlayStatus.HIDDEN, repo.pendingEdits.value.single().status?.value)

        // Disconnecting without a local API key signs out cleanly.
        repo.disconnectFromServer()
        assertNull(settings.serverConnection.first())
        assertNull(settings.account.first())
        assertTrue(repo.items.first().isEmpty())
    }

    @Test
    fun `connecting from standalone mode merges local statuses and manual HLTB matches`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "LocalUser", null, null))
        val repo = newRepository()
        repo.awaitLoaded()
        repo.setPlayStatus(10, PlayStatus.FINISHED)
        repo.setNoHltbMatch(10)
        repo.importLibrary(LibrarySource.GOG, "The Witcher")
        val localGogId = repo.items.first().single { it.source == LibrarySource.GOG }.appId
        repo.setPlayStatus(localGogId, PlayStatus.DROPPED)

        var receivedOverrides: UserOverridesImport? = null
        val initialSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiUser"),
            games = listOf(
                OwnedGame(appId = 10, name = "Hollow Knight"),
                OwnedGame(appId = -5, name = "The Witcher", source = LibrarySource.GOG, playtimeKnown = false),
            ),
        )
        val mergedSnapshot = initialSnapshot.copy(
            statuses = mapOf(10 to PlayStatus.FINISHED, -5 to PlayStatus.DROPPED),
            hltb = listOf(HltbInfo(appId = 10, fetchedAt = now, manual = true)),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" ->
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), initialSnapshot))
                request.method == "POST" && request.target == "/api/v1/overrides/merge" -> {
                    receivedOverrides = testJson.decodeFromString(UserOverridesImport.serializer(), request.body!!.utf8())
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), mergedSnapshot))
                }
                else -> MockResponse(code = 404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        repo.connectToServer(baseUrl, "tok")

        val overrides = receivedOverrides
        assertNotNull(overrides)
        assertEquals(mapOf(10 to PlayStatus.FINISHED), overrides!!.statuses)
        assertEquals(listOf(10), overrides.manualHltb.map { it.appId })
        assertEquals(1, overrides.imported.size)
        assertEquals("The Witcher", overrides.imported.single().name)
        assertEquals(PlayStatus.DROPPED, overrides.imported.single().status)

        // Connected library shows the server's authoritative IDs (no duplicate local imported games).
        assertEquals(setOf(10, -5), repo.items.first().map { it.appId }.toSet())
        assertEquals(PlayStatus.DROPPED, repo.items.first().single { it.appId == -5 }.status)

        // Disconnecting with a local API key returns to standalone mode instead of signing out.
        repo.disconnectFromServer()
        assertNull(settings.serverConnection.first())
        assertNotNull(settings.account.first())
        assertFalse(repo.items.first().any { it.appId == -5 })
    }

    @Test
    fun `connecting keeps local overrides if server rejects merge before initial sync`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "LocalUser", null, null))
        val repo = newRepository()
        repo.awaitLoaded()
        repo.setPlayStatus(10, PlayStatus.FINISHED)

        val emptyInitial = LibrarySnapshot(account = RemoteAccount(steamId = "76561198000000001", personaName = "PiUser"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" ->
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), emptyInitial))
                request.method == "POST" && request.target == "/api/v1/overrides/merge" ->
                    MockResponse(code = 503)
                else -> MockResponse(code = 404)
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        var failed = false
        try {
            repo.connectToServer(baseUrl, "tok")
        } catch (e: ServerApiException) {
            failed = e.reason == ServerApiException.Reason.HTTP_ERROR && e.detail == "503"
        }
        assertTrue(failed)
        assertNull(settings.serverConnection.first())
        assertEquals(mapOf(10 to PlayStatus.FINISHED), repo.exportUserOverrides().statuses)
    }

    @Test
    fun `connecting to a server for a different Steam account is refused without altering local account`() = runTest {
        val local = Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "AccountA", null, null)
        settings.saveAccount(local)
        val repo = newRepository()
        repo.awaitLoaded()

        val otherAccountSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000999", personaName = "AccountB"),
            games = listOf(OwnedGame(appId = 10, name = "Hollow Knight")),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), otherAccountSnapshot))
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        var mismatch = false
        try {
            repo.connectToServer(baseUrl, "tok")
        } catch (e: ServerApiException) {
            mismatch = e.reason == ServerApiException.Reason.ACCOUNT_MISMATCH
        }
        assertTrue(mismatch)
        assertNull(settings.serverConnection.first())
        assertEquals(local, settings.account.first())
    }

    @Test
    fun `concurrent library pull does not overwrite a newer remote status edit`() = runTest {
        val pullStarted = CountDownLatch(1)
        val allowPullToFinish = CountDownLatch(1)
        var serverStatus: PlayStatus? = null
        var pullCount = 0

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" -> {
                    val currentPull = ++pullCount
                    val snapshot = LibrarySnapshot(
                        account = RemoteAccount(steamId = "76561198000000001", personaName = "PiPlayer"),
                        games = listOf(OwnedGame(appId = 10, name = "Hollow Knight")),
                        statuses = serverStatus?.let { mapOf(10 to it) } ?: emptyMap(),
                    )
                    if (currentPull == 2) {
                        pullStarted.countDown()
                        allowPullToFinish.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), snapshot))
                }
                request.method == "PUT" && request.target == "/api/v1/games/10/status" -> {
                    val update = testJson.decodeFromString(PlayStatusUpdate.serializer(), request.body!!.utf8())
                    serverStatus = update.status
                    MockResponse(code = 204)
                }
                else -> MockResponse(code = 404)
            }
        }

        val repo = newRepository()
        val baseUrl = server.url("").toString().trimEnd('/')
        repo.connectToServer(baseUrl, "tok")

        val pullJob = launch(Dispatchers.IO) { repo.runSync(force = false) }
        assertTrue(pullStarted.await(5, TimeUnit.SECONDS))
        val editJob = launch(Dispatchers.IO) { repo.setPlayStatus(10, PlayStatus.FINISHED) }
        // Even after a brief delay, the edit must wait for the in-flight pull rather than completing first and getting clobbered.
        Thread.sleep(50)
        allowPullToFinish.countDown()
        pullJob.join()
        editJob.join()

        assertEquals(PlayStatus.FINISHED, serverStatus)
        assertEquals(PlayStatus.FINISHED, repo.items.first().single { it.appId == 10 }.status)
    }

    @Test
    fun `mergeUserOverrides refuses merge when lastLibrarySync is set but owned games cache is empty`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "PiUser", null, null))
        settings.setLastLibrarySync(now)
        val repo = newRepository()
        assertFalse(repo.mergeUserOverrides(UserOverridesImport(statuses = mapOf(10 to PlayStatus.FINISHED))))
    }

    @Test
    fun `reconnecting with a new token while a status edit is in flight does not overwrite the edit`() = runTest {
        val reconnectFetchStarted = CountDownLatch(1)
        val allowReconnectFetchToFinish = CountDownLatch(1)
        var serverStatus: PlayStatus? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" -> {
                    val snapshot = LibrarySnapshot(
                        account = RemoteAccount(steamId = "76561198000000001", personaName = "PiPlayer"),
                        games = listOf(OwnedGame(appId = 10, name = "Hollow Knight")),
                        statuses = serverStatus?.let { mapOf(10 to it) } ?: emptyMap(),
                    )
                    if (request.headers["Authorization"] == "Bearer tok-2") {
                        reconnectFetchStarted.countDown()
                        allowReconnectFetchToFinish.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), snapshot))
                }
                request.method == "PUT" && request.target == "/api/v1/games/10/status" -> {
                    val update = testJson.decodeFromString(PlayStatusUpdate.serializer(), request.body!!.utf8())
                    serverStatus = update.status
                    MockResponse(code = 204)
                }
                else -> MockResponse(code = 404)
            }
        }

        val repo = newRepository()
        val baseUrl = server.url("").toString().trimEnd('/')
        repo.connectToServer(baseUrl, "tok-1")

        val reconnectJob = launch(Dispatchers.IO) { repo.connectToServer(baseUrl, "tok-2") }
        assertTrue(reconnectFetchStarted.await(5, TimeUnit.SECONDS))
        val editJob = launch(Dispatchers.IO) { repo.setPlayStatus(10, PlayStatus.FINISHED) }
        Thread.sleep(50)
        allowReconnectFetchToFinish.countDown()
        reconnectJob.join()
        editJob.join()

        assertEquals("tok-2", settings.serverConnection.first()?.token)
        assertEquals(PlayStatus.FINISHED, serverStatus)
        assertEquals(PlayStatus.FINISHED, repo.items.first().single { it.appId == 10 }.status)
    }

    @Test
    fun `connected client searches Steam, updates Steam match and sets alternative title through server API`() = runTest {
        val importedId = -101
        val matchStore = StoreInfo(
            appId = 2840770,
            fetchedAt = now,
            found = true,
            headerImage = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/2840770/header.jpg",
        )
        val match = SteamStoreMatch(2840770, "Avatar: Frontiers of Pandora", matchStore)
        val snapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiPlayer"),
            games = listOf(
                OwnedGame(appId = 10, name = "Hollow Knight"),
                OwnedGame(appId = importedId, name = "AFOP", source = LibrarySource.UBISOFT_CONNECT, playtimeKnown = false),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" ->
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), snapshot))
                request.method == "GET" && request.target.startsWith("/api/v1/steam/search") ->
                    MockResponse(code = 200, body = testJson.encodeToString(ListSerializer(SteamStoreMatch.serializer()), listOf(match)))
                request.method == "PUT" && request.target == "/api/v1/games/$importedId/steam" -> {
                    val body = testJson.decodeFromString(SteamMatchUpdate.serializer(), request.body!!.utf8())
                    val response = when (body.action) {
                        SteamMatchAction.PICK -> GameDetailsResponse(
                            store = matchStore.copy(appId = importedId, steamAppId = 2840770, manual = true),
                            proton = ProtonInfo(appId = importedId, fetchedAt = now, tier = ProtonTier.GOLD, total = 50),
                        )
                        SteamMatchAction.NONE -> GameDetailsResponse(
                            store = StoreInfo(appId = importedId, fetchedAt = now, found = false, manual = true),
                            proton = null,
                        )
                        SteamMatchAction.AUTO -> GameDetailsResponse(
                            store = StoreInfo(appId = importedId, fetchedAt = now, found = false),
                            proton = null,
                        )
                    }
                    MockResponse(code = 200, body = testJson.encodeToString(GameDetailsResponse.serializer(), response))
                }
                request.method == "PUT" && request.target == "/api/v1/games/$importedId/title" -> {
                    val body = testJson.decodeFromString(CustomTitleUpdate.serializer(), request.body!!.utf8())
                    val response = CustomTitleResponse(
                        customTitle = body.title,
                        store = if (body.title != null) matchStore.copy(appId = importedId, steamAppId = 2840770) else StoreInfo(importedId, now, found = false),
                        proton = if (body.title != null) ProtonInfo(importedId, now, tier = ProtonTier.GOLD, total = 50) else null,
                        hltb = if (body.title != null) HltbInfo(importedId, now, hltbId = 99, name = body.title, mainSeconds = 79_200) else HltbInfo(importedId, now),
                    )
                    MockResponse(code = 200, body = testJson.encodeToString(CustomTitleResponse.serializer(), response))
                }
                else -> MockResponse(code = 404)
            }
        }

        val repo = newRepository()
        repo.connectToServer(server.url("").toString().trimEnd('/'), "tok")

        val results = repo.searchSteam("Avatar")
        assertEquals(listOf(2840770), results.map { it.appId })

        repo.setSteamMatch(importedId, results.single())
        var item = repo.items.first().single { it.appId == importedId }
        assertEquals(2840770, item.steamAppId)
        assertTrue(item.store?.manual == true)
        assertEquals(ProtonTier.GOLD, item.protonTier)

        repo.setNoSteamMatch(importedId)
        item = repo.items.first().single { it.appId == importedId }
        assertNull(item.steamAppId)
        assertNull(item.proton)

        repo.setCustomTitle(importedId, "Avatar: Frontiers of Pandora")
        item = repo.items.first().single { it.appId == importedId }
        assertEquals("Avatar: Frontiers of Pandora", item.name)
        assertEquals("AFOP", item.originalName)
        assertEquals(2840770, item.steamAppId)
        assertEquals(ProtonTier.GOLD, item.protonTier)
        assertEquals("Avatar: Frontiers of Pandora", item.hltb?.name)
    }

    @Test
    fun `mergeUserOverrides preserves existing server custom titles and manual Steam matches while adding missing ones`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "PiUser", null, null))
        settings.setLastLibrarySync(now)
        // The import looks its games up; a server without answers would keep each request waiting for its timeout.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse(code = 404)
        }
        cacheDir.mkdirs()
        cacheDir.resolve("games.json").writeText(
            testJson.encodeToString(ListSerializer(OwnedGame.serializer()), listOf(OwnedGame(10, "Hollow Knight"))),
        )
        val repo = newRepository()
        repo.awaitLoaded()
        repo.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP\nAC3")
        val byName = repo.items.first().associateBy { it.originalName }
        val afop = byName.getValue("AFOP")
        val ac3 = byName.getValue("AC3")

        // Server already has a custom title for AC3; incoming mobile override has both AFOP and AC3.
        repo.setCustomTitle(ac3.appId, "Assassin's Creed III (Server)")
        val merged = repo.mergeUserOverrides(
            UserOverridesImport(
                imported = listOf(
                    ImportedGameOverride(
                        source = LibrarySource.UBISOFT_CONNECT,
                        name = "AFOP",
                        customTitle = "Avatar: Frontiers of Pandora",
                        store = StoreInfo(appId = -999, fetchedAt = now, found = true, steamAppId = 2840770, manual = true),
                    ),
                    ImportedGameOverride(
                        source = LibrarySource.UBISOFT_CONNECT,
                        name = "AC3",
                        customTitle = "Assassin's Creed III (Mobile)",
                    ),
                ),
            ),
        )
        assertTrue(merged)
        val updatedAfop = repo.items.first().single { it.appId == afop.appId }
        val updatedAc3 = repo.items.first().single { it.appId == ac3.appId }
        assertEquals("Avatar: Frontiers of Pandora", updatedAfop.name)
        assertEquals(2840770, updatedAfop.steamAppId)
        assertTrue(updatedAfop.store?.manual == true)
        assertEquals("Assassin's Creed III (Server)", updatedAc3.name)
    }

    @Test
    fun `mergeUserOverrides rematches existing automatic Steam and HLTB entries for newly accepted alternative titles`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "PiUser", null, null))
        settings.setLastLibrarySync(now)
        cacheDir.mkdirs()
        cacheDir.resolve("games.json").writeText(
            testJson.encodeToString(ListSerializer(OwnedGame.serializer()), listOf(OwnedGame(10, "Hollow Knight"))),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/IStoreQueryService/SearchSuggestions/v1/" -> MockResponse(
                    code = 200,
                    body = """{"response":{"store_items":[{"item_type":0,"id":2840770,"appid":2840770,"name":"Avatar: Frontiers of Pandora","type":0,"success":1,"assets":{"asset_url_format":"steam/apps/2840770/${'$'}{FILENAME}","header":"header.jpg"}}]}}""",
                )
                "/api/v1/reports/summaries/2840770.json" -> MockResponse(
                    code = 200,
                    body = """{"tier":"gold","total":12,"confidence":"good"}""",
                )
                "/api/search/site/init" -> MockResponse(code = 200, body = """{"token":"t"}""")
                "/api/search/site" -> MockResponse(
                    code = 200,
                    body = """{"data":[{"game_id":555,"game_name":"Avatar: Frontiers of Pandora","game_image":"avatar.jpg","comp_main":79200}]}""",
                )
                else -> MockResponse(code = 404)
            }
        }
        val seedRepo = newRepository()
        seedRepo.awaitLoaded()
        seedRepo.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
        val afopId = seedRepo.items.first().single { it.originalName == "AFOP" }.appId
        // Pre-populate stale automatic Steam + HLTB entries on the server before migration.
        cacheDir.resolve("store.json").writeText(
            testJson.encodeToString(
                ListSerializer(StoreInfo.serializer()),
                listOf(StoreInfo(appId = afopId, fetchedAt = now, found = true, steamAppId = 999, manual = false)),
            ),
        )
        cacheDir.resolve("hltb.json").writeText(
            testJson.encodeToString(
                ListSerializer(HltbInfo.serializer()),
                listOf(HltbInfo(appId = afopId, fetchedAt = now, hltbId = 111, name = "Wrong Game", mainSeconds = 3600, manual = false)),
            ),
        )
        val repo = newRepository()
        repo.awaitLoaded()
        assertEquals(999, repo.items.first().single { it.appId == afopId }.steamAppId)

        assertTrue(
            repo.mergeUserOverrides(
                UserOverridesImport(
                    imported = listOf(
                        ImportedGameOverride(
                            source = LibrarySource.UBISOFT_CONNECT,
                            name = "AFOP",
                            customTitle = "Avatar: Frontiers of Pandora",
                        ),
                    ),
                ),
            ),
        )

        val migrated = repo.items.first().single { it.appId == afopId }
        assertEquals("Avatar: Frontiers of Pandora", migrated.name)
        assertEquals(2840770, migrated.steamAppId)
        assertEquals(ProtonTier.GOLD, migrated.protonTier)
        assertEquals("Avatar: Frontiers of Pandora", migrated.hltb?.name)
    }

    @Test
    fun `ratings sync with server and merge without overwriting existing server ratings`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "LocalUser", null, null))
        val repo = newRepository()
        repo.awaitLoaded()
        repo.setRating(10, 9.5)
        repo.importLibrary(LibrarySource.GOG, "The Witcher")
        val localGogId = repo.items.first().single { it.source == LibrarySource.GOG }.appId
        repo.setRating(localGogId, 8.0)

        var receivedOverrides: UserOverridesImport? = null
        var lastPutRating: Double? = null
        val initialSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiUser"),
            games = listOf(
                OwnedGame(appId = 10, name = "Hollow Knight"),
                OwnedGame(appId = -5, name = "The Witcher", source = LibrarySource.GOG, playtimeKnown = false),
            ),
            ratings = mapOf(10 to 9.0),
        )
        val mergedSnapshot = initialSnapshot.copy(ratings = mapOf(10 to 9.0, -5 to 8.0))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" ->
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), initialSnapshot))
                request.method == "POST" && request.target == "/api/v1/overrides/merge" -> {
                    receivedOverrides = testJson.decodeFromString(UserOverridesImport.serializer(), request.body!!.utf8())
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), mergedSnapshot))
                }
                request.method == "PUT" && request.target == "/api/v1/games/10/rating" -> {
                    lastPutRating = testJson.decodeFromString(RatingUpdate.serializer(), request.body!!.utf8()).rating
                    MockResponse(code = 204)
                }
                else -> MockResponse(code = 404)
            }
        }

        repo.connectToServer(server.url("").toString().trimEnd('/'), "tok")
        assertEquals(mapOf(10 to 9.5), receivedOverrides?.ratings)
        assertEquals(8.0, receivedOverrides?.imported?.single()?.rating)
        assertEquals(9.0, repo.items.first().single { it.appId == 10 }.rating)
        assertEquals(8.0, repo.items.first().single { it.appId == -5 }.rating)

        repo.setRating(10, 9.5)
        assertEquals(9.5, lastPutRating)
        assertEquals(9.5, repo.items.first().single { it.appId == 10 }.rating)

        repo.setRating(10, null)
        assertNull(lastPutRating)
        assertNull(repo.items.first().single { it.appId == 10 }.rating)
    }

    @Test
    fun `a reading list can migrate without a Steam library but owned game references must wait`() = runTest {
        settings.saveAccount(Account("76561198000000001", "local-key", "LocalUser", null, null))
        val repo = newRepository()
        val book = manual(Kind.BOOK, "Dune", "1965", "")
        val reading = CollectionList("local-id", "Lecturas", listOf(book.key))
        val local = Shelf(mapOf(book.key to Entry(book, progress = 42)), lists = listOf(reading))
        val mixed = local.copy(lists = listOf(reading.copy(keys = reading.keys + "owned-620")))
        assertFalse(repo.mergeUserOverrides(UserOverridesImport(shelf = mixed)))
        assertTrue(repo.mergeUserOverrides(UserOverridesImport(shelf = local)))
        assertEquals(42, repo.shelf.value.entries.getValue(book.key).progress)
        assertEquals(listOf(book.key), repo.shelf.value.lists.single().keys)
    }

    @Test
    fun `media persists across restart and an old server cannot discard local progress`() = runTest {
        val account = Account("76561198000000001", "local-key", "LocalUser", null, null)
        settings.saveAccount(account)
        val book = manual(Kind.BOOK, "Dune", "1965", "Ciencia ficción")
        val entry = Entry(book, Stage.ACTIVE, progress = 31, percent = true, notes = "privado")
        newRepository().changeShelf(Change(Operation.SAVE, book.key, entry, revision = 0))

        val repo = newRepository()
        repo.awaitLoaded()
        assertEquals(entry.copy(changed = now, started = now), repo.shelf.value.entries.getValue(book.key))
        val legacy = LibrarySnapshot(RemoteAccount(account.steamId))
        server.enqueue(MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), legacy)))
        val failure = runCatching { repo.connectToServer(server.url("").toString(), "token") }.exceptionOrNull()
        assertTrue(failure is ServerApiException)
        assertNull(settings.serverConnection.first())
        assertEquals(1L, repo.shelf.value.revision)
        assertEquals("privado", repo.shelf.value.entries.getValue(book.key).notes)

        repo.clearAll()
        assertEquals(Shelf(), repo.shelf.value)
        assertFalse(cacheDir.resolve("media.json").exists())
    }

    @Test
    fun `export and merge migrate standalone imported platform libraries`() = runTest {
        val account = Account("76561198000000001", "local-key", "LocalUser", null, null)
        settings.saveAccount(account)
        val phoneRepo = newRepository()
        phoneRepo.importLibrary(LibrarySource.GOG, "Hollow Knight\t120\nCeleste\t30")
        val exported = phoneRepo.exportUserOverrides()
        assertEquals(2, exported.importedGames.size)

        // Fresh server with one existing GOG game merges the phone's standalone imported games without losing existing ones.
        val serverSettings = SettingsStore(
            PreferenceDataStoreFactory.create(scope = dataStoreScope) { tmp.root.resolve("server-settings.preferences_pb") },
            testJson,
        )
        serverSettings.saveAccount(account)
        val serverRepo = LibraryRepository(
            steam = SteamApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
            protonDb = ProtonDbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
            hltb = HltbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
            cache = CacheStore(tmp.newFolder(), testJson),
            settings = serverSettings,
            scope = backgroundScope,
            clock = { now },
            launcher = object : SyncLauncher {
                override fun start(force: Boolean) {}
                override fun stop() {}
            },
            serverApi = ServerApi(http, testJson),
        )
        serverRepo.importLibrary(LibrarySource.GOG, "Hollow Knight\t240\nHades\t60")
        assertTrue(serverRepo.mergeUserOverrides(exported))
        val mergedNames = serverSettings.importedGames.first().associate { it.name to it.playtimeForever }
        assertEquals(240, mergedNames["Hollow Knight"]) // existing server entry kept
        assertEquals(60, mergedNames["Hades"])
        assertEquals(30, mergedNames["Celeste"]) // newly migrated from phone
    }

    @Test
    fun `ServerApi changeShelf handles delta ack, proxy-stripped response header, local-apply fallback, and full shelf`() = runTest {
        val api = ServerApi(http, testJson)
        val conn = dev.steamshelf.model.ServerConnection(server.url("").toString().trimEnd('/'), "tok")
        val bookA = manual(Kind.BOOK, "Dune", "1965", "Sci-Fi")
        val bookB = manual(Kind.BOOK, "Foundation", "1951", "Sci-Fi")
        val bookC = manual(Kind.BOOK, "Hyperion", "1989", "Sci-Fi")

        // 1. Happy path: delta ack with header + self-identifying deltaAck field.
        val changeA = Change(Operation.SAVE, bookA.key, Entry(bookA, Stage.ACTIVE), revision = 0)
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader(dev.steamshelf.media.MEDIA_DELTA_HEADER, "1")
                .body(testJson.encodeToString(dev.steamshelf.media.ShelfChangeAck.serializer(), dev.steamshelf.media.ShelfChangeAck(revision = 1, changedAt = 1000L)))
                .build(),
        )
        val afterA = api.changeShelf(conn, changeA, Shelf(), emptySet())
        assertEquals(1L, afterA.revision)
        assertEquals(1000L, afterA.entries.getValue(bookA.key).changed)

        // 2. Reverse proxy strips X-OmniShelf-Media-Delta response header -> body's deltaAck:true MUST still trigger delta apply (never wipe shelf!).
        val changeB = Change(Operation.SAVE, bookB.key, Entry(bookB, Stage.PENDING), revision = 1)
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(testJson.encodeToString(dev.steamshelf.media.ShelfChangeAck.serializer(), dev.steamshelf.media.ShelfChangeAck(revision = 2, changedAt = 2000L)))
                .build(),
        )
        val afterB = api.changeShelf(conn, changeB, afterA, emptySet())
        assertEquals(2L, afterB.revision)
        assertEquals(setOf(bookA.key, bookB.key), afterB.entries.keys)
        assertEquals(2000L, afterB.entries.getValue(bookB.key).changed)

        // 3. Local apply fails (e.g., revision mismatch in ack) -> transparently falls back to GET /api/v1/media.
        val serverShelf = afterB.apply(Change(Operation.SAVE, bookC.key, Entry(bookC), revision = 2), emptySet(), 3000L)
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader(dev.steamshelf.media.MEDIA_DELTA_HEADER, "1")
                .body(testJson.encodeToString(dev.steamshelf.media.ShelfChangeAck.serializer(), dev.steamshelf.media.ShelfChangeAck(revision = 99, changedAt = 3000L)))
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(testJson.encodeToString(Shelf.serializer(), serverShelf))
                .build(),
        )
        val afterFallback = api.changeShelf(conn, Change(Operation.SAVE, bookC.key, Entry(bookC), revision = 2), afterB, emptySet())
        assertEquals(serverShelf, afterFallback)

        // 4. Full Shelf response (no header, no deltaAck — e.g. older server or behind client) decodes normally.
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(testJson.encodeToString(Shelf.serializer(), serverShelf))
                .build(),
        )
        val afterFull = api.changeShelf(conn, Change(Operation.SAVE, bookC.key, Entry(bookC), revision = 1), afterA, emptySet())
        assertEquals(serverShelf, afterFull)
    }

    /** A server that answers 304 to its current version, and counts the full downloads. */
    private inner class VersionedServer(var library: LibrarySnapshot) : Dispatcher() {
        var version = "\"v1\""
        var lastSync = library.lastLibrarySync
        var downloads = 0
        var unchanged = 0

        override fun dispatch(request: RecordedRequest): MockResponse = when {
            request.method == "PUT" -> MockResponse(code = 204)
            request.target != "/api/v1/library" -> MockResponse(code = 404)
            request.headers["If-None-Match"] == version -> {
                unchanged++
                MockResponse.Builder().code(304).addHeader("ETag", version)
                    .addHeader("X-OmniShelf-Last-Sync", lastSync.toString()).build()
            }
            else -> {
                downloads++
                MockResponse.Builder().code(200).addHeader("ETag", version)
                    .body(testJson.encodeToString(LibrarySnapshot.serializer(), library)).build()
            }
        }
    }

    private val versionedLibrary = LibrarySnapshot(
        account = RemoteAccount("76561198000000001"),
        games = listOf(OwnedGame(10, "Hollow Knight"), OwnedGame(20, "Celeste")),
        store = listOf(StoreInfo(appId = 10, fetchedAt = 1)),
        statuses = mapOf(10 to PlayStatus.PLAYING),
        lastLibrarySync = 1_000,
        shelf = Shelf(),
    )

    @Test
    fun `reopening the app downloads the library again only when it changed`() = runTest {
        val backend = VersionedServer(versionedLibrary).also { server.dispatcher = it }
        newRepository().connectToServer(server.url("").toString(), "token")
        assertEquals(1, backend.downloads)

        // Same library, though the server has checked Steam since: only the time moves.
        backend.lastSync = 9_000
        val reopened = newRepository()
        reopened.runSync(force = false)
        assertEquals(1, backend.downloads)
        assertEquals(1, backend.unchanged)
        assertEquals(9_000L, settings.syncPrefs.first().lastLibrarySync)
        assertEquals(PlayStatus.PLAYING, reopened.item(10)?.status)

        backend.version = "\"v2\""
        backend.library = versionedLibrary.copy(statuses = mapOf(10 to PlayStatus.FINISHED))
        reopened.runSync(force = false)
        assertEquals(2, backend.downloads)
        assertEquals(PlayStatus.FINISHED, reopened.item(10)?.status)

        val again = newRepository()
        again.runSync(force = false)
        assertEquals(2, backend.downloads)
        assertEquals(PlayStatus.FINISHED, again.item(10)?.status)
    }

    @Test
    fun `an edit made here is replaced when the server goes back to the version downloaded before it`() = runTest {
        val backend = VersionedServer(versionedLibrary).also { server.dispatcher = it }
        val repo = newRepository()
        repo.connectToServer(server.url("").toString(), "token")

        // Changed here, then undone on the web: the server is at the first version again, this phone isn't.
        repo.setPlayStatus(10, PlayStatus.DROPPED)
        repo.flush()
        assertFalse(cacheDir.resolve("server-library.json").exists())
        val reopened = newRepository()
        reopened.runSync(force = false)
        assertEquals(2, backend.downloads)
        assertEquals(PlayStatus.PLAYING, reopened.item(10)?.status)
    }

    @Test
    fun `the saved version isn't trusted after an app update, a damaged file or a disconnect`() = runTest {
        val backend = VersionedServer(versionedLibrary).also { server.dispatcher = it }
        newRepository().connectToServer(server.url("").toString(), "token")
        val saved = cacheDir.resolve("server-library.json")
        assertTrue(saved.exists())

        newRepository(installId = "updated").runSync(force = false)
        assertEquals(2, backend.downloads)

        cacheDir.resolve("store.json").writeText("{broken")
        val recovered = newRepository(installId = "updated")
        recovered.runSync(force = false)
        assertEquals(3, backend.downloads)
        assertNotNull(recovered.item(10)?.store)

        recovered.disconnectFromServer()
        assertFalse(saved.exists())
    }

    private fun TestScope.newRepository(installId: String = ""): LibraryRepository = LibraryRepository(
        steam = SteamApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        protonDb = ProtonDbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        hltb = HltbApi(http, testJson, baseUrl = server.url("/").toString().trimEnd('/')),
        cache = CacheStore(cacheDir, testJson),
        settings = settings,
        scope = backgroundScope,
        clock = { now },
        launcher = object : SyncLauncher {
            override fun start(force: Boolean) {}
            override fun stop() {}
        },
        serverApi = ServerApi(http, testJson),
        installId = installId,
    )
}
