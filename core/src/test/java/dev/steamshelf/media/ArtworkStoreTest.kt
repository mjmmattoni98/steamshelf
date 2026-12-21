package dev.steamshelf.media

import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.model.ServerConnection
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ArtworkStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val book = "https://covers.openlibrary.org/b/id/11481354-M.jpg".toHttpUrl()
    private val next = "https://covers.openlibrary.org/b/id/14627509-M.jpg".toHttpUrl()
    private val game = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/620/header.jpg".toHttpUrl()
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVQImWP8z8Dwn4GBgYGJAQoAHxcCAi5/y90AAAAASUVORK5CYII=")
    private val requests = CopyOnWriteArrayList<Request>()
    private fun client(reply: Response.Builder.(Request) -> Unit = {}) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("art")
                .body(png.toResponseBody("image/png".toMediaType())).apply { reply(request) }.build()
        }.build()

    private fun shelf(url: HttpUrl): Shelf {
        val work = Work("ol-OL893414W", Kind.BOOK, "Dune", image = url.toString())
        return Shelf(entries = mapOf(work.key to Entry(work)))
    }

    @Test fun previewIsPinnedOnceAndSurvivesRestartAndEviction() = runBlocking {
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client(), this, budget = png.size.toLong())
        val covers = List(12) { async { store.get(book) } }.awaitAll()
        val file = requireNotNull(covers.distinct().single())
        assertArrayEquals(png, file.readBytes())
        store.pin(shelf(book))
        store.pin(shelf(book).copy(revision = 42))
        assertEquals(1, requests.size)
        val preview = requireNotNull(store.get(next))
        assertNotNull(store.get(game))
        assertFalse(preview.exists())
        assertTrue(file.exists())
        val cold = ArtworkStore(dir, client(), this, budget = png.size.toLong())
        cold.pin(shelf(book))
        assertEquals(file, cold.get(book))
        assertEquals(1, requests.count { it.url == book })
        cold.pin(shelf(next))
        assertNotEquals(file, cold.get(next))
        assertNotNull(cold.get(game))
        assertFalse(file.exists())
    }

    @Test fun backfillsSavedBooksAndFollowsOnlyExpectedArchiveRedirects() = runBlocking {
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client { request ->
            when (request.url.host) {
                "covers.openlibrary.org" -> code(302).header("Location", "https://archive.org/download/m_covers_0011/cover.jpg")
                "archive.org" -> code(302).header("Location", "https://ia800505.us.archive.org/view_archive.php?file=cover.jpg")
            }
        }, this)
        store.pin(shelf(book))
        withTimeout(4000) { while (dir.listFiles().orEmpty().none { it.extension == "png" }) delay(10) }
        assertArrayEquals(png, store.get(book)!!.readBytes())
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.header("Authorization") == null })
    }

    @Test fun rejectsUnknownHostsBadRedirectsAndInvalidBodiesThenRetries() = runBlocking {
        var time = 0L
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client {
            when (requests.size) {
                1 -> code(302).header("Location", "https://example.net/archive.jpg")
                2 -> body("<html>error</html>".toResponseBody("image/png".toMediaType()))
                3 -> body((png + ByteArray(4 * 1024 * 1024)).toResponseBody("image/png".toMediaType()))
            }
        }, this, clock = { time })
        listOf("https://example.com/image.jpg", "https://covers.openlibrary.org.example.com/b/id/1-M.jpg",
            "https://archive.org/download/test", "http://covers.openlibrary.org/b/id/1-M.jpg",
            "https://covers.openlibrary.org:8443/b/id/1-M.jpg", "https://covers.openlibrary.org/admin").forEach {
            assertNull(store.get(it.toHttpUrl()))
            assertNull(Artwork.parse(Artwork.reference(it.toHttpUrl())))
        }
        assertTrue(requests.isEmpty())
        repeat(3) {
            assertNull(store.get(book))
            assertNull(store.get(book))
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            time += 61_000
        }
        assertArrayEquals(png, store.get(book)!!.readBytes())
        assertEquals(4, requests.size)
    }

    @Test fun pairedDeviceUsesAuthenticatedServerOnceAndDoesNotForwardToken() = runBlocking {
        val http = client { request ->
            if (request.url.host == "shelf.example" && request.url.encodedPath.endsWith(Artwork.reference(next))) {
                code(302).header("Location", book.toString())
            }
        }
        val server = ServerConnection("https://shelf.example/omni", "test-token")
        val api = ServerApi(http, Json)
        val store = ArtworkStore(folder.newFolder(), http, this) { api.artworkRequest(server, it) }
        repeat(3) { assertNotNull(store.get(book)) }
        assertNull(store.get(next))
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.url.host == "shelf.example" && it.header("Authorization") == "Bearer test-token" })
        assertTrue(requests.first().url.encodedPath.startsWith("/omni/api/v1/artwork/"))
    }

    @Test fun signOutWhileReadingNeverRestoresFiles() = runBlocking {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client {
            entered.countDown()
            resume.await(5, TimeUnit.SECONDS)
        }, this)
        val job = async(Dispatchers.IO) { store.get(book) }
        assertTrue(entered.await(4, TimeUnit.SECONDS))
        store.clear()
        resume.countDown()
        assertNull(job.await())
        assertFalse(dir.exists())
    }

    @Test fun cancellingFirstRequesterLetsAttachedWaiterRecover() = runBlocking {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val attempt = java.util.concurrent.atomic.AtomicInteger(0)
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client {
            if (attempt.incrementAndGet() == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
        }, this)
        val first = async(Dispatchers.IO) { store.get(book) }
        assertTrue(firstEntered.await(4, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { store.get(book) }
        // Let second attach to first's inFlight deferred before cancelling first.
        delay(50)
        first.cancel()
        releaseFirst.countDown()
        val result = second.await()
        assertNotNull(result)
        assertArrayEquals(png, result!!.readBytes())
    }

    @Test fun staleGenerationAfterClearDoesNotEvictNewerInFlightDownload() = runBlocking {
        val g0Entered = CountDownLatch(1)
        val releaseG0 = CountDownLatch(1)
        val g1Entered = CountDownLatch(1)
        val releaseG1 = CountDownLatch(1)
        val callNo = java.util.concurrent.atomic.AtomicInteger(0)
        val dir = folder.newFolder()
        val store = ArtworkStore(dir, client {
            when (callNo.incrementAndGet()) {
                1 -> {
                    g0Entered.countDown()
                    releaseG0.await(5, TimeUnit.SECONDS)
                }
                2 -> {
                    g1Entered.countDown()
                    releaseG1.await(5, TimeUnit.SECONDS)
                }
            }
        }, this)

        val g0 = async(Dispatchers.IO) { store.get(book) }
        assertTrue(g0Entered.await(4, TimeUnit.SECONDS))
        store.clear()

        // Start a fresh g1 download and coalesce a second g1 waiter while g0 is still unwinding.
        val g1Owner = async(Dispatchers.IO) { store.get(book) }
        assertTrue(g1Entered.await(4, TimeUnit.SECONDS))
        val g1Waiter = async(Dispatchers.IO) { store.get(book) }
        delay(40)
        releaseG0.countDown()
        assertNull(g0.await())
        releaseG1.countDown()
        val f1 = requireNotNull(g1Owner.await())
        val f2 = requireNotNull(g1Waiter.await())
        assertEquals(f1, f2)
        assertEquals(2, callNo.get()) // 1 aborted g0 + 1 coalesced g1
    }
}
