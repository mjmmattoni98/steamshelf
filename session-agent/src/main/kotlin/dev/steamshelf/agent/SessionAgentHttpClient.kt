package dev.steamshelf.agent

import dev.steamshelf.data.net.await
import dev.steamshelf.session.SESSION_REPORT_PATH
import dev.steamshelf.session.SessionReportAck
import dev.steamshelf.session.SessionReportBatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Base type for typed agent network failures. Messages NEVER contain tokens or Authorization headers. */
open class AgentException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** HTTP 401/403: scoped token invalid/revoked/wrong scope. Runtime pauses uploads and keeps spooling locally. */
class AgentAuthException(
    val statusCode: Int,
    message: String = "Authentication rejected by server (HTTP $statusCode)",
) : AgentException(message)

/** HTTP 429/5xx, timeouts, IO failures, oversized/undecodable ack: retryable. Spool is always kept. */
class AgentRetryableException(
    val retryAfterSeconds: Long? = null,
    val statusCode: Int? = null,
    message: String = "Retryable upload failure" + (statusCode?.let { " (HTTP $it)" } ?: ""),
    cause: Throwable? = null,
) : AgentException(message, cause)

/** HTTP 400/422: server rejected the batch envelope itself. Runtime quarantines/drops the poison sent batch to avoid infinite retry. */
class AgentBadRequestException(
    val statusCode: Int,
    message: String = "Server rejected batch envelope (HTTP $statusCode)",
) : AgentException(message)

/** Other non-2xx (e.g. 404 when server route not deployed yet): treated as transient by runtime (spool retained). */
class AgentHttpException(
    val statusCode: Int,
    message: String = "Unexpected HTTP status from session endpoint: $statusCode",
) : AgentException(message)

/**
 * Posts validated session batches to `${serverUrl}/api/v1/sessions/report` using a dedicated scoped bearer token.
 * Redirects (both HTTP and SSL) are disabled so Authorization can never be forwarded elsewhere.
 */
class SessionAgentHttpClient(
    baseClient: OkHttpClient,
    private val json: Json,
) {
    private val bodyJson: Json = Json(json) {
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    private val http: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun sendBatch(serverUrl: String, token: String, batch: SessionReportBatch): SessionReportAck {
        require(token.isNotBlank()) { "Bearer token must not be blank" }
        require(batch.reports.isNotEmpty() && batch.reports.size <= 100) { "Batch must contain 1..100 reports" }
        val base = serverUrl.trim().trimEnd('/')
        require(base.isNotEmpty()) { "serverUrl must not be blank" }
        val payload = bodyJson.encodeToString(SessionReportBatch.serializer(), batch)
        val request = Request.Builder()
            .url(base + SESSION_REPORT_PATH)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            val response = http.newCall(request).await()
            return withContext(Dispatchers.IO) { handleResponse(response, batch.reports.size) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentException) {
            throw e
        } catch (e: IOException) {
            throw AgentRetryableException(
                retryAfterSeconds = null,
                statusCode = null,
                message = "Network error contacting session endpoint (${e.javaClass.simpleName})",
                cause = e,
            )
        }
    }

    private fun handleResponse(response: Response, sentCount: Int): SessionReportAck = response.use { res ->
        val code = res.code
        if (code !in 200..299) {
            when (code) {
                401, 403 -> throw AgentAuthException(code)
                429 -> throw AgentRetryableException(
                    retryAfterSeconds = parseRetryAfterSeconds(res.header("Retry-After")),
                    statusCode = code,
                    message = "Rate limited by server (HTTP 429)",
                )
                in 500..599 -> throw AgentRetryableException(
                    retryAfterSeconds = parseRetryAfterSeconds(res.header("Retry-After")),
                    statusCode = code,
                    message = "Server error (HTTP $code)",
                )
                400, 422 -> throw AgentBadRequestException(code)
                else -> throw AgentHttpException(code)
            }
        }

        val body = res.body
        val maxBytes = MAX_RESPONSE_BYTES
        if (body.contentLength() > maxBytes) {
            throw AgentRetryableException(statusCode = code, message = "Server response exceeded 1 MiB limit")
        }
        val source = body.source()
        if (source.request(maxBytes + 1)) {
            throw AgentRetryableException(statusCode = code, message = "Server response exceeded 1 MiB limit")
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val text = source.readString(charset)
        if (text.isBlank()) return@use SessionReportAck(accepted = sentCount, duplicate = 0)
        try {
            json.decodeFromString(SessionReportAck.serializer(), text)
        } catch (e: Exception) {
            // Never clear spool on garbage ack: retry with identical report IDs so server dedupe keeps it safe.
            throw AgentRetryableException(
                statusCode = code,
                message = "Undecodable session ack from server; will retry with identical report IDs",
                cause = e,
            )
        }
    }

    /** Evicts pooled idle connections. Shared dispatcher/threads remain owned by the caller's base client. */
    fun close() {
        http.connectionPool.evictAll()
    }

    private fun parseRetryAfterSeconds(header: String?): Long? {
        val clean = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        clean.toLongOrNull()?.let { seconds ->
            if (seconds in 0L..86_400L) return seconds
        }
        return try {
            val epochMs = ZonedDateTime.parse(clean, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            ((epochMs - System.currentTimeMillis()) / 1_000L).coerceIn(0L, 3_600L)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 1024L * 1024L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
