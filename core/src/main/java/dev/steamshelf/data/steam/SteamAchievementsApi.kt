package dev.steamshelf.data.steam

import dev.steamshelf.data.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Typed failure from [SteamAchievementsApi]. Messages and causes are deliberately built without URLs or
 * response snippets so an API key passed as `key=...` can never leak into logs, analytics or UI text.
 */
class SteamAchievementsException(
    val kind: Kind,
    message: String,
    val retryAfterSeconds: Long? = null,
    val httpCode: Int? = null,
) : Exception(message) {
    enum class Kind {
        RATE_LIMITED,
        TRANSIENT,
        PRIVATE,
        NO_DATA,
        INVALID,
    }

    /** Alias for callers that prefer a shorter name for the captured `Retry-After` delta-seconds. */
    val retryAfter: Long? get() = retryAfterSeconds
}

/** One achievement definition from `ISteamUserStats/GetSchemaForGame/v2`. */
@Serializable
data class SchemaAchievement(
    val name: String,
    val displayName: String = "",
    val description: String = "",
    val icon: String = "",
    val icongray: String = "",
    val hidden: Boolean = false,
    val defaultValue: Int? = null,
)

/** Game schema; a game with no achievements (or HTTP 400/404) returns an empty [achievements] list. */
@Serializable
data class SchemaResult(
    val appId: Int,
    val gameName: String = "",
    val gameVersion: String? = null,
    val achievements: List<SchemaAchievement> = emptyList(),
) {
    val total: Int get() = achievements.size
}

/** One entry of `IPlayerService/GetPlayerAchievements/v1`; [unlocktime] is epoch seconds (0 when locked). */
@Serializable
data class PlayerAchievement(
    val apiname: String,
    val achieved: Boolean = false,
    val unlocktime: Long = 0,
)

@Serializable
data class UnlockResult(
    val appId: Int,
    val gameName: String = "",
    val achievements: List<PlayerAchievement> = emptyList(),
) {
    val unlocked: Int get() = achievements.count { it.achieved }
}

/**
 * Steam achievement endpoints. Throws [SteamAchievementsException] for rate limits, private profiles,
 * transport failures and malformed payloads; HTTP 400/404 (and empty game schemas) are non-fatal and
 * return empty results. Coroutine cancellation is always rethrown.
 */
class SteamAchievementsApi(
    private val client: OkHttpClient,
    private val json: Json,
    private val baseUrl: String = API_BASE,
) {
    private val normalizedBase = baseUrl.trimEnd('/')

    suspend fun schema(apiKey: String, appId: Int, language: String = "english"): SchemaResult {
        val raw = get(
            path = "ISteamUserStats/GetSchemaForGame/v2/",
            params = listOf("key" to apiKey, "appid" to appId.toString(), "l" to language),
            appId = appId,
            operation = "achievement schema",
            emptyOnMissing = true,
        ) ?: return SchemaResult(appId = appId)
        val root = parseRootObject(raw.body, appId, "achievement schema")
        val stats = (root["availablegamestats"] ?: root["availableGameStats"]).asObjectOrNull()
        val gameName = root["gameName"].asText()?.takeIf { it.isNotEmpty() }
            ?: stats?.get("gameName").asText().orEmpty()
        val gameVersion = root["gameVersion"].asText()
        val list = stats?.get("achievements").asArrayOrNull().orEmpty()
            .asSequence()
            .mapNotNull { element ->
                val obj = element.asObjectOrNull() ?: return@mapNotNull null
                val name = obj["name"].asText()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SchemaAchievement(
                    name = name,
                    displayName = obj["displayName"].asText()?.takeIf { it.isNotBlank() } ?: name,
                    description = obj["description"].asText() ?: "",
                    icon = obj["icon"].asText() ?: "",
                    icongray = obj["icongray"].asText() ?: "",
                    hidden = obj["hidden"].asBooleanOrNull() ?: false,
                    defaultValue = (obj["defaultvalue"] ?: obj["defaultValue"]).asIntOrNull(),
                )
            }
            .distinctBy { it.name }
            .take(MAX_ACHIEVEMENTS)
            .toList()
        return SchemaResult(appId = appId, gameName = gameName, gameVersion = gameVersion, achievements = list)
    }

    suspend fun playerAchievements(
        apiKey: String,
        steamId: String,
        appId: Int,
        language: String = "english",
    ): UnlockResult {
        val raw = get(
            path = "IPlayerService/GetPlayerAchievements/v1/",
            params = listOf(
                "key" to apiKey,
                "steamid" to steamId,
                "appid" to appId.toString(),
                "l" to language,
            ),
            appId = appId,
            operation = "player achievements",
            emptyOnMissing = true,
        ) ?: return UnlockResult(appId = appId)
        val root = parseRootObject(raw.body, appId, "player achievements")
        val stats = root["playerstats"].asObjectOrNull()
            ?: if (root.containsKey("success")) root else null
            ?: throw SteamAchievementsException(
                SteamAchievementsException.Kind.NO_DATA,
                "Steam returned no player stats for app $appId.",
            )
        val success = stats["success"].asBooleanOrNull()
        val array = stats["achievements"].asArrayOrNull()
        if (success == false || (success == null && array == null)) {
            throw SteamAchievementsException(
                SteamAchievementsException.Kind.PRIVATE,
                "Steam player achievements are private or unavailable for app $appId.",
            )
        }
        val gameName = stats["gameName"].asText().orEmpty()
        val achievements = array.orEmpty()
            .asSequence()
            .mapNotNull { element ->
                val obj = element.asObjectOrNull() ?: return@mapNotNull null
                val apiName = obj["apiname"].asText()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val achieved = obj["achieved"].asBooleanOrNull() ?: false
                PlayerAchievement(
                    apiname = apiName,
                    achieved = achieved,
                    unlocktime = (obj["unlocktime"].asLongOrNull() ?: 0L).coerceAtLeast(0L),
                )
            }
            .distinctBy { it.apiname }
            .take(MAX_ACHIEVEMENTS)
            .toList()
        return UnlockResult(appId = appId, gameName = gameName, achievements = achievements)
    }

    /** Public global unlock percentages (0..100), keyed by internal achievement name. Never sends the API key. */
    suspend fun globalPercentages(appId: Int): Map<String, Double> {
        val raw = get(
            path = "ISteamUserStats/GetGlobalAchievementPercentagesForApp/v2/",
            params = listOf("gameid" to appId.toString()),
            appId = appId,
            operation = "global achievement percentages",
            emptyOnMissing = true,
        ) ?: return emptyMap()
        val root = parseRootObject(raw.body, appId, "global achievement percentages")
        val container = root["achievementpercentages"].asObjectOrNull()
            ?: root["achievementPercentages"].asObjectOrNull()
        val array = container?.get("achievements").asArrayOrNull().orEmpty()
        val out = LinkedHashMap<String, Double>()
        for (element in array) {
            if (out.size >= MAX_ACHIEVEMENTS) break
            val obj = element.asObjectOrNull() ?: continue
            val name = obj["name"].asText()?.takeIf { it.isNotBlank() } ?: continue
            val rawPercent = obj["percent"].asText()?.trim() ?: continue
            val value = (rawPercent.toDoubleOrNull() ?: rawPercent.replace(',', '.').toDoubleOrNull()) ?: continue
            if (!value.isFinite()) continue
            out[name] = value.coerceIn(0.0, 100.0)
        }
        return out
    }

    private class RawResponse(val body: String)

    private suspend fun get(
        path: String,
        params: List<Pair<String, String>>,
        appId: Int,
        operation: String,
        emptyOnMissing: Boolean,
    ): RawResponse? {
        val builder = ("$normalizedBase/$path").toHttpUrl().newBuilder()
        for ((key, value) in params) builder.addQueryParameter(key, value)
        builder.addQueryParameter("format", "json")
        val request = Request.Builder().url(builder.build()).build()
        val response = try {
            client.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw SteamAchievementsException(
                SteamAchievementsException.Kind.TRANSIENT,
                "Network error during Steam $operation for app $appId.",
            )
        }
        return response.use { res ->
            currentCoroutineContext().ensureActive()
            val code = res.code
            val retryAfter = parseRetryAfterSeconds(res.header("Retry-After"))
            when {
                code in 200..299 -> RawResponse(readBoundedBody(res.body, appId, operation))
                code == 429 -> throw SteamAchievementsException(
                    SteamAchievementsException.Kind.RATE_LIMITED,
                    "Steam rate limit reached during $operation for app $appId.",
                    retryAfterSeconds = retryAfter,
                    httpCode = code,
                )
                code == 401 -> throw SteamAchievementsException(
                    SteamAchievementsException.Kind.INVALID,
                    "Steam rejected authentication during $operation (HTTP 401) for app $appId.",
                    httpCode = code,
                )
                code == 403 -> throw SteamAchievementsException(
                    SteamAchievementsException.Kind.PRIVATE,
                    "Steam achievements are private or unavailable for app $appId (HTTP 403).",
                    httpCode = code,
                )
                code == 400 || code == 404 -> {
                    if (emptyOnMissing) return@use null
                    throw SteamAchievementsException(
                        SteamAchievementsException.Kind.INVALID,
                        "Steam rejected $operation for app $appId (HTTP $code).",
                        httpCode = code,
                    )
                }
                code in 500..599 -> throw SteamAchievementsException(
                    SteamAchievementsException.Kind.TRANSIENT,
                    "Steam server error during $operation for app $appId (HTTP $code).",
                    httpCode = code,
                )
                else -> throw SteamAchievementsException(
                    SteamAchievementsException.Kind.TRANSIENT,
                    "Unexpected Steam response during $operation for app $appId (HTTP $code).",
                    httpCode = code,
                )
            }
        }
    }

    private suspend fun readBoundedBody(body: ResponseBody, appId: Int, operation: String): String {
        val text = try {
            withContext(Dispatchers.IO) {
                if (body.contentLength() > MAX_RESPONSE_BYTES) {
                    throw SteamAchievementsException(
                        SteamAchievementsException.Kind.INVALID,
                        "Steam $operation response for app $appId exceeded the 8 MiB size limit.",
                    )
                }
                val source = body.source()
                if (source.request(MAX_RESPONSE_BYTES + 1L)) {
                    throw SteamAchievementsException(
                        SteamAchievementsException.Kind.INVALID,
                        "Steam $operation response for app $appId exceeded the 8 MiB size limit.",
                    )
                }
                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                source.readString(charset)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw SteamAchievementsException(
                SteamAchievementsException.Kind.TRANSIENT,
                "Failed reading Steam $operation response for app $appId.",
            )
        }
        return text
    }

    private fun parseRootObject(text: String, appId: Int, operation: String): JsonObject {
        val element: JsonElement = try {
            json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw SteamAchievementsException(
                SteamAchievementsException.Kind.INVALID,
                "Malformed JSON in Steam $operation response for app $appId.",
            )
        } catch (_: IllegalArgumentException) {
            throw SteamAchievementsException(
                SteamAchievementsException.Kind.INVALID,
                "Malformed JSON in Steam $operation response for app $appId.",
            )
        }
        return element.jsonObjectOrNull() ?: throw SteamAchievementsException(
            SteamAchievementsException.Kind.INVALID,
            "Unexpected JSON shape in Steam $operation response for app $appId.",
        )
    }

    private fun parseRetryAfterSeconds(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { return if (it >= 0L) it else null }
        return runCatching {
            val epochSeconds = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
            (epochSeconds - System.currentTimeMillis() / 1000L).coerceAtLeast(0L)
        }.getOrNull()
    }

    private fun JsonElement?.jsonObjectOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

    private fun JsonElement?.asText(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.content
    }

    private fun JsonElement?.asBooleanOrNull(): Boolean? = when (asText()?.trim()?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }

    private fun JsonElement?.asIntOrNull(): Int? {
        val text = asText()?.trim() ?: return null
        return text.toIntOrNull() ?: text.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }
            ?.toInt()
    }

    private fun JsonElement?.asLongOrNull(): Long? {
        val text = asText()?.trim() ?: return null
        return text.toLongOrNull() ?: text.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
    }

    companion object {
        const val API_BASE = "https://api.steampowered.com"
        const val MAX_RESPONSE_BYTES: Long = 8L * 1024 * 1024
        const val MAX_ACHIEVEMENTS: Int = 10_000
    }
}
