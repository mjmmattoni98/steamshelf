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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Only public artwork, never arbitrary URLs supplied through imported metadata or a redirect. */
object Artwork {
    private val book = Regex("/b/id/[0-9]+-[SML]\\.jpg")
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val sha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    internal class AcceptedUrl(val url: HttpUrl, val id: String)

    private val INVALID_URL = Any()
    private const val MAX_ACCEPTED_CACHE = 8_192
    private val acceptedCache = object : LinkedHashMap<String, Any>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>) = size > MAX_ACCEPTED_CACHE
    }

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

    fun id(url: HttpUrl): String {
        val digest = sha256.get()
        digest.reset()
        return encoder.encodeToString(digest.digest(url.toString().toByteArray()))
    }

    internal fun acceptAndId(raw: String): AcceptedUrl? {
        synchronized(acceptedCache) {
            acceptedCache[raw]?.let { cached ->
                return if (cached === INVALID_URL) null else cached as AcceptedUrl
            }
        }
        val parsed = raw.toHttpUrlOrNull()?.takeIf(::accepts)
        val result = parsed?.let { AcceptedUrl(it, id(it)) }
        synchronized(acceptedCache) {
            acceptedCache[raw] = result ?: INVALID_URL
        }
        return result
    }
}

/**
 * The library owns its covers. Searches and automatically imported game art share a bounded disk
 * cache: adding an already viewed work pins the same file, without another download or a copy.
 * Pinned artwork is also capped by [pinnedBudget] using LRU eviction (re-fetched on demand if evicted).
 */
class ArtworkStore(
    private val dir: File, client: OkHttpClient, private val scope: CoroutineScope,
    private val budget: Long = 128L * 1024 * 1024,
    private val pinnedBudget: Long = 256L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
    private val relay: suspend (String) -> Request? = { null },
) {
    private class CachedFile(val file: File, val size: Long)
    private class InFlightLoad(val generation: Long, val deferred: CompletableDeferred<File?>)

    private val http = client.newBuilder().cache(null).followRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()
    private val downloads = Semaphore(6)
    private val inFlight = ConcurrentHashMap<String, InFlightLoad>()
    private val disk = Mutex()
    private val files = LinkedHashMap<String, CachedFile>(128, .75f, true)
    private val retryAfter = LinkedHashMap<String, Long>()
    private var indexed = false
    private var transientBytes = 0L
    private var pinnedBytes = 0L
    private var pinned = emptySet<String>()
    private val pending = ArrayDeque<HttpUrl>()
    private val workers = mutableSetOf<Job>()
    @Volatile private var generation = 0L

    private fun index() {
        if (indexed) return
        val listed = dir.listFiles()
        if (listed != null && listed.isNotEmpty()) {
            class FileStat(val key: String, val file: File, val modified: Long, val size: Long)
            val stats = ArrayList<FileStat>(listed.size)
            for (file in listed) {
                if (file.extension == "tmp") {
                    file.delete()
                } else if (file.isFile) {
                    stats.add(FileStat(file.nameWithoutExtension, file, file.lastModified(), file.length()))
                }
            }
            stats.sortBy { it.modified }
            var tBytes = 0L
            var pBytes = 0L
            for (stat in stats) {
                files[stat.key] = CachedFile(stat.file, stat.size)
                if (stat.key in pinned) pBytes += stat.size else tBytes += stat.size
            }
            transientBytes = tBytes
            pinnedBytes = pBytes
        } else {
            transientBytes = 0L
            pinnedBytes = 0L
        }
        cleanupStaleStagingFiles()
        indexed = true
    }

    private fun cleanupStaleStagingFiles() {
        val stagingDir = dir.parentFile?.takeIf { it.isDirectory } ?: return
        val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        stagingDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(".omnishelf-art-") && f.name.endsWith(".tmp") && f.lastModified() < cutoff) {
                f.delete()
            }
        }
    }

    private fun trim() {
        val entries = files.iterator()
        while (transientBytes > budget && entries.hasNext()) {
            val (key, cached) = entries.next()
            if (key in pinned) continue
            transientBytes = (transientBytes - cached.size).coerceAtLeast(0L)
            entries.remove()
            cached.file.delete()
        }
        if (pinnedBytes > pinnedBudget) {
            val pinnedEntries = files.iterator()
            while (pinnedBytes > pinnedBudget && pinnedEntries.hasNext()) {
                val (key, cached) = pinnedEntries.next()
                if (key !in pinned) continue
                pinnedBytes = (pinnedBytes - cached.size).coerceAtLeast(0L)
                pinnedEntries.remove()
                cached.file.delete()
            }
        }
    }

    /** Called after a successful local write, a server snapshot, or a cold start. Never waits for HTTP. */
    suspend fun pin(shelf: Shelf) = withContext(Dispatchers.IO) {
        val urls = LinkedHashMap<String, HttpUrl>((shelf.entries.size * 4) / 3 + 1)
        for (entry in shelf.entries.values) {
            val raw = entry.work.image ?: continue
            val accepted = Artwork.acceptAndId(raw) ?: continue
            urls[accepted.id] = accepted.url
        }
        disk.withLock {
            if (indexed && pinned == urls.keys) return@withLock
            if (indexed) {
                for (id in pinned) {
                    if (id !in urls) {
                        val len = files[id]?.size ?: 0L
                        transientBytes += len
                        pinnedBytes = (pinnedBytes - len).coerceAtLeast(0L)
                    }
                }
                for (id in urls.keys) {
                    if (id !in pinned) {
                        val len = files[id]?.size ?: 0L
                        transientBytes = (transientBytes - len).coerceAtLeast(0L)
                        pinnedBytes += len
                    }
                }
            }
            pinned = urls.keys.toHashSet()
            index()
            trim()
            pending.clear()
            urls.forEach { (key, url) -> if (key !in files) pending.addLast(url) }
            // Keep 2 of the 6 download slots free for visible on-demand artwork, even on a large initial sync.
            // A second save updates the queue without cancelling a download already in progress.
            val start = generation
            while (workers.size < minOf(4, pending.size)) {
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
            inFlight.clear()
            files.clear()
            indexed = false
            retryAfter.clear()
            pinned = emptySet()
            transientBytes = 0
            pinnedBytes = 0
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
        while (true) {
            val cachedFile = disk.withLock {
                if (start != generation) return null
                index()
                files[id]?.let { cached ->
                    if (cached.file.length() in 1..MAX_BYTES) return@withLock cached.file
                    files.remove(id)
                    if (id in pinned) pinnedBytes = (pinnedBytes - cached.size).coerceAtLeast(0L)
                    else transientBytes = (transientBytes - cached.size).coerceAtLeast(0L)
                }
                if ((retryAfter[id] ?: 0) > clock()) return null
                null
            }
            if (cachedFile != null) return cachedFile

            val created = InFlightLoad(start, CompletableDeferred())
            val existing = inFlight.putIfAbsent(id, created)
            if (existing != null) {
                if (existing.generation != start) {
                    if (existing.generation < start) {
                        inFlight.remove(id, existing)
                        continue
                    }
                    // A clear() occurred and a newer generation is already downloading; do not evict it.
                    return null
                }
                return try {
                    existing.deferred.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }

            try {
                val result = fetchAndStore(url, id, start)
                created.deferred.complete(result)
                return result
            } catch (t: Throwable) {
                created.deferred.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(id, created)
            }
        }
    }

    private suspend fun fetchAndStore(url: HttpUrl, id: String, start: Long): File? {
        // Stream directly to a temp file outside the disk mutex to avoid buffering 4 MiB images in heap or stalling readers.
        var staged: StagedPicture? = null
        try {
            staged = try {
                downloads.withPermit { downloadToTemp(url, id, start) }
            } catch (_: IOException) {
                null
            }
            return disk.withLock {
                if (start != generation) return null
                if (staged == null) {
                    retryAfter[id] = clock() + 60_000
                    if (retryAfter.size > 1024) retryAfter.remove(retryAfter.keys.first())
                    return null
                }
                retryAfter.remove(id)
                try {
                    dir.mkdirs()
                    val file = File(dir, "$id.${staged.extension}")
                    Files.move(staged.tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    val old = files.put(id, CachedFile(file, staged.size))
                    val oldSize = old?.size ?: 0L
                    val delta = staged.size - oldSize
                    if (id in pinned) pinnedBytes = (pinnedBytes + delta).coerceAtLeast(0L)
                    else transientBytes = (transientBytes + delta).coerceAtLeast(0L)
                    trim()
                    file.takeIf { it.isFile }
                } catch (_: IOException) {
                    null
                }
            }
        } finally {
            staged?.tmp?.let { if (it.exists()) it.delete() }
        }
    }

    private class StagedPicture(val extension: String, val tmp: File, val size: Long)

    private suspend fun downloadToTemp(origin: HttpUrl, id: String, start: Long): StagedPicture? {
        if (start != generation) return null
        // A paired phone asks its own server first. Never follow a redirect with its bearer token.
        relay(Artwork.reference(origin))?.let { request ->
            http.newCall(request).await().use { response ->
                if (response.code != 404) return streamPicture(response, id, start)
            }
        }
        var url = origin
        repeat(5) {
            if (start != generation) return null
            val request = Request.Builder().url(url).header("User-Agent", "OmniShelf/1.0 (personal media catalog)").build()
            http.newCall(request).await().use { response ->
                if (!response.isRedirect) return streamPicture(response, id, start)
                val next = response.header("Location")?.let(url::resolve) ?: return null
                if (!Artwork.redirect(origin, next)) return null
                url = next
            }
        }
        return null
    }

    private fun streamPicture(response: okhttp3.Response, id: String, start: Long): StagedPicture? {
        if (start != generation) return null
        val body = response.body
        if (response.code != 200 || body.contentType()?.type != "image" || body.contentLength() > MAX_BYTES) return null
        // Stage outside [dir] so a concurrent clear() never has its deleted directory recreated mid-download.
        val stagingDir = dir.parentFile?.takeIf { it.isDirectory } ?: File(System.getProperty("java.io.tmpdir"))
        val tmp = File(stagingDir, ".omnishelf-art-$id-${System.nanoTime()}.tmp")
        var total = 0L
        val header = ByteArray(24)
        var headerLen = 0
        try {
            val buffer = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                tmp.outputStream().use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (headerLen < header.size) {
                            val take = minOf(read, header.size - headerLen)
                            System.arraycopy(buffer, 0, header, headerLen, take)
                            headerLen += take
                        }
                        total += read
                        if (total > MAX_BYTES) {
                            tmp.delete()
                            return null
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        if (headerLen < 24 || total < 24) {
            tmp.delete()
            return null
        }
        val extension = when {
            // Accept standard JPEG SOI magic (FF D8 FF); valid JPEGs may carry trailing padding after EOI.
            header[0] == 0xff.toByte() && header[1] == 0xd8.toByte() && header[2] == 0xff.toByte() -> "jpg"
            header[0] == 0x89.toByte() && header.decodeToString(1, 8) == "PNG\r\n\u001a\n" -> "png"
            header.decodeToString(0, 4) == "RIFF" && header.decodeToString(8, 12) == "WEBP" -> "webp"
            else -> {
                tmp.delete()
                return null
            }
        }
        return StagedPicture(extension, tmp, total)
    }

    private companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
    }
}
