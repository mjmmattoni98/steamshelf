package dev.steamshelf.media

import dev.steamshelf.data.net.await
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Only public artwork, never arbitrary URLs supplied through imported metadata or a redirect. */
object Artwork {
    private val book = Regex("/b/id/[0-9]+-[SML]\\.jpg")
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun accepts(url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.toString().length > 1024) return false
        val path = url.encodedPath
        return when (url.host) {
            "covers.openlibrary.org" -> book.matches(path)
            "image.tmdb.org" -> path.startsWith("/t/p/")
            "static.tvmaze.com" -> path.startsWith("/uploads/images/")
            "media.kitsu.app", "media.kitsu.io" -> path.startsWith("/anime/")
            "upload.wikimedia.org", "thumb.wikimedia.org" -> path.startsWith("/wikipedia/")
            "shared.akamai.steamstatic.com", "shared.fastly.steamstatic.com", "cdn.akamai.steamstatic.com" ->
                path.startsWith("/store_item_assets/steam/apps/") || path.startsWith("/steam/apps/")
            "howlongtobeat.com" -> path.startsWith("/games/")
            else -> false
        }
    }

    // Open Library sometimes serves a cover through a second redirect to an Internet Archive shard.
    internal fun redirect(origin: HttpUrl, next: HttpUrl): Boolean {
        if (next.host == origin.host) return accepts(next)
        return origin.host == "covers.openlibrary.org" && next.isHttps && next.port == 443 &&
            next.username.isEmpty() && next.password.isEmpty() &&
            (next.host == "archive.org" || next.host.endsWith(".archive.org")) &&
            (next.encodedPath.startsWith("/download/") || next.encodedPath == "/view_archive.php")
    }

    /** The path is stable across server restarts and changes when the provider changes the artwork. */
    fun reference(url: HttpUrl): String = encoder.encodeToString(url.toString().toByteArray())
    fun parse(reference: String): HttpUrl? {
        if (reference.length !in 1..1366) return null
        return runCatching { Base64.getUrlDecoder().decode(reference).decodeToString().toHttpUrlOrNull() }
            .getOrNull()?.takeIf(::accepts)
    }

    fun id(url: HttpUrl): String =
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(url.toString().toByteArray()))
}

/**
 * The library owns its covers. Searches and automatically imported game art share a bounded disk
 * cache: adding an already viewed work pins the same file, without another download or a copy.
 */
class ArtworkStore(
    private val dir: File, client: OkHttpClient, private val scope: CoroutineScope,
    private val budget: Long = 128L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
    private val relay: suspend (String) -> Request? = { null },
) {
    private val http = client.newBuilder().cache(null).followRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()
    private val downloads = Semaphore(6)
    private val locks = Array(128) { Mutex() }
    private val disk = Mutex()
    private val files = LinkedHashMap<String, File>(128, .75f, true)
    private val retryAfter = LinkedHashMap<String, Long>()
    private var indexed = false
    private var transientBytes = 0L
    private var pinned = emptySet<String>()
    private val pending = ArrayDeque<HttpUrl>()
    private val workers = mutableSetOf<Job>()
    @Volatile private var generation = 0L

    private fun index() {
        if (indexed) return
        dir.listFiles()?.sortedBy(File::lastModified)?.forEach { file ->
            if (file.extension == "tmp") file.delete()
            else if (file.isFile) files[file.nameWithoutExtension] = file
        }
        transientBytes = files.entries.sumOf { (key, file) -> if (key in pinned) 0L else file.length() }
        indexed = true
    }

    private fun trim() {
        val entries = files.iterator()
        while (transientBytes > budget && entries.hasNext()) {
            val (key, file) = entries.next()
            if (key in pinned) continue
            transientBytes -= file.length()
            entries.remove()
            file.delete()
        }
    }

    /** Called after a successful local write, a server snapshot, or a cold start. Never waits for HTTP. */
    suspend fun pin(shelf: Shelf) = withContext(Dispatchers.IO) {
        val urls = shelf.entries.values.mapNotNull { it.work.image?.toHttpUrlOrNull()?.takeIf(Artwork::accepts) }
            .associateBy(Artwork::id)
        disk.withLock {
            if (indexed && pinned == urls.keys) return@withLock
            if (indexed) {
                for (id in pinned - urls.keys) transientBytes += files[id]?.length() ?: 0L
                for (id in urls.keys - pinned) transientBytes -= files[id]?.length() ?: 0L
            }
            pinned = urls.keys
            index()
            trim()
            pending.clear()
            urls.forEach { (key, url) -> if (key !in files) pending.addLast(url) }
            // Keep the remaining slots available for visible artwork, even on a large initial sync.
            // A second save updates the queue without cancelling a download already in progress.
            val start = generation
            while (workers.size < minOf(2, pending.size)) {
                workers += scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        val next = disk.withLock {
                            if (generation != start || pending.isEmpty()) {
                                workers.remove(coroutineContext.job)
                                return@launch
                            }
                            pending.removeFirst()
                        }
                        load(next, start)
                    }
                }
            }
        }
    }

    /** Invalidate pending writes too, so sign-out cannot bring the previous account's files back. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        disk.withLock {
            generation++
            workers.forEach { it.cancel() }
            workers.clear()
            pending.clear()
            files.clear()
            indexed = false
            retryAfter.clear()
            pinned = emptySet()
            transientBytes = 0
            dir.deleteRecursively()
        }
    }

    suspend fun get(url: HttpUrl): File? {
        if (!Artwork.accepts(url)) return null
        val start = generation
        return withContext(Dispatchers.IO) { load(url, start) }
    }

    private suspend fun load(url: HttpUrl, start: Long): File? {
        val id = Artwork.id(url)
        return locks[(id.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            disk.withLock {
                if (start != generation) return null
                index()
                files[id]?.let { file ->
                    if (file.length() in 1..MAX_BYTES) return file
                    files.remove(id)
                }
                if ((retryAfter[id] ?: 0) > clock()) return null
            }
            val image = try { downloads.withPermit { download(url) } }
                catch (_: IOException) { null }
            disk.withLock {
                if (start != generation) return null
                if (image == null) {
                    retryAfter[id] = clock() + 60_000
                    if (retryAfter.size > 1024) retryAfter.remove(retryAfter.keys.first())
                    return null
                }
                retryAfter.remove(id)
                try {
                    dir.mkdirs()
                    val file = File(dir, "$id.${image.extension}")
                    val tmp = File(dir, "$id.tmp")
                    try {
                        tmp.writeBytes(image.bytes)
                        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } finally { tmp.delete() }
                    files[id] = file
                    if (id !in pinned) transientBytes += image.bytes.size
                    trim()
                    file.takeIf { it.isFile }
                } catch (_: IOException) { null }
            }
        }
    }

    private class Picture(val extension: String, val bytes: ByteArray)

    private suspend fun download(origin: HttpUrl): Picture? {
        // A paired phone asks its own server first. Never follow a redirect with its bearer token.
        relay(Artwork.reference(origin))?.let { request ->
            http.newCall(request).await().use { response ->
                if (response.code != 404) return picture(response)
            }
        }
        var url = origin
        repeat(5) {
            val request = Request.Builder().url(url).header("User-Agent", "OmniShelf/1.0 (personal media catalog)").build()
            http.newCall(request).await().use { response ->
                if (!response.isRedirect) return picture(response)
                val next = response.header("Location")?.let(url::resolve) ?: return null
                if (!Artwork.redirect(origin, next)) return null
                url = next
            }
        }
        return null
    }

    private fun picture(response: okhttp3.Response): Picture? {
        val body = response.body
        if (response.code != 200 || body.contentType()?.type != "image" || body.contentLength() > MAX_BYTES ||
            body.source().request(MAX_BYTES + 1)) return null
        val bytes = body.bytes()
        if (bytes.size < 24) return null
        val extension = when {
            bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
                && bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte() -> "jpg"
            bytes[0] == 0x89.toByte() && bytes.decodeToString(1, 8) == "PNG\r\n\u001a\n" -> "png"
            bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "webp"
            else -> return null
        }
        return Picture(extension, bytes)
    }

    private companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
    }
}
