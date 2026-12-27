package dev.steamshelf.server

import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.server.CreateListRequest
import dev.steamshelf.data.server.CustomTitleResponse
import dev.steamshelf.data.server.CustomTitleUpdate
import dev.steamshelf.data.server.GameDetailsResponse
import dev.steamshelf.data.server.HltbAction
import dev.steamshelf.data.server.HltbResponse
import dev.steamshelf.data.server.HltbUpdate
import dev.steamshelf.data.server.ImportedGameOverride
import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.ListEntryOverride
import dev.steamshelf.data.server.ListOverride
import dev.steamshelf.data.server.MoveGameRequest
import dev.steamshelf.data.server.PlayStatusUpdate
import dev.steamshelf.data.server.RatingUpdate
import dev.steamshelf.data.server.ReorderListRequest
import dev.steamshelf.data.server.SteamMatchAction
import dev.steamshelf.data.server.SteamMatchUpdate
import dev.steamshelf.data.server.UpdateListRequest
import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.*
import dev.steamshelf.model.Account
import dev.steamshelf.model.GameList
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.fake.FakeBackend
import dev.steamshelf.server.fake.FakeGame
import dev.steamshelf.server.fake.FakeOpenId
import dev.steamshelf.server.fake.SampleLibrary
import dev.steamshelf.server.views.artworkUrl
import dev.steamshelf.server.views.gameContent
import dev.steamshelf.server.views.renderFragment
import kotlinx.html.div
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import kotlinx.serialization.builtins.ListSerializer
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CopyOnWriteArrayList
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

/** The web app end to end: Ktor's test engine in front, a fake Steam/ProtonDB/HowLongToBeat behind. */
class ServerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val backend = FakeBackend(SampleLibrary.small)
    private val steam = MockWebServer()
    private lateinit var container: ServerContainer
    private lateinit var heroicCache: File
    private val providerCalls = CopyOnWriteArrayList<okhttp3.Request>()
    private val cover = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVQImWP8z8Dwn4GBgYGJAQoAHxcCAi5/y90AAAAASUVORK5CYII=")

    @Volatile private var sagaVolumes = false

    private fun providerClient() = FakeBackend.routingClient(steam).newBuilder().apply {
        interceptors().add(0, okhttp3.Interceptor { chain ->
            val request = chain.request()
            if (request.url.host == "covers.openlibrary.org") {
                providerCalls.add(request)
                return@Interceptor okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("art").body(cover.toResponseBody("image/png".toMediaType())).build()
            }
            if (request.url.host !in setOf("openrouter.ai", "api.themoviedb.org", "api.trakt.tv", "api.hardcover.app", "openlibrary.org", "query.wikidata.org")) {
                return@Interceptor chain.proceed(request)
            }
            providerCalls.add(request)
            val (code, body) = when (request.url.encodedPath) {
                "/search.json" -> {
                    val spanish = request.url.queryParameter("lang") == "es"
                    val title = if (spanish) "El nombre del viento" else "The Name of the Wind"
                    val art = if (spanish) 122 else 123
                    val second = if (sagaVolumes) """,{"key":"/works/OL2W","title":"Second","author_name":["Patrick Rothfuss"]}""" else ""
                    200 to """{"docs":[{"key":"/works/OL8479867W","title":"The Name of the Wind","ratings_average":4.3,
                        "editions":{"docs":[{"title":"$title","cover_i":$art}]}}$second]}"""
                }
                "/api/v1/key" -> if (request.header("Authorization") == "Bearer test-router-private") 200 to """{"data":{"limit":0}}"""
                    else 401 to "rejected"
                "/api/v1/chat/completions" -> 200 to """{"choices":[{"message":{"content":"Buen ritmo [1]"}}]}"""
                "/3/authentication" -> 200 to """{"success":true}"""
                "/3/find/tt11280740" -> 200 to """{"tv_results":[{"id":95396}]}"""
                "/3/tv/95396/reviews" -> 200 to """{"results":[{"content":"Beautiful shots","author":"Art"}]}"""
                "/3/tv/95396" -> 200 to """{"reviews":{"results":[{"content":"Una serie excelente","author":"Ana"}]}}"""
                "/sparql" -> 200 to """{"results":{"bindings":[${listOf("1" to "OL8479867W", "2" to "OL2W").joinToString(",") { (n, id) ->
                    """{"s":{"value":"http://www.wikidata.org/entity/Q1"},"w":{"value":"http://www.wikidata.org/entity/Q1$n"},
                        "sagaNames":{"value":"es:Crónica del asesino de reyes"},"names":{"value":"es:Volumen $n"},
                        "position":{"value":"$n"},"book":{"value":"$id"}}"""
                }}]}}"""
                "/works/OL27448W.json" -> 200 to """{"description":"One ring & a long walk"}"""
                "/works/OL27448W/ratings.json" -> 200 to """{"summary":{}}"""
                "/genres/shows" -> 200 to """[{"name":"Drama"}]"""
                "/v1/graphql" -> when {
                    request.header("Authorization") != "Bearer test-hardcover-private" -> 401 to """{"error":"invalid_token"}"""
                    okio.Buffer().apply { request.body!!.writeTo(this) }.readUtf8().contains("me {") -> 200 to """{"data":{"me":[{"id":1}]}}"""
                    else -> 200 to """{"data":{"editions":[]}}"""
                }
                else -> 404 to "unexpected"
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code).message("provider").body(body.toResponseBody()).build()
        })
    }.build()

    @Before
    fun setUp() {
        steam.dispatcher = backend
        steam.start()
        heroicCache = tmp.newFolder("heroic")
        container = ServerContainer(
            ServerConfig(dataDir = tmp.root, allowHttp = true, heroicCache = heroicCache),
            httpClient = providerClient(),
        )
        // HLTB lookups are paced for politeness; the tests that need HLTB search it directly.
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

    private suspend fun HttpClient.signIn(
        steamId: String = SampleLibrary.STEAM_ID,
        block: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse {
        val start = get("/auth/steam", block)
        val location = requireNotNull(start.headers[HttpHeaders.Location]) { "Expected redirect from /auth/steam" }
        val returnTo = requireNotNull(location.toHttpUrl().queryParameter("openid.return_to")) { "Missing return_to in $location" }
        val callback = FakeOpenId.callbackUrl(returnTo, steamId).toHttpUrl()
        val pathAndQuery = callback.encodedPath + callback.encodedQuery?.let { "?$it" }.orEmpty()
        return get(pathAndQuery, block)
    }

    /** GETs [url] and follows the server's redirects (old URLs redirect to the new pages), keeping cookies. */
    private suspend fun HttpClient.follow(
        url: String,
        block: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse {
        var response = get(url, block)
        repeat(5) {
            if (response.status != HttpStatusCode.Found) return response
            response = get(requireNotNull(response.headers[HttpHeaders.Location]), block)
        }
        return response
    }

    /** Signs in as the owner, enters the API key and waits for the first sync to finish. */
    private suspend fun HttpClient.setUpOwner() {
        assertEquals("/setup", signIn().headers[HttpHeaders.Location])
        val setup = submitForm(
            "/setup",
            parameters {
                append("api_key", SampleLibrary.API_KEY)
                append("language", "english")
                append("country", "US")
            },
        )
        assertEquals(HttpStatusCode.Found, setup.status)
        assertEquals("/", setup.headers[HttpHeaders.Location])
        withTimeout(10_000) {
            while (container.repository.sync.value.running || container.repository.items.first().size < 3) delay(20)
        }
    }

    @Test
    fun `save downloads artwork once for browser and paired phone before opening the book`() = app {
        val web = browser()
        val phone = browser()
        val image = "https://covers.openlibrary.org/b/id/11481354-M.jpg"
        val url = artworkUrl(image)
        assertTrue(url.startsWith("/artwork/"))
        assertEquals(HttpStatusCode.Found, web.get(url).status)
        assertEquals(HttpStatusCode.Unauthorized, phone.get("/api/v1$url").status)
        web.setUpOwner()
        assertEquals(HttpStatusCode.BadRequest, web.get("/artwork/unknown").status)
        val token = "Bearer " + container.serverSettings.generateApiToken()
        val work = Work("ol-OL893414W", Kind.BOOK, "Dune", image = image)
        val change = Change(Operation.SAVE, work.key, Entry(work), revision = 0)
        val saved = phone.post("/api/v1/media/change") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(Change.serializer(), change))
        }
        assertEquals(HttpStatusCode.OK, saved.status)
        val dir = tmp.root.resolve("library-cache/artwork")
        withTimeout(4000) { while (dir.listFiles().orEmpty().none { it.extension == "png" }) delay(10) }
        val shelf = phone.get("/api/v1/media") { header(HttpHeaders.Authorization, token) }
        val etag = shelf.headers[HttpHeaders.ETag]!!
        assertEquals(HttpStatusCode.NotModified, phone.get("/api/v1/media") {
            header(HttpHeaders.Authorization, token); header(HttpHeaders.IfNoneMatch, etag)
        }.status)
        assertEquals("/titles/${work.key}", web.get("/media?key=${work.key}").headers[HttpHeaders.Location])
        val details = web.get("/titles/${work.key}").bodyAsText()
        assertEquals(1, details.split("src=\"$url\"").size - 1)
        assertTrue(web.get("/library?category=book").bodyAsText().contains(url))
        assertFalse(details.contains("https://covers.openlibrary.org/"))
        val art = web.get(url)
        assertEquals("image/png", art.headers[HttpHeaders.ContentType])
        assertTrue(art.headers[HttpHeaders.CacheControl]!!.contains("private"))
        assertTrue(cover.contentEquals(art.bodyAsBytes()))
        assertTrue(cover.contentEquals(phone.get("/api/v1$url") { header(HttpHeaders.Authorization, token) }.bodyAsBytes()))
        // A new logical edit gets a new opId; reusing the previous opId would be treated as a transport retry.
        container.repository.changeShelf(change.copy(opId = java.util.UUID.randomUUID().toString(), revision = 1, entry = Entry(work, progress = 42)))
        assertEquals(HttpStatusCode.OK, phone.get("/api/v1/media") {
            header(HttpHeaders.Authorization, token); header(HttpHeaders.IfNoneMatch, etag)
        }.status)
        assertEquals(1, providerCalls.size)
        assertEquals(null, providerCalls.single().header("Authorization"))
        container.repository.clearAll()
        assertFalse(dir.exists())
    }

    @Test
    fun `web and Android manage validated server credentials without disclosing keys`() = app {
        val web = browser()
        val mobile = browser()
        val route = "/settings/integrations"
        val api = "/api/v1/integrations"
        assertEquals(HttpStatusCode.Found, web.get(route).status)
        assertEquals(HttpStatusCode.Unauthorized, mobile.get(api).status)
        assertEquals(HttpStatusCode.Unauthorized, mobile.post(api).status)
        web.setUpOwner()
        val token = "Bearer " + container.serverSettings.generateApiToken()
        suspend fun state(): IntegrationState {
            val result = mobile.get(api) { header(HttpHeaders.Authorization, token) }
            val text = result.bodyAsText()
            assertFalse(text.contains("private"))
            return container.json.decodeFromString(IntegrationState.serializer(), text)
        }
        suspend fun save(change: IntegrationEdit) = mobile.post(api) {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(IntegrationEdit.serializer(), change))
        }
        val series = Work("maze-44933", Kind.SERIES, "Severance", imdb = "tt11280740")
        container.repository.changeShelf(Change(Operation.SAVE, series.key, Entry(series, notes = "PRIVATE-NOTES"), revision = 0))
        val detail = "/titles/maze-44933"
        val reviews = "/media?key=maze-44933&opinions=1"
        assertEquals(detail, web.get("/media?key=maze-44933").headers[HttpHeaders.Location])
        val empty = web.get(detail) { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(empty.contains("Conectar TMDB o Trakt"))
        assertTrue(empty.contains("https://www.imdb.com/title/tt11280740/reviews/"))
        assertFalse(empty.contains("https://letterboxd.com/search/Severance/"))
        assertTrue(web.get("$route?work=ol-OL893414W") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("/titles/ol-OL893414W"))
        assertTrue(web.get("$route?work=maze-44933") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("Volver a la ficha"))
        // Verify English locale renders consistent English UI on the same media route too.
        assertTrue(web.get(detail).bodyAsText().contains("Connect TMDB or Trakt"))
        assertEquals(HttpStatusCode.Forbidden, web.submitForm(route, parameters {
            append("action", "key"); append("provider", "OPENROUTER"); append("secret", "test-router-private"); append("revision", "0")
        }) { header(HttpHeaders.Origin, "https://example.org") }.status)
        assertTrue(providerCalls.isEmpty())
        val connected = web.submitForm(route, parameters {
            append("action", "key"); append("provider", "OPENROUTER"); append("secret", "test-router-private"); append("revision", "0")
        })
        assertEquals(HttpStatusCode.Found, connected.status)
        assertEquals(setOf(Integration.OPENROUTER), state().saved)
        val rejected = save(IntegrationEdit(1, Integration.OPENROUTER, "bad-private-key"))
        assertEquals(HttpStatusCode.UnprocessableEntity, rejected.status)
        assertFalse(rejected.bodyAsText().contains("bad-private-key"))
        assertEquals(1L, state().revision)
        assertEquals(HttpStatusCode.OK, save(IntegrationEdit(1, Integration.TMDB, "test-tmdb-private")).status)
        val fast = web.get(detail) { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(fast.contains("Severance") && fast.contains("hx-trigger=\"load\""))
        val html = web.get(reviews) {
            header("HX-Request", "true")
            header(HttpHeaders.AcceptLanguage, "es")
        }.bodyAsText()
        assertFalse(html.contains("s-hero"))
        assertFalse(html.contains("<!DOCTYPE html>"))
        assertTrue(html.contains("Una serie excelente"))
        assertTrue(html.contains("Beautiful shots"))
        assertTrue(web.get(detail) { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("Beautiful shots"))
        assertTrue(html.contains("Español (1)") && html.contains("Inglés (1)"))
        val english = web.get("$detail?language=en") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(english.contains("Beautiful shots"))
        assertFalse(english.contains("Una serie excelente"))
        assertFalse(html.contains("Analizar opiniones con IA"))
        assertTrue(providerCalls.none { it.url.encodedPath.endsWith("completions") })
        assertEquals(HttpStatusCode.UnprocessableEntity, save(IntegrationEdit(1, Integration.TMDB, remove = true)).status)
        assertEquals(HttpStatusCode.OK, save(IntegrationEdit(2, summaries = setOf("tmdb"))).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, save(IntegrationEdit(3, summaries = setOf("unknown"))).status)
        val analyzePost = web.submitForm("/media/analyze", parameters { append("key", series.key) }) {
            header(HttpHeaders.AcceptLanguage, "es")
        }
        assertEquals(HttpStatusCode.SeeOther, analyzePost.status)
        val redirectLocation = requireNotNull(analyzePost.headers[HttpHeaders.Location])
        val summarized = web.get(redirectLocation.substringBefore('#')) { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(summarized.contains("Buen ritmo [1]"))
        val completion = providerCalls.single { it.url.encodedPath.endsWith("completions") }
        val body = okio.Buffer().apply { completion.body!!.writeTo(this) }.readUtf8()
        assertTrue(body.contains("openrouter/free"))
        assertTrue(body.contains("Una serie excelente"))
        assertFalse(body.contains("PRIVATE-NOTES"))
        assertEquals("Bearer test-router-private", completion.header("Authorization"))
        assertTrue(providerCalls.filter { it.url.host == "api.themoviedb.org" }.all { it.header("Authorization") == "Bearer test-tmdb-private" })
        assertEquals(HttpStatusCode.OK, save(IntegrationEdit(3, Integration.TRAKT, "test-trakt-private")).status)
        assertEquals("test-trakt-private", providerCalls.last().header("trakt-api-key"))
        val book = Work("ol-OL893414W", Kind.BOOK, "Dune", isbn = "9780441172719")
        container.repository.changeShelf(Change(Operation.SAVE, book.key, Entry(book), revision = 0))
        suspend fun bookReviews() = web.get("/media?key=${book.key}&opinions=1") {
            header("HX-Request", "true")
            header(HttpHeaders.AcceptLanguage, "es")
        }.bodyAsText()
        assertTrue(bookReviews().contains("Conectar Hardcover"))
        assertEquals(HttpStatusCode.UnprocessableEntity, save(IntegrationEdit(4, Integration.HARDCOVER, "bad-hardcover-key")).status)
        assertEquals(HttpStatusCode.OK, save(IntegrationEdit(4, Integration.HARDCOVER, "Bearer test-hardcover-private")).status)
        assertTrue(Integration.HARDCOVER in state().saved)
        assertFalse(bookReviews().contains("Conectar Hardcover"))
        assertTrue(providerCalls.any { it.url.host == "api.hardcover.app" && okio.Buffer().apply { it.body!!.writeTo(this) }.readUtf8().contains("9780441172719") })
        val reloaded = Integrations(container.serverSettings, container.settings, container.config, container.http, container.clock)
        assertEquals(state(), reloaded.status())
        assertFalse(web.get(route).bodyAsText().contains("-private"))
        assertFalse(mobile.get("/api/v1/library") { header(HttpHeaders.Authorization, token) }.bodyAsText().contains("-private"))
        assertFalse(tmp.root.resolve("server.preferences_pb").readBytes().decodeToString().contains("-private"))
        assertTrue(tmp.root.resolve("integrations.key").isFile)
        assertEquals(HttpStatusCode.OK, save(IntegrationEdit(5, Integration.OPENROUTER, remove = true)).status)
        assertFalse(container.integrations.lookup(Lookup()).modelAvailable)
        assertTrue(state().summaries.isEmpty())
        web.post("/settings/sign-out")
        assertTrue(container.integrations.status().saved.isEmpty())
        assertEquals(HttpStatusCode.Unauthorized, mobile.get(api) { header(HttpHeaders.Authorization, token) }.status)
    }

    @Test
    fun `a saga leads the search and its volumes come with every title`() = app {
        val web = browser()
        web.setUpOwner()
        sagaVolumes = true
        suspend fun fragment(url: String) = web.get(url) { header("HX-Request", "true"); header(HttpHeaders.AcceptLanguage, "es") }
        val query = "q=${"crónica asesino reyes".encodeURLParameter()}&kind=BOOK"
        assertTrue("the search doesn't wait for the saga", web.get("/explore?$query").bodyAsText().contains("hx-get=\"/explore/sagas?q="))
        assertFalse(web.get("/explore").bodyAsText().contains("/explore/sagas"))
        val page = fragment("/explore/sagas?$query").bodyAsText()
        assertTrue(page.contains("Saga · Crónica del asesino de reyes"))
        assertTrue(page.indexOf("1. Volumen 1") in 0 until page.indexOf("2. Volumen 2"))
        val second = requireNotNull(Regex("/titles/(ol-OL2W~[a-f0-9-]+)").find(page)).groupValues[1]
        val title = web.get("/titles/$second") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(title.contains("<h1>Volumen 2</h1>"))
        assertTrue("the page doesn't wait for other catalogs", title.contains("hx-get=\"/titles/$second/related\""))

        suspend fun related(key: String) = fragment("/titles/$key/related")
        val rows = related(second).bodyAsText()
        assertFalse(rows.contains("<html"))
        assertTrue(rows.contains("Estás aquí"))
        val first = requireNotNull(Regex("/titles/(ol-OL8479867W~[a-f0-9-]+)").find(rows)).groupValues[1]
        assertEquals("reopening it keeps the same links", rows, related(second).bodyAsText())

        val work = requireNotNull(container.media.resolve(first))
        container.repository.changeShelf(Change(Operation.SAVE, work.key, Entry(work, Stage.DONE), revision = container.repository.shelf.value.revision))
        val saved = related(second).bodyAsText()
        assertTrue(saved.contains("En tu biblioteca · Terminado"))
        assertTrue("a saved volume opens its own page", saved.contains("href=\"/titles/ol-OL8479867W\""))

        assertEquals("/titles/$second", web.get("/titles/$second/related").headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, related("ol-OL404W").status)
        val game = container.repository.items.first().first().appId
        assertTrue(web.get("/games/$game").bodyAsText().contains("hx-get=\"/titles/owned-$game/related\""))
        assertEquals(HttpStatusCode.OK, related("owned-$game").status)
    }

    @Test
    fun `a book saved without a description gets it after the page opens`() = app {
        val web = browser()
        web.setUpOwner()
        suspend fun open(url: String) = web.get(url) { header("HX-Request", "true") }.bodyAsText()
        for (work in listOf(Work("ol-OL27448W", Kind.BOOK, "The Lord of the Rings"), Work("ol-OL5W", Kind.BOOK, "Told", description = "Already here"))) {
            container.repository.changeShelf(Change(Operation.SAVE, work.key, Entry(work), revision = container.repository.shelf.value.revision))
        }
        val page = open("/titles/ol-OL27448W")
        assertTrue(page.contains("Looking for a description…"))
        assertTrue(page.contains("/media?key=ol-OL27448W&amp;opinions=1&amp;about=1"))
        val late = open("/media?key=ol-OL27448W&opinions=1&about=1")
        assertTrue(late, late.contains("""<div id="title-about" hx-swap-oob="true"><p>One ring &amp; a long walk</p></div>"""))
        val again = open("/titles/ol-OL27448W")
        assertTrue("known by now, so it comes with the page", again.contains("One ring &amp; a long walk") && !again.contains("title-about"))
        val told = open("/titles/ol-OL5W")
        assertTrue(told.contains("Already here") && !told.contains("title-about") && !told.contains("about=1"))
    }

    @Test
    fun `search tabs isolate editions and saving reuses the same tracking record`() = app {
        val web = browser()
        web.setUpOwner()
        val key = "ol-OL8479867W"
        suspend fun search(q: String): String {
            assertTrue(web.get("/media?tab=SEARCH&kind=BOOK&q=$q").headers[HttpHeaders.Location]!!.startsWith("/explore?"))
            val page = web.get("/explore?kind=BOOK&q=$q").bodyAsText()
            return requireNotNull(Regex("$key~[a-f0-9-]+").find(page)).value
        }
        suspend fun save(preview: String) {
            val result = web.submitForm("/media/change", parameters {
                append("revision", container.repository.shelf.value.revision.toString())
                append("op", "SAVE"); append("key", preview); append("progress", "24")
                append("stage", "ACTIVE"); append("notes", "Keep this")
            }) { header(HttpHeaders.Referrer, "http://localhost/titles/$preview") }
            assertEquals(HttpStatusCode.Found, result.status)
            assertEquals("/titles/$key", result.headers[HttpHeaders.Location])
        }
        val spanish = search("El%20nombre%20del%20viento")
        val english = search("The%20Name%20of%20the%20Wind")
        val es = web.get("/titles/$spanish").bodyAsText()
        assertTrue(es.contains("<h1>El nombre del viento</h1>"))
        assertTrue(es.contains("value=\"$spanish\""))
        assertTrue(web.get("/titles/$english").bodyAsText().contains("<h1>The Name of the Wind</h1>"))
        save(english)
        val before = container.repository.shelf.value.entries.getValue(key)
        assertTrue(before.work.image!!.endsWith("/123-M.jpg"))
        val preview = web.get("/titles/$spanish").bodyAsText()
        assertTrue(preview.contains("<h1>El nombre del viento</h1>"))
        assertTrue(preview.contains("Keep this"))
        assertTrue(web.get("/titles/$key").bodyAsText().contains("<h1>The Name of the Wind</h1>"))
        assertEquals(before, container.repository.shelf.value.entries.getValue(key))
        save(spanish)
        val after = container.repository.shelf.value.entries.values.single()
        assertEquals("El nombre del viento", after.work.title)
        assertTrue(after.work.image!!.endsWith("/122-M.jpg"))
        assertEquals(24, after.progress)
        assertEquals("Keep this", after.notes)
    }

    @Test
    fun `web and Android share media, list membership and progress with stale write protection`() = app {
        val web = browser()
        val mobile = browser()
        assertEquals(HttpStatusCode.Found, web.get("/media").status)
        assertEquals(HttpStatusCode.Unauthorized, mobile.get("/api/v1/media").status)
        web.setUpOwner()
        val bearer = "Bearer " + container.serverSettings.generateApiToken()
        suspend fun state(): Shelf {
            val result = mobile.get("/api/v1/media") { header(HttpHeaders.Authorization, bearer) }
            return container.json.decodeFromString(Shelf.serializer(), result.bodyAsText())
        }
        suspend fun save(change: Change) = mobile.post("/api/v1/media/change") {
            header(HttpHeaders.Authorization, bearer)
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(Change.serializer(), change))
        }
        assertEquals("/", web.get("/media").headers[HttpHeaders.Location])
        assertTrue(web.get("/") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("Ciencia ficción en menos de dos horas"))
        assertTrue(web.get("/").bodyAsText().contains("Sci-fi I can finish in under two hours"))
        // Owned games found in Explore open their game page.
        assertTrue(web.follow("/media?tab=SEARCH&kind=GAME&q=Portal") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("href=\"/games/620\""))
        val add = web.submitForm("/media/change", parameters {
            append("revision", "0"); append("op", "SAVE"); append("kind", "BOOK"); append("manual", "1")
            append("title", "Dune <script>alert(1)</script>"); append("genres", "Ciencia ficción")
        })
        assertEquals(HttpStatusCode.Found, add.status)
        val book = state().entries.values.single()
        val key = book.work.key
        val changed = Change(Operation.SAVE, key, book.copy(progress = 200, stage = Stage.ACTIVE, rating = 9.5), revision = 1)
        assertEquals(HttpStatusCode.OK, save(changed).status)
        // Replaying the exact same opId is a safe idempotent retry (e.g. lost response).
        assertEquals(HttpStatusCode.OK, save(changed).status)
        // A genuinely NEW operation with a stale revision is still refused with 422.
        assertEquals(HttpStatusCode.UnprocessableEntity, save(changed.copy(opId = java.util.UUID.randomUUID().toString())).status)
        val html = web.get("/titles/$key") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(html, html.contains("p. 200"))
        assertTrue(html.contains("9.5"))
        assertFalse(html.contains("<script>alert"))
        assertEquals(HttpStatusCode.OK, save(Change(Operation.CREATE, name = "Next", revision = 2)).status)
        val list = state().lists.single().id
        for ((i, id) in listOf(key, "owned-620").withIndex()) {
            assertEquals(HttpStatusCode.OK, save(Change(Operation.ADD, id, list = list, revision = i + 3L)).status)
        }
        assertEquals("/lists?list=$list", web.get("/media?tab=LISTS&list=$list").headers[HttpHeaders.Location])
        val mixed = web.get("/lists?list=$list") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText()
        assertTrue(mixed.contains("Dune"))
        assertTrue(mixed.contains("Portal 2"))
        assertTrue(web.follow("/media?tab=STATS") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("Página 200"))
        assertTrue(web.follow("/media?tab=SHELF&kind=BOOK") { header(HttpHeaders.AcceptLanguage, "es") }.bodyAsText().contains("Dune"))
        val snapshot = mobile.get("/api/v1/library") { header(HttpHeaders.Authorization, bearer) }
        assertEquals(state(), container.json.decodeFromString(LibrarySnapshot.serializer(), snapshot.bodyAsText()).shelf)
        assertEquals(HttpStatusCode.Forbidden, web.submitForm("/media/change", parameters {
            append("revision", "5"); append("op", "REMOVE"); append("key", key)
        }) { header(HttpHeaders.Origin, "https://example.org") }.status)
        assertEquals(HttpStatusCode.NotFound, web.follow("/media?key=missing").status)
        // An unknown category is ignored rather than failing the page.
        assertEquals(HttpStatusCode.OK, web.get("/explore?kind=INVALID").status)
        assertEquals(5L, state().revision)
        container.repository.clearEnrichment()
        assertEquals(5L, state().revision)
        container.repository.clearAll()
        assertEquals(Shelf(), state())
    }

    @Test
    fun `signed-out visitors are sent to the sign-in page`() = app {
        val client = browser()
        val home = client.get("/")
        assertEquals(HttpStatusCode.Found, home.status)
        assertEquals("/login", home.headers[HttpHeaders.Location])
        assertTrue(client.get("/login").bodyAsText().contains("Sign in through Steam"))
        assertEquals(HttpStatusCode.Found, client.get("/settings").status)
    }

    @Test
    fun `sign-in goes to Steam and comes back to this server`() = app {
        val redirect = browser().get("/auth/steam")
        val location = redirect.headers[HttpHeaders.Location].orEmpty()
        assertTrue(location, location.startsWith("https://steamcommunity.com/openid/login?"))
        assertTrue(location, location.contains("openid.return_to=" + "http://localhost/auth/steam/callback".encodeURLParameter()))
    }

    @Test
    fun `signing in and entering the API key shows the library`() = app {
        val client = browser()
        client.setUpOwner()

        assertEquals(HttpStatusCode.OK, client.get("/").status)
        val library = client.get("/library?category=game").bodyAsText()
        listOf("Hollow Knight", "Portal 2", "Hades").forEach { assertTrue(it, library.contains(it)) }
        assertTrue(library, Regex("""id="shelf-count">3\b""").containsMatchIn(library))
        assertEquals(1, backend.openIdChecks.get())
    }

    @Test
    fun `a wrong API key keeps the setup page with a message`() = app {
        val client = browser()
        client.signIn()
        val response = client.submitForm("/setup", parameters { append("api_key", "not-a-key") })
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        assertTrue(response.bodyAsText().contains("32 letters and numbers"))
        assertEquals(null, container.settings.account.first())
    }

    @Test
    fun `once set up, other Steam accounts can't sign in`() = app {
        browser().setUpOwner()

        val stranger = browser()
        val response = stranger.signIn(SampleLibrary.OTHER_STEAM_ID)
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(response.bodyAsText().contains("belongs to another Steam account"))
        assertEquals("/login", stranger.get("/").headers[HttpHeaders.Location])
    }

    @Test
    fun `a sign-in response can't be replayed, requires browser state, and Steam has to confirm it`() = app {
        // Direct callback without initiating /auth/steam in this browser is rejected (prevents login fixation).
        val uninitiated = FakeOpenId.callbackUrl("http://localhost/auth/steam/callback", SampleLibrary.STEAM_ID).removePrefix("http://localhost")
        assertEquals("/login?error=state", browser().get(uninitiated).headers[HttpHeaders.Location])

        // Even with a valid state cookie, replaying the same Steam nonce is rejected.
        val client = browser()
        val start = client.get("/auth/steam")
        val returnTo = start.headers[HttpHeaders.Location]!!.toHttpUrl().queryParameter("openid.return_to")!!
        val callback = FakeOpenId.callbackUrl(returnTo, SampleLibrary.STEAM_ID).toHttpUrl()
        val path = callback.encodedPath + "?" + callback.encodedQuery
        assertEquals("/setup", client.get(path).headers[HttpHeaders.Location])
        val replay = client.get(path)
        assertTrue(replay.headers[HttpHeaders.Location].orEmpty().startsWith("/login?error="))

        backend.openIdValid = false
        val forged = browser().signIn()
        assertEquals("/login?error=verify", forged.headers[HttpHeaders.Location])
    }

    @Test
    fun `filters and search in the URL narrow the list`() = app {
        val client = browser()
        client.setUpOwner()

        // Old games library URLs on "/" open the same games in the unified Library.
        assertEquals("/library?category=game&play=unplayed", client.get("/?play=unplayed").headers[HttpHeaders.Location])
        val unplayed = client.follow("/?play=unplayed").bodyAsText()
        assertTrue(unplayed.contains("Hades"))
        assertFalse(unplayed.contains("Hollow Knight"))
        assertTrue(unplayed, unplayed.contains("1 of 3"))

        val search = client.follow("/?q=portal").bodyAsText()
        assertTrue(search.contains("Portal 2"))
        assertFalse(search.contains("Hades"))
        val librarySearch = client.get("/library?category=game&q=portal").bodyAsText()
        assertTrue(librarySearch.contains("Portal 2"))
        assertFalse(librarySearch.contains("Hades"))

        val fragment = client.get("/library/more?category=game&q=portal&offset=0").bodyAsText()
        assertTrue(fragment.contains("Portal 2"))
        assertFalse(fragment.contains("Hades"))

        // The old "random game" link picks from the same games in the unified Library.
        val random = client.get("/random?q=portal")
        assertEquals(HttpStatusCode.Found, random.status)
        assertEquals("/library/random?category=game&q=portal", random.headers[HttpHeaders.Location])
        assertEquals("/library/random?category=game", client.get("/random").headers[HttpHeaders.Location])
        assertEquals("/games/620", client.get("/library/random?category=game&q=portal").headers[HttpHeaders.Location])
    }

    @Test
    fun `a quick chip pushes the canonical URL and redraws the filters`() = app {
        val client = browser()
        client.setUpOwner()

        val response = client.get("/library?toggle=flip:play=unplayed&sort=name&sorted=name&desc=0") { header("HX-Request", "true") }
        assertEquals("/library?play=unplayed&sort=name", response.headers["HX-Push-Url"])
        val body = response.bodyAsText()
        assertTrue(body.contains("""id="shelf-filters-body" hx-swap-oob="true""""))
        assertTrue(body.contains("Hades"))
        assertFalse(body.contains("Hollow Knight"))
        // The view is remembered for a bare "/library".
        assertTrue(client.get("/library").bodyAsText().contains("1 of 3"))
        // An old quick-chip URL on "/" still applies its toggle on the way to the Library.
        val legacy = client.get("/?toggle=unplayed").headers[HttpHeaders.Location].orEmpty()
        assertTrue(legacy, legacy.startsWith("/library?category=game") && legacy.contains("play=unplayed"))
    }

    @Test
    fun `cross-site POSTs are refused`() = app {
        val client = browser()
        client.setUpOwner()
        assertEquals(HttpStatusCode.Forbidden, client.post("/sync") { header(HttpHeaders.Origin, "https://evil.example") }.status)
        assertEquals(HttpStatusCode.NoContent, client.post("/sync") { header(HttpHeaders.Origin, "http://localhost") }.status)
    }

    @Test
    fun `Heroic refresh updates both providers and skips malformed or empty caches`() = app {
        val client = browser()
        client.setUpOwner()
        val path = "/settings/libraries/heroic"
        assertTrue(client.get("/settings").bodyAsText().contains("Sync from Heroic"))
        client.submitForm("/settings/libraries/gog", parameters { append("games", "Fallout\t120") })
        val gogBefore = container.settings.importedGames.first().single()
        heroicCache.resolve("gog_library.json").writeText("""{"games":[{"title":"Fallout"},{"title":"The Witcher"}]}""")
        heroicCache.resolve("legendary_library.json").writeText("""{"library":[{"title":"Alan Wake 2"}]}""")

        val foreign = client.post(path) { header(HttpHeaders.Origin, "https://other.example") }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)
        assertEquals(listOf(gogBefore), container.settings.importedGames.first())
        val result = client.post(path).bodyAsText()
        assertTrue(result.contains("Updated Epic Games (1), GOG (2)."))
        val imported = container.settings.importedGames.first()
        assertEquals(gogBefore, imported.single { it.name == "Fallout" })
        assertEquals(LibrarySource.EPIC_GAMES, imported.single { it.name == "Alan Wake 2" }.source)
        assertFalse(imported.single { it.name == "The Witcher" }.playtimeKnown)

        heroicCache.resolve("legendary_library.json").writeText("""{"library":[{}]}""")
        heroicCache.resolve("gog_library.json").writeText("""{"games":[{"title":"Fallout"}]}""")
        val partial = client.post(path).bodyAsText()
        assertTrue(partial.contains("Updated GOG (1)."))
        assertTrue(partial.contains("No readable, non-empty Heroic library for Epic Games."))
        val afterPartial = container.settings.importedGames.first()
        assertEquals(setOf("Alan Wake 2", "Fallout"), afterPartial.map { it.name }.toSet())
        assertEquals(gogBefore, afterPartial.single { it.source == LibrarySource.GOG })

        heroicCache.resolve("gog_library.json").writeText("""{"games":[]}""")
        assertTrue(client.post(path).bodyAsText().contains("No readable, non-empty Heroic library for Epic Games, GOG."))
        assertEquals(afterPartial, container.settings.importedGames.first())
    }

    @Test
    fun `platform imports appear in the library and keep game details when updated`() = app {
        val client = browser()
        client.setUpOwner()

        val settings = client.get("/settings").bodyAsText()
        val sources = mapOf(
            "ubisoft_connect" to "Beyond Good & Evil",
            "gog" to "Hollow Knight",
            "epic_games" to "Alan Wake 2",
            "ea" to "Mass Effect Legendary Edition",
            "battle_net" to "Diablo IV",
            "playstation" to "Astro Bot",
            "nintendo_switch" to "Super Mario Odyssey",
        )
        for ((source, name) in sources) {
            val path = "/settings/libraries/$source"
            assertTrue(settings.contains(path))
            assertTrue(client.get(path).bodyAsText().contains("Save library"))
            val response = client.submitForm(path, parameters { append("games", name) })
            assertEquals("/settings#platform-libraries", response.headers[HttpHeaders.Location])
        }
        withTimeout(10_000) {
            while (container.repository.sync.value.running ||
                container.repository.items.first().any { !it.source.isSteam && it.store == null }
            ) delay(20)
        }
        assertEquals(10, container.repository.items.first().size)
        val imported = container.repository.items.first().single { it.source == LibrarySource.GOG }
        assertTrue(imported.appId < 0)
        assertEquals(367520, imported.steamAppId)
        val unmatched = container.repository.items.first().single { it.source == LibrarySource.PLAYSTATION }
        assertEquals(null, unmatched.steamAppId)

        val filtered = client.get("/library?category=game&source=gog").bodyAsText()
        assertTrue(filtered.contains("Hollow Knight"))
        assertTrue(filtered, filtered.contains("Playtime unknown"))
        // The imported game shows the matched Steam game's artwork, served locally.
        assertTrue(filtered.contains(artworkUrl("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/367520/header.jpg")))
        assertFalse(filtered.contains("Alan Wake 2"))
        assertTrue(filtered.contains("/games/${imported.appId}"))
        assertFalse(filtered.contains("/games/367520"))
        assertTrue(client.get("/library?category=game&source=gog&deck=verified").bodyAsText().contains("Hollow Knight"))
        assertFalse(client.get("/library?category=game&source=gog&play=unplayed").bodyAsText().contains("Hollow Knight"))
        assertTrue(client.get("/library?category=game&source=gog&proton=platinum").bodyAsText().contains("Hollow Knight"))
        assertTrue(client.follow("/?source=ea").bodyAsText().contains("Mass Effect Legendary Edition"))
        assertTrue(client.get("/library?category=game&source=battle_net").bodyAsText().contains("Diablo IV"))

        val gamePath = "/games/${imported.appId}"
        val matchedPage = client.get(gamePath).bodyAsText()
        assertTrue(matchedPage.contains("https://store.steampowered.com/app/367520"))
        assertTrue(matchedPage.contains("https://www.protondb.com/app/367520"))
        assertTrue(matchedPage.contains("https://steamdb.info/app/367520/"))
        assertFalse(client.get("/games/${unmatched.appId}").bodyAsText().contains("store.steampowered.com"))
        assertEquals(HttpStatusCode.OK, client.submitForm(gamePath + "/status", parameters { append("status", "finished") }).status)
        assertEquals(HttpStatusCode.OK, client.post(gamePath + "/hltb/none").status)

        val gogPath = "/settings/libraries/gog"
        val invalid = client.submitForm(gogPath, parameters { append("games", "Hollow Knight\t-80") })
        assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status)
        assertTrue(invalid.bodyAsText().contains("whole number of minutes"))
        assertTrue(client.get(gogPath).bodyAsText().contains("Hollow Knight"))
        assertFalse(container.settings.importedGames.first().single { it.source == LibrarySource.GOG }.playtimeKnown)

        val updated = client.submitForm(gogPath, parameters { append("games", "Hollow Knight\t120\r\nHollow Knight\t90") })
        assertEquals(HttpStatusCode.Found, updated.status)
        val entry = container.repository.items.first().single { it.source == LibrarySource.GOG }
        assertEquals(imported.appId, entry.appId)
        assertEquals(120, entry.game.playtimeForever)
        assertEquals(PlayStatus.FINISHED, entry.status)
        assertTrue(entry.hltb?.manual == true)
        assertEquals(HttpStatusCode.Forbidden, client.post("$gogPath/remove") {
            header(HttpHeaders.Origin, "https://other.example")
        }.status)
        assertEquals(HttpStatusCode.Found, client.post("$gogPath/remove").status)
        assertEquals(HttpStatusCode.NotFound, client.get(gamePath).status)
        assertEquals(9, container.repository.items.first().size)
    }

    @Test
    fun `the game page sets a status and fixes the HowLongToBeat match`() = app {
        val client = browser()
        client.setUpOwner()

        assertTrue(client.get("/games/367520").bodyAsText().contains("Your status"))
        assertEquals(HttpStatusCode.OK, client.submitForm("/games/367520/status", parameters { append("status", "finished") }).status)
        assertEquals(PlayStatus.FINISHED, container.repository.items.first().first { it.appId == 367520 }.status)

        val results = client.get("/games/367520/hltb/search?q=Hollow").bodyAsText()
        assertTrue(results, results.contains("Hollow Knight"))
        val hltbId = Regex("""<button[^>]*name="id"[^>]*value="(\d+)"""").find(results)!!.groupValues[1]
        val pick = client.submitForm("/games/367520/hltb/pick", parameters { append("id", hltbId) })
        assertEquals("""{"dialog-close":true}""", pick.headers["HX-Trigger"])
        val hltb = container.repository.items.first().first { it.appId == 367520 }.hltb!!
        assertTrue(hltb.manual)
        assertEquals(27.5 * 3600, hltb.mainSeconds.toDouble(), 1.0)

        assertEquals(HttpStatusCode.NotFound, client.get("/games/1").status)
    }

    @Test
    fun `imported games can be marked playing and given a playtime`() = app {
        val client = browser()
        client.setUpOwner()
        client.submitForm("/settings/libraries/playstation", parameters { append("games", "Shadow of the Colossus") })
        withTimeout(10_000) {
            while (container.repository.sync.value.running) delay(20)
        }
        val imported = container.repository.items.first().single { it.source == LibrarySource.PLAYSTATION }
        val path = "/games/${imported.appId}"
        val page = client.get(path).bodyAsText()
        assertTrue(page.contains("""Played</span><span class="s-big">Unknown<"""))
        assertTrue(page.contains("""value="playing""""))
        assertTrue(page.contains("Save playtime"))
        assertFalse(client.get("/games/367520").bodyAsText().contains("Save playtime"))

        val saved = client.submitForm(
            "$path/playtime",
            parameters {
                append("hours", "7")
                append("minutes", "30")
            },
        )
        assertEquals(HttpStatusCode.OK, saved.status)
        assertTrue(saved.bodyAsText().contains("7 h 30 min"))
        assertEquals(450, container.repository.items.first().single { it.appId == imported.appId }.game.playtimeForever)

        assertEquals(HttpStatusCode.OK, client.submitForm("$path/status", parameters { append("status", "playing") }).status)
        val playing = container.repository.items.first().single { it.appId == imported.appId }
        assertEquals(PlayStatus.PLAYING, playing.status)
        assertTrue(client.get("/library?category=game&play=playing").bodyAsText().contains("Shadow of the Colossus"))

        val cleared = client.submitForm("$path/playtime", parameters { append("clear", "1") })
        assertEquals(HttpStatusCode.OK, cleared.status)
        assertFalse(container.repository.items.first().single { it.appId == imported.appId }.game.playtimeKnown)

        val steam = client.submitForm("/games/367520/playtime", parameters { append("hours", "1"); append("minutes", "0") })
        assertEquals(HttpStatusCode.OK, steam.status)
        assertTrue(steam.headers["HX-Trigger"].orEmpty().contains("Playtime can only be set for imported games."))
        val invalid = client.submitForm("$path/playtime", parameters { append("hours", "1"); append("minutes", "90") })
        assertEquals(HttpStatusCode.OK, invalid.status)
        assertTrue(invalid.headers["HX-Trigger"].orEmpty().contains("Minutes must be between 0 and 59."))
        assertFalse(container.repository.items.first().single { it.appId == imported.appId }.game.playtimeKnown)
    }

    @Test
    fun `behind tailscale serve the session cookie is HTTPS-only and sign-in works`() {
        container.close()
        container = ServerContainer(ServerConfig(dataDir = tmp.newFolder(), allowHttp = false), httpClient = FakeBackend.routingClient(steam))
        app {
            val proxied: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
                header(HttpHeaders.Host, "raspberrypi.tail1234.ts.net")
                header("X-Forwarded-Host", "raspberrypi.tail1234.ts.net")
                header("X-Forwarded-Proto", "https")
            }
            val client = browser()
            // Plain HTTP is refused before going to Steam.
            assertEquals("/login?error=insecure", client.get("/auth/steam").headers[HttpHeaders.Location])

            val returnToBase = "https://raspberrypi.tail1234.ts.net/auth/steam/callback"
            val authStart = client.get("/auth/steam", proxied)
            val stateSetCookie = authStart.headers[HttpHeaders.SetCookie].orEmpty()
            assertTrue(
                stateSetCookie,
                stateSetCookie.contains("Secure") && stateSetCookie.contains("HttpOnly") && stateSetCookie.contains("SameSite=Lax"),
            )
            val stateCookieHeader = stateSetCookie.substringBefore(';')
            val steamRedirect = authStart.headers[HttpHeaders.Location].orEmpty()
            assertTrue(steamRedirect, steamRedirect.contains(returnToBase.encodeURLParameter()))
            val returnTo = steamRedirect.toHttpUrl().queryParameter("openid.return_to")!!
            assertTrue(returnTo.startsWith("$returnToBase?state="))
            val callback = FakeOpenId.callbackUrl(returnTo, SampleLibrary.STEAM_ID).removePrefix("https://raspberrypi.tail1234.ts.net")
            val signedIn = client.get(callback) {
                proxied()
                // Ktor's test client connects over plain http://localhost so HttpCookies strips Secure cookies;
                // behind tailscale serve the browser connects over HTTPS and sends the Secure state cookie.
                header(HttpHeaders.Cookie, stateCookieHeader)
            }
            assertEquals("/setup", signedIn.headers[HttpHeaders.Location])
            val cookie = signedIn.headers[HttpHeaders.SetCookie].orEmpty()
            assertTrue(cookie, cookie.contains("Secure") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax"))
        }
    }

    @Test
    fun `signing out forgets the account and the browser's session`() = app {
        val client = browser()
        client.setUpOwner()
        client.submitForm("/settings/libraries/gog", parameters { append("games", "Hollow Knight") })
        assertTrue(container.settings.importedGames.first().isNotEmpty())
        val response = client.post("/settings/sign-out")
        assertEquals("/login", response.headers["HX-Redirect"])
        assertEquals(null, container.settings.account.first())
        assertTrue(container.repository.items.first().isEmpty())
        assertEquals("/login", client.get("/").headers[HttpHeaders.Location])
    }

    @Test
    fun `mobile API exposes the library, saves edits shared with web, and respects token revocation`() = app {
        val web = browser()
        web.setUpOwner()
        web.submitForm("/settings/libraries/gog", parameters { append("games", "The Witcher\t90") })
        val gogId = container.repository.items.first().single { it.source == LibrarySource.GOG }.appId

        // Unauthenticated API requests get 401 rather than a redirect to /login.
        val api = createClient { followRedirects = false }
        assertEquals(HttpStatusCode.Unauthorized, api.get("/api/v1/library").status)

        // Create an access token from Settings; shown once in the HTML response with a copy action.
        val tokenPage = web.post("/settings/api-token").bodyAsText()
        val token = Regex("""id="api-token-value"[^>]*><code>([^<]+)</code>""").find(tokenPage)!!.groupValues[1]
        assertTrue(tokenPage.contains("""data-copy="$token""""))
        assertFalse(web.get("/settings").bodyAsText().contains(token))

        val libraryResponse = api.get("/api/v1/library") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, libraryResponse.status)
        val rawBody = libraryResponse.bodyAsText()
        assertFalse("API response must never leak the Steam Web API key", rawBody.contains(SampleLibrary.API_KEY))
        val snapshot = container.json.decodeFromString(LibrarySnapshot.serializer(), rawBody)
        assertEquals(SampleLibrary.STEAM_ID, snapshot.account.steamId)
        assertEquals(4, snapshot.games.size)
        assertTrue(snapshot.games.any { it.appId == gogId && it.name == "The Witcher" })

        // Updating status from mobile API updates the shared repository and is visible in the web app.
        val statusRes = api.put("/api/v1/games/367520/status") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(PlayStatusUpdate.serializer(), PlayStatusUpdate(PlayStatus.FINISHED)))
        }
        assertEquals(HttpStatusCode.NoContent, statusRes.status)
        assertEquals(PlayStatus.FINISHED, container.repository.items.first().single { it.appId == 367520 }.status)
        assertTrue(web.follow("/?play=beaten").bodyAsText().contains("Hollow Knight"))

        // Cross-site API write is still blocked.
        val crossSite = api.put("/api/v1/games/367520/status") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Origin, "https://evil.example")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(PlayStatusUpdate.serializer(), PlayStatusUpdate(PlayStatus.DROPPED)))
        }
        assertEquals(HttpStatusCode.Forbidden, crossSite.status)

        // HLTB search and manual pick via API.
        val searchBody = api.get("/api/v1/hltb/search?q=Hollow") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.bodyAsText()
        val hits = container.json.decodeFromString(ListSerializer(HltbGame.serializer()), searchBody)
        assertTrue(hits.isNotEmpty())
        val hltbRes = api.put("/api/v1/games/367520/hltb") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(HltbUpdate.serializer(), HltbUpdate(HltbAction.PICK, hits.first())))
        }
        assertEquals(HttpStatusCode.OK, hltbRes.status)
        val updatedHltb = container.json.decodeFromString(HltbResponse.serializer(), hltbRes.bodyAsText()).hltb
        assertTrue(updatedHltb?.manual == true)

        // Ensure-details and trigger sync endpoints.
        val ensureRes = api.post("/api/v1/games/620/ensure-details") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, ensureRes.status)
        assertTrue(container.json.decodeFromString(GameDetailsResponse.serializer(), ensureRes.bodyAsText()).store != null)

        assertEquals(
            HttpStatusCode.Accepted,
            api.post("/api/v1/sync") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
        )

        // Merging mobile overrides preserves existing server status/manual HLTB and adds missing ones.
        val mergeRes = api.post("/api/v1/overrides/merge") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                container.json.encodeToString(
                    UserOverridesImport.serializer(),
                    UserOverridesImport(
                        statuses = mapOf(367520 to PlayStatus.DROPPED, 620 to PlayStatus.HIDDEN),
                        manualHltb = listOf(HltbInfo(appId = 620, fetchedAt = 1_000, manual = true)),
                        imported = listOf(ImportedGameOverride(LibrarySource.GOG, "The Witcher", status = PlayStatus.FINISHED)),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, mergeRes.status)
        val merged = container.json.decodeFromString(LibrarySnapshot.serializer(), mergeRes.bodyAsText())
        assertEquals(PlayStatus.FINISHED, merged.statuses[367520]) // server wins
        assertEquals(PlayStatus.HIDDEN, merged.statuses[620]) // merged from mobile
        assertEquals(PlayStatus.FINISHED, merged.statuses[gogId]) // matched imported game by source + name
        assertTrue(merged.hltb.single { it.appId == 620 }.manual)

        // Revoking the token immediately blocks API access.
        assertEquals(HttpStatusCode.OK, web.post("/settings/api-token/revoke").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            api.get("/api/v1/library") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
        )
    }

    @Test
    fun `mobile API refuses plain HTTP when allowHttp is false`() {
        container.close()
        container = ServerContainer(ServerConfig(dataDir = tmp.newFolder(), allowHttp = false), httpClient = FakeBackend.routingClient(steam))
        runBlocking { container.settings.setAutoHltb(false) }
        app {
            val proxied: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
                header(HttpHeaders.Host, "raspberrypi.tail1234.ts.net")
                header("X-Forwarded-Host", "raspberrypi.tail1234.ts.net")
                header("X-Forwarded-Proto", "https")
            }
            val token = runBlocking {
                container.settings.saveAccount(Account(SampleLibrary.STEAM_ID, SampleLibrary.API_KEY, "Player", null, null))
                container.serverSettings.generateApiToken()
            }

            val api = createClient { followRedirects = false }
            assertEquals(
                HttpStatusCode.Unauthorized,
                api.get("/api/v1/library") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                api.get("/api/v1/library") {
                    proxied()
                    header(HttpHeaders.Authorization, "Bearer $token")
                }.status,
            )
            // Before the server has completed its initial Steam sync, override merge returns 503 so clients keep local overrides.
            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                api.post("/api/v1/overrides/merge") {
                    proxied()
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(container.json.encodeToString(UserOverridesImport.serializer(), UserOverridesImport(statuses = mapOf(367520 to PlayStatus.FINISHED))))
                }.status,
            )
        }
    }

    @Test
    fun `custom lists work on web, filter the library, and sync through the mobile API`() = app {
        val web = browser()
        web.setUpOwner()

        // Create a list on web the way the Lists page does: every list lives in the shelf.
        val createRes = web.submitForm("/media/change", parameters {
            append("op", "CREATE")
            append("name", "Play next")
            append("revision", container.repository.shelf.value.revision.toString())
        })
        assertEquals(HttpStatusCode.Found, createRes.status)
        assertTrue(web.get("/lists").bodyAsText().contains("Play next"))
        val listId = container.repository.lists.value.single().id

        // Add games from the game pages.
        val firstAdded = web.post("/games/367520/lists/$listId")
        assertEquals(HttpStatusCode.OK, firstAdded.status)
        val firstAddedBody = firstAdded.bodyAsText()
        assertTrue(firstAddedBody.contains("#1 of 1"))
        // Selected list chips use CSS ::before for their checkmark, never a duplicate inline check icon.
        assertFalse(firstAddedBody.contains("""aria-pressed="true"><svg class="icon" aria-hidden="true" focusable="false"><use href="#i-check"/>"""))
        val listPage = "/lists?list=$listId"
        assertEquals(HttpStatusCode.OK, web.post("/games/620/lists/$listId").status)
        assertEquals(listOf(367520, 620), container.repository.lists.value.single().appIds)

        // The Lists page ranks the games in order, with move/remove controls, under the active Lists nav item.
        val listsHtml = web.get(listPage).bodyAsText()
        assertTrue(listsHtml.contains("""<span class="s-rank">1</span>"""))
        assertTrue(listsHtml.indexOf("Hollow Knight") < listsHtml.indexOf("Portal 2"))
        // Every list lives in the shelf now, so its rows change through /media/change like any mixed list.
        assertTrue(listsHtml.contains("""action="/media/change""""))
        assertTrue(listsHtml.contains("""name="key" value="owned-620""""))
        assertTrue(listsHtml.contains("""name="op" value="UP""""))
        assertTrue(listsHtml.contains("""name="op" value="UNLINK""""))
        assertTrue(container.repository.shelf.value.lists.single().keys.containsAll(listOf("owned-367520", "owned-620")))
        assertTrue(listsHtml.contains("""href="/library?list=$listId&amp;visit=1""""))
        assertTrue(listsHtml.contains("""<a href="/lists" aria-current="page">"""))

        // Dragging a row sends its new position in one go.
        assertTrue(listsHtml.contains("""data-reorder="list-move""""))
        assertTrue(listsHtml.contains("""name="op" value="MOVE""""))
        suspend fun drag(to: String) = web.submitForm("/media/change", parameters {
            append("op", "MOVE")
            append("list", listId)
            append("key", "owned-620")
            append("value", to)
            append("revision", container.repository.shelf.value.revision.toString())
        })
        assertEquals(HttpStatusCode.Found, drag("0").status)
        assertEquals(listOf(620, 367520), container.repository.lists.value.single().appIds)
        assertFalse(drag("").status == HttpStatusCode.Found)
        assertEquals(HttpStatusCode.Found, drag("1").status)
        assertEquals(listOf(367520, 620), container.repository.lists.value.single().appIds)

        // Game-list form posts go back to the Lists page (htmx ones too), behind the CSRF guard.
        assertEquals(
            HttpStatusCode.Forbidden,
            web.submitForm("/lists/$listId/games/620/move", parameters { append("dir", "up") }) {
                header(HttpHeaders.Origin, "https://evil.example")
            }.status,
        )
        assertEquals(listOf(367520, 620), container.repository.lists.value.single().appIds)
        assertEquals(
            listPage,
            web.submitForm("/lists/$listId/games/620/move", parameters { append("dir", "up") }) {
                header("HX-Request", "true")
            }.headers[HttpHeaders.Location],
        )
        assertEquals(listOf(620, 367520), container.repository.lists.value.single().appIds)
        assertEquals(
            HttpStatusCode.BadRequest,
            web.submitForm("/lists/$listId/games/620/move", parameters { append("dir", "sideways") }).status,
        )

        // Move priority directly from the game detail page as well.
        val detailPage = web.get("/games/367520").bodyAsText()
        assertTrue(detailPage.contains("#2 of 2"))
        assertEquals(
            HttpStatusCode.OK,
            web.submitForm("/games/367520/lists/$listId/move", parameters { append("dir", "up") }).status,
        )
        assertEquals(listOf(367520, 620), container.repository.lists.value.single().appIds)
        assertEquals(
            HttpStatusCode.OK,
            web.submitForm("/games/367520/lists/$listId/move", parameters { append("dir", "down") }).status,
        )
        assertEquals(listOf(620, 367520), container.repository.lists.value.single().appIds)

        // Filter library by the custom list.
        val filtered = web.get("/library?list=$listId").bodyAsText()
        assertTrue(filtered.contains("Portal 2"))
        assertTrue(filtered.contains("Hollow Knight"))
        assertFalse(filtered.contains("Hades"))
        assertTrue(web.follow("/?list=$listId").bodyAsText().let { it.contains("Portal 2") && !it.contains("Hades") })

        // The list chip toggles the list filter on and off.
        val toggledOn = web.get("/library?toggle=flip:list=$listId") { header("HX-Request", "true") }
        assertEquals("/library?list=$listId", toggledOn.headers["HX-Push-Url"])
        val toggledOff = web.get("/library?list=$listId&toggle=flip:list=$listId") { header("HX-Request", "true") }
        assertFalse(toggledOff.headers["HX-Push-Url"].orEmpty().contains("list="))
        assertFalse(web.get("/?list=$listId&toggle_list=$listId").headers[HttpHeaders.Location].orEmpty().contains("list="))

        // Mobile API can create, edit, add/remove games, merge overrides, and delete lists.
        val token = runBlocking { container.serverSettings.generateApiToken() }
        val api = createClient { followRedirects = false }
        val apiCreated = api.post("/api/v1/lists") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(CreateListRequest.serializer(), CreateListRequest("Weekend")))
        }
        assertEquals(HttpStatusCode.Created, apiCreated.status)
        val weekend = container.json.decodeFromString(GameList.serializer(), apiCreated.bodyAsText())

        // Renaming a game list from the Lists page refuses a duplicate name with an error page, else goes back.
        val dupRename = web.submitForm("/lists/${weekend.id}/rename", parameters { append("name", "play next") })
        assertEquals(HttpStatusCode.UnprocessableEntity, dupRename.status)
        assertTrue(dupRename.bodyAsText().contains("/lists"))
        assertEquals(
            "/lists?list=${weekend.id}",
            web.submitForm("/lists/${weekend.id}/rename", parameters { append("name", "Weekend") }).headers[HttpHeaders.Location],
        )

        val added = api.put("/api/v1/lists/${weekend.id}/games/1145360") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, added.status)
        assertEquals(listOf(1145360), container.json.decodeFromString(GameList.serializer(), added.bodyAsText()).appIds)

        // Server-side move applies to the server's current list (preserving games added on web).
        assertEquals(HttpStatusCode.OK, web.post("/games/620/lists/${weekend.id}").status)
        val moved = api.post("/api/v1/lists/${weekend.id}/games/620/move") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(MoveGameRequest.serializer(), MoveGameRequest(-1)))
        }
        assertEquals(HttpStatusCode.OK, moved.status)
        assertEquals(listOf(620, 1145360), container.json.decodeFromString(GameList.serializer(), moved.bodyAsText()).appIds)
        assertEquals(
            HttpStatusCode.BadRequest,
            api.post("/api/v1/lists/${weekend.id}/games/620/move") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(MoveGameRequest.serializer(), MoveGameRequest(0)))
            }.status,
        )

        assertEquals(
            HttpStatusCode.OK,
            api.post("/api/v1/lists/${weekend.id}/reorder") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(ReorderListRequest.serializer(), ReorderListRequest(listOf(1145360, 620))))
            }.status,
        )
        assertEquals(listOf(1145360, 620), container.repository.lists.value.single { it.id == weekend.id }.appIds)

        val renamed = api.put("/api/v1/lists/${weekend.id}") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(UpdateListRequest.serializer(), UpdateListRequest(name = "Short Weekend")))
        }
        assertEquals(HttpStatusCode.OK, renamed.status)
        assertTrue(web.get("/lists").bodyAsText().contains("Short Weekend"))

        // Merging mobile list overrides appends missing games without clobbering server order.
        val mergeRes = api.post("/api/v1/overrides/merge") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                container.json.encodeToString(
                    UserOverridesImport.serializer(),
                    UserOverridesImport(
                        lists = listOf(
                            ListOverride("Play next", listOf(ListEntryOverride(appId = 1145360), ListEntryOverride(appId = 367520))),
                            ListOverride("Deck", listOf(ListEntryOverride(appId = 620))),
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, mergeRes.status)
        val mergedSnapshot = container.json.decodeFromString(LibrarySnapshot.serializer(), mergeRes.bodyAsText())
        assertEquals(listOf(620, 367520, 1145360), mergedSnapshot.lists.single { it.name == "Play next" }.appIds)
        assertEquals(listOf(620), mergedSnapshot.lists.single { it.name == "Deck" }.appIds)

        // Removing a game and deleting a list from the Lists page go back to it.
        assertEquals(
            "/lists?list=${weekend.id}",
            web.post("/lists/${weekend.id}/games/620/remove").headers[HttpHeaders.Location],
        )
        assertEquals(listOf(1145360), container.repository.lists.value.single { it.id == weekend.id }.appIds)
        val deck = mergedSnapshot.lists.single { it.name == "Deck" }
        assertEquals("/lists", web.post("/lists/${deck.id}/delete").headers[HttpHeaders.Location])
        assertFalse(container.repository.lists.value.any { it.id == deck.id })

        assertEquals(
            HttpStatusCode.NoContent,
            api.delete("/api/v1/lists/${weekend.id}") { header(HttpHeaders.Authorization, "Bearer $token") }.status,
        )
        assertFalse(container.repository.lists.value.any { it.id == weekend.id })
    }

    @Test
    fun `games can be hidden and restored directly from the main library view`() = app {
        val web = browser()
        web.setUpOwner()

        // Both list and grid views expose hide controls.
        val listHtml = web.get("/library?category=game&view=list").bodyAsText()
        assertTrue(listHtml.contains("""hx-post="/library/hide""""))
        assertTrue(listHtml, listHtml.contains("owned-367520"))
        val gridHtml = web.get("/library?category=game").bodyAsText()
        assertTrue(gridHtml.contains("""hx-post="/library/hide""""))

        // Set a non-default status first, so hiding can hand it back for Undo.
        assertEquals(
            HttpStatusCode.OK,
            web.submitForm("/games/367520/status", parameters { append("status", "finished") }).status,
        )

        // Hiding answers with the redrawn item, whose unhide button remembers the old status.
        val hideRes = web.submitForm("/library/hide", parameters {
            append("key", "owned-367520"); append("hidden", "true"); append("layout", "list")
        })
        assertEquals(HttpStatusCode.OK, hideRes.status)
        val hideBody = hideRes.bodyAsText()
        assertTrue(hideBody, hideBody.contains("""data-hidden="true""""))
        assertTrue(hideBody, hideBody.contains("restore") && hideBody.contains("FINISHED"))
        assertTrue(hideRes.headers["HX-Trigger"].orEmpty().contains("toast"))
        assertEquals(PlayStatus.HIDDEN, container.repository.items.first().single { it.appId == 367520 }.status)
        assertFalse(web.get("/library?category=game").bodyAsText().contains("Hollow Knight"))

        // With hidden titles shown, the game is still listed; unhiding with the remembered status restores it (Undo).
        val hiddenView = web.get("/library?category=game&hidden=1").bodyAsText()
        assertTrue(hiddenView.contains("Hollow Knight"))
        assertTrue(hiddenView.contains("""data-hidden="true""""))
        val undo = web.submitForm("/library/hide", parameters {
            append("key", "owned-367520"); append("hidden", "false"); append("restore", "FINISHED")
        })
        assertTrue(undo.bodyAsText().contains("""data-hidden="false""""))
        assertEquals(PlayStatus.FINISHED, container.repository.items.first().single { it.appId == 367520 }.status)
        assertEquals(
            HttpStatusCode.NotFound,
            web.submitForm("/library/hide", parameters { append("key", "owned-999999"); append("hidden", "true") }).status,
        )

        // The Library's hide button hides and restores in place, answering with the redrawn item.
        val hidden = web.submitForm("/library/hide", parameters {
            append("key", "owned-367520"); append("hidden", "true"); append("layout", "list")
        })
        assertEquals(HttpStatusCode.OK, hidden.status)
        assertTrue(hidden.bodyAsText().contains("""data-hidden="true""""))
        assertEquals(PlayStatus.HIDDEN, container.repository.items.first().single { it.appId == 367520 }.status)
        assertFalse(web.get("/library?category=game").bodyAsText().contains("Hollow Knight"))
        assertEquals(HttpStatusCode.Forbidden, web.submitForm("/library/hide", parameters {
            append("key", "owned-367520"); append("hidden", "false")
        }) { header(HttpHeaders.Origin, "https://evil.example") }.status)
        val restored = web.submitForm("/library/hide", parameters { append("key", "owned-367520"); append("hidden", "false") })
        assertTrue(restored.bodyAsText().contains("""data-hidden="false""""))
        // Without a status to give back, unhiding clears HIDDEN.
        assertEquals(null, container.repository.items.first().single { it.appId == 367520 }.status)
        assertTrue(web.get("/library?category=game").bodyAsText().contains("Hollow Knight"))
    }

    @Test
    fun `imported games support manual Steam search and alternative titles on web and mobile API`() = app {
        backend.storeCatalog = listOf(
            FakeGame(
                appId = 2840770,
                name = "Avatar: Frontiers of Pandora",
                deck = 2,
                protonTier = "gold",
                hltbMainHours = 22.0,
                releaseYear = 2023,
                developer = "Massive Entertainment",
            ),
        )
        val web = browser()
        web.setUpOwner()
        runBlocking {
            container.repository.importLibrary(LibrarySource.UBISOFT_CONNECT, "AFOP")
            container.repository.runSync(force = false)
        }
        val afop = runBlocking { container.repository.items.first().single { it.source == LibrarySource.UBISOFT_CONNECT } }

        // Unmatched imported game page shows Steam search and Alternative title cards.
        val initialPage = web.get("/games/${afop.appId}").bodyAsText()
        assertTrue(initialPage.contains("Search Steam"))
        assertTrue(initialPage.contains("Alternative title"))
        assertTrue(initialPage.contains("""id="steam-dialog""""))

        // Manual Steam search + pick attaches artwork, ProtonDB and store details.
        val searchHtml = web.get("/games/${afop.appId}/steam/search?q=Avatar").bodyAsText()
        assertTrue(searchHtml.contains("Avatar: Frontiers of Pandora"))
        assertTrue(searchHtml.contains("steam-match-art"))
        val pickRes = web.submitForm("/games/${afop.appId}/steam/pick", parameters { append("id", "2840770") })
        assertEquals(HttpStatusCode.OK, pickRes.status)
        val pickedHtml = pickRes.bodyAsText()
        assertTrue(pickedHtml.contains("Matched by you on Steam"))
        assertTrue(pickedHtml.contains("Wrong game?"))
        assertTrue(pickedHtml.contains(artworkUrl("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/2840770/header.jpg")))
        assertEquals(2840770, runBlocking { container.repository.item(afop.appId)?.steamAppId })

        // "Not on Steam" clears the match and ProtonDB; "Auto-match" removes manual override.
        val noneHtml = web.post("/games/${afop.appId}/steam/none").bodyAsText()
        assertTrue(noneHtml.contains("Marked as not on Steam."))
        assertEquals(null, runBlocking { container.repository.item(afop.appId)?.steamAppId })
        assertEquals(HttpStatusCode.OK, web.post("/games/${afop.appId}/steam/auto").status)
        assertFalse(runBlocking { container.repository.item(afop.appId)?.store?.manual == true })

        // Setting an alternative title renames display title and auto-matches Steam, ProtonDB and HLTB.
        val titledHtml = web.submitForm(
            "/games/${afop.appId}/title",
            parameters { append("title", "Avatar: Frontiers of Pandora") },
        ).bodyAsText()
        assertTrue(titledHtml.contains("Avatar: Frontiers of Pandora"))
        assertTrue(titledHtml.contains("Imported as AFOP"))
        assertTrue(titledHtml.contains(artworkUrl("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/2840770/header.jpg")))
        val updated = runBlocking { container.repository.item(afop.appId)!! }
        assertEquals(2840770, updated.steamAppId)
        assertEquals("Avatar: Frontiers of Pandora", updated.hltb?.name)

        // Library search matches both the alternative title and the original imported title.
        assertTrue(web.get("/library?q=Avatar").bodyAsText().contains("Avatar: Frontiers of Pandora"))
        assertTrue(web.get("/library?q=AFOP").bodyAsText().contains("Avatar: Frontiers of Pandora"))

        // Reset restores the original title.
        val resetHtml = web.submitForm("/games/${afop.appId}/title", parameters { append("reset", "1") }).bodyAsText()
        assertTrue(resetHtml.contains(">AFOP<"))
        assertEquals(null, runBlocking { container.repository.item(afop.appId)?.customTitle })

        // Mobile API parity: Steam search, Steam match update, and alternative title.
        val token = runBlocking { container.serverSettings.generateApiToken() }
        val api = createClient { followRedirects = false }
        val apiSearch = api.get("/api/v1/steam/search?q=Avatar") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, apiSearch.status)
        val matches = container.json.decodeFromString(ListSerializer(SteamStoreMatch.serializer()), apiSearch.bodyAsText())
        assertEquals(listOf(2840770), matches.map { it.appId })

        val apiPick = api.put("/api/v1/games/${afop.appId}/steam") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(SteamMatchUpdate.serializer(), SteamMatchUpdate(SteamMatchAction.PICK, matches.single())))
        }
        assertEquals(HttpStatusCode.OK, apiPick.status)
        val pickDetails = container.json.decodeFromString(GameDetailsResponse.serializer(), apiPick.bodyAsText())
        assertEquals(2840770, pickDetails.store?.steamAppId)
        assertTrue(pickDetails.store?.manual == true)
        assertTrue(pickDetails.proton != null)

        // Steam-native games reject manual Steam matching and alternative titles with 400.
        assertEquals(
            HttpStatusCode.BadRequest,
            api.put("/api/v1/games/367520/steam") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(SteamMatchUpdate.serializer(), SteamMatchUpdate(SteamMatchAction.NONE)))
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            api.put("/api/v1/games/367520/title") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(CustomTitleUpdate.serializer(), CustomTitleUpdate("Other")))
            }.status,
        )

        // API alternative title updates snapshot and returns fresh metadata.
        val apiTitle = api.put("/api/v1/games/${afop.appId}/title") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(container.json.encodeToString(CustomTitleUpdate.serializer(), CustomTitleUpdate("Avatar: Frontiers of Pandora")))
        }
        assertEquals(HttpStatusCode.OK, apiTitle.status)
        val titleResp = container.json.decodeFromString(CustomTitleResponse.serializer(), apiTitle.bodyAsText())
        assertEquals("Avatar: Frontiers of Pandora", titleResp.customTitle)
        assertEquals("Avatar: Frontiers of Pandora", titleResp.hltb?.name)

        val snap = container.json.decodeFromString(
            LibrarySnapshot.serializer(),
            api.get("/api/v1/library") { header(HttpHeaders.Authorization, "Bearer $token") }.bodyAsText(),
        )
        assertEquals("Avatar: Frontiers of Pandora", snap.customTitles[afop.appId])
    }

    @Test
    fun `Steam games show a platform pill like other platforms, ratings work across web and API, and recommendations adapt`() = app {
        val web = browser()
        web.setUpOwner()

        // Steam games render the same neutral source pill as other platforms.
        val gamePageHtml = web.get("/games/367520").bodyAsText()
        assertTrue(gamePageHtml, Regex("""<p class="s-label">Game · [^<]*· Steam</p>""").containsMatchIn(gamePageHtml))

        // Game page displays rating control, syncs saves against metadata polls, and preserves unsaved edits across polls.
        assertTrue(gamePageHtml.contains("Your rating"))
        assertTrue(gamePageHtml.contains("""step="0.5""""))
        assertTrue(gamePageHtml.contains("""hx-post="/games/367520/rating""""))
        assertTrue(gamePageHtml.contains("""hx-sync="#game:drop""""))
        assertTrue(gamePageHtml.contains("""hx-disabled-elt="#game button[type='submit'], #game button[hx-post], dialog button[hx-post]""""))
        assertFalse(gamePageHtml.contains("""hx-preserve="true""""))
        val pollHtml = web.get("/games/367520?poll=1").bodyAsText()
        assertTrue(pollHtml.contains("""id="rating-card-367520" hx-preserve="true""""))
        val hollowKnight = runBlocking { container.repository.item(367520)!! }
        val loadingHtml = renderFragment {
            div { gameContent(hollowKnight, emptyMap(), emptyList(), setOf(367520), loading = true, now = 0L) }
        }
        assertTrue(loadingHtml.contains("""hx-get="/games/367520?poll=1""""))
        assertTrue(loadingHtml.contains("""hx-trigger="load delay:1500ms, game-poll-retry""""))
        assertTrue(loadingHtml.contains("""hx-sync="this:abort""""))

        assertEquals(
            HttpStatusCode.BadRequest,
            web.submitForm("/games/367520/rating", parameters { append("rating", "7.3") }).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            web.submitForm("/games/367520/rating", parameters { append("rating", "10.5") }).status,
        )

        val ratedRes = web.submitForm("/games/367520/rating", parameters { append("rating", "9.5") })
        assertEquals(HttpStatusCode.OK, ratedRes.status)
        assertEquals(9.5, runBlocking { container.repository.item(367520)?.rating })
        assertTrue(ratedRes.bodyAsText().contains("★ 9.5"))
        assertFalse(ratedRes.bodyAsText().contains("""hx-preserve="true""""))

        // Library filters and sorts by personal rating and shows the rating badge.
        val ratedOnly = web.get("/library?category=game&rating=at_least_9").bodyAsText()
        assertTrue(ratedOnly.contains("Hollow Knight"))
        assertFalse(ratedOnly.contains("Portal 2"))
        assertTrue(ratedOnly.contains("""<span class="s-badge">★ 9.5</span>"""))
        assertTrue(web.get("/library?category=game&sort=user_rating").bodyAsText().let { it.indexOf("Hollow Knight") < it.indexOf("Portal 2") })

        val unratedOnly = web.get("/library?category=game&rating=unrated").bodyAsText()
        assertFalse(unratedOnly.contains("Hollow Knight"))
        assertTrue(unratedOnly.contains("Hades"))

        // Recommendations page shows taste profile, eligible recommendations, and quick-rate preserves active filters.
        val recHtml = web.get("/recommendations").bodyAsText()
        assertTrue(recHtml.contains("Recommendations"))
        assertTrue(recHtml.contains("1 game rated · avg 9.5 / 10"))
        assertTrue(recHtml.contains("Hades"))
        assertTrue(recHtml.contains("% match"))
        assertTrue(recHtml.contains("""hx-include="#rec-filters""""))
        assertTrue(recHtml.contains("""<span class="pill neutral source-pill"><span>Steam</span></span>"""))

        // Quick-rate Portal 2 while active filters are included via #rec-filters.
        val quickRateRes = web.submitForm(
            "/recommendations/rate",
            parameters {
                append("appId", "620")
                append("rating", "8.5")
                append("mode", "unplayed")
                append("compat", "1")
            },
        ) { header("HX-Request", "true") }
        assertEquals(HttpStatusCode.OK, quickRateRes.status)
        assertEquals("/recommendations?mode=unplayed&compat=1", quickRateRes.headers["HX-Push-Url"])
        assertEquals(8.5, runBlocking { container.repository.item(620)?.rating })
        assertTrue(quickRateRes.bodyAsText().contains("2 games rated · avg 9 / 10"))

        // Clear rating from game page.
        val clearedRes = web.submitForm("/games/620/rating", parameters { append("clear", "1") })
        assertEquals(HttpStatusCode.OK, clearedRes.status)
        assertEquals(null, runBlocking { container.repository.item(620)?.rating })

        // Mobile API sets/clears/validates ratings and exposes them in library snapshot & overrides merge.
        val token = runBlocking { container.serverSettings.generateApiToken() }
        val api = createClient { followRedirects = false }
        assertEquals(
            HttpStatusCode.BadRequest,
            api.put("/api/v1/games/620/rating") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(RatingUpdate.serializer(), RatingUpdate(8.2)))
            }.status,
        )
        assertEquals(
            HttpStatusCode.NoContent,
            api.put("/api/v1/games/620/rating") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(container.json.encodeToString(RatingUpdate.serializer(), RatingUpdate(8.0)))
            }.status,
        )
        assertEquals(8.0, runBlocking { container.repository.item(620)?.rating })

        val mergeRes = api.post("/api/v1/overrides/merge") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                container.json.encodeToString(
                    UserOverridesImport.serializer(),
                    UserOverridesImport(ratings = mapOf(367520 to 5.0, 1145360 to 9.0)),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, mergeRes.status)
        val mergedSnap = container.json.decodeFromString(LibrarySnapshot.serializer(), mergeRes.bodyAsText())
        assertEquals(9.5, mergedSnap.ratings[367520]) // server wins
        assertEquals(8.0, mergedSnap.ratings[620])
        assertEquals(9.0, mergedSnap.ratings[1145360]) // merged from mobile
    }

    @Test
    fun `HTMX library requests return compact fragments, and web UX enhancements render cleanly`() = app {
        val web = browser()
        web.setUpOwner()

        // Full page includes color-scheme meta and a high-priority LCP image without lazy loading.
        val fullPage = web.get("/library?category=game&sort=name").bodyAsText()
        assertTrue(fullPage.contains("""<meta name="color-scheme" content="light dark">"""))
        assertTrue(fullPage, Regex("""<img [^>]*fetchpriority="high"""").containsMatchIn(fullPage))
        assertFalse(Regex("""<img [^>]*loading="lazy"[^>]*fetchpriority="high"""").containsMatchIn(fullPage))

        // Regular HTMX search/filter omits full document chrome and the filter drawer, keeping #shelf-results + OOB counts.
        val htmxSearch = web.get("/library?q=portal") { header("HX-Request", "true") }
        assertEquals(HttpStatusCode.OK, htmxSearch.status)
        assertEquals("HX-Request", htmxSearch.headers[HttpHeaders.Vary])
        val searchBody = htmxSearch.bodyAsText()
        assertFalse(searchBody.contains("<!DOCTYPE html>"))
        assertTrue(searchBody.contains("""id="shelf-results""""))
        assertTrue(searchBody.contains("""id="shelf-count" hx-swap-oob="true""""))
        assertTrue(searchBody, searchBody.contains("""id="shelf-filter-count" hx-swap-oob="true""""))
        assertFalse(searchBody.contains("""id="shelf-filters-body""""))
        assertTrue(searchBody.contains("Portal 2"))

        // History restore still receives the full HTML page.
        val restore = web.get("/library?q=portal") {
            header("HX-Request", "true")
            header("HX-History-Restore-Request", "true")
        }.bodyAsText()
        assertTrue(restore.contains("<!DOCTYPE html>"))

        // Game page: unified title header, high-priority cover art, closedby="any" dialog, and tag links into the Library.
        val gameHtml = web.get("/games/367520").bodyAsText()
        assertTrue(gameHtml.contains("""class="s-hero""""))
        assertTrue(gameHtml.contains("""fetchpriority="high""""))
        assertTrue(gameHtml.contains("""closedby="any""""))
        assertTrue(gameHtml.contains("""href="/library?genre="""))

        // Tag links from recommendations open that tag's games in the Library.
        val recHtml = web.get("/recommendations").bodyAsText()
        val tagHref = Regex("""href="(/library\?genre=[^"]+)" class="pill neutral tag-link"""").find(recHtml)!!.groupValues[1].replace("&amp;", "&")
        val tagPage = web.get(tagHref)
        assertEquals(HttpStatusCode.OK, tagPage.status)
        assertTrue(tagPage.bodyAsText().contains("id=\"shelf-results\""))

        // Settings page exposes the 3-state Appearance selector.
        val settingsHtml = web.get("/settings").bodyAsText()
        assertTrue(settingsHtml.contains("""data-theme-control"""))
        assertTrue(settingsHtml.contains("Appearance"))

        // The play filter exposes "Finished", its chip toggles it, and it matches only games marked finished.
        assertTrue(fullPage.contains("""<input type="checkbox" name="play" value="finished">"""))
        assertEquals(
            HttpStatusCode.OK,
            web.submitForm("/games/367520/status", parameters { append("status", "finished") }).status,
        )
        val finishedToggle = web.get("/library?toggle=flip:play=finished&view=list") { header("HX-Request", "true") }
        assertEquals(HttpStatusCode.OK, finishedToggle.status)
        assertEquals("/library?play=finished&view=list", finishedToggle.headers["HX-Push-Url"])
        val finishedBody = finishedToggle.bodyAsText()
        assertTrue(finishedBody.contains("""id="shelf-filters-body" hx-swap-oob="true""""))
        assertTrue(finishedBody.contains("""<input type="checkbox" name="play" value="finished" checked="checked">"""))
        assertTrue(finishedBody.contains("Hollow Knight"))
        assertFalse(finishedBody.contains("Portal 2"))
        assertFalse(finishedBody.contains("Hades"))
    }

    @Test
    fun `library API supports ETag conditional GET, invalid game status returns 400, and media 422 preserves typed notes`() = app {
        val web = browser()
        web.setUpOwner()

        // Invalid game status returns 400 Bad Request instead of silently resetting to automatic.
        assertEquals(
            HttpStatusCode.BadRequest,
            web.submitForm("/games/367520/status", parameters { append("status", "bogus") }).status,
        )

        // GET /api/v1/library returns ETag and honors If-None-Match with 304 Not Modified.
        val token = runBlocking { container.serverSettings.generateApiToken() }
        val api = createClient { followRedirects = false }
        val first = api.get("/api/v1/library") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, first.status)
        val etag = first.headers[HttpHeaders.ETag]
        assertTrue(!etag.isNullOrBlank())

        val notModified = api.get("/api/v1/library") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.IfNoneMatch, etag!!)
        }
        assertEquals(HttpStatusCode.NotModified, notModified.status)

        // A sync that finds nothing new moves only the time, which is sent along.
        container.settings.setLastLibrarySync(1_234_567_890_123L)
        val synced = api.get("/api/v1/library") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.IfNoneMatch, etag!!)
        }
        assertEquals(HttpStatusCode.NotModified, synced.status)
        assertEquals("1234567890123", synced.headers["X-OmniShelf-Last-Sync"])

        // After an edit, ETag changes and 200 OK is returned.
        assertEquals(
            HttpStatusCode.OK,
            web.submitForm("/games/367520/status", parameters { append("status", "finished") }).status,
        )
        val changed = api.get("/api/v1/library") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.IfNoneMatch, etag!!)
        }
        assertEquals(HttpStatusCode.OK, changed.status)
        assertFalse(etag == changed.headers[HttpHeaders.ETag])

        // Non-overlapping media edits succeed without false conflict, while stale edits to the same work
        // return 422 and preserve the user's typed notes inline.
        val baseRev = container.repository.shelf.value.revision
        val saveA = web.submitForm(
            "/media/change",
            parameters {
                append("op", Operation.SAVE.name)
                append("manual", "1")
                append("revision", baseRev.toString())
                append("kind", Kind.BOOK.name)
                append("title", "Dune")
                append("year", "1965")
                append("stage", Stage.ACTIVE.name)
                append("notes", "First save")
            },
        )
        assertEquals(HttpStatusCode.Found, saveA.status)
        val keyA = container.repository.shelf.value.entries.keys.single()

        // Edit a different work with the older baseRev -> allowed because targets do not overlap.
        val saveB = web.submitForm(
            "/media/change",
            parameters {
                append("op", Operation.SAVE.name)
                append("manual", "1")
                append("revision", baseRev.toString())
                append("kind", Kind.BOOK.name)
                append("title", "Foundation")
                append("year", "1951")
                append("stage", Stage.PENDING.name)
                append("notes", "Unrelated work")
            },
        )
        assertEquals(HttpStatusCode.Found, saveB.status)
        assertEquals(2, container.repository.shelf.value.entries.size)

        // Now submit a stale edit to keyA with baseRev -> 422 UnprocessableEntity preserving typed notes.
        val staleA = web.submitForm(
            "/media/change",
            parameters {
                append("op", Operation.SAVE.name)
                append("revision", baseRev.toString())
                append("key", keyA)
                append("stage", Stage.DONE.name)
                append("notes", "Do not lose my careful paragraph!")
            },
        )
        assertEquals(HttpStatusCode.UnprocessableEntity, staleA.status)
        val body = staleA.bodyAsText()
        assertTrue(body, body.contains("Do not lose my careful paragraph!"))
        assertTrue(body, body.contains("role=\"alert\""))

        // Accept-Language q-weights negotiate Spanish over lower-priority English and vice versa.
        val weightedEs = web.get("/") { header(HttpHeaders.AcceptLanguage, "fr-FR,es;q=0.9,en;q=0.8") }.bodyAsText()
        assertTrue(weightedEs.contains("<html lang=\"es\">"))
        val weightedEn = web.get("/") { header(HttpHeaders.AcceptLanguage, "es;q=0.1,en;q=0.9") }.bodyAsText()
        assertTrue(weightedEn.contains("<html lang=\"en\">"))
    }

    @Test
    fun `media change delta ack returns lightweight payload when up to date and falls back to full shelf when behind`() = app {
        val web = browser()
        web.setUpOwner()
        val token = runBlocking { container.serverSettings.generateApiToken() }
        val api = createClient { followRedirects = false }
        val json = container.json

        var localShelf = json.decodeFromString(
            Shelf.serializer(),
            api.get("/api/v1/media") { header(HttpHeaders.Authorization, "Bearer $token") }.bodyAsText(),
        )
        val bookA = manual(Kind.BOOK, "Hyperion", "1989", "Sci-Fi")
        val saveA = Change(Operation.SAVE, bookA.key, Entry(bookA, stage = Stage.ACTIVE), revision = localShelf.revision)
        val saveRes = api.post("/api/v1/media/change") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(MEDIA_DELTA_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(Change.serializer(), saveA))
        }
        assertEquals(HttpStatusCode.OK, saveRes.status)
        assertEquals("1", saveRes.headers[MEDIA_DELTA_HEADER])
        val ackSave = json.decodeFromString(ShelfChangeAck.serializer(), saveRes.bodyAsText())
        localShelf = localShelf.apply(saveA, emptySet(), ackSave.changedAt ?: 0L)
        assertEquals(container.repository.shelf.value, localShelf)
        assertEquals(container.repository.shelf.value.etag, localShelf.etag)

        // CREATE list also works via delta ack with server-chosen list ID.
        val createList = Change(Operation.CREATE, name = "Classics", revision = localShelf.revision)
        val createRes = api.post("/api/v1/media/change") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(MEDIA_DELTA_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(Change.serializer(), createList))
        }
        assertEquals(HttpStatusCode.OK, createRes.status)
        assertEquals("1", createRes.headers[MEDIA_DELTA_HEADER])
        val ackCreate = json.decodeFromString(ShelfChangeAck.serializer(), createRes.bodyAsText())
        assertTrue(!ackCreate.createdListId.isNullOrBlank())
        localShelf = localShelf.apply(createList, emptySet(), 0L, createdListId = ackCreate.createdListId)
        assertEquals(container.repository.shelf.value, localShelf)

        // Advance server independently, then send a non-conflicting edit with the older revision -> must fall back to full Shelf!
        val bookB = manual(Kind.BOOK, "Neuromancer", "1984", "Cyberpunk")
        container.repository.changeShelf(Change(Operation.SAVE, bookB.key, Entry(bookB), revision = localShelf.revision))

        val bookC = manual(Kind.BOOK, "Snow Crash", "1992", "Cyberpunk")
        val behindChange = Change(Operation.SAVE, bookC.key, Entry(bookC), revision = localShelf.revision)
        val fallbackRes = api.post("/api/v1/media/change") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(MEDIA_DELTA_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(Change.serializer(), behindChange))
        }
        assertEquals(HttpStatusCode.OK, fallbackRes.status)
        assertNull(fallbackRes.headers[MEDIA_DELTA_HEADER])
        val fullShelf = json.decodeFromString(Shelf.serializer(), fallbackRes.bodyAsText())
        assertEquals(container.repository.shelf.value, fullShelf)
        assertTrue(bookB.key in fullShelf.entries && bookC.key in fullShelf.entries)
    }

    /** DataStore refuses a file another store still holds, and lets go of it only once its last coroutine has ended. */
    @Test
    fun `a closed ServerContainer has let go of its files`() {
        val dir = tmp.newFolder("reopen")
        repeat(200) { round ->
            ServerContainer(ServerConfig(dataDir = dir, allowHttp = true)).use { c ->
                runBlocking { c.serverSettings.saveShelfView("round=$round") }
            }
        }
    }

    @Test
    fun `closing ServerContainer flushes pending debounced library prefs to disk`() {
        val dir = tmp.newFolder("prefs-flush")
        val c1 = ServerContainer(ServerConfig(dataDir = dir, allowHttp = true))
        val updated = dev.steamshelf.model.LibraryPrefs(
            filter = dev.steamshelf.model.LibraryFilter(playStates = setOf(dev.steamshelf.model.PlayStateFilter.UNPLAYED)),
        )
        c1.rememberLibraryPrefs(updated)
        assertEquals(updated, runBlocking { c1.currentLibraryPrefs() })
        // Close immediately before the 1s debounce fires; close() must flush to DataStore.
        c1.close()

        val c2 = ServerContainer(ServerConfig(dataDir = dir, allowHttp = true))
        try {
            assertEquals(updated, runBlocking { c2.currentLibraryPrefs() })
        } finally {
            c2.close()
        }
    }
}
