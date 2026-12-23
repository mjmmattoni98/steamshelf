package dev.steamshelf.server

import dev.steamshelf.media.Change
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import dev.steamshelf.server.fake.FakeBackend
import dev.steamshelf.server.fake.FakeOpenId
import dev.steamshelf.server.fake.SampleLibrary
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.time.Instant
import kotlin.system.exitProcess

/**
 * `./gradlew :server:smokeFixture --args=<empty folder>`: a signed-in server's data with games, media, ratings
 * and a list (`<folder>/data`), and the session cookie that opens it (`<folder>/cookie`).
 * tools/smoke-test-image.sh starts the real image on it, because every page worth checking needs an account.
 */
fun main(args: Array<String>) {
    val out = File(args.single())
    val dataDir = File(out, "data").apply { mkdirs() }
    val steam = MockWebServer()
    steam.dispatcher = FakeBackend(SampleLibrary.small)
    steam.start()
    val container = ServerContainer(
        ServerConfig(dataDir = dataDir, allowHttp = true, heroicCache = File(out, "no-heroic")),
        httpClient = FakeBackend.routingClient(steam),
    )
    // The key is saved with the data, so the image accepts the cookie signed here.
    val sessionKey = runBlocking { container.serverSettings.sessionKey() }

    testApplication {
        application { steamShelf(container, sessionKey) }
        val web = createClient {
            install(HttpCookies)
            followRedirects = false
        }
        val returnTo = requireNotNull(web.get("/auth/steam").headers[HttpHeaders.Location]).toHttpUrl()
            .queryParameter("openid.return_to")!!
        val callback = FakeOpenId.callbackUrl(returnTo, SampleLibrary.STEAM_ID).toHttpUrl()
        val signedIn = web.get(callback.encodedPath + "?" + callback.encodedQuery)
        val cookie = signedIn.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            .map { it.substringBefore(';') }.single { it.startsWith("steamshelf_session=") }
        File(out, "cookie").writeText(cookie)
        web.submitForm("/setup", parameters {
            append("api_key", SampleLibrary.API_KEY)
            append("language", "english")
            append("country", "US")
        })
        val repository = container.repository
        withTimeout(30_000) {
            while (repository.sync.value.running || repository.items.first().size < SampleLibrary.small.size) delay(50)
        }

        suspend fun change(op: Operation, key: String = "", entry: Entry? = null, list: String = "", name: String = "") =
            repository.changeShelf(Change(op, key, entry, list, name, repository.shelf.value.revision))

        val dune = Work("ol-OL893414W", Kind.BOOK, "Dune", 1965, "Frank Herbert", listOf("Science fiction"), total = 600)
        val severance = Work("maze-44933", Kind.SERIES, "Severance", 2022, minutes = 50, total = 19)
        change(Operation.SAVE, dune.key, Entry(dune, Stage.ACTIVE, progress = 212, rating = 8.5))
        change(Operation.SAVE, severance.key, Entry(severance, Stage.PENDING))
        // Something finished, so the diary and its year have dates to format in each language.
        val film = Work("wiki-1", Kind.MOVIE, "Heat", 1995, minutes = 170)
        change(Operation.SAVE, film.key, Entry(film, Stage.DONE, finished = Instant.parse("2026-03-02T12:00:00Z").toEpochMilli()))
        change(Operation.CREATE, name = "Play next")
        val list = repository.shelf.value.lists.single().id
        change(Operation.ADD, "owned-620", list = list)
        change(Operation.ADD, dune.key, list = list)
    }
    container.close()
    steam.close()
    // The HTTP client's idle threads would keep the process around for another minute.
    exitProcess(0)
}
