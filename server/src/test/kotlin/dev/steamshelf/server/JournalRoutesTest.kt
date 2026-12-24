package dev.steamshelf.server

import dev.steamshelf.data.Backup
import dev.steamshelf.media.*
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.fake.FakeBackend
import dev.steamshelf.server.fake.FakeOpenId
import dev.steamshelf.server.fake.SampleLibrary
import dev.steamshelf.shelf.open
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.ZoneOffset

/** Logging, dates, views, backups and imports on the web. */
class JournalRoutesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val steam = MockWebServer()
    private lateinit var container: ServerContainer
    private val dune = Work("ol-OL893414W", Kind.BOOK, "Dune", 1965, "Frank Herbert", total = 600)
    private val severance = Work("maze-44933", Kind.SERIES, "Severance", 2022, minutes = 50, total = 19, seasons = listOf(9, 10))
    private val film = Work("wiki-1", Kind.MOVIE, "Heat", 1995, minutes = 170)

    @Before fun setUp() {
        steam.dispatcher = FakeBackend(SampleLibrary.games)
        steam.start()
        container = ServerContainer(ServerConfig(dataDir = tmp.root, allowHttp = true), httpClient = FakeBackend.routingClient(steam))
        runBlocking { container.settings.setAutoHltb(false) }
    }

    @After fun tearDown() { container.close(); steam.close() }

    private val shelf get() = container.repository.shelf.value
    private suspend fun save(entry: Entry) =
        container.repository.changeShelf(Change(Operation.SAVE, entry.work.key, entry, revision = shelf.revision))

    private fun app(block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application { steamShelf(container, ByteArray(32) { it.toByte() }) }
        val web = createClient { install(HttpCookies); followRedirects = false }
        val returnTo = web.get("/auth/steam").headers[HttpHeaders.Location]!!.toHttpUrl().queryParameter("openid.return_to")!!
        val callback = FakeOpenId.callbackUrl(returnTo, SampleLibrary.STEAM_ID).toHttpUrl()
        web.get(callback.encodedPath + "?" + callback.encodedQuery)
        web.submitForm("/setup", parameters { append("api_key", SampleLibrary.API_KEY); append("language", "english"); append("country", "US") })
        withTimeout(10_000) { while (container.repository.sync.value.running || container.repository.items.first().size < 3) delay(20) }
        save(Entry(dune, Stage.ACTIVE, 212)); save(Entry(severance, Stage.ACTIVE, 9)); save(Entry(film))
        block(web)
    }

    private suspend fun HttpClient.form(path: String, vararg fields: Pair<String, String>, htmx: Boolean = false): HttpResponse =
        submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) { if (htmx) header("HX-Request", "true") }
    private fun undoId(response: HttpResponse) = Regex("\"id\":\"([^\"]+)\"").find(response.headers["HX-Trigger"]!!)!!.groupValues[1]

    @Test fun `one tap logs from Home and can be undone`() = app { web ->
        val home = web.get("/").bodyAsText()
        assertTrue(home.contains("Watched S2 · E1"))
        assertTrue("the page of a book is asked for", home.contains("name=\"count\" min=\"0\" max=\"600\"") || home.contains("max=\"600\""))
        val logged = web.form("/log", "key" to severance.key, "do" to "EPISODES", "count" to "1", "view" to "continue", htmx = true)
        assertEquals(2 to 1, shelf.entries.getValue(severance.key).let { it.season to it.progress })
        assertTrue(logged.bodyAsText(), logged.bodyAsText().contains("Watched S2 · E2"))
        assertEquals(HttpStatusCode.NoContent, web.form("/log/undo", "id" to undoId(logged)).status)
        assertEquals(1 to 9, shelf.entries.getValue(severance.key).let { it.season to it.progress })
        assertEquals("the history forgets it", 3, shelf.history.size)
        assertEquals(HttpStatusCode.Gone, web.form("/log/undo", "id" to undoId(logged)).status)

        web.form("/log", "key" to dune.key, "do" to "PAGE", "count" to "300", htmx = true)
        assertEquals(300, shelf.entries.getValue(dune.key).progress)
        val finished = web.form("/log", "key" to film.key, "do" to "FINISH", "count" to "1", "view" to "plan", htmx = true)
        assertTrue(finished.bodyAsText().contains("Rate it"))
        assertNotNull(shelf.entries.getValue(film.key).finished)
        val plain = web.form("/log", "key" to film.key, "do" to "AGAIN", "count" to "1")
        assertEquals("/titles/wiki-1", plain.headers[HttpHeaders.Location])
        assertEquals(1, shelf.entries.getValue(film.key).runs.size)
        assertEquals("nothing is lost when it can't be done", "none",
            web.form("/log", "key" to film.key, "do" to "EPISODES", "count" to "1", htmx = true).headers["HX-Reswap"])
        assertEquals(HttpStatusCode.BadRequest, web.form("/log", "key" to film.key, "do" to "DELETE", "count" to "1").status)
        assertEquals(HttpStatusCode.NotFound, web.form("/log", "key" to "nope", "do" to "FINISH", "count" to "1").status)
    }

    @Test fun `games log, keep notes and dates, and can be played again`() = app { web ->
        web.form("/log", "key" to "owned-620", "do" to "FINISH", "count" to "1", htmx = true)
        assertEquals(PlayStatus.FINISHED, container.repository.item(620)!!.status)
        web.form("/games/620/journal", "notes" to "PROTON_LOG=1 %command%", "started" to "2026-01-02", "finished" to "2026-02-03", "revision" to "${shelf.revision}")
        val log = shelf.gameLogs.getValue("owned-620")
        assertEquals(LocalDate.parse("2026-02-03").atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), log.finished)
        assertTrue(web.get("/library?q=PROTON_LOG").bodyAsText().let { it.contains("Portal 2") && it.contains("In your notes") })
        val page = web.get("/games/620").bodyAsText()
        assertTrue(page.contains("value=\"2026-02-03\""))
        assertTrue(page.contains("Play it again"))
        web.form("/games/620/again")
        assertEquals(PlayStatus.PLAYING, container.repository.item(620)!!.status)
        assertEquals(1, shelf.gameLogs.getValue("owned-620").runs.size)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.form("/games/620/journal", "notes" to "", "started" to "2026-05-01", "finished" to "2026-02-03", "revision" to "${shelf.revision}").status)
        assertTrue(web.get("/stats").bodyAsText().contains("href=\"/games/620\""))
    }

    @Test fun `review filters and AI summaries reach an owned game's reviews`() = app { web ->
        val filtered = web.get("/games/620?language=es&sort=date").bodyAsText()
        assertTrue(filtered.contains("/media?key=owned-620&amp;opinions=1&amp;language=es&amp;sort=date"))
        assertTrue(web.get("/games/620?ai=abc123").bodyAsText().contains("opinions=1&amp;ai=abc123"))
        assertFalse("only its own parameters", web.get("/games/620?evil=1").bodyAsText().contains("evil"))
        assertEquals("/games/620?language=es&sort=date", web.get("/media?key=owned-620&language=es&sort=date").headers[HttpHeaders.Location])
    }

    @Test fun `dates and lengths are edited on the title page`() = app { web ->
        web.form("/media/change", "op" to "SAVE", "key" to dune.key, "revision" to "${shelf.revision}", "stage" to "DONE", "progress" to "600",
            "rating" to "9", "notes" to "", "started" to "2026-03-01", "finished" to "2026-03-20", "return" to "title")
        val saved = shelf.entries.getValue(dune.key)
        assertEquals("2026-03-20", saved.finished?.let { dev.steamshelf.server.views.shelf.localDate(it).toString() })
        web.form("/titles/${dune.key}/details", "total" to "412", "revision" to "${shelf.revision}")
        assertEquals(412 to true, shelf.entries.getValue(dune.key).work.let { it.total to it.ownLength })
        assertEquals("and the dates stay", saved.finished, shelf.entries.getValue(dune.key).finished)
        web.form("/titles/${severance.key}/details", "minutes" to "45", "total" to "9, 10, 8", "revision" to "${shelf.revision}")
        assertEquals(listOf(9, 10, 8), shelf.entries.getValue(severance.key).work.seasons)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.form("/titles/${severance.key}/details", "total" to "many", "revision" to "${shelf.revision}").status)
        val mine = Work("manual-00000000-0000-0000-0000-000000000001", Kind.MOVIE, "Home video")
        save(Entry(mine))
        web.form("/titles/${mine.key}/details", "title" to "Holidays", "by" to "Dad", "year" to "2001", "genres" to "Family, Comedy", "minutes" to "35", "image" to "", "description" to "", "revision" to "${shelf.revision}")
        assertEquals(listOf("Holidays", "Dad", 2001, 35, 2), shelf.entries.getValue(mine.key).work.let { listOf(it.title, it.by, it.year, it.minutes, it.genres.size) })
        val stats = web.get("/stats?year=2026").bodyAsText()
        assertTrue(stats.contains("Your 2026"))
        assertTrue(stats.contains("20 days"))
    }

    @Test fun `views, pace and the next of a saga`() = app { web ->
        web.get("/library?category=book&time=short")
        val library = web.get("/library?category=book&visit=1").bodyAsText()
        assertTrue(library, library.contains("name=\"state\" form=\"save-view\" value=\"category=book\"") || Regex("<input[^>]*save-view[^>]*category=book").containsMatchIn(library))
        assertEquals("/library?category=book", web.form("/views", "name" to "Books", "state" to "category=book").headers[HttpHeaders.Location])
        assertEquals(setOf(Kind.BOOK), shelf.views.single().open()!!.filter.kinds)
        assertTrue(web.get("/library?view=grid").bodyAsText().contains("Books<span"))
        web.form("/views/delete", "id" to shelf.views.single().id)
        assertTrue(shelf.views.isEmpty())
        web.form("/settings/pace", "pages" to "80")
        assertEquals(80, shelf.pagesPerHour)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.form("/settings/pace", "pages" to "1").status)
        val next = UpNext("Dune", "Dune", 1, 6, Work("ol-OL2W", Kind.BOOK, "Dune Messiah", 1969), "2")
        val source = object : MediaProvider {
            override suspend fun lookup(input: Lookup) = Results()
            override suspend fun saga(work: Work) = if (work.key != dune.key) null else
                Related(Relation.SAGA, "Dune", listOf(dune, next.work), mapOf(dune.key to "1", next.work.key to "2"))
        }
        save(Entry(dune, Stage.DONE, 600))
        CatalogKeeper(container.repository, source, pauseMs = 0).refresh()
        val home = web.get("/").bodyAsText()
        assertTrue(home.contains("Dune Messiah"))
        assertEquals("/titles/ol-OL2W", web.form("/next", "key" to "ol-OL2W", "do" to "save").headers[HttpHeaders.Location])
        assertTrue("ol-OL2W" in shelf.entries)
    }

    private suspend fun HttpClient.upload(path: String, name: String, bytes: ByteArray, vararg fields: Pair<String, String>) =
        submitFormWithBinaryData(path, formData {
            fields.forEach { (k, v) -> append(k, v) }
            append("file", bytes, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"$name\"") })
        })

    @Test fun `a backup downloads, holds no secrets and restores`() = app { web ->
        save(Entry(film, Stage.DONE, rating = 8.0, notes = "Privado"))
        val file = web.get("/settings/backup")
        assertTrue(file.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment"))
        val text = file.bodyAsText()
        for (secret in listOf(SampleLibrary.API_KEY, SampleLibrary.STEAM_ID)) assertFalse(text.contains(secret, ignoreCase = true))
        container.json.decodeFromString(Backup.serializer(), text)
        container.repository.changeShelf(Change(Operation.REMOVE, film.key, revision = shelf.revision))
        assertEquals("/library", web.upload("/settings/restore", "b.json", text.toByteArray(), "mode" to "merge").headers[HttpHeaders.Location])
        assertEquals("Privado", shelf.entries.getValue(film.key).notes)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.upload("/settings/restore", "b.json", "{}".toByteArray(), "mode" to "replace").status)
        assertEquals(3, shelf.entries.size)
        val csv = web.get("/settings/library.csv").bodyAsText()
        assertTrue(csv.contains("Movies,Heat,"))
        assertTrue(csv.contains("Games,Portal 2,"))
    }

    @Test fun `an uploaded history is reviewed before it is saved`() = app { web ->
        // Wikipedia knows no such film. Without an answer the importer retries for 24 seconds and pauses instead.
        val backend = steam.dispatcher
        steam.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.url.encodedPath == "/w/api.php") MockResponse(body = "{}") else backend.dispatch(request)
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, web.upload("/settings/import", "x.csv", "hello".toByteArray()).status)
        val csv = "Date,Name,Year,Letterboxd URI,Rating\n1,Unknown film,2001,u,4\n"
        assertEquals("/settings/import", web.upload("/settings/import", "ratings.csv", csv.toByteArray()).headers[HttpHeaders.Location])
        val job = withTimeout(10_000) { container.importer.job.first { it!!.phase != ImportPhase.MATCHING }!! }
        assertEquals(ImportPhase.REVIEW, job.phase)
        val page = web.get("/settings/import").bodyAsText()
        assertEquals("nothing saved yet", 3, shelf.entries.size)
        assertTrue(page.contains("Unknown film"))
        web.form("/settings/import/apply", "id" to job.id, "missing" to "1")
        assertEquals(8.0, shelf.entries.values.single { it.work.title == "Unknown film" }.rating!!, .0)
        web.form("/settings/import/discard")
        assertNull(container.importer.job.value)
    }

    @Test fun `saving a title or finishing one wakes the catalog updates up`() = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            asked += url.host
            val body = if (url.host != "api.tvmaze.com") """{"results":{"bindings":[]}}""" else
                """{"status":"Ended","averageRuntime":40,"_embedded":{"episodes":[{"season":1,"number":1,"airstamp":"2020-01-01T00:00:00+00:00"}]}}"""
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        ServerContainer(ServerConfig(dataDir = tmp.newFolder(), allowHttp = true), httpClient = http).use { server ->
            server.startCatalogUpdates(checkEveryMillis = 600_000)
            val repository = server.repository
            repository.awaitLoaded()
            delay(300)
            val show = Work("maze-7", Kind.SERIES, "A show")
            repository.changeShelf(Change(Operation.SAVE, show.key, Entry(show, Stage.ACTIVE), revision = 0))
            val filled = withTimeout(10_000) { repository.shelf.first { it.entries.getValue(show.key).work.seasons.isNotEmpty() } }
            assertEquals(40, filled.entries.getValue(show.key).work.minutes)
            assertFalse("query.wikidata.org" in asked)
            repository.changeShelf(Change(Operation.SAVE, show.key, filled.entries.getValue(show.key).advance(), revision = filled.revision))
            withTimeout(10_000) { while ("query.wikidata.org" !in asked) delay(50) }
        }
    }

    @Test fun `every new page speaks both languages`() = app { web ->
        save(Entry(film, Stage.DONE, rating = 8.0))
        for (path in listOf("/", "/library", "/stats?year=${LocalDate.now().year}", "/titles/${severance.key}", "/titles/${dune.key}", "/games/620", "/lists", "/settings/import")) {
            for (language in listOf("es", "en")) {
                val page = web.get(path) { header(HttpHeaders.AcceptLanguage, language) }
                assertEquals("$language $path", HttpStatusCode.OK, page.status)
                val html = page.bodyAsText()
                assertTrue("$language $path", html.contains("<html lang=\"$language\""))
                // A browser drops a form inside another, and its button then submits the outer one.
                var open = 0
                for (tag in Regex("</?form\\b").findAll(html)) {
                    open += if (tag.value == "<form") 1 else -1
                    assertTrue("$language $path has a form inside a form", open in 0..1)
                }
            }
        }
    }

    @Test fun `the phone's API imports and backs up, and none of it is open to others`() = app { web ->
        val token = container.serverSettings.generateApiToken()
        suspend fun api(path: String, method: HttpMethod = HttpMethod.Get, body: ByteArray? = null) = web.request("/api/v1/$path") {
            this.method = method; header(HttpHeaders.Authorization, "Bearer $token"); if (body != null) setBody(body)
        }
        assertEquals("{}", api("import").bodyAsText())
        assertEquals(HttpStatusCode.UnprocessableEntity, api("import", HttpMethod.Post, "x".toByteArray()).status)
        val started = api("import", HttpMethod.Post, "Date,Name,Year,Letterboxd URI\n1,A film,2001,u\n".toByteArray())
        assertEquals(1, container.json.decodeFromString(ImportStatus.serializer(), started.bodyAsText()).job!!.total)
        assertEquals("{}", api("import", HttpMethod.Delete).bodyAsText())
        val backup = api("backup").bodyAsText()
        assertEquals(HttpStatusCode.NoContent, api("backup?replace=true", HttpMethod.Post, backup.toByteArray()).status)
        val stranger = createClient { followRedirects = false }
        for (path in listOf("/settings/backup", "/settings/library.csv", "/settings/import", "/api/v1/backup", "/api/v1/import"))
            assertTrue(path, stranger.get(path).status.value in listOf(302, 401))
        assertTrue(stranger.submitForm("/log", parameters { append("key", film.key); append("do", "FINISH"); append("count", "1") }).status.value in listOf(302, 401))
        val crossSite = web.submitForm("/log", parameters { append("key", film.key); append("do", "FINISH"); append("count", "1") }) { header(HttpHeaders.Origin, "https://evil.example") }
        assertEquals(HttpStatusCode.Forbidden, crossSite.status)
        assertEquals(Stage.PENDING, shelf.entries.getValue(film.key).stage)
    }

    @Test fun `old tabs can't overwrite newer edits`() = app { web ->
        val logged = web.form("/log", "key" to severance.key, "do" to "EPISODES", "count" to "1", "at" to "ACTIVE:1:9:0", htmx = true)
        save(shelf.entries.getValue(severance.key).copy(notes = "From another tab"))
        assertEquals(HttpStatusCode.Gone, web.form("/log/undo", "id" to undoId(logged)).status)
        assertEquals("From another tab", shelf.entries.getValue(severance.key).notes)
        val stale = web.form("/log", "key" to severance.key, "do" to "EPISODES", "count" to "1", "at" to "ACTIVE:1:9:0", htmx = true)
        assertEquals("not logged twice", 1, shelf.entries.getValue(severance.key).progress)
        assertTrue(stale.headers["HX-Trigger"]!!.contains("has changed"))
        val drawn = shelf.revision.toString()
        web.form("/games/620/journal", "notes" to "Second tab", "started" to "", "finished" to "", "revision" to drawn)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.form("/games/620/journal", "notes" to "First tab", "started" to "", "finished" to "", "revision" to drawn).status)
        assertEquals("Second tab", shelf.gameLogs.getValue("owned-620").notes)
        web.form("/titles/${dune.key}/details", "total" to "500", "revision" to drawn)
        assertEquals(HttpStatusCode.UnprocessableEntity, web.form("/titles/${dune.key}/details", "total" to "400", "revision" to drawn).status)
        assertEquals(500, shelf.entries.getValue(dune.key).work.total)
    }

    @Test fun `changing a game's status redraws its dates, and the pace reaches the title page`() = app { web ->
        val answer = web.form("/games/620/status", "status" to "finished", htmx = true).bodyAsText()
        assertTrue(answer.contains("#game-journal-dates"))
        val dates = answer.substringAfter("id=\"game-journal-dates\"").substringBefore("<textarea")
        assertTrue(dates.contains(LocalDate.now().toString()))
        assertTrue(dates.contains("Play it again"))
        container.repository.changeShelf(Change(Operation.PACE, value = 80, revision = shelf.revision))
        assertTrue(web.get("/titles/${dune.key}").bodyAsText().contains("80 pages"))
        web.form("/views", "name" to "Books", "state" to "category=book")
        fun selected(html: String) = Regex("<a[^>]*aria-current=\"true\"[^>]*>(?:(?!</a>).)*Books").containsMatchIn(html)
        assertTrue(selected(web.get("/library?category=book").bodyAsText()))
        val changed = web.get("/library?category=movie") { header("HX-Request", "true") }.bodyAsText()
        assertTrue(changed.contains("shelf-view-chips"))
        assertFalse(selected(changed))
    }
}
