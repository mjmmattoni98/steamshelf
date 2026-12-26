package dev.steamshelf.data.net

import dev.steamshelf.media.LAST_SYNC_HEADER
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

class HttpStatusException(val code: Int, val body: String?) : IOException("HTTP $code")

data class HttpResult(
    val code: Int,
    val body: String,
    val etag: String? = null,
    val mediaDelta: Boolean = false,
    val lastSync: Long? = null,
    val libraryStale: Boolean? = null,
    val libraryStaleReason: String? = null,
) {
    val isSuccessful: Boolean get() = code in 200..299
}

const val DEFAULT_MAX_HTTP_BYTES: Long = 16L * 1024 * 1024

/** Cancellable suspend wrapper around an OkHttp call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }
    })
}

/** Executes [request] and returns status + bounded body without throwing on HTTP errors. */
suspend fun OkHttpClient.fetch(request: Request, maxBytes: Long = DEFAULT_MAX_HTTP_BYTES): HttpResult {
    val response = newCall(request).await()
    return withContext(Dispatchers.IO) {
        response.use { res ->
            val body = res.body
            if (body.contentLength() > maxBytes) {
                throw IOException("HTTP response exceeded $maxBytes byte limit")
            }
            val source = body.source()
            if (source.request(maxBytes + 1)) {
                throw IOException("HTTP response exceeded $maxBytes byte limit")
            }
            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val text = source.readString(charset)
            HttpResult(
                res.code, text, res.header("ETag"), res.header("X-OmniShelf-Media-Delta") == "1",
                res.header(LAST_SYNC_HEADER)?.toLongOrNull()?.takeIf { it > 0 },
                res.header("X-OmniShelf-Library-Stale")?.let { it == "1" || it.equals("true", ignoreCase = true) },
                res.header("X-OmniShelf-Library-Stale-Reason")?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/** Executes [request] and returns the body, throwing [HttpStatusException] on non-2xx. */
suspend fun OkHttpClient.fetchString(request: Request, maxBytes: Long = DEFAULT_MAX_HTTP_BYTES): String {
    val result = fetch(request, maxBytes)
    if (!result.isSuccessful) throw HttpStatusException(result.code, result.body.take(500))
    return result.body
}
