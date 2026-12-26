package dev.steamshelf.data.steam

import dev.steamshelf.data.net.HttpStatusException
import dev.steamshelf.data.net.fetchString
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.StoreInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** A Steam failure the UI can explain; [message] stays English for logs, [reason] and [detail] drive the UI text. */
class SteamApiException(val reason: Reason, message: String, val detail: String? = null) : Exception(message) {
    enum class Reason {
        NO_GAMES,
        KEY_REJECTED,
        RATE_LIMITED,
        HTTP_ERROR,
        PROFILE_NOT_FOUND,
        VANITY_NOT_FOUND,
        SIGN_IN_INVALID,
        SIGN_IN_CANCELLED,
        SIGN_IN_UNEXPECTED,
        SIGN_IN_NO_STEAM_ID,
        SIGN_IN_NOT_VERIFIED,
        FAMILY_TOKEN_INVALID,
        FAMILY_WRONG_ACCOUNT,
        FAMILY_NOT_MEMBER,
    }
}

data class SteamProfile(
    val steamId: String,
    val personaName: String,
    val avatarUrl: String?,
    val profileUrl: String?,
)

/** One game hit from Steam store search, already carrying full store metadata. */
@Serializable
data class SteamStoreMatch(
    val appId: Int,
    val name: String,
    val store: StoreInfo,
)

/** Steam Web API + public store endpoints. */
class SteamApi(
    private val client: OkHttpClient,
    private val json: Json,
    private val baseUrl: String = API_BASE,
) {

    suspend fun getOwnedGames(apiKey: String, steamId: String, includeFreeGames: Boolean): List<OwnedGame> {
        val url = api("IPlayerService/GetOwnedGames/v1/")
            .addQueryParameter("key", apiKey)
            .addQueryParameter("steamid", steamId)
            .addQueryParameter("include_appinfo", "1")
            .addQueryParameter("include_played_free_games", if (includeFreeGames) "1" else "0")
            .addQueryParameter("skip_unvetted_apps", "0")
            .addQueryParameter("format", "json")
            .build()
        val body = get(url)
        val response = try {
            json.decodeFromString<OwnedGamesEnvelope>(body).response
        } catch (_: kotlinx.serialization.SerializationException) {
            throw SteamApiException(
                SteamApiException.Reason.HTTP_ERROR,
                "Steam returned an unreadable library response.",
                "200",
            )
        }
        val games = response.games
        if (games == null) {
            if (response.gameCount != null && response.gameCount != 0) {
                throw incompleteLibraryException(response.gameCount, 0)
            }
            throw SteamApiException(
                SteamApiException.Reason.NO_GAMES,
                "Steam returned no games. Make sure the API key belongs to this account, " +
                    "or set \"Game details\" to Public in your Steam privacy settings.",
            )
        }
        // Never save a truncated HTTP 200 library over a complete cache.
        if (response.gameCount != null && response.gameCount != games.size) {
            throw incompleteLibraryException(response.gameCount, games.size)
        }
        return games.map {
            OwnedGame(
                appId = it.appid,
                name = it.name ?: "App ${it.appid}",
                playtimeForever = effectivePlaytimeMinutes(it.playtimeForever, it.playtimeDisconnected),
                playtime2Weeks = it.playtime2Weeks,
                lastPlayed = it.lastPlayed,
                playtimeLinux = it.playtimeLinux,
                playtimeDeck = it.playtimeDeck,
                playtimeDisconnected = it.playtimeDisconnected,
            )
        }
    }

    /**
     * Games other members of the user's Steam Family share with them. Steam only answers this with a
     * short-lived sign-in token ([accessToken], the store's `webapi_token`), never with the Web API key,
     * so callers use the token once and keep only the result. Apps the user owns are left out.
     */
    suspend fun getFamilySharedGames(accessToken: String, steamId: String): List<OwnedGame> {
        val token = accessToken.trim()
        val tokenOwner = tokenSteamId(token) ?: throw SteamApiException(
            SteamApiException.Reason.FAMILY_TOKEN_INVALID,
            "That isn't a valid Steam sign-in token.",
        )
        if (tokenOwner != steamId) {
            throw SteamApiException(
                SteamApiException.Reason.FAMILY_WRONG_ACCOUNT,
                "The Steam sign-in belongs to another account ($tokenOwner).",
                tokenOwner,
            )
        }
        val groupUrl = api("IFamilyGroupsService/GetFamilyGroupForUser/v1/")
            .addQueryParameter("access_token", token)
            .build()
        val group = json.decodeFromString<FamilyGroupEnvelope>(familyGet(groupUrl)).response
        val groupId = group.familyGroupId?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" && !group.notMember }
            ?: throw SteamApiException(SteamApiException.Reason.FAMILY_NOT_MEMBER, "This Steam account isn't in a Steam Family.")
        val appsUrl = api("IFamilyGroupsService/GetSharedLibraryApps/v1/")
            .addQueryParameter("access_token", token)
            .addQueryParameter("family_groupid", groupId)
            .addQueryParameter("include_own", "false")
            .addQueryParameter("include_excluded", "false")
            .addQueryParameter("include_free", "false")
            .addQueryParameter("include_non_games", "false")
            .addQueryParameter("steamid", steamId)
            .build()
        val apps = json.decodeFromString<SharedAppsEnvelope>(familyGet(appsUrl)).response.apps
        return apps
            .filter { it.appid > 0 && it.excludeReason == 0 && it.ownerSteamIds.none { owner -> owner.content == steamId } }
            .distinctBy { it.appid }
            .map {
                OwnedGame(
                    appId = it.appid,
                    name = it.name?.takeIf(String::isNotBlank) ?: "App ${it.appid}",
                    playtimeForever = it.playtime,
                    lastPlayed = it.lastPlayed,
                    familyShared = true,
                )
            }
    }

    private suspend fun familyGet(url: HttpUrl): String = try {
        client.fetchString(Request.Builder().url(url).build())
    } catch (e: HttpStatusException) {
        throw when (e.code) {
            401, 403 -> SteamApiException(
                SteamApiException.Reason.FAMILY_TOKEN_INVALID,
                "Steam didn't accept the sign-in token (HTTP ${e.code}). Sign in again and retry.",
                e.code.toString(),
            )
            429 -> SteamApiException(SteamApiException.Reason.RATE_LIMITED, "Steam is rate limiting requests. Try again in a few minutes.")
            else -> SteamApiException(SteamApiException.Reason.HTTP_ERROR, "Steam API error (HTTP ${e.code}).", e.code.toString())
        }
    }

    suspend fun getPlayerSummary(apiKey: String, steamId: String): SteamProfile {
        val url = api("ISteamUser/GetPlayerSummaries/v2/")
            .addQueryParameter("key", apiKey)
            .addQueryParameter("steamids", steamId)
            .build()
        val player = json.decodeFromString<PlayersEnvelope>(get(url)).response.players.firstOrNull()
            ?: throw SteamApiException(SteamApiException.Reason.PROFILE_NOT_FOUND, "No Steam profile found for $steamId.", steamId)
        return SteamProfile(player.steamid, player.personaname, player.avatarfull, player.profileurl)
    }

    suspend fun resolveVanity(apiKey: String, vanity: String): String {
        val url = api("ISteamUser/ResolveVanityURL/v1/")
            .addQueryParameter("key", apiKey)
            .addQueryParameter("vanityurl", vanity)
            .build()
        val response = json.decodeFromString<VanityEnvelope>(get(url)).response
        return response.steamid?.takeIf { response.success == 1 }
            ?: throw SteamApiException(
                SteamApiException.Reason.VANITY_NOT_FOUND,
                "Couldn't find a Steam profile called \"$vanity\".",
                vanity,
            )
    }

    /**
     * Batched store metadata in [language] (a [SteamLanguage] code). Apps the store doesn't know (delisted,
     * region-locked) come back with found=false.
     */
    suspend fun getStoreItems(
        appIds: List<Int>,
        countryCode: String,
        now: Long,
        language: String = SteamLanguage.ENGLISH,
    ): List<StoreInfo> {
        val byId = storeItems(appIds, countryCode, language)
        return appIds.map { id ->
            val item = byId[id]
            if (item == null || item.success != 1) StoreInfo(appId = id, fetchedAt = now, found = false)
            else item.toStoreInfo(id, now, language)
        }
    }

    /** The base games among [appIds], named and in that order. DLC, soundtracks and delisted apps are left out. */
    suspend fun getStoreGames(appIds: List<Int>, countryCode: String, now: Long, language: String): List<SteamStoreMatch> {
        if (appIds.isEmpty()) return emptyList()
        val byId = storeItems(appIds, countryCode, language)
        return appIds.mapNotNull { id -> byId[id]?.toMatch(now, language) }
    }

    private suspend fun storeItems(appIds: List<Int>, countryCode: String, language: String): Map<Int?, StoreItemDto> {
        val input = buildJsonObject {
            putJsonArray("ids") { appIds.forEach { id -> addJsonObject { put("appid", id) } } }
            putJsonObject("context") {
                put("language", language)
                put("country_code", countryCode)
            }
            putJsonObject("data_request") { putStoreDataRequest() }
        }
        val url = api("IStoreBrowseService/GetItems/v1/")
            .addQueryParameter("input_json", input.toString())
            .build()
        val items = json.decodeFromString<StoreItemsEnvelope>(get(url)).response.storeItems
        // Unknown apps come back with appid 0 and the requested id in "id".
        return items.associateBy { it.appid?.takeIf { id -> id != 0 } ?: it.id }
    }

    /**
     * Searches the public Steam store catalog for base games matching [query], returning full store metadata
     * in [language] in a single request.
     */
    suspend fun searchStore(
        query: String,
        countryCode: String,
        now: Long,
        language: String = SteamLanguage.ENGLISH,
        maxResults: Int = 10,
    ): List<SteamStoreMatch> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val input = buildJsonObject {
            put("search_term", trimmed)
            put("max_results", maxResults)
            putJsonObject("filters") {
                putJsonObject("type_filters") { put("include_games", true) }
            }
            putJsonObject("context") {
                put("language", language)
                put("country_code", countryCode)
            }
            putJsonObject("data_request") { putStoreDataRequest() }
        }
        val url = api("IStoreQueryService/SearchSuggestions/v1/")
            .addQueryParameter("input_json", input.toString())
            .build()
        val items = json.decodeFromString<StoreItemsEnvelope>(get(url)).response.storeItems
        return items.mapNotNull { it.toMatch(now, language) }
    }

    private fun StoreItemDto.toMatch(now: Long, language: String): SteamStoreMatch? {
        val appId = appid?.takeIf { it > 0 } ?: id?.takeIf { it > 0 } ?: return null
        val title = name?.takeIf { it.isNotBlank() } ?: return null
        if (success != 1 || type != 0) return null
        return SteamStoreMatch(appId = appId, name = title, store = toStoreInfo(appId, now, language))
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putStoreDataRequest() {
        put("include_basic_info", true)
        put("include_tag_count", 20)
        put("include_platforms", true)
        put("include_release", true)
        put("include_reviews", true)
        put("include_assets", true)
    }

    suspend fun getTagNames(language: String = SteamLanguage.ENGLISH): Map<Int, String> {
        val url = api("IStoreService/GetTagList/v1/").addQueryParameter("language", language).build()
        return json.decodeFromString<TagListEnvelope>(get(url)).response.tags.associate { it.tagid to it.name }
    }

    private suspend fun get(url: HttpUrl): String = try {
        client.fetchString(Request.Builder().url(url).build())
    } catch (e: HttpStatusException) {
        throw when (e.code) {
            401, 403 -> SteamApiException(
                SteamApiException.Reason.KEY_REJECTED,
                "Steam rejected the API key (HTTP ${e.code}). Check that it's correct.",
                e.code.toString(),
            )
            429 -> SteamApiException(SteamApiException.Reason.RATE_LIMITED, "Steam is rate limiting requests. Try again in a few minutes.")
            else -> SteamApiException(SteamApiException.Reason.HTTP_ERROR, "Steam API error (HTTP ${e.code}).", e.code.toString())
        }
    }

    private fun api(path: String): HttpUrl.Builder = "${baseUrl.trimEnd('/')}/$path".toHttpUrl().newBuilder()

    private fun incompleteLibraryException(expected: Int, actual: Int) = SteamApiException(
        // Reuses HTTP_ERROR so exhaustive Reason `when`s in app/server don't need new branches.
        SteamApiException.Reason.HTTP_ERROR,
        "Steam returned an incomplete game list (expected $expected games, received $actual). Please try again.",
        "200",
    )

    private fun effectivePlaytimeMinutes(forever: Int, disconnected: Int): Int =
        (forever.toLong() + disconnected.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun StoreItemDto.toStoreInfo(appId: Int, now: Long, language: String): StoreInfo {
        fun asset(file: String?): String? {
            val format = assets?.assetUrlFormat ?: return null
            if (file.isNullOrBlank()) return null
            return "$ASSET_BASE${format.replace("\${FILENAME}", file)}"
        }
        val summary = reviews?.summaryFiltered
        return StoreInfo(
            appId = appId,
            fetchedAt = now,
            found = true,
            shortDescription = basicInfo?.shortDescription,
            developers = basicInfo?.developers.orEmpty().map { it.name },
            publishers = basicInfo?.publishers.orEmpty().map { it.name },
            releaseDate = release?.steamReleaseDate ?: release?.originalReleaseDate,
            windows = platforms?.windows == true,
            mac = platforms?.mac == true,
            linux = platforms?.steamosLinux == true,
            deckCompat = platforms?.steamDeckCompatCategory ?: 0,
            tagIds = tagids,
            playerCategoryIds = categories?.supportedPlayerCategoryIds.orEmpty(),
            controllerCategoryIds = categories?.controllerCategoryIds.orEmpty(),
            reviewPercent = summary?.percentPositive?.takeIf { (summary.reviewCount ?: 0) > 0 },
            reviewCount = summary?.reviewCount,
            reviewLabel = summary?.reviewScoreLabel,
            headerImage = asset(assets?.header),
            capsuleImage = asset(assets?.libraryCapsule ?: assets?.libraryCapsule2x),
            heroImage = asset(assets?.libraryHero),
            language = language,
        )
    }

    companion object {
        const val API_BASE = "https://api.steampowered.com"

        /** Signed-in store page whose JSON carries the `webapi_token` needed for Steam Family. */
        const val STORE_TOKEN_URL = "https://store.steampowered.com/pointssummary/ajaxgetasyncconfig"

        private val lenientJson = Json { ignoreUnknownKeys = true }

        /** The `webapi_token` from [STORE_TOKEN_URL]'s response, or null when the store session isn't signed in. */
        fun parseStoreToken(body: String): String? = runCatching {
            lenientJson.decodeFromString<AsyncConfigEnvelope>(body).data?.webapiToken?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()

        /** The SteamID a sign-in token (a JWT) was issued to, read from its `sub` claim; null if it isn't one. */
        fun tokenSteamId(token: String): String? {
            val parts = token.trim().split('.')
            if (parts.size != 3) return null
            return runCatching {
                val payload = java.util.Base64.getUrlDecoder().decode(parts[1].trimEnd('=')).decodeToString()
                lenientJson.decodeFromString<TokenClaims>(payload).sub?.takeIf { it.matches(Regex("^\\d{17}$")) }
            }.getOrNull()
        }
        private const val ASSET_BASE = "https://shared.akamai.steamstatic.com/store_item_assets/"
    }
}

@Serializable
private data class OwnedGamesEnvelope(val response: OwnedGamesResponse = OwnedGamesResponse())

@Serializable
private data class OwnedGamesResponse(
    val games: List<OwnedGameDto>? = null,
    @SerialName("game_count") val gameCount: Int? = null,
)

@Serializable
private data class OwnedGameDto(
    val appid: Int,
    val name: String? = null,
    @SerialName("playtime_forever") val playtimeForever: Int = 0,
    @SerialName("playtime_2weeks") val playtime2Weeks: Int = 0,
    @SerialName("playtime_linux_forever") val playtimeLinux: Int = 0,
    @SerialName("playtime_deck_forever") val playtimeDeck: Int = 0,
    @SerialName("rtime_last_played") val lastPlayed: Long = 0,
    @SerialName("playtime_disconnected") val playtimeDisconnected: Int = 0,
)

@Serializable
private data class AsyncConfigEnvelope(val success: Int = 0, val data: AsyncConfigData? = null)

@Serializable
private data class AsyncConfigData(@SerialName("webapi_token") val webapiToken: String? = null)

@Serializable
private data class TokenClaims(val sub: String? = null)

@Serializable
private data class FamilyGroupEnvelope(val response: FamilyGroupResponse = FamilyGroupResponse())

@Serializable
private data class FamilyGroupResponse(
    @SerialName("family_groupid") val familyGroupId: JsonPrimitive? = null,
    @SerialName("is_not_member_of_any_group") val notMember: Boolean = false,
)

@Serializable
private data class SharedAppsEnvelope(val response: SharedAppsResponse = SharedAppsResponse())

@Serializable
private data class SharedAppsResponse(val apps: List<SharedAppDto> = emptyList())

@Serializable
private data class SharedAppDto(
    val appid: Int = 0,
    val name: String? = null,
    @SerialName("owner_steamids") val ownerSteamIds: List<JsonPrimitive> = emptyList(),
    @SerialName("exclude_reason") val excludeReason: Int = 0,
    @SerialName("rt_playtime") val playtime: Int = 0,
    @SerialName("rt_last_played") val lastPlayed: Long = 0,
)

@Serializable
private data class PlayersEnvelope(val response: PlayersResponse = PlayersResponse())

@Serializable
private data class PlayersResponse(val players: List<PlayerDto> = emptyList())

@Serializable
private data class PlayerDto(
    val steamid: String,
    val personaname: String = "",
    val avatarfull: String? = null,
    val profileurl: String? = null,
)

@Serializable
private data class VanityEnvelope(val response: VanityResponse = VanityResponse())

@Serializable
private data class VanityResponse(val steamid: String? = null, val success: Int = 0)

@Serializable
private data class TagListEnvelope(val response: TagListResponse = TagListResponse())

@Serializable
private data class TagListResponse(val tags: List<TagDto> = emptyList())

@Serializable
private data class TagDto(val tagid: Int, val name: String)

@Serializable
private data class StoreItemsEnvelope(val response: StoreItemsResponse = StoreItemsResponse())

@Serializable
private data class StoreItemsResponse(@SerialName("store_items") val storeItems: List<StoreItemDto> = emptyList())

@Serializable
private data class StoreItemDto(
    val id: Int? = null,
    val appid: Int? = null,
    val name: String? = null,
    val type: Int = 0,
    val success: Int = 0,
    val tagids: List<Int> = emptyList(),
    val categories: CategoriesDto? = null,
    val reviews: ReviewsDto? = null,
    @SerialName("basic_info") val basicInfo: BasicInfoDto? = null,
    val release: ReleaseDto? = null,
    val platforms: PlatformsDto? = null,
    val assets: AssetsDto? = null,
)

@Serializable
private data class CategoriesDto(
    @SerialName("supported_player_categoryids") val supportedPlayerCategoryIds: List<Int> = emptyList(),
    @SerialName("controller_categoryids") val controllerCategoryIds: List<Int> = emptyList(),
)

@Serializable
private data class ReviewsDto(@SerialName("summary_filtered") val summaryFiltered: ReviewSummaryDto? = null)

@Serializable
private data class ReviewSummaryDto(
    @SerialName("review_count") val reviewCount: Int? = null,
    @SerialName("percent_positive") val percentPositive: Int? = null,
    @SerialName("review_score_label") val reviewScoreLabel: String? = null,
)

@Serializable
private data class BasicInfoDto(
    @SerialName("short_description") val shortDescription: String? = null,
    val publishers: List<NameDto> = emptyList(),
    val developers: List<NameDto> = emptyList(),
)

@Serializable
private data class NameDto(val name: String)

@Serializable
private data class ReleaseDto(
    @SerialName("steam_release_date") val steamReleaseDate: Long? = null,
    @SerialName("original_release_date") val originalReleaseDate: Long? = null,
)

@Serializable
private data class PlatformsDto(
    val windows: Boolean = false,
    val mac: Boolean = false,
    @SerialName("steamos_linux") val steamosLinux: Boolean = false,
    @SerialName("steam_deck_compat_category") val steamDeckCompatCategory: Int = 0,
)

@Serializable
private data class AssetsDto(
    @SerialName("asset_url_format") val assetUrlFormat: String? = null,
    val header: String? = null,
    @SerialName("library_capsule") val libraryCapsule: String? = null,
    @SerialName("library_capsule_2x") val libraryCapsule2x: String? = null,
    @SerialName("library_hero") val libraryHero: String? = null,
)
