package dev.steamshelf.server

import dev.steamshelf.media.Change
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.fake.FakeBackend
import dev.steamshelf.server.fake.FakeOpenId
import dev.steamshelf.server.fake.SampleLibrary
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The unified Library at /library: games and media together, end to end. */
class ShelfRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val steam = MockWebServer()
    private lateinit var container: ServerContainer

    @Before
    fun setUp() {
        steam.dispatcher = FakeBackend(SampleLibrary.small)
        steam.start()
        container = ServerContainer(
            ServerConfig(dataDir = tmp.root, allowHttp = true, heroicCache = tmp.newFolder("heroic")),
            httpClient = FakeBackend.routingClient(steam),
        )
        runBlocking { container.settings.setAutoHltb(false) }
    }

    @After
    fun tearDown() {
        container.close()
        steam.close()
    }

    private fun app(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { steamShelf(container, ByteArray(32) { it.toByte() }) }
        block()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient {
        install(HttpCookies)
        followRedirects = false
    }

    private suspend fun HttpClient.signIn(): HttpResponse {
        val start = get("/auth/steam")
        val location = requireNotNull(start.headers[HttpHeaders.Location])
        val returnTo = requireNotNull(location.toHttpUrl().queryParameter("openid.return_to"))
        val callback = FakeOpenId.callbackUrl(returnTo, SampleLibrary.STEAM_ID).toHttpUrl()
        return get(callback.encodedPath + callback.encodedQuery?.let { "?$it" }.orEmpty())
    }

    private suspend fun HttpClient.setUpOwner() {
        signIn()
        submitForm("/setup", parameters {
            append("api_key", SampleLibrary.API_KEY)
            append("language", "english")
            append("country", "US")
        })
        withTimeout(10_000) {
            while (container.repository.sync.value.running || container.repository.items.first().size < 3) delay(20)
        }
        val dune = Work("ol-OL893414W", Kind.BOOK, "Dune", 1965, "Frank Herbert", listOf("Science fiction"), total = 600)
        val severance = Work("maze-44933", Kind.SERIES, "Severance", 2022, minutes = 50, total = 19)
        container.repository.changeShelf(Change(Operation.SAVE, dune.key, Entry(dune, Stage.ACTIVE, progress = 212), revision = 0))
        container.repository.changeShelf(Change(Operation.SAVE, severance.key, Entry(severance, Stage.PENDING), revision = 1))
    }

    @Test
    fun `library shows games and media together, and the games pack only narrows games`() = app {
        val web = browser()
        web.setUpOwner()
        val all = web.get("/library?view=grid").bodyAsText()
        listOf("Hollow Knight", "Portal 2", "Hades", "Dune", "Severance").forEach { assertTrue(it, all.contains(it)) }
        assertTrue(all.contains("id=\"shelf-filters\""))

        val books = web.get("/library?category=book").bodyAsText()
        assertTrue(books.contains("Dune"))
        assertFalse(books.contains(">Hades<"))

        // ProtonDB Gold only matches Portal 2 among the games; the book and the series still show.
        val gold = web.get("/library?proton=gold&sort=name").bodyAsText()
        assertTrue(gold.contains("Portal 2") && gold.contains("Dune") && gold.contains("Severance"))
        assertFalse(gold.contains("Hollow Knight"))
        assertFalse(gold.contains(">Hades<"))
    }

    @Test
    fun `games library URLs keep working`() = app {
        val web = browser()
        web.setUpOwner()
        val legacy = web.get("/library?deck=verified&sort=last_played&category=game").bodyAsText()
        assertTrue(legacy.contains("Hollow Knight") && legacy.contains("Portal 2"))
        assertFalse(legacy.contains(">Hades<"))
        assertTrue(legacy.contains("value=\"last_activity\" selected"))
    }

    @Test
    fun `chips flip filters and htmx answers carry the counts out of band`() = app {
        val web = browser()
        web.setUpOwner()
        val partial = web.get("/library?toggle=flip:status=active") { header("HX-Request", "true") }
        assertEquals("/library?status=active", partial.headers["HX-Push-Url"])
        val body = partial.bodyAsText()
        assertTrue(body.contains("id=\"shelf-results\""))
        assertTrue(body.contains("id=\"shelf-count\" hx-swap-oob=\"true\""))
        assertTrue(body.contains("id=\"shelf-filters-body\" hx-swap-oob=\"true\""))
        assertTrue(body.contains("Dune"))
        assertFalse(body.contains("Severance"))

        val off = web.get("/library?status=active&toggle=flip:status=active") { header("HX-Request", "true") }
        assertEquals("/library?view=grid", off.headers["HX-Push-Url"])

        val linux = web.get("/library?toggle=flip:proton=native,platinum,gold") { header("HX-Request", "true") }
        assertEquals("/library?proton=native&proton=platinum&proton=gold", linux.headers["HX-Push-Url"])

        val hltb = web.get("/library?toggle=flip:hltb_review=1") { header("HX-Request", "true") }
        assertEquals("/library?category=game&hltb_review=1", hltb.headers["HX-Push-Url"])

        val cleared = web.get("/library?status=active&view=list&toggle=clear") { header("HX-Request", "true") }
        assertEquals("/library?view=list", cleared.headers["HX-Push-Url"])
    }

    @Test
    fun `a bare library opens the last view`() = app {
        val web = browser()
        web.setUpOwner()
        web.get("/library?category=book&view=list")
        val reopened = web.get("/library").bodyAsText()
        assertTrue(reopened.contains("value=\"book\" checked"))
        assertTrue(reopened.contains("class=\"s-rows\""))
    }

    @Test
    fun `hiding works for games and media and keeps tracking`() = app {
        val web = browser()
        web.setUpOwner()
        val game = web.submitForm("/library/hide", parameters {
            append("key", "owned-1145360"); append("hidden", "true"); append("layout", "grid")
        })
        assertEquals(HttpStatusCode.OK, game.status)
        assertTrue(game.headers["HX-Trigger"]!!.contains("toast"))
        assertEquals(PlayStatus.HIDDEN, container.repository.item(1145360)!!.status)
        assertFalse(web.get("/library?sort=name").bodyAsText().contains(">Hades<"))

        web.submitForm("/library/hide", parameters { append("key", "ol-OL893414W"); append("hidden", "true") })
        val book = container.repository.shelf.value.entries.getValue("ol-OL893414W")
        assertTrue(book.hidden)
        assertEquals(212, book.progress)
        val withHidden = web.get("/library?hidden=1&sort=name").bodyAsText()
        assertTrue(withHidden.contains(">Hades<") && withHidden.contains("Dune"))

        web.submitForm("/library/hide", parameters { append("key", "owned-1145360"); append("hidden", "false") })
        assertEquals(null, container.repository.item(1145360)!!.status)

        // A finished game comes back finished when unhidden from the same card.
        container.repository.setPlayStatus(620, PlayStatus.FINISHED)
        val hiddenCard = web.submitForm("/library/hide", parameters { append("key", "owned-620"); append("hidden", "true") }).bodyAsText()
        assertTrue(hiddenCard.contains("&quot;restore&quot;:&quot;FINISHED&quot;") || hiddenCard.contains("\"restore\":\"FINISHED\""))
        web.submitForm("/library/hide", parameters { append("key", "owned-620"); append("hidden", "false"); append("restore", "FINISHED") })
        assertEquals(PlayStatus.FINISHED, container.repository.item(620)!!.status)
        assertEquals(HttpStatusCode.NotFound, web.submitForm("/library/hide", parameters { append("key", "owned-1") }).status)
    }

    @Test
    fun `random pick and paging stay inside the view`() = app {
        val web = browser()
        web.setUpOwner()
        val random = web.get("/library/random?category=book")
        assertEquals("/titles/ol-OL893414W", random.headers[HttpHeaders.Location])
        val none = web.get("/library/random?category=anime")
        assertTrue(none.headers[HttpHeaders.Location]!!.startsWith("/library?category=anime"))
        val more = web.get("/library/more?sort=name&offset=2").bodyAsText()
        assertTrue(more.contains("class=\"page\""))
        assertEquals(3, Regex("class=\"s-card\"").findAll(more).count())
    }

    @Test
    fun `title pages show media with tracking and send forms back to them`() = app {
        val web = browser()
        web.setUpOwner()
        val page = web.get("/titles/maze-44933").bodyAsText()
        assertTrue(page.contains("class=\"s-hero\""))
        assertTrue(page.contains("Severance"))
        assertTrue(page.contains("action=\"/media/change\""))
        assertTrue(page.contains("Fits tonight?") || page.contains("¿Cabe esta noche?"))

        val saved = web.submitForm("/media/change", parameters {
            append("op", "SAVE"); append("key", "maze-44933"); append("stage", "ACTIVE"); append("progress", "3")
            append("season", "1"); append("revision", container.repository.shelf.value.revision.toString()); append("return", "title")
        })
        assertEquals("/titles/maze-44933", saved.headers[HttpHeaders.Location])
        assertEquals(3, container.repository.shelf.value.entries.getValue("maze-44933").progress)

        assertEquals("/games/620", web.get("/titles/owned-620").headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, web.get("/titles/ol-OL1W").status)
    }

    @Test
    fun `home plans tonight across categories and the pickers update in place`() = app {
        val web = browser()
        web.setUpOwner()
        val home = web.get("/").bodyAsText()
        assertTrue(home.contains("id=\"tonight-sentence\""))
        assertTrue(home.contains("Pick up where you left off") || home.contains("Retoma lo que dejaste"))
        assertTrue(home.contains("Your shelves") || home.contains("Tus estanterías"))
        // Dune is being read: an hour of reading fits; Severance's 50-minute episodes fit too.
        assertTrue(home.contains("Dune") && home.contains("Severance"))

        val read = web.get("/?t=hour&what=read") { header("HX-Request", "true") }
        assertEquals("/?t=hour&what=read", read.headers["HX-Push-Url"])
        val body = read.bodyAsText()
        assertTrue(body.contains("id=\"tonight-sentence\" hx-swap-oob=\"true\""))
        assertTrue(body.contains("Dune"))
        assertFalse(body.contains("Severance"))
        assertTrue(body.contains("/library?category=book"))

        val asked = web.get("/?ask=dune").bodyAsText()
        assertTrue(asked.contains("Your matches") || asked.contains("Tus coincidencias"))
    }
}
