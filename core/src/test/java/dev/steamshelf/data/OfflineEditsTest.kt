package dev.steamshelf.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.server.*
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.media.*
import dev.steamshelf.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A phone against a real repository answering as its server, which can be switched off. */
class OfflineEditsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val web = MockWebServer()
    private val stores = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var now = 1_800_000_000_000L
    private var down = false
    private var loseAnswers = false
    private lateinit var home: LibraryRepository
    private lateinit var phoneSettings: SettingsStore
    private val account = Account("76561198000000001", "local-key", "Me", null, null)
    private val book = Work("ol-OL1W", Kind.BOOK, "Piranesi", 2020, total = 272)
    private val film = Work("wiki-1", Kind.MOVIE, "Dune", 2021, minutes = 155)

    @Before fun start() = web.start()
    @After fun stop() { stores.cancel(); web.close() }

    private fun settings(name: String) = SettingsStore(PreferenceDataStoreFactory.create(scope = stores) { tmp.root.resolve("$name.preferences_pb") }, testJson)

    private fun TestScope.repository(settings: SettingsStore, dir: String, api: Boolean): LibraryRepository {
        val http = OkHttpClient()
        val steam = MockWebServer().also { it.start() }.baseUrl
        return LibraryRepository(SteamApi(http, testJson, steam), ProtonDbApi(http, testJson, steam), HltbApi(http, testJson, steam),
            CacheStore(tmp.root.resolve(dir), testJson), settings, backgroundScope, { now }, object : SyncLauncher {
                override fun start(force: Boolean) {}
                override fun stop() {}
            }, serverApi = if (api) ServerApi(http, testJson) else null)
    }

    private suspend fun TestScope.pair(): LibraryRepository {
        val serverSettings = settings("server").also { it.saveAccount(account) }
        tmp.root.resolve("server").mkdirs()
        tmp.root.resolve("server/games.json").writeText("""[{"appId":620,"name":"Portal 2","playtimeForever":60}]""")
        serverSettings.setLastLibrarySync(now)
        home = repository(serverSettings, "server", api = false).also { it.awaitLoaded() }
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = runBlocking {
                if (down) return@runBlocking MockResponse(code = 502)
                val body = request.body?.utf8().orEmpty()
                val target = request.target
                val answer = when {
                    target == "/api/v1/library" -> jsonResponse(testJson.encodeToString(LibrarySnapshot.serializer(), home.snapshot()!!))
                    target == "/api/v1/media" -> jsonResponse(testJson.encodeToString(Shelf.serializer(), home.shelf.value))
                    target == "/api/v1/media/change" -> try {
                        val change = testJson.decodeFromString(Change.serializer(), body)
                        jsonResponse(testJson.encodeToString(Shelf.serializer(), home.changeShelfWithResult(change.upgraded(home.shelf.value)).shelf))
                    } catch (e: IllegalArgumentException) { MockResponse(code = 422, body = e.message.orEmpty()) }
                    target.endsWith("/status") -> {
                        home.setPlayStatus(620, testJson.decodeFromString(PlayStatusUpdate.serializer(), body).status); MockResponse(code = 204)
                    }
                    target.endsWith("/rating") -> {
                        home.setRating(620, testJson.decodeFromString(RatingUpdate.serializer(), body).rating); MockResponse(code = 204)
                    }
                    else -> MockResponse(code = 404)
                }
                if (loseAnswers) MockResponse(code = 504) else answer
            }
        }
        phoneSettings = settings("phone")
        val phone = repository(phoneSettings, "phone", api = true)
        phone.connectToServer(web.url("/").toString(), "token")
        return phone
    }

    private suspend fun LibraryRepository.save(entry: Entry) =
        changeShelf(Change(Operation.SAVE, entry.work.key, entry, revision = shelf.value.revision))

    @Test fun `edits made offline show at once, survive a restart and reach the server in order`() = runTest {
        val phone = pair()
        phone.save(Entry(book, Stage.ACTIVE, 10))
        down = true
        phone.save(phone.shelf.value.entries.getValue(book.key).read(40))
        phone.save(phone.shelf.value.entries.getValue(book.key).read(30))
        phone.changeShelf(Change(Operation.CREATE, name = "Viaje", revision = phone.shelf.value.revision))
        val list = phone.shelf.value.lists.single().id
        phone.changeShelf(Change(Operation.ADD, book.key, list = list, revision = phone.shelf.value.revision))
        phone.addGameToList(list, 620)
        phone.save(Entry(film, Stage.DONE, rating = 9.0))
        phone.setPlayStatus(620, PlayStatus.FINISHED)
        phone.setRating(620, 8.5)
        assertEquals(80, phone.shelf.value.entries.getValue(book.key).progress)
        assertEquals("two saves of one book are one edit", 7, phone.pendingEdits.value.size)
        assertEquals(10, home.shelf.value.entries.getValue(book.key).progress)
        assertFalse(phone.sendPendingEdits())

        val reopened = repository(phoneSettings, "phone", api = true).also { it.awaitLoaded() }
        assertEquals(7, reopened.pendingEdits.value.size)
        assertEquals(80, reopened.shelf.value.entries.getValue(book.key).progress)
        val offlineAt = now
        now += 5 * 3_600_000
        down = false
        assertTrue(reopened.sendPendingEdits())
        assertTrue(reopened.pendingEdits.value.isEmpty())
        val saved = home.shelf.value
        assertEquals(80, saved.entries.getValue(book.key).progress)
        assertEquals("finished when it was marked, not when it was sent", offlineAt, saved.entries.getValue(film.key).finished)
        assertEquals(list, saved.lists.single().id)
        assertEquals(listOf(book.key, "owned-620"), saved.lists.single().keys)
        assertEquals(PlayStatus.FINISHED to 8.5, home.item(620)!!.let { it.status to it.rating })
        assertNotNull(saved.gameLogs.getValue("owned-620").finished)
        assertEquals(saved, reopened.shelf.value)
    }

    @Test fun `a title changed on both sides waits for the owner and other edits go through`() = runTest {
        val phone = pair()
        phone.save(Entry(book, Stage.ACTIVE, 10))
        phone.save(Entry(film))
        down = true
        phone.save(phone.shelf.value.entries.getValue(book.key).copy(progress = 99))
        phone.save(phone.shelf.value.entries.getValue(film.key).copy(rating = 7.0))
        home.save(home.shelf.value.entries.getValue(book.key).copy(progress = 50))
        down = false
        phone.refreshShelf()
        val conflict = phone.pendingEdits.value.single()
        assertEquals("Piranesi", conflict.title)
        assertNotNull(conflict.conflict)
        assertEquals(50, phone.shelf.value.entries.getValue(book.key).progress)
        assertEquals(7.0, home.shelf.value.entries.getValue(film.key).rating!!, .0)
        phone.resolveConflict(conflict.id, mine = true)
        assertEquals(99, home.shelf.value.entries.getValue(book.key).progress)
        assertEquals(99, phone.shelf.value.entries.getValue(book.key).progress)
        assertTrue(phone.pendingEdits.value.isEmpty())
    }

    @Test fun `an edit whose answer was lost isn't made twice nor called a conflict`() = runTest {
        val phone = pair()
        loseAnswers = true
        phone.save(Entry(book, Stage.ACTIVE, 10))
        assertEquals(10, home.shelf.value.entries.getValue(book.key).progress)
        assertEquals(1, phone.pendingEdits.value.size)
        loseAnswers = false
        val revision = home.shelf.value.revision
        assertTrue(phone.sendPendingEdits())
        assertTrue(phone.pendingEdits.value.isEmpty())
        assertEquals(revision, home.shelf.value.revision)
    }

    @Test fun `a new edit after coming back goes behind the waiting ones, and refusals still show`() = runTest {
        val phone = pair()
        down = true
        phone.save(Entry(book, Stage.ACTIVE, 10))
        down = false
        phone.save(phone.shelf.value.entries.getValue(book.key).read(5))
        assertEquals(15, home.shelf.value.entries.getValue(book.key).progress)
        assertTrue(phone.pendingEdits.value.isEmpty())
        assertTrue(runCatching { phone.changeShelf(Change(Operation.DELETE, list = "nope", revision = phone.shelf.value.revision)) }.exceptionOrNull() is ServerApiException)
        assertTrue("a refused edit isn't kept", phone.pendingEdits.value.isEmpty())
    }

    @Test fun `a backup without keys brings everything back after signing out`() = runTest {
        pair()
        home.save(Entry(book, Stage.DONE, 272, rating = 9.0, notes = "Privado", finished = now - 1000))
        home.setPlayStatus(620, PlayStatus.FINISHED)
        home.changeShelf(Change(Operation.GAME, "owned-620", game = GameLog("Con Ana", 5, 6), revision = home.shelf.value.revision))
        home.changeShelf(Change(Operation.PACE, value = 55, revision = home.shelf.value.revision))
        val before = home.shelf.value
        val file = testJson.encodeToString(Backup.serializer(), home.backup())
        for (secret in listOf(account.apiKey, account.steamId, "token")) assertFalse(secret, secret in file)
        val backup = testJson.decodeFromString(Backup.serializer(), file)
        home.changeShelf(Change(Operation.REMOVE, book.key, revision = home.shelf.value.revision))
        home.save(Entry(film))
        home.setPlayStatus(620, null)
        assertTrue(home.restore(backup, replace = false))
        assertEquals("merging keeps what is here", setOf(book.key, film.key), home.shelf.value.entries.keys)
        assertTrue(home.restore(backup, replace = true))
        assertEquals(before.entries, home.shelf.value.entries)
        assertEquals(before.gameLogs, home.shelf.value.gameLogs)
        assertEquals(55, home.shelf.value.pagesPerHour)
        assertEquals(PlayStatus.FINISHED, home.item(620)!!.status)
        assertTrue(tmp.root.resolve("server/${LibraryRepository.BEFORE_RESTORE_FILE}").exists())
        val broken = backup.copy(data = backup.data.copy(shelf = before.copy(entries = mapOf("x" to Entry(book)))))
        assertTrue(runCatching { home.restore(broken, replace = true) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("a bad file removes nothing", before.entries, home.shelf.value.entries)
    }

    @Test fun `playing a game again keeps when it was finished`() = runTest {
        pair()
        home.setPlayStatus(620, PlayStatus.FINISHED)
        val first = now
        now += 1000
        home.replayGame(620)
        assertEquals(PlayStatus.PLAYING, home.item(620)!!.status)
        assertEquals(GameLog(started = now, runs = listOf(Run(null, first))), home.shelf.value.gameLogs.getValue("owned-620"))
        home.setPlayStatus(620, PlayStatus.HIDDEN)
        assertEquals("hiding isn't progress", 2, home.shelf.value.history.size)
    }
}
