package dev.steamshelf.media

import dev.steamshelf.data.net.fetch
import dev.steamshelf.model.GameIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** IGDB could not answer (missing credentials, OAuth failure, HTTP error or bad payload); callers may fall back to Wikidata. */
class NonSteamUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

@Serializable
data class NonSteamGameInfo(
    val igdbId: Long,
    val name: String,
    val slug: String = "",
    val summary: String = "",
    val year: Int? = null,
    val coverUrl: String? = null,
    val genres: List<String> = emptyList(),
    val platforms: List<String> = emptyList(),
    val developer: String = "",
    val franchiseIds: List<Long> = emptyList(),
    val similarIds: List<Long> = emptyList(),
    val companyIds: List<Long> = emptyList(),
    val firstReleaseSeconds: Long? = null,
) {
    /** A shelf-ready non-Steam game work with an IGDB external id and canonical identity. */
    fun toWork(platformFallback: String = ""): Work {
        val ids = mapOf("igdb" to igdbId.toString())
        val uuid = GameIdentity.canonicalUuid("igdb", name, "", ids)
        val cleanSlug = slug.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' || it == '-' }.take(120).trim('-')
        return Work(
            key = "manual-$uuid",
            kind = Kind.GAME,
            title = name.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(300).ifBlank { "Game $igdbId" },
            year = year?.takeIf { it in -5000..3000 },
            by = developer.take(300),
            genres = genres.map { it.take(80) }.filter { it.isNotBlank() }.distinct().take(12),
            image = coverUrl?.takeIf { it.startsWith("https://images.igdb.com/igdb/image/upload/") && it.length <= 1024 },
            link = "https://www.igdb.com/games/${cleanSlug.ifBlank { igdbId.toString() }}",
            description = summary.clean(2000),
            steamId = null,
            platforms = sanitizePlatforms(listOf(platformFallback) + platforms),
            externalIds = ids,
            gameUuid = uuid,
        )
    }
}

private const val USER_AGENT = "OmniShelf/1.8 (https://github.com/mjmmattoni98/steamshelf)"
private const val MAX_HTTP_BODY = 4L * 1024 * 1024
internal const val IGDB_GAME_FIELDS =
    "id,name,slug,summary,first_release_date,cover.image_id,genres.name,platforms.name,involved_companies.company.name,franchises,similar_games"
internal const val IGDB_RELATED_DETAIL_FIELDS =
    "id,name,slug,summary,first_release_date,cover.image_id,genres.name,platforms.name," +
        "involved_companies.company.name,involved_companies.company.id,involved_companies.developer," +
        "franchises,franchises.name,similar_games,total_rating_count"

private val IGDB_PLATFORM_IDS_BY_NAME = mapOf(
    "pc" to 6, "windows" to 6, "microsoft windows" to 6, "pc (microsoft windows)" to 6, "win" to 6,
    "linux" to 3, "mac" to 14, "macos" to 14, "os x" to 14, "mac os" to 14, "mac os x" to 14,
    "ps5" to 167, "playstation 5" to 167, "playstation5" to 167,
    "ps4" to 48, "playstation 4" to 48, "playstation4" to 48,
    "ps3" to 9, "playstation 3" to 9, "playstation3" to 9,
    "ps2" to 8, "playstation 2" to 8, "playstation2" to 8,
    "ps1" to 7, "psx" to 7, "playstation" to 7, "playstation 1" to 7,
    "psp" to 38, "playstation portable" to 38, "ps portable" to 38,
    "ps vita" to 46, "psvita" to 46, "playstation vita" to 46, "vita" to 46,
    "xbox series" to 169, "xbox series x" to 169, "xbox series s" to 169, "xbox series x/s" to 169, "xbox series x|s" to 169,
    "xbox one" to 49, "xbox 360" to 12, "xbox" to 11, "original xbox" to 11,
    "switch" to 130, "nintendo switch" to 130,
    "wii u" to 41, "nintendo wii u" to 41, "wii" to 5, "nintendo wii" to 5,
    "gamecube" to 21, "game cube" to 21, "nintendo gamecube" to 21, "gc" to 21,
    "n64" to 4, "nintendo 64" to 4,
    "snes" to 19, "super nintendo" to 19, "super nintendo entertainment system" to 19, "super famicom" to 19, "sfc" to 19,
    "nes" to 18, "nintendo entertainment system" to 18, "famicom" to 18,
    "gba" to 24, "game boy advance" to 24, "nintendo game boy advance" to 24,
    "gbc" to 22, "game boy color" to 22, "game boy colour" to 22,
    "gb" to 33, "game boy" to 33,
    "ds" to 20, "nds" to 20, "nintendo ds" to 20, "3ds" to 37, "nintendo 3ds" to 37,
    "dreamcast" to 23, "sega dreamcast" to 23, "dc" to 23,
    "saturn" to 32, "sega saturn" to 32,
    "genesis" to 29, "mega drive" to 29, "megadrive" to 29, "sega genesis" to 29, "sega mega drive" to 29,
    "sega mega drive/genesis" to 29, "mega drive/genesis" to 29,
)

private val IGDB_PLATFORM_NAMES_BY_ID = mapOf(
    6 to "Windows", 3 to "Linux", 14 to "Mac", 167 to "PlayStation 5", 48 to "PlayStation 4", 9 to "PlayStation 3",
    8 to "PlayStation 2", 7 to "PlayStation", 38 to "PSP", 46 to "PlayStation Vita", 169 to "Xbox Series",
    49 to "Xbox One", 12 to "Xbox 360", 11 to "Xbox", 130 to "Switch", 41 to "Wii U", 5 to "Wii", 21 to "GameCube",
    4 to "Nintendo 64", 19 to "Super Nintendo", 18 to "NES", 24 to "Game Boy Advance", 22 to "Game Boy Color",
    33 to "Game Boy", 20 to "Nintendo DS", 37 to "Nintendo 3DS", 23 to "Dreamcast", 32 to "Saturn", 29 to "Genesis",
)

private fun normalizePlatformKey(platform: String): String = platform.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

/** IGDB numeric platform id(s) for a human or IGDB platform name. */
fun igdbPlatformIds(platform: String): List<Int> {
    val key = normalizePlatformKey(platform)
    if (key.isEmpty()) return emptyList()
    IGDB_PLATFORM_IDS_BY_NAME[key]?.let { return listOf(it) }
    val stripped = key.removePrefix("sony ").removePrefix("nintendo ").removePrefix("microsoft ").removePrefix("sega ").trim()
    IGDB_PLATFORM_IDS_BY_NAME[stripped]?.let { return listOf(it) }
    return emptyList()
}

/** Whether [wanted] plausibly appears among a game's [candidates] platform labels. */
fun gamePlatformMatches(wanted: String, candidates: List<String>): Boolean {
    if (wanted.isBlank() || candidates.isEmpty()) return false
    val wantedIds = igdbPlatformIds(wanted).toSet()
    val candidateIds = candidates.flatMap { igdbPlatformIds(it) }.toSet()
    if (wantedIds.isNotEmpty() && candidateIds.isNotEmpty()) return (wantedIds intersect candidateIds).isNotEmpty()
    val w = GameIdentity.normalizePart(wanted)
    return w.isNotBlank() && candidates.any { c ->
        val k = GameIdentity.normalizePart(c)
        k == w || (w.length >= 3 && w in k)
    }
}

private fun JsonObject.longVal(key: String): Long? =
    (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }

private fun JsonObject.boolVal(key: String): Boolean =
    (get(key) as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)

private fun idList(element: JsonElement?): List<Long> {
    val array = element as? JsonArray ?: return emptyList()
    return array.mapNotNull { item ->
        when (item) {
            is JsonObject -> item.longVal("id")
            is JsonPrimitive -> item.longOrNull ?: item.contentOrNull?.trim()?.toLongOrNull()
            else -> null
        }
    }.filter { it > 0 }.distinct()
}

/**
 * Self-contained IGDB (Twitch OAuth + APICalypse) and Wikipedia/Wikidata fallback catalog for non-Steam games.
 * Secrets and tokens stay in memory only and are never logged.
 */
class NonSteamCatalog(
    http: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true; coerceInputValues = true },
    private val credentials: () -> Pair<String, String>? = { null },
    private val igdbBaseUrl: String = "https://api.igdb.com/v4",
    private val twitchTokenUrl: String = "https://id.twitch.tv/oauth2/token",
    private val wikiBaseUrl: String = "https://es.wikipedia.org/w/api.php",
    private val clock: () -> Long = System::currentTimeMillis,
    private val callTimeoutMs: Long = 10_000L,
) {
    private class Token(val value: String, val expiresAtMs: Long)

    private val client: OkHttpClient = http.newBuilder().cache(null).followRedirects(false)
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
    private val tokenMutex = Mutex()
    @Volatile private var cachedToken: Token? = null

    private val searchCache = object : LinkedHashMap<String, List<NonSteamGameInfo>>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<NonSteamGameInfo>>) = size > 512
    }
    private val wikiCache = object : LinkedHashMap<String, List<Work>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Work>>) = size > 128
    }

    fun hasCredentials(): Boolean {
        val pair = credentials() ?: return false
        return pair.first.isNotBlank() && pair.second.isNotBlank()
    }

    private fun apicalypseString(raw: String): String {
        val clean = raw.filter { !it.isISOControl() }.trim().take(120)
        return "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    private suspend fun accessToken(): String {
        cachedToken?.takeIf { it.expiresAtMs - 60_000L > clock() }?.let { return it.value }
        return tokenMutex.withLock {
            cachedToken?.takeIf { it.expiresAtMs - 60_000L > clock() }?.let { return@withLock it.value }
            val pair = credentials()?.takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
                ?: throw NonSteamUnavailableException("IGDB is not configured.")
            val form = FormBody.Builder()
                .add("client_id", pair.first)
                .add("client_secret", pair.second)
                .add("grant_type", "client_credentials")
                .build()
            val request = Request.Builder().url(twitchTokenUrl).header("User-Agent", USER_AGENT).post(form).build()
            val result = try {
                client.fetch(request, MAX_HTTP_BODY)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw NonSteamUnavailableException("IGDB authentication request failed.", e)
            }
            if (!result.isSuccessful) throw NonSteamUnavailableException("IGDB authentication failed (HTTP ${result.code}).")
            val root = runCatching { json.parseToJsonElement(result.body) as? JsonObject }.getOrNull()
            val token = root?.str("access_token")?.takeIf { it.isNotBlank() }
                ?: throw NonSteamUnavailableException("IGDB authentication response had no token.")
            val expiresIn = root.longVal("expires_in") ?: 3600L
            val tokenEntry = Token(token, clock() + expiresIn.coerceAtLeast(120L) * 1000L)
            cachedToken = tokenEntry
            tokenEntry.value
        }
    }

    private suspend fun igdbPost(endpoint: String, body: String, canRetryAuth: Boolean = true): JsonArray {
        val pair = credentials()?.takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
            ?: throw NonSteamUnavailableException("IGDB is not configured.")
        val token = accessToken()
        val request = Request.Builder().url("${igdbBaseUrl.trimEnd('/')}/$endpoint")
            .header("Client-ID", pair.first)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(body.toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        val result = try {
            client.fetch(request, MAX_HTTP_BODY)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw NonSteamUnavailableException("IGDB request failed.", e)
        }
        if ((result.code == 401 || result.code == 403) && canRetryAuth) {
            tokenMutex.withLock { if (cachedToken?.value == token) cachedToken = null }
            return igdbPost(endpoint, body, false)
        }
        if (!result.isSuccessful) throw NonSteamUnavailableException("IGDB returned HTTP ${result.code}.")
        val element = runCatching { json.parseToJsonElement(result.body) }.getOrNull()
        if (element is JsonObject && "error" in element) throw NonSteamUnavailableException("IGDB rejected the query.")
        return element as? JsonArray ?: throw NonSteamUnavailableException("IGDB returned an unexpected payload.")
    }

    /** Runs an authenticated `/games` APICalypse query and returns raw game objects. [whereClause] is APICalypse `where` body without keyword. */
    internal suspend fun igdbGames(
        whereClause: String,
        fields: String = IGDB_GAME_FIELDS,
        limit: Int = 20,
        sort: String? = null,
        searchTerm: String? = null,
    ): List<JsonObject> {
        val body = buildString {
            if (searchTerm != null) append("search ").append(apicalypseString(searchTerm)).append(";\n")
            if (fields.isNotBlank()) append("fields ").append(fields).append(";\n")
            if (whereClause.isNotBlank()) append("where ").append(whereClause).append(";\n")
            if (!sort.isNullOrBlank()) append("sort ").append(sort).append(";\n")
            append("limit ").append(limit.coerceIn(1, 50)).append(";\n")
        }
        return igdbPost("games", body).filterIsInstance<JsonObject>()
    }

    /** IGDB search. Throws [NonSteamUnavailableException] when IGDB cannot answer. */
    suspend fun search(title: String, platform: String = "", limit: Int = 5): List<NonSteamGameInfo> {
        val cleanTitle = title.filter { !it.isISOControl() }.trim()
        if (cleanTitle.isEmpty()) return emptyList()
        val cap = limit.coerceIn(1, 25)
        val key = "${GameIdentity.normalizePart(cleanTitle)}|${platform.trim().lowercase(Locale.ROOT)}|$cap"
        synchronized(searchCache) { searchCache[key] }?.let { return it }
        val platformIds = igdbPlatformIds(platform)
        val rows = igdbGames(
            whereClause = if (platformIds.isEmpty()) "" else "platforms = (${platformIds.joinToString(",")})",
            fields = IGDB_GAME_FIELDS,
            limit = cap,
            searchTerm = cleanTitle,
        )
        val result = rows.mapNotNull { parseInfo(it) }
        synchronized(searchCache) { searchCache[key] = result }
        return result
    }

    suspend fun byId(igdbId: Long): NonSteamGameInfo? {
        if (igdbId <= 0) return null
        return igdbGames(whereClause = "id = $igdbId", fields = IGDB_GAME_FIELDS, limit = 1).firstOrNull()?.let { parseInfo(it) }
    }

    suspend fun gamesByIds(ids: List<Long>, platformFallback: String = ""): List<Work> {
        val clean = ids.filter { it > 0 }.distinct().take(40)
        if (clean.isEmpty()) return emptyList()
        val rows = igdbGames(whereClause = "id = (${clean.joinToString(",")})", fields = IGDB_GAME_FIELDS, limit = clean.size)
        val byId = rows.mapNotNull { parseInfo(it) }.associateBy { it.igdbId }
        return clean.mapNotNull { byId[it] }.map { it.toWork(platformFallback) }.filter { runCatching { it.validate() }.isSuccess }
    }

    internal fun parseInfo(row: JsonObject): NonSteamGameInfo? {
        val id = row.longVal("id")?.takeIf { it > 0 } ?: return null
        val name = row.str("name")?.map { if (it.isISOControl()) ' ' else it }?.joinToString("")
            ?.trim()?.take(300) ?: return null
        val releaseSeconds = row.longVal("first_release_date")?.let { raw ->
            if (raw > 100_000_000_000L) raw / 1000L else raw
        }
        val year = releaseSeconds?.let {
            runCatching { Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year }.getOrNull()?.takeIf { y -> y in 1800..3000 }
        }
        val imageId = row.obj("cover").str("image_id")?.takeIf { it.matches(Regex("[A-Za-z0-9]+")) }
        val genres = row.rows("genres").mapNotNull { it.str("name")?.take(80) }.filter { it.isNotBlank() }.distinct().take(12)
        val platformNames = row.rows("platforms").mapNotNull { it.str("name") }
        val platforms = (if (platformNames.isNotEmpty()) platformNames
            else idList(row["platforms"]).mapNotNull { IGDB_PLATFORM_NAMES_BY_ID[it.toInt()] })
            .mapNotNull { sanitizePlatformLabel(it) }.distinct().take(16)
        val involved = row.rows("involved_companies")
        val devCompany = involved.firstOrNull { it.boolVal("developer") }?.obj("company")
        val company = devCompany ?: involved.firstOrNull { it.obj("company").str("name") != null }?.obj("company")
        val developer = (company?.str("name") ?: "").take(300)
        val devCompanyId = devCompany?.longVal("id")
        val companyIds = (listOfNotNull(devCompanyId) + involved.mapNotNull { it.obj("company").longVal("id") })
            .filter { it > 0 }.distinct().take(4)
        val franchiseIds = idList(row["franchises"]).ifEmpty { idList(row["franchises.name"]) }
        return NonSteamGameInfo(
            igdbId = id, name = name, slug = row.str("slug").orEmpty().take(200),
            summary = row.str("summary").orEmpty().clean(2000), year = year,
            coverUrl = imageId?.let { "https://images.igdb.com/igdb/image/upload/t_cover_big/$it.jpg" },
            genres = genres, platforms = platforms, developer = developer,
            franchiseIds = franchiseIds.take(20),
            similarIds = idList(row["similar_games"]).take(20),
            companyIds = companyIds,
            firstReleaseSeconds = releaseSeconds,
        )
    }

    /** Runs a bounded APICalypse query with an explicit sort (for franchise, company or similar lists). */
    suspend fun whereGames(
        whereClause: String,
        sort: String? = null,
        limit: Int = 20,
        fields: String = IGDB_GAME_FIELDS,
    ): List<NonSteamGameInfo> = igdbGames(whereClause, fields, limit, sort).mapNotNull { parseInfo(it) }

    /** Detailed game info including company ids and franchises (fields needed by related/saga builders). */
    suspend fun detailedById(igdbId: Long): NonSteamGameInfo? {
        if (igdbId <= 0) return null
        return igdbGames(whereClause = "id = $igdbId", fields = IGDB_RELATED_DETAIL_FIELDS, limit = 1).firstOrNull()?.let { parseInfo(it) }
    }

    /** Franchise name lookup, cached briefly by IGDB's game search cache size bounds. */
    suspend fun franchiseName(franchiseId: Long): String? {
        if (franchiseId <= 0) return null
        return try {
            igdbPost("franchises", "fields name;\nwhere id = $franchiseId;\nlimit 1;\n")
                .filterIsInstance<JsonObject>().firstOrNull()?.str("name")?.take(200)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** IGDB works first; when IGDB fails or has nothing, falls back to Wikipedia/Wikidata. Never throws except cancellation. */
    suspend fun searchWithFallback(title: String, platform: String = "", limit: Int = 5): List<Work> {
        val cap = limit.coerceIn(1, 10)
        if (title.isBlank()) return emptyList()
        if (hasCredentials()) {
            try {
                val igdb = search(title, platform, cap)
                    .let { hits -> if (hits.isEmpty() && platform.isNotBlank()) search(title, "", cap) else hits }
                val works = igdb.map { it.toWork(platform) }.filter { runCatching { it.validate() }.isSuccess }
                if (works.isNotEmpty()) return works.take(cap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall through to Wikipedia/Wikidata.
            }
        }
        return wikiGameWorks(title, platform, cap)
    }

    /** Wikipedia/Wikidata fallback producing `manual-` game works with `externalIds["wikidata"]` when known. */
    suspend fun wikiGameWorks(title: String, platform: String = "", limit: Int = 5): List<Work> {
        val cleanTitle = title.filter { !it.isISOControl() }.trim().take(160)
        if (cleanTitle.isEmpty()) return emptyList()
        val cap = limit.coerceIn(1, 10)
        val cacheKey = "${GameIdentity.normalizePart(cleanTitle)}|${platform.lowercase(Locale.ROOT)}|$cap"
        synchronized(wikiCache) { wikiCache[cacheKey] }?.let { return it }

        val apiUrl = wikiBaseUrl.toHttpUrlOrNull() ?: return emptyList()
        val lang = apiUrl.host.substringBefore('.').takeIf { it.length == 2 } ?: "es"
        val gameWord = if (lang == "en") "video game" else "videojuego"

        suspend fun get(params: List<Pair<String, String>>): JsonObject? {
            val urlBuilder = apiUrl.newBuilder()
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            val request = Request.Builder().url(urlBuilder.build()).header("User-Agent", USER_AGENT).get().build()
            val result = try {
                client.fetch(request, MAX_HTTP_BODY)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return null
            }
            if (!result.isSuccessful) return null
            return runCatching { json.parseToJsonElement(result.body) as? JsonObject }.getOrNull()?.takeIf { "error" !in it }
        }

        suspend fun searchIds(term: String): List<Long> {
            val data = get(listOf(
                "action" to "query", "list" to "search", "srsearch" to term, "srlimit" to (cap * 2).coerceAtMost(20).toString(),
                "format" to "json", "utf8" to "1",
            )) ?: return emptyList()
            return data.obj("query").rows("search").mapNotNull { it.longVal("pageid")?.takeIf { id -> id > 0 } }.distinct().take(cap * 2)
        }

        var ids = searchIds("$cleanTitle $gameWord")
        if (ids.isEmpty()) ids = searchIds(cleanTitle)
        if (ids.isEmpty()) return emptyList()

        val details = get(listOf(
            "action" to "query", "pageids" to ids.take(cap * 2).joinToString("|"),
            "prop" to "pageprops|extracts|pageimages|info", "ppprop" to "wikibase_item",
            "exintro" to "1", "explaintext" to "1", "exchars" to "1200",
            "piprop" to "thumbnail|original", "pithumbsize" to "480", "inprop" to "url", "redirects" to "1",
            "format" to "json", "utf8" to "1",
        )) ?: return emptyList()
        val pagesElement = details.obj("query")["pages"]
        val pages: List<JsonObject> = when (pagesElement) {
            is JsonObject -> pagesElement.values.filterIsInstance<JsonObject>()
            is JsonArray -> pagesElement.filterIsInstance<JsonObject>()
            else -> emptyList()
        }
        val byPageId = pages.associateBy { it.longVal("pageid") }
        val qualifier = Regex(" \\((?:videojuego|video game|juego|game|juego electrónico)[^)]*\\)$", RegexOption.IGNORE_CASE)

        val works = ids.mapNotNull { pageId -> byPageId[pageId] }.mapNotNull { page ->
            val props = page.obj("pageprops")
            if ("disambiguation" in props) return@mapNotNull null
            val rawTitle = page.str("title") ?: return@mapNotNull null
            if (rawTitle.startsWith("List of ", ignoreCase = true) || rawTitle.startsWith("Lista de ", ignoreCase = true)) return@mapNotNull null
            val name = rawTitle.replace(qualifier, "").trim().take(300).ifBlank { rawTitle.take(300) }
            val qid = props.str("wikibase_item")?.takeIf { it.matches(Regex("Q[0-9]+")) }
            val seed = qid ?: "page:${page.longVal("pageid") ?: name}"
            val uuid = UUID.nameUUIDFromBytes("wiki-game:$seed".toByteArray(Charsets.UTF_8)).toString()
            val summary = page.str("extract").orEmpty().clean(2000)
            val image = listOfNotNull(page.obj("thumbnail").str("source"), page.obj("original").str("source"))
                .firstOrNull()?.let { if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it }
                ?.takeIf { it.startsWith("https://") && it.length <= 1024 }
            val link = page.str("fullurl")?.takeIf { it.startsWith("https://") && it.length <= 1024 }
                ?: "https://$lang.wikipedia.org/?curid=${page.longVal("pageid") ?: ""}"
            Work(
                key = "manual-$uuid", kind = Kind.GAME, title = name, by = "", image = image, link = link,
                description = summary, steamId = null,
                platforms = listOfNotNull(sanitizePlatformLabel(platform)),
                externalIds = if (qid != null) mapOf("wikidata" to qid) else emptyMap(),
                gameUuid = uuid,
            ).takeIf { runCatching { it.validate() }.isSuccess }
        }.distinctBy { it.key }.take(cap)

        synchronized(wikiCache) { wikiCache[cacheKey] = works }
        return works
    }
}
