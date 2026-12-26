package dev.steamshelf.media

import dev.steamshelf.data.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

@Serializable
enum class SgdbAssetType { GRID, HERO, LOGO, ICON }

@Serializable
data class SgdbAsset(
    val id: Long,
    val url: String,
    val thumb: String = url,
    val width: Int = 0,
    val height: Int = 0,
    val nsfw: Boolean = false,
    val animated: Boolean = false,
    val authorName: String = "",
)

/**
 * Typed SteamGridDB failure. Messages and causes never include the API key or raw response bodies.
 * [retryAfterSeconds] is populated for [Kind.RATE_LIMITED] when SGDB sends `Retry-After`.
 */
class SteamGridDbException(
    val kind: Kind,
    message: String,
    val retryAfterSeconds: Long? = null,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause) {
    enum class Kind { UNAUTHORIZED, NOT_FOUND, RATE_LIMITED, TRANSIENT }
}

/**
 * Official SteamGridDB v2 client. The bearer token is sent exclusively in the `Authorization` header to
 * [baseUrl] (redirects are disabled so the token cannot be forwarded to another origin), never in URLs.
 * Successful lookups are cached in a bounded TTL cache keyed by a SHA-256 hash of the API key (never the raw key).
 */
class SteamGridDbApi(
    client: OkHttpClient,
    private val json: Json = DEFAULT_JSON,
    private val baseUrl: String = BASE_URL,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val cacheMaxEntries: Int = DEFAULT_CACHE_MAX_ENTRIES,
) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()

    private data class CacheKey(val keyHash: String, val appId: Int, val type: SgdbAssetType)
    private class CacheEntry(val storedAt: Long, val assets: List<SgdbAsset>)

    private val cacheLock = Any()
    private val cache = LinkedHashMap<CacheKey, CacheEntry>(64, 0.75f, true)

    /** Clears all cached search results (call on SteamGridDB credential change or sign-out). */
    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    suspend fun search(
        apiKey: String,
        appId: Int,
        type: SgdbAssetType,
        limit: Int = 30,
        includeNsfw: Boolean = false,
    ): List<SgdbAsset> = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isEmpty() || key.any { it.code < 32 || it.code == 127 }) {
            throw SteamGridDbException(SteamGridDbException.Kind.UNAUTHORIZED, "SteamGridDB API key is missing or invalid")
        }
        val effectiveLimit = limit.coerceIn(1, 60)
        if (appId <= 0) return@withContext emptyList()

        val keyHash = Artwork.sha256Hex(key.toByteArray(Charsets.UTF_8))
        val cacheKey = CacheKey(keyHash, appId, type)
        val now = clock()
        val cached: List<SgdbAsset>? = synchronized(cacheLock) {
            val entry = cache[cacheKey]
            if (entry != null && cacheTtlMs > 0L && now - entry.storedAt in 0 until cacheTtlMs) {
                entry.assets
            } else {
                if (entry != null) cache.remove(cacheKey)
                null
            }
        }

        val pool = cached ?: fetchAssetPool(key, appId, type)
            ?.also { fetched ->
                if (cacheTtlMs > 0L && cacheMaxEntries > 0) {
                    synchronized(cacheLock) {
                        cache[cacheKey] = CacheEntry(now, fetched)
                        while (cache.size > cacheMaxEntries) {
                            val eldest = cache.keys.firstOrNull() ?: break
                            cache.remove(eldest)
                        }
                    }
                }
            }

        if (pool.isNullOrEmpty()) return@withContext emptyList()
        return@withContext pool.asSequence()
            .filter { includeNsfw || !it.nsfw }
            .take(effectiveLimit)
            .toList()
    }

    /** Returns validated items before NSFW filtering; null means "return emptyList and do not cache" (HTTP 404). */
    private suspend fun fetchAssetPool(apiKey: String, appId: Int, type: SgdbAssetType): List<SgdbAsset>? {
        val segment = when (type) {
            SgdbAssetType.GRID -> "grids"
            SgdbAssetType.HERO -> "heroes"
            SgdbAssetType.LOGO -> "logos"
            SgdbAssetType.ICON -> "icons"
        }
        val includeTypes = type == SgdbAssetType.GRID || type == SgdbAssetType.HERO
        val base = baseUrl.trimEnd('/').toHttpUrlOrNull()
            ?: throw SteamGridDbException(SteamGridDbException.Kind.TRANSIENT, "SteamGridDB base URL is invalid")
        val endpointBuilder = base.newBuilder()
            .addPathSegment(segment)
            .addPathSegment("steam")
            .addPathSegment(appId.toString())
        if (includeTypes) endpointBuilder.addQueryParameter("types", "static,animated")
        val url = endpointBuilder.build()

        val request = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .header("User-Agent", "OmniShelf/1.0 (personal media catalog)")
                .build()
        } catch (_: IllegalArgumentException) {
            throw SteamGridDbException(SteamGridDbException.Kind.UNAUTHORIZED, "SteamGridDB credentials are invalid")
        }

        val response = try {
            client.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw SteamGridDbException(
                SteamGridDbException.Kind.TRANSIENT,
                "SteamGridDB network request failed (${e.javaClass.simpleName})",
                cause = e,
            )
        }

        return response.use { res ->
            when {
                res.code == 401 || res.code == 403 -> throw SteamGridDbException(
                    SteamGridDbException.Kind.UNAUTHORIZED,
                    "SteamGridDB API key was rejected (HTTP ${res.code})",
                    httpStatus = res.code,
                )
                res.code == 404 -> return@use null
                res.code == 429 -> throw SteamGridDbException(
                    SteamGridDbException.Kind.RATE_LIMITED,
                    "SteamGridDB rate limit exceeded",
                    retryAfterSeconds = parseRetryAfterSeconds(res.header("Retry-After")),
                    httpStatus = res.code,
                )
                res.code in 500..599 -> throw SteamGridDbException(
                    SteamGridDbException.Kind.TRANSIENT,
                    "SteamGridDB server error (HTTP ${res.code})",
                    httpStatus = res.code,
                )
                !res.isSuccessful -> throw SteamGridDbException(
                    SteamGridDbException.Kind.TRANSIENT,
                    "SteamGridDB request failed (HTTP ${res.code})",
                    httpStatus = res.code,
                )
            }

            val body = res.body
            if (body.contentLength() > MAX_JSON_BYTES) {
                throw SteamGridDbException(SteamGridDbException.Kind.TRANSIENT, "SteamGridDB response exceeded size limit")
            }
            val bytes = try {
                body.byteStream().use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        if (out.size() > MAX_JSON_BYTES) {
                            throw SteamGridDbException(
                                SteamGridDbException.Kind.TRANSIENT,
                                "SteamGridDB response exceeded size limit",
                            )
                        }
                    }
                    out.toByteArray()
                }
            } catch (e: SteamGridDbException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw SteamGridDbException(
                    SteamGridDbException.Kind.TRANSIENT,
                    "Failed to read SteamGridDB response",
                    cause = e,
                )
            }

            val root = runCatching { json.parseToJsonElement(bytes.decodeToString()) }.getOrNull() as? JsonObject
                ?: throw SteamGridDbException(SteamGridDbException.Kind.TRANSIENT, "Malformed SteamGridDB JSON response")
            if (boolValue(root["success"]) == false) {
                throw SteamGridDbException(
                    SteamGridDbException.Kind.TRANSIENT,
                    "SteamGridDB returned an unsuccessful result",
                    httpStatus = res.code,
                )
            }
            val data = root["data"] as? JsonArray ?: return@use emptyList()
            val items = ArrayList<SgdbAsset>(minOf(data.size, MAX_CACHED_ITEMS))
            for (element in data) {
                if (items.size >= MAX_CACHED_ITEMS) break
                val obj = element as? JsonObject ?: continue
                val asset = parseAsset(obj) ?: continue
                items.add(asset)
            }
            items
        }
    }

    private fun parseAsset(obj: JsonObject): SgdbAsset? {
        val rawUrl = stringValue(obj["url"]) ?: return null
        val url = rawUrl.toHttpUrlOrNull() ?: return null
        if (!Artwork.accepts(url) && !Artwork.isCustomUrl(url)) return null

        val rawThumb = stringValue(obj["thumb"]) ?: rawUrl
        val thumb = rawThumb.toHttpUrlOrNull() ?: return null
        if (!Artwork.accepts(thumb) && !Artwork.isCustomUrl(thumb)) return null

        val width = intValue(obj["width"])?.coerceIn(0, 100_000) ?: 0
        val height = intValue(obj["height"])?.coerceIn(0, 100_000) ?: 0
        val nsfw = boolValue(obj["nsfw"]) ?: false
        val explicitAnimated = boolValue(obj["animated"]) ?: false
        val typeField = stringValue(obj["type"])?.lowercase(Locale.ROOT)
        val styleField = stringValue(obj["style"])?.lowercase(Locale.ROOT)
        val pathLower = url.encodedPath.lowercase(Locale.ROOT)
        val animated = explicitAnimated || typeField == "animated" || styleField == "animated" ||
            pathLower.endsWith(".gif") || pathLower.endsWith(".gifv") || "/animated/" in pathLower

        val authorName = when (val author = obj["author"]) {
            is JsonObject -> stringValue(author["name"]).orEmpty()
            is JsonPrimitive -> author.contentOrNull.orEmpty()
            else -> stringValue(obj["author_name"]).orEmpty()
        }

        return SgdbAsset(
            id = longValue(obj["id"]) ?: 0L,
            url = url.toString(),
            thumb = thumb.toString(),
            width = width,
            height = height,
            nsfw = nsfw,
            animated = animated,
            authorName = authorName,
        )
    }

    private fun stringValue(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun boolValue(element: JsonElement?): Boolean? {
        val primitive = element as? JsonPrimitive ?: return null
        primitive.booleanOrNull?.let { return it }
        return when (primitive.contentOrNull?.lowercase(Locale.ROOT)) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }

    private fun longValue(element: JsonElement?): Long? = (element as? JsonPrimitive)?.longOrNull

    private fun intValue(element: JsonElement?): Int? = (element as? JsonPrimitive)?.intOrNull

    private fun parseRetryAfterSeconds(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val trimmed = header.trim()
        trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        // HTTP-date form, if a proxy/SGDB ever uses it.
        return runCatching {
            val zoned = java.time.ZonedDateTime.parse(trimmed, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            (zoned.toEpochSecond() - java.time.Instant.now().epochSecond).coerceAtLeast(0L)
        }.getOrNull()
    }

    companion object {
        const val BASE_URL = "https://www.steamgriddb.com/api/v2"
        const val BASE = BASE_URL
        private const val MAX_JSON_BYTES = 4L * 1024 * 1024
        private const val MAX_CACHED_ITEMS = 120
        private const val DEFAULT_CACHE_TTL_MS = 10L * 60 * 1000
        private const val DEFAULT_CACHE_MAX_ENTRIES = 256
        private val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
        }
    }
}
