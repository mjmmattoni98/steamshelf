package dev.steamshelf.media

import dev.steamshelf.data.net.await
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Artwork URL policy.
 *
 * [accepts] covers official allowlisted provider CDNs and path prefixes. [isCustomUrl] covers user-chosen
 * public HTTPS image URLs (https, port 443, non-root path, no userinfo/fragment, public host name / non-private
 * IP literal). [isSyntheticUploadUrl] covers locally stored user uploads on a reserved RFC 2606 `.invalid`
 * host that never goes over the network. [isAllowedUrl] is the union accepted by [parse] and [ArtworkStore.get].
 * Note that arbitrary public HTTPS hosts are only safe to fetch with [SafeArtworkDns] on the HTTP client,
 * which [ArtworkStore] installs by default so hostnames resolving to private/loopback IPs are rejected.
 */
object Artwork {
    private val book = Regex("/b/id/[0-9]+-[SML]\\.jpg")
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val sha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val UPLOAD_PATH = Regex("^/([0-9a-f]{64})\\.(jpg|png|webp)$")

    /** Reserved RFC 2606 host for user-uploaded bytes stored locally. Guaranteed never to resolve on the public DNS. */
    const val UPLOAD_HOST = "user-artwork.omnishelf.invalid"

    internal class AcceptedUrl(val url: HttpUrl, val id: String)

    private val INVALID_URL = Any()
    private const val MAX_ACCEPTED_CACHE = 8_192
    private val acceptedCache = object : LinkedHashMap<String, Any>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>) = size > MAX_ACCEPTED_CACHE
    }

    private fun sgdbPath(path: String): Boolean =
        path.startsWith("/grid/") || path.startsWith("/hero/") || path.startsWith("/logo/") || path.startsWith("/icon/")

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
            "images.igdb.com" -> path.startsWith("/igdb/image/upload/")
            "cdn2.steamgriddb.com", "cdn.cloudflare.steamgriddb.com" -> sgdbPath(path)
            else -> url.host.endsWith(".steamgriddb.com") && sgdbPath(path)
        }
    }

    /**
     * User-chosen custom image URL safety check (string/host/IP-literal level). DNS resolution to public
     * addresses is additionally enforced at connect time by [SafeArtworkDns] inside [ArtworkStore].
     */
    fun isCustomUrl(url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.toString().length > 1024) return false
        val path = url.encodedPath
        if (path.isBlank() || path == "/") return false
        val host = url.host.removeSuffix(".").lowercase(Locale.ROOT)
        if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home.arpa")) return false
        if (looksLikeIpLiteral(host)) {
            if (!isPublicLiteralHost(host)) return false
        } else if (host.all { it.isDigit() }) {
            return false
        }
        return true
    }

    /** True for canonical URLs returned by [ArtworkStore.storeBytes]/[ArtworkStore.storeStream]. */
    fun isSyntheticUploadUrl(url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.query != null || url.host != UPLOAD_HOST) return false
        return UPLOAD_PATH.matches(url.encodedPath)
    }

    /** Official artwork, safe public custom HTTPS URLs, or canonical local upload URLs. */
    fun isAllowedUrl(url: HttpUrl): Boolean = accepts(url) || isCustomUrl(url) || isSyntheticUploadUrl(url)

    /** Alias for callers that prefer an explicit combined name. */
    fun isAllowedArtworkUrl(url: HttpUrl): Boolean = isAllowedUrl(url)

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
    fun parse(reference: String): HttpUrl? = decodeReference(reference)
        ?.takeIf { accepts(it) || isSyntheticUploadUrl(it) }

    /** Decodes a base64url reference; callers must apply an allowlist or registration check before fetching. */
    fun decodeReference(reference: String): HttpUrl? {
        if (reference.length !in 1..1366) return null
        return runCatching { Base64.getUrlDecoder().decode(reference).decodeToString().toHttpUrlOrNull() }.getOrNull()
    }

    fun id(url: HttpUrl): String {
        val digest = sha256.get()
        digest.reset()
        return encoder.encodeToString(digest.digest(url.toString().toByteArray()))
    }

    /** `"image/jpeg"`, `"image/png"`, or `"image/webp"` from extension or magic bytes; never from untrusted text. */
    fun contentTypeFor(file: File): String {
        contentTypeForExtension(file.extension)?.let { return it }
        val header = ByteArray(12)
        val read = runCatching {
            file.inputStream().use { input ->
                var total = 0
                while (total < header.size) {
                    val r = input.read(header, total, header.size - total)
                    if (r < 0) break
                    total += r
                }
                total
            }
        }.getOrDefault(0)
        detectImageExtension(header, read, minHeader = 12)?.let { ext -> contentTypeForExtension(ext)?.let { return it } }
        return "application/octet-stream"
    }

    internal fun contentTypeForExtension(ext: String): String? = when (ext.lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> null
    }

    internal fun detectImageExtension(header: ByteArray, headerLen: Int, minHeader: Int): String? {
        if (headerLen < minHeader || headerLen < 12 || header.size < 12) return null
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        return when {
            header[0] == 0xff.toByte() && header[1] == 0xd8.toByte() && header[2] == 0xff.toByte() -> "jpg"
            header.copyOfRange(0, 8).contentEquals(pngSig) -> "png"
            header.decodeToString(0, 4) == "RIFF" && header.decodeToString(8, 12) == "WEBP" -> "webp"
            else -> null
        }
    }

    /** Disk/tracking key for a synthetic upload URL (`u_<sha256hex>`), or null for non-upload URLs. */
    internal fun uploadKeyFor(url: HttpUrl): String? {
        if (!isSyntheticUploadUrl(url)) return null
        val name = url.encodedPath.removePrefix("/")
        val sha = name.substringBefore('.')
        if (sha.length != 64) return null
        return "u_$sha"
    }

    internal fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    internal fun toHex(digest: ByteArray): String {
        val out = CharArray(digest.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xff
            out[i * 2] = alphabet[v ushr 4]
            out[i * 2 + 1] = alphabet[v and 0x0f]
        }
        return String(out)
    }

    internal fun acceptAndId(raw: String): AcceptedUrl? {
        synchronized(acceptedCache) {
            acceptedCache[raw]?.let { cached ->
                return if (cached === INVALID_URL) null else cached as AcceptedUrl
            }
        }
        val parsed = raw.toHttpUrlOrNull()?.takeIf(::isAllowedUrl)
        val result = parsed?.let { AcceptedUrl(it, id(it)) }
        synchronized(acceptedCache) {
            acceptedCache[raw] = result ?: INVALID_URL
        }
        return result
    }
}

/** A user-uploaded image persisted on disk under a content-addressed synthetic URL. */
data class StoredImage(val url: HttpUrl, val reference: String, val byteCount: Long, val extension: String)

/**
 * The library owns its covers. Searches and automatically imported game art share a bounded disk
 * cache: adding an already viewed work pins the same file, without another download or a copy.
 * Pinned artwork is also capped by [pinnedBudget] using LRU eviction (re-fetched on demand if evicted).
 *
 * Upload layout & persistence:
 * - Downloads (official or custom) are stored as `<Artwork.id(url)>.<ext>` and tracked by `Artwork.id(url)`
 *   (43-char base64url SHA-256 of the URL).
 * - Uploaded bytes are content-addressed by the SHA-256 hex of their bytes: URL
 *   `https://user-artwork.omnishelf.invalid/<sha256hex>.<ext>` and file `<dir>/u_<sha256hex>.<ext>`, tracked by
 *   key `u_<sha256hex>` (66 chars, never collides with 43-char download ids). They never touch the network,
 *   are never evicted by [trim], and after a restart [index] rediscovers `u_*` files on disk so [get] serves
 *   them immediately without network or a sidecar manifest. Uploads are removed only by
 *   [removeUnreferencedUploads] or [clear], and their combined size is capped by [uploadBudget].
 *
 * Pinning keeps two independent sets: shelf pins ([pin]) and override pins ([pinOverrides]). Calling [pin]
 * never clears override pins. Effective pinning is their union, subject to [pinnedBudget] LRU (uploads excluded).
 */
class ArtworkStore(
    private val dir: File, client: OkHttpClient, private val scope: CoroutineScope,
    private val budget: Long = 128L * 1024 * 1024,
    private val pinnedBudget: Long = 256L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
    private val customUrlValidator: (HttpUrl) -> Boolean = { Artwork.isCustomUrl(it) },
    dns: Dns? = null,
    private val uploadBudget: Long = DEFAULT_UPLOAD_BUDGET,
    private val relay: suspend (String) -> Request? = { null },
) {
    private class CachedFile(val file: File, val size: Long)
    private class InFlightLoad(val generation: Long, val deferred: CompletableDeferred<File?>)

    // Direct origin artwork downloads enforce SafeArtworkDns (unless a test overrides dns) so a custom URL
    // hostname cannot resolve to loopback/private/link-local/CGNAT addresses at connect time.
    private val http = client.newBuilder().cache(null).followRedirects(false)
        .dns(dns ?: SafeArtworkDns())
        .callTimeout(15, TimeUnit.SECONDS).build()

    // Paired-server relay requests keep the caller's DNS (home servers often live on private LAN IPs) and
    // never follow redirects so the bearer token cannot leak.
    private val relayHttp = client.newBuilder().cache(null).followRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()

    private val downloads = Semaphore(6)
    private val inFlight = ConcurrentHashMap<String, InFlightLoad>()
    private val disk = Mutex()
    private val files = LinkedHashMap<String, CachedFile>(128, .75f, true)
    private val retryAfter = LinkedHashMap<String, Long>()
    private var indexed = false
    private var transientBytes = 0L
    private var pinnedBytes = 0L
    private var uploadBytes = 0L
    private var shelfUrls = emptyMap<String, HttpUrl>()
    private var overrideUrls = emptyMap<String, HttpUrl>()
    private val pending = ArrayDeque<HttpUrl>()
    private val workers = mutableSetOf<Job>()
    @Volatile private var generation = 0L

    private fun isUploadKey(key: String): Boolean =
        key.length == 66 && key.startsWith("u_") && key.substring(2).all { it in '0'..'9' || it in 'a'..'f' }

    private fun storageKeyFor(url: HttpUrl): String = Artwork.uploadKeyFor(url) ?: Artwork.id(url)

    private fun effectivePinnedIdsLocked(): Set<String> = when {
        shelfUrls.isEmpty() -> overrideUrls.keys
        overrideUrls.isEmpty() -> shelfUrls.keys
        else -> shelfUrls.keys + overrideUrls.keys
    }

    private fun recomputeBucketsLocked() {
        val pinnedIds = effectivePinnedIdsLocked()
        var t = 0L
        var p = 0L
        var u = 0L
        for ((key, cached) in files) {
            when {
                isUploadKey(key) -> u += cached.size
                key in pinnedIds -> p += cached.size
                else -> t += cached.size
            }
        }
        transientBytes = t
        pinnedBytes = p
        uploadBytes = u
    }

    private fun index() {
        if (indexed) return
        val listed = dir.listFiles()
        if (listed != null && listed.isNotEmpty()) {
            class FileStat(val key: String, val file: File, val modified: Long, val size: Long)
            val stats = ArrayList<FileStat>(listed.size)
            for (file in listed) {
                if (file.extension == "tmp") {
                    file.delete()
                } else if (file.isFile && file.extension.lowercase(Locale.ROOT) in IMAGE_EXTENSIONS) {
                    stats.add(FileStat(file.nameWithoutExtension, file, file.lastModified(), file.length()))
                }
            }
            stats.sortBy { it.modified }
            for (stat in stats) {
                files[stat.key] = CachedFile(stat.file, stat.size)
            }
        }
        recomputeBucketsLocked()
        cleanupStaleStagingFiles()
        indexed = true
    }

    private fun cleanupStaleStagingFiles() {
        val stagingDir = dir.parentFile?.takeIf { it.isDirectory } ?: return
        val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        stagingDir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff &&
                (f.name.startsWith(".omnishelf-art-") || f.name.startsWith(".omnishelf-upload-")) &&
                f.name.endsWith(".tmp")) {
                f.delete()
            }
        }
    }

    private fun trim() {
        val pinnedIds = effectivePinnedIdsLocked()
        if (transientBytes > budget) {
            val entries = files.entries.iterator()
            while (transientBytes > budget && entries.hasNext()) {
                val entry = entries.next()
                val key = entry.key
                if (isUploadKey(key) || key in pinnedIds) continue
                transientBytes = (transientBytes - entry.value.size).coerceAtLeast(0L)
                entries.remove()
                entry.value.file.delete()
            }
        }
        if (pinnedBytes > pinnedBudget) {
            val pinnedEntries = files.entries.iterator()
            while (pinnedBytes > pinnedBudget && pinnedEntries.hasNext()) {
                val entry = pinnedEntries.next()
                val key = entry.key
                if (isUploadKey(key) || key !in pinnedIds) continue
                pinnedBytes = (pinnedBytes - entry.value.size).coerceAtLeast(0L)
                pinnedEntries.remove()
                entry.value.file.delete()
            }
        }
    }

    private fun allowedByStore(url: HttpUrl): Boolean =
        Artwork.accepts(url) || Artwork.isSyntheticUploadUrl(url) || customUrlValidator(url)

    /** Called after a successful local write, a server snapshot, or a cold start. Never waits for HTTP. */
    suspend fun pin(shelf: Shelf) {
        val urls = LinkedHashMap<String, HttpUrl>((shelf.entries.size * 4) / 3 + 1)
        for (entry in shelf.entries.values) {
            val raw = entry.work.image ?: continue
            val url = raw.toHttpUrlOrNull() ?: continue
            if (!allowedByStore(url)) continue
            urls[storageKeyFor(url)] = url
        }
        applyPins(shelf = urls, overrides = null)
    }

    /**
     * Replaces the override-pinned URL set (independent of shelf pins) and starts background downloads for
     * any override artwork not yet cached. Pass all current override URLs on every load/update.
     */
    suspend fun pinOverrides(urls: Collection<HttpUrl>) {
        val map = LinkedHashMap<String, HttpUrl>(urls.size)
        for (url in urls) {
            if (!allowedByStore(url)) continue
            map[storageKeyFor(url)] = url
        }
        applyPins(shelf = null, overrides = map)
    }

    /** Alias for [pinOverrides]. */
    suspend fun pinExtra(urls: Collection<HttpUrl>) = pinOverrides(urls)

    private suspend fun applyPins(shelf: Map<String, HttpUrl>?, overrides: Map<String, HttpUrl>?) = withContext(Dispatchers.IO) {
        disk.withLock {
            val shelfChanged = shelf != null && shelf != shelfUrls
            val overrideChanged = overrides != null && overrides != overrideUrls
            if (indexed && !shelfChanged && !overrideChanged) return@withLock
            if (shelf != null) shelfUrls = LinkedHashMap(shelf)
            if (overrides != null) overrideUrls = LinkedHashMap(overrides)
            index()
            recomputeBucketsLocked()
            trim()
            pending.clear()
            val combined = LinkedHashMap<String, HttpUrl>(overrideUrls.size + shelfUrls.size)
            combined.putAll(overrideUrls)
            for ((k, v) in shelfUrls) combined.putIfAbsent(k, v)
            for ((key, url) in combined) {
                if (key !in files && !Artwork.isSyntheticUploadUrl(url)) pending.addLast(url)
            }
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
    /** Clears downloaded/evictable artwork like "Clear cache" while keeping user-uploaded (`u_*`) image bytes. */
    suspend fun clearCacheKeepUploads() = withContext(Dispatchers.IO) {
        disk.withLock {
            generation++
            workers.forEach { it.cancel() }
            workers.clear()
            pending.clear()
            inFlight.clear()
            retryAfter.clear()
            shelfUrls = emptyMap()
            overrideUrls = emptyMap()
            transientBytes = 0
            pinnedBytes = 0
            uploadBytes = 0
            dir.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith("u_") }.forEach { it.delete() }
            files.clear()
            indexed = false
        }
    }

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
            shelfUrls = emptyMap()
            overrideUrls = emptyMap()
            transientBytes = 0
            pinnedBytes = 0
            uploadBytes = 0
            dir.deleteRecursively()
        }
    }

    /** Looks up an image reference, serving custom URLs only if already pinned as an override/shelf image. */
    suspend fun getByReference(reference: String): File? =
        Artwork.decodeReference(reference)?.let { get(it) }

    suspend fun get(url: HttpUrl): File? = withContext(Dispatchers.IO) {
        if (Artwork.isSyntheticUploadUrl(url)) return@withContext loadLocalUpload(url)
        if (Artwork.accepts(url)) return@withContext load(url, generation)
        // Custom user URLs are fetchable by reference only once explicitly registered via pinOverrides
        // (or saved as a pinned shelf image). This prevents open-proxy fetching of arbitrary URLs.
        val registeredOverride = disk.withLock { overrideUrls.containsKey(storageKeyFor(url)) }
        val pinnedShelf = disk.withLock { shelfUrls.containsKey(storageKeyFor(url)) }
        if (!registeredOverride && !pinnedShelf) return@withContext null
        if (!allowedByStore(url)) return@withContext null
        load(url, generation)
    }

    private suspend fun loadLocalUpload(url: HttpUrl): File? {
        val key = Artwork.uploadKeyFor(url) ?: return null
        return disk.withLock {
            index()
            val cached = files[key] ?: return@withLock null
            if (cached.file.isFile && cached.file.length() in 1..MAX_BYTES) cached.file else null
        }
    }

    private suspend fun load(url: HttpUrl, start: Long): File? {
        val id = storageKeyFor(url)
        while (true) {
            val cachedFile = disk.withLock {
                if (start != generation) return null
                index()
                files[id]?.let { cached ->
                    if (cached.file.isFile && cached.file.length() in 1..MAX_BYTES) return@withLock cached.file
                    files.remove(id)
                    recomputeBucketsLocked()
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
                    moveReplacing(staged.tmp, file)
                    val previous = files[id]
                    files.put(id, CachedFile(file, staged.size))
                    if (previous != null && previous.file != file) previous.file.delete()
                    recomputeBucketsLocked()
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
        val official = Artwork.accepts(origin)
        if (!official && !customUrlValidator(origin)) return null
        // A paired phone asks its own server first. Never follow a redirect with its bearer token.
        relay(Artwork.reference(origin))?.let { request ->
            relayHttp.newCall(request).await().use { response ->
                if (response.code != 404) return streamPicture(response, id, start)
            }
        }
        var url = origin
        var redirects = 0
        while (true) {
            if (start != generation) return null
            val request = Request.Builder().url(url).header("User-Agent", "OmniShelf/1.0 (personal media catalog)").build()
            http.newCall(request).await().use { response ->
                if (!response.isRedirect) return streamPicture(response, id, start)
                if (redirects >= MAX_REDIRECTS) return null
                val next = response.header("Location")?.let(url::resolve) ?: return null
                val allowed = if (official) {
                    Artwork.redirect(origin, next)
                } else {
                    next.username.isEmpty() && next.password.isEmpty() && next.fragment == null &&
                        customUrlValidator(next)
                }
                if (!allowed) return null
                url = next
                redirects++
            }
        }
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
        val extension = Artwork.detectImageExtension(header, headerLen, minHeader = 24) ?: run {
            tmp.delete()
            return null
        }
        if (total < 24) {
            tmp.delete()
            return null
        }
        return StagedPicture(extension, tmp, total)
    }

    /** Validates and stores uploaded bytes locally without any network fetch; null if invalid or > 4 MiB. */
    suspend fun storeBytes(bytes: ByteArray): StoredImage? {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_BYTES) return null
        return storeStream(bytes.inputStream(), MAX_BYTES)
    }

    /**
     * Streams uploaded bytes to a staging file (never buffering more than 16 KiB in heap) and rejects anything
     * larger than `minOf(maxBytes, 4 MiB)` or without JPEG/PNG/WebP magic bytes. Does not close [input].
     * Throws [IOException] if persisting a valid new upload would exceed [uploadBudget].
     */
    suspend fun storeStream(input: InputStream, maxBytes: Long = MAX_BYTES): StoredImage? = withContext(Dispatchers.IO) {
        val limit = minOf(maxBytes, MAX_BYTES)
        if (limit <= 0L) return@withContext null
        val stagingDir = (dir.parentFile ?: File(System.getProperty("java.io.tmpdir"))).apply { mkdirs() }
        val tmp = File(stagingDir, ".omnishelf-upload-${System.nanoTime()}-${Thread.currentThread().id}.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val header = ByteArray(24)
        var headerLen = 0
        try {
            try {
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (headerLen < header.size) {
                            val take = minOf(read, header.size - headerLen)
                            System.arraycopy(buffer, 0, header, headerLen, take)
                            headerLen += take
                        }
                        total += read
                        if (total > limit) {
                            tmp.delete()
                            return@withContext null
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            } catch (e: CancellationException) {
                tmp.delete()
                throw e
            } catch (_: IOException) {
                tmp.delete()
                return@withContext null
            }

            val extension = Artwork.detectImageExtension(header, headerLen, minHeader = 12) ?: run {
                tmp.delete()
                return@withContext null
            }
            if (total < 12L) {
                tmp.delete()
                return@withContext null
            }
            val shaHex = Artwork.toHex(digest.digest())
            val key = "u_$shaHex"
            val syntheticUrl = "https://${Artwork.UPLOAD_HOST}/$shaHex.$extension".toHttpUrl()
            val reference = Artwork.reference(syntheticUrl)

            disk.withLock {
                index()
                val existing = files[key]
                if (existing != null && existing.file.isFile && existing.file.length() == total) {
                    tmp.delete()
                    return@withContext StoredImage(syntheticUrl, reference, total, extension)
                }
                recomputeBucketsLocked()
                if (uploadBytes + total > uploadBudget) {
                    tmp.delete()
                    throw IOException("Artwork upload storage budget exceeded")
                }
                dir.mkdirs()
                val target = File(dir, "$key.$extension")
                moveReplacing(tmp, target)
                if (existing != null && existing.file != target) existing.file.delete()
                files[key] = CachedFile(target, total)
                recomputeBucketsLocked()
            }
            StoredImage(syntheticUrl, reference, total, extension)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Deletes locally stored uploads (`u_*` files) that are no longer referenced by [referencedUrls] or by
     * any current override/shelf pin. Never touches regular downloaded artwork files.
     */
    suspend fun removeUnreferencedUploads(referencedUrls: Set<HttpUrl>) = withContext(Dispatchers.IO) {
        disk.withLock {
            index()
            val keep = HashSet<String>()
            for (url in referencedUrls) {
                Artwork.uploadKeyFor(url)?.let(keep::add)
            }
            keep.addAll(overrideUrls.keys)
            keep.addAll(shelfUrls.keys)
            val iterator = files.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (isUploadKey(entry.key) && entry.key !in keep) {
                    entry.value.file.delete()
                    iterator.remove()
                }
            }
            recomputeBucketsLocked()
        }
    }

    /** Convenience overload of [removeUnreferencedUploads] taking full URL strings or artwork references. */
    suspend fun removeUnpinnedUploads(keepReferences: Set<String>) {
        val urls = HashSet<HttpUrl>()
        for (ref in keepReferences) {
            val url = Artwork.parse(ref) ?: ref.toHttpUrlOrNull()
            if (url != null) urls.add(url)
        }
        removeUnreferencedUploads(urls)
    }

    /** Strictly checks whether [reference] is a canonical uploaded-image reference (never a path). */
    fun isUploadReference(reference: String): Boolean {
        if (reference.isEmpty() || reference.length > 1366) return false
        val url = Artwork.parse(reference) ?: return false
        return Artwork.isSyntheticUploadUrl(url)
    }

    /** Serves a previously stored upload by strict reference lookup, or null when unknown. */
    suspend fun uploadFile(reference: String): File? {
        if (!isUploadReference(reference)) return null
        val url = Artwork.parse(reference)?.takeIf(Artwork::isSyntheticUploadUrl) ?: return null
        val file = get(url) ?: return null
        val dirPath = dir.canonicalFile.toPath()
        return if (file.canonicalFile.toPath().parent == dirPath && file.name.startsWith("u_")) file else null
    }

    fun contentTypeFor(file: File): String = Artwork.contentTypeFor(file)

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
        const val MAX_REDIRECTS = 5
        const val DEFAULT_UPLOAD_BUDGET = 256L * 1024 * 1024
        val IMAGE_EXTENSIONS = setOf("jpg", "png", "webp")
    }
}
