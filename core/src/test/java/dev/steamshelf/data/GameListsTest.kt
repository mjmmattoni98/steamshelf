package dev.steamshelf.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.server.CreateListRequest
import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.MoveGameRequest
import dev.steamshelf.data.server.RemoteAccount
import dev.steamshelf.data.server.ReorderListRequest
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.data.server.UpdateListRequest
import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.model.Account
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.SortOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GameListsTest {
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
    fun `list name validation normalizes whitespace and rejects invalid names`() {
        assertEquals("Play next", GameList.normalizeName("  Play   next \t "))
        assertTrue(runCatching { GameList.normalizeName("   ") }.isFailure)
        assertTrue(runCatching { GameList.normalizeName("a".repeat(GameList.MAX_NAME_LENGTH + 1)) }.isFailure)
        assertTrue(runCatching { GameList.normalizeName("Play\nnext") }.isFailure)
    }

    @Test
    fun `LibraryQuery filters by custom list and ignores stale list IDs`() {
        val items = listOf(
            GameItem(OwnedGame(1, "Alpha"), null, null, null),
            GameItem(OwnedGame(2, "Beta"), null, null, null),
            GameItem(OwnedGame(3, "Gamma"), null, null, null),
        )
        val lists = listOf(GameList("l1", "Play next", listOf(3, 1)))
        val filtered = LibraryQuery.apply(items, LibraryFilter(listId = "l1"), "", SortOption(), lists)
        assertEquals(listOf(1, 3), filtered.map { it.appId })

        val stale = LibraryQuery.apply(items, LibraryFilter(listId = "deleted"), "", SortOption(), lists)
        assertEquals(listOf(1, 2, 3), stale.map { it.appId })
    }

    @Test
    fun `standalone CRUD, reordering, persistence and clearEnrichment survival`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "Player", null, null))
        CacheStore(cacheDir, testJson).write(
            "games.json",
            ListSerializer(OwnedGame.serializer()),
            listOf(
                OwnedGame(10, "Hollow Knight"),
                OwnedGame(20, "Hades"),
                OwnedGame(30, "Portal 2"),
            ),
        )
        val repo = newRepository()
        repo.awaitLoaded()

        val created = repo.createList("  Play next ")
        assertEquals("Play next", created.name)
        assertTrue(runCatching { repo.createList("play next") }.isFailure)

        // Case-only rename of the same list is allowed.
        val renamed = repo.renameList(created.id, "Play Next")
        assertEquals("Play Next", renamed.name)

        repo.addGameToList(created.id, 10)
        repo.addGameToList(created.id, 20)
        repo.addGameToList(created.id, 30)
        repo.addGameToList(created.id, 20) // duplicate ignored
        assertEquals(listOf(10, 20, 30), repo.lists.value.single().appIds)

        // Move up and down.
        repo.moveGameInList(created.id, 30, -1)
        assertEquals(listOf(10, 30, 20), repo.lists.value.single().appIds)
        repo.moveGameInList(created.id, 10, 1)
        assertEquals(listOf(30, 10, 20), repo.lists.value.single().appIds)

        // Full drag-and-drop reorder ignores unknown IDs and preserves omitted entries.
        repo.reorderListGames(created.id, listOf(20, 999, 30, 20))
        assertEquals(listOf(20, 10, 30), repo.lists.value.single().appIds)
        repo.reorderListGames(created.id, listOf(30, 10, 20))
        assertEquals(listOf(30, 10, 20), repo.lists.value.single().appIds)

        // Remove game.
        repo.removeGameFromList(created.id, 10)
        assertEquals(listOf(30, 20), repo.lists.value.single().appIds)

        // Survives clearEnrichment and persists across reload.
        repo.clearEnrichment()
        repo.flush()
        val reloaded = newRepository()
        reloaded.awaitLoaded()
        assertEquals(listOf(GameList(created.id, "Play Next", listOf(30, 20))), reloaded.lists.value)

        // Delete removes only the list.
        assertTrue(reloaded.deleteList(created.id))
        assertFalse(reloaded.deleteList(created.id))
        assertTrue(reloaded.lists.value.isEmpty())
        assertEquals(3, reloaded.items.first().size)
    }

    @Test
    fun `server mode syncs list mutations, fails cleanly offline, and merges local lists on first connect`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "LocalUser", null, null))
        CacheStore(cacheDir, testJson).write(
            "games.json",
            ListSerializer(OwnedGame.serializer()),
            listOf(OwnedGame(10, "Hollow Knight"), OwnedGame(20, "Hades")),
        )
        val repo = newRepository()
        repo.awaitLoaded()
        repo.importLibrary(LibrarySource.GOG, "The Witcher")
        val localGogId = repo.items.first().single { it.source == LibrarySource.GOG }.appId
        val localList = repo.createList("Play next")
        repo.addGameToList(localList.id, 10)
        repo.addGameToList(localList.id, localGogId)

        var failMutations = false
        var receivedOverrides: UserOverridesImport? = null
        val remoteLists = mutableListOf(GameList("srv-1", "Play next", listOf(20)))
        val baseSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiUser"),
            games = listOf(
                OwnedGame(10, "Hollow Knight"),
                OwnedGame(20, "Hades"),
                OwnedGame(-5, "The Witcher", source = LibrarySource.GOG, playtimeKnown = false),
            ),
            lists = remoteLists,
            lastLibrarySync = now,
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (failMutations && request.method != "GET") return MockResponse(code = 503)
                return when {
                    request.method == "GET" && request.target == "/api/v1/library" ->
                        MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), baseSnapshot.copy(lists = remoteLists.toList())))
                    request.method == "POST" && request.target == "/api/v1/overrides/merge" -> {
                        receivedOverrides = testJson.decodeFromString(UserOverridesImport.serializer(), request.body!!.utf8())
                        remoteLists[0] = GameList("srv-1", "Play next", listOf(20, 10, -5))
                        MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), baseSnapshot.copy(lists = remoteLists.toList())))
                    }
                    request.method == "POST" && request.target == "/api/v1/lists" -> {
                        val req = testJson.decodeFromString(CreateListRequest.serializer(), request.body!!.utf8())
                        val created = GameList("srv-2", req.name)
                        remoteLists += created
                        MockResponse(code = 201, body = testJson.encodeToString(GameList.serializer(), created))
                    }
                    request.method == "PUT" && request.target == "/api/v1/lists/srv-2/games/10" -> {
                        val idx = remoteLists.indexOfFirst { it.id == "srv-2" }
                        val updated = remoteLists[idx].copy(appIds = remoteLists[idx].appIds + 10)
                        remoteLists[idx] = updated
                        MockResponse(code = 200, body = testJson.encodeToString(GameList.serializer(), updated))
                    }
                    request.method == "POST" && request.target == "/api/v1/lists/srv-1/games/10/move" -> {
                        val req = testJson.decodeFromString(MoveGameRequest.serializer(), request.body!!.utf8())
                        assertEquals(-1, req.delta)
                        // Simulate a concurrent game (30) added on the server after Android's last pull:
                        // server-side move must preserve it instead of overwriting from Android's stale cache.
                        val updated = GameList("srv-1", "Play next", listOf(10, 20, -5, 30))
                        remoteLists[0] = updated
                        MockResponse(code = 200, body = testJson.encodeToString(GameList.serializer(), updated))
                    }
                    request.method == "DELETE" && request.target == "/api/v1/lists/srv-2" -> {
                        remoteLists.removeAll { it.id == "srv-2" }
                        MockResponse(code = 204)
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        repo.connectToServer(baseUrl, "tok")

        val overrides = receivedOverrides
        assertNotNull(overrides)
        assertEquals(1, overrides!!.lists.size)
        assertEquals("Play next", overrides.lists.single().name)
        assertEquals(2, overrides.lists.single().entries.size)
        assertEquals(listOf(20, 10, -5), repo.lists.value.single().appIds)

        val second = repo.createList("Weekend")
        assertEquals("srv-2", second.id)
        repo.addGameToList("srv-2", 10)
        assertEquals(listOf(10), repo.lists.value.single { it.id == "srv-2" }.appIds)

        repo.moveGameInList("srv-1", 10, -1)
        assertEquals(listOf(10, 20, -5, 30), repo.lists.value.single { it.id == "srv-1" }.appIds)

        // Offline failure leaves local state unchanged.
        failMutations = true
        var failed = false
        try {
            repo.deleteList("srv-2")
        } catch (e: ServerApiException) {
            failed = e.reason == ServerApiException.Reason.HTTP_ERROR
        }
        assertTrue(failed)
        assertTrue(repo.lists.value.any { it.id == "srv-2" })

        failMutations = false
        repo.deleteList("srv-2")
        assertFalse(repo.lists.value.any { it.id == "srv-2" })

        // Disconnect back to standalone remaps matching remote negative IDs to their local imported game IDs.
        repo.disconnectFromServer()
        assertEquals(listOf(10, 20, localGogId, 30), repo.lists.value.single { it.id == "srv-1" }.appIds)
    }

    @Test
    fun `mergeListOrder preserves omitted slots, concurrent additions, and ignores stale or bogus IDs`() {
        assertEquals(listOf(30, 10, 20), LibraryRepository.mergeListOrder(listOf(10, 20, 30), listOf(30, 10, 20)))
        // Temporarily removed Steam Family game (999) keeps its slot while visible games reorder around it.
        assertEquals(listOf(30, 999, 10, 20), LibraryRepository.mergeListOrder(listOf(10, 999, 20, 30), listOf(30, 10, 20)))
        // Concurrent addition (40) stays in place.
        assertEquals(listOf(30, 10, 20, 40), LibraryRepository.mergeListOrder(listOf(10, 20, 30, 40), listOf(30, 10, 20)))
        // Concurrently deleted game (20) is not resurrected, unknown ID (888) is ignored.
        assertEquals(listOf(30, 10), LibraryRepository.mergeListOrder(listOf(10, 30), listOf(30, 888, 10, 20, 30)))
        assertEquals(listOf(10, 20), LibraryRepository.mergeListOrder(listOf(10, 20), listOf(999)))
    }

    @Test
    fun `server mode reorder uses reorder endpoint and falls back to PUT on older servers`() = runTest {
        val repo = newRepository()
        repo.awaitLoaded()

        var supportReorderEndpoint = true
        var reorderCalls = 0
        var putFallbackCalls = 0
        val remoteLists = mutableListOf(GameList("srv-1", "Play next", listOf(10, 20, 30, 40)))
        val baseSnapshot = LibrarySnapshot(
            account = RemoteAccount(steamId = "76561198000000001", personaName = "PiUser"),
            games = listOf(OwnedGame(10, "A"), OwnedGame(20, "B"), OwnedGame(30, "C"), OwnedGame(40, "D")),
            lists = remoteLists,
            lastLibrarySync = now,
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method == "GET" && request.target == "/api/v1/library" ->
                    MockResponse(code = 200, body = testJson.encodeToString(LibrarySnapshot.serializer(), baseSnapshot.copy(lists = remoteLists.toList())))
                request.method == "POST" && request.target == "/api/v1/lists/srv-1/reorder" -> {
                    if (!supportReorderEndpoint) {
                        MockResponse(code = 404)
                    } else {
                        reorderCalls++
                        val req = testJson.decodeFromString(ReorderListRequest.serializer(), request.body!!.utf8())
                        val updated = remoteLists[0].copy(appIds = LibraryRepository.mergeListOrder(remoteLists[0].appIds, req.appIds))
                        remoteLists[0] = updated
                        MockResponse(code = 200, body = testJson.encodeToString(GameList.serializer(), updated))
                    }
                }
                request.method == "PUT" && request.target == "/api/v1/lists/srv-1" -> {
                    putFallbackCalls++
                    val req = testJson.decodeFromString(UpdateListRequest.serializer(), request.body!!.utf8())
                    val updated = remoteLists[0].copy(appIds = req.appIds!!)
                    remoteLists[0] = updated
                    MockResponse(code = 200, body = testJson.encodeToString(GameList.serializer(), updated))
                }
                else -> MockResponse(code = 404)
            }
        }

        repo.connectToServer(server.url("").toString().trimEnd('/'), "tok")
        // Reorder subset [30, 10, 20] preserves game 40.
        repo.reorderListGames("srv-1", listOf(30, 10, 20))
        assertEquals(1, reorderCalls)
        assertEquals(0, putFallbackCalls)
        assertEquals(listOf(30, 10, 20, 40), repo.lists.value.single().appIds)

        // Older server without /reorder falls back cleanly to PUT /api/v1/lists/{id}.
        supportReorderEndpoint = false
        repo.reorderListGames("srv-1", listOf(20, 30, 10))
        assertEquals(1, putFallbackCalls)
        assertEquals(listOf(20, 30, 10, 40), repo.lists.value.single().appIds)
    }

    @Test
    fun `old game lists move into the shelf once, keep a backup, and every list edit lands in the shelf`() = runTest {
        settings.saveAccount(Account("76561198000000001", "0123456789ABCDEF0123456789ABCDEF", "Player", null, null))
        val store = CacheStore(cacheDir, testJson)
        store.write("games.json", ListSerializer(OwnedGame.serializer()), listOf(OwnedGame(10, "Hollow Knight"), OwnedGame(20, "Hades")))
        val book = dev.steamshelf.media.Work("ol-OL1W", dev.steamshelf.media.Kind.BOOK, "Dune")
        store.write(
            "media.json", dev.steamshelf.media.Shelf.serializer(),
            dev.steamshelf.media.Shelf(
                entries = mapOf(book.key to dev.steamshelf.media.Entry(book)),
                lists = listOf(dev.steamshelf.media.CollectionList("c1", "Weekend", listOf("ol-OL1W"))),
            ),
        )
        store.write("lists.json", ListSerializer(GameList.serializer()), listOf(
            GameList("g1", "Play next", listOf(20, 10)),
            GameList("g2", "weekend", listOf(10)),
        ))

        val repo = newRepository()
        repo.awaitLoaded()
        val lists = repo.shelf.value.lists
        assertEquals(listOf("c1", "g1"), lists.map { it.id })
        assertEquals(listOf("ol-OL1W", "owned-10"), lists[0].keys) // same name, case aside: joined
        assertEquals(listOf("owned-20", "owned-10"), lists[1].keys)
        assertEquals(listOf(GameList("c1", "Weekend", listOf(10)), GameList("g1", "Play next", listOf(20, 10))), repo.lists.value)
        assertTrue(cacheDir.resolve("lists-before-merge.json").exists())

        // Game list edits change the shelf; media in a mixed list keep their places.
        repo.addGameToList("c1", 20)
        repo.moveGameInList("c1", 20, -1)
        assertEquals(listOf("ol-OL1W", "owned-20", "owned-10"), repo.shelf.value.lists.first { it.id == "c1" }.keys)
        val created = repo.createList("Couch co-op")
        assertTrue(repo.shelf.value.lists.any { it.id == created.id && it.name == "Couch co-op" })
        repo.deleteList("g1")
        assertFalse(repo.shelf.value.lists.any { it.id == "g1" })
        repo.flush()

        // Loading again doesn't merge the mirror of the lists a second time or bring the deleted list back.
        val again = newRepository()
        again.awaitLoaded()
        assertEquals(listOf("c1", created.id), again.shelf.value.lists.map { it.id })
        assertEquals(listOf("ol-OL1W", "owned-20", "owned-10"), again.shelf.value.lists.first().keys)
    }

    @Test
    fun `unified list helpers keep media in place and prefer the server's lists when leaving it`() {
        assertEquals(
            listOf("owned-3", "book", "owned-1", "owned-2"),
            UnifiedLists.replaceGames(listOf("owned-1", "book", "owned-2"), listOf(3, 1, 2)),
        )
        assertEquals(listOf("book"), UnifiedLists.replaceGames(listOf("owned-1", "book"), emptyList()))
        val local = listOf(
            dev.steamshelf.media.CollectionList("old", "Play next", listOf("owned-1", "film")),
            dev.steamshelf.media.CollectionList("mine", "Mine", listOf("film")),
        )
        val adopted = UnifiedLists.adoptServerLists(local, listOf(GameList("srv", "play next", listOf(2, 1))))
        assertEquals(listOf("srv", "mine"), adopted.map { it.id })
        assertEquals(listOf("owned-2", "film", "owned-1"), adopted.first().keys)
        val full = dev.steamshelf.media.Shelf(lists = (1..UnifiedLists.MAX_LISTS).map { dev.steamshelf.media.CollectionList("l$it", "L$it") })
        assertEquals(UnifiedLists.MAX_LISTS, UnifiedLists.migrate(full, listOf(GameList("x", "New"))).lists.size)
        val bumped = UnifiedLists.migrate(dev.steamshelf.media.Shelf(revision = 4), listOf(GameList("x", "New", listOf(1))))
        assertEquals(5, bumped.revision)
        assertEquals(5L, bumped.listRevisions["x"])
    }

    private fun TestScope.newRepository(): LibraryRepository = LibraryRepository(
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
    )
}
