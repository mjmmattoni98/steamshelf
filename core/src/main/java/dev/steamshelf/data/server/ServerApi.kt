package dev.steamshelf.data.server

import dev.steamshelf.data.Backup
import dev.steamshelf.data.BackupBundle
import dev.steamshelf.data.MAX_BACKUP_BYTES
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.net.fetch
import dev.steamshelf.data.net.await
import kotlinx.coroutines.withContext
import dev.steamshelf.data.achievements.GameAchievementDetails
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.*
import dev.steamshelf.model.GameList
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.model.StoreInfo
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class ServerApiException(
    val reason: Reason,
    val detail: String? = null,
) : IOException(detail ?: reason.name) {
    enum class Reason {
        INVALID_URL,
        UNAUTHORIZED,
        NOT_FOUND,
        ACCOUNT_MISMATCH,
        INVALID_INPUT,
        PAYLOAD_TOO_LARGE,
        HTTP_ERROR,
        INVALID_RESPONSE,
    }
}

@Serializable
data class RemoteAccount(
    val steamId: String,
    val personaName: String = "",
    val avatarUrl: String? = null,
    val profileUrl: String? = null,
)

@Serializable
data class LibrarySnapshot(
    val account: RemoteAccount,
    val games: List<OwnedGame> = emptyList(),
    val store: List<StoreInfo> = emptyList(),
    val proton: List<ProtonInfo> = emptyList(),
    val hltb: List<HltbInfo> = emptyList(),
    val statuses: Map<Int, PlayStatus> = emptyMap(),
    val tagNames: Map<Int, String> = emptyMap(),
    val lists: List<GameList> = emptyList(),
    val customTitles: Map<Int, String> = emptyMap(),
    val ratings: Map<Int, Double> = emptyMap(),
    val lastLibrarySync: Long = 0,
    val shelf: Shelf? = null,
    /** True when Steam refresh failed or looked incomplete and the last complete snapshot was kept. */
    val libraryStale: Boolean = false,
    /** Machine-readable reason code (`INCOMPLETE_COUNT`, `IMPLAUSIBLE_DROP`, `FETCH_FAILED`), never secrets. */
    val libraryStaleReason: String? = null,
    val artworkOverrides: Map<Int, ArtworkOverride> = emptyMap(),
    val artworkOverridesRevision: Long = 0,
)

@Serializable
data class AchievementsOverview(
    val summaries: List<dev.steamshelf.data.achievements.GameAchievementSummary> = emptyList(),
    val stats: dev.steamshelf.data.achievements.AchievementStats = dev.steamshelf.data.achievements.AchievementStats(),
    val milestones: List<dev.steamshelf.data.achievements.AchievementMilestone> = emptyList(),
    val syncing: Boolean = false,
)

@Serializable
data class AchievementDetailsResponse(
    val details: dev.steamshelf.data.achievements.GameAchievementDetails? = null,
)

@Serializable
data class CreateListRequest(val name: String)

@Serializable
data class UpdateListRequest(
    val name: String? = null,
    val appIds: List<Int>? = null,
)

@Serializable
data class MoveGameRequest(val delta: Int)

@Serializable
data class ReorderListRequest(val appIds: List<Int>)

/** A short-lived Steam sign-in token the server uses once to fetch the Steam Family library. */
@Serializable
data class FamilyImportRequest(val accessToken: String)

@Serializable
data class ListEntryOverride(
    val appId: Int? = null,
    val source: LibrarySource? = null,
    val name: String? = null,
)

@Serializable
data class ListOverride(
    val name: String,
    val entries: List<ListEntryOverride> = emptyList(),
)

@Serializable
data class PlayStatusUpdate(val status: PlayStatus? = null, /** When it was set, if that wasn't now. */ val at: Long? = null)

@Serializable
data class RatingUpdate(val rating: Double? = null, val at: Long? = null)

/** Playtime for an imported game, in minutes. Null marks playtime as unknown. */
@Serializable
data class PlaytimeUpdate(val minutes: Int? = null)

@Serializable
enum class HltbAction { CONFIRM, NONE, AUTO, PICK }

@Serializable
data class HltbUpdate(
    val action: HltbAction,
    val match: HltbGame? = null,
)

@Serializable
data class HltbResponse(val hltb: HltbInfo? = null)

@Serializable
enum class SteamMatchAction { NONE, AUTO, PICK }

@Serializable
data class SteamMatchUpdate(
    val action: SteamMatchAction,
    val match: SteamStoreMatch? = null,
)

@Serializable
data class CustomTitleUpdate(val title: String? = null)

@Serializable
data class CustomTitleResponse(
    val customTitle: String? = null,
    val store: StoreInfo? = null,
    val proton: ProtonInfo? = null,
    val hltb: HltbInfo? = null,
)

@Serializable
data class GameDetailsResponse(
    val store: StoreInfo? = null,
    val proton: ProtonInfo? = null,
    val hltb: HltbInfo? = null,
)

@Serializable
data class ImportedGameOverride(
    val source: LibrarySource,
    val name: String,
    val status: PlayStatus? = null,
    val hltb: HltbInfo? = null,
    val customTitle: String? = null,
    val store: StoreInfo? = null,
    val rating: Double? = null,
)

@Serializable
data class ImportedGameEntry(
    val source: LibrarySource,
    val name: String,
    val minutesPlayed: Int? = null,
)

@Serializable
data class UserOverridesImport(
    val statuses: Map<Int, PlayStatus> = emptyMap(),
    val manualHltb: List<HltbInfo> = emptyList(),
    val imported: List<ImportedGameOverride> = emptyList(),
    val lists: List<ListOverride> = emptyList(),
    val ratings: Map<Int, Double> = emptyMap(),
    val shelf: Shelf? = null,
    val importedKeys: Map<String, ListEntryOverride> = emptyMap(),
    val importedGames: List<ImportedGameEntry> = emptyList(),
    val artworkOverrides: List<ArtworkOverride> = emptyList(),
)

const val LIBRARY_STALE_HEADER = "X-OmniShelf-Library-Stale"
const val LIBRARY_STALE_REASON_HEADER = "X-OmniShelf-Library-Stale-Reason"

data class LibraryFetch(
    val snapshot: LibrarySnapshot?,
    val etag: String?,
    /** When the server last read the library from Steam; also sent when the library itself hasn't changed. */
    val lastLibrarySync: Long? = null,
    val libraryStale: Boolean? = null,
    val libraryStaleReason: String? = null,
)

object ServerUrl {
    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "10.0.2.2")

    /**
     * Normalizes a user-entered server address (defaulting to HTTPS, trimming trailing slashes).
     * Plain HTTP is only accepted for loopback addresses so bearer tokens aren't sent in cleartext.
     */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.query != null || parsed.fragment != null) return null
        val allowedScheme = parsed.scheme == "https" ||
            (parsed.scheme == "http" && parsed.host.lowercase() in LOOPBACK_HOSTS)
        if (!allowedScheme) return null
        return parsed.toString().trimEnd('/')
    }
}

/** Client for a self-hosted SteamShelf server's JSON API. */
class ServerApi(
    baseClient: OkHttpClient,
    private val json: Json,
) {
    // API endpoints never redirect; disabling redirects avoids forwarding bearer tokens or reading HTML login pages.
    private val http: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** For whole libraries going up or down. */
    private val slow: OkHttpClient = http.newBuilder()
        .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    suspend fun integrations(connection: ServerConnection, edit: IntegrationEdit? = null): IntegrationState {
        val request = request(connection, "api/v1/integrations")
        if (edit != null) request.post(json.encodeToString(IntegrationEdit.serializer(), edit).toRequestBody(JSON_MEDIA_TYPE))
        return executeJson(request.build(), IntegrationState.serializer())
    }

    /**
     * Requests a lightweight delta ack when the local shelf is up to date with the server,
     * falling back seamlessly to decoding a full [Shelf] or re-fetching when behind.
     * Detects delta acks from either the response header or the self-identifying `deltaAck` JSON field
     * so a proxy stripping custom response headers can never cause an ack to decode as an empty [Shelf].
     */
    suspend fun changeShelf(
        connection: ServerConnection,
        change: Change,
        local: Shelf,
        ownedGameKeys: Set<String>,
    ): Shelf {
        val body = json.encodeToString(Change.serializer(), change).toRequestBody(JSON_MEDIA_TYPE)
        val req = request(connection, "api/v1/media/change")
            .header(MEDIA_DELTA_HEADER, "1")
            .post(body)
            .build()
        val response = http.fetch(req)
        if (response.isSuccessful && (response.mediaDelta || isDeltaAckBody(response.body))) {
            val ack = decode(response, ShelfChangeAck.serializer())
            val applied = runCatching {
                local.apply(
                    change = change,
                    games = ownedGameKeys,
                    now = ack.changedAt ?: 0L,
                    createdListId = ack.createdListId,
                )
            }.getOrNull()
            if (applied != null && applied.revision == ack.revision) return applied
            return getShelf(connection)
        }
        return decode(response, Shelf.serializer())
    }

    private fun isDeltaAckBody(body: String): Boolean {
        if (body.length > 1024 || !body.contains("\"deltaAck\"")) return false
        return runCatching {
            (json.parseToJsonElement(body) as? JsonObject)
                ?.get("deltaAck")
                ?.jsonPrimitive
                ?.booleanOrNull == true
        }.getOrDefault(false)
    }

    suspend fun getShelf(connection: ServerConnection, local: Shelf? = null): Shelf {
        val request = request(connection, "api/v1/media")
        if (local != null) request.header("If-None-Match", local.etag)
        val response = http.fetch(request.get().build())
        if (response.code == 304 && local != null) return local
        return decode(response, Shelf.serializer())
    }

    fun artworkRequest(connection: ServerConnection, reference: String): Request =
        request(connection, "api/v1/artwork/$reference").header("Accept", "image/*").build()

    suspend fun media(connection: ServerConnection, query: Lookup): Results {
        val body = json.encodeToString(Lookup.serializer(), query).toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/media/lookup").post(body).build()
        val client = if (query.analyze) {
            http.newBuilder()
                .readTimeout(95, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(105, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        } else {
            http
        }
        return executeJson(request, Results.serializer(), client = client)
    }

    suspend fun getLibrary(connection: ServerConnection): LibrarySnapshot =
        requireNotNull(getLibraryConditional(connection, ifNoneMatch = null).snapshot)

    suspend fun getLibraryConditional(connection: ServerConnection, ifNoneMatch: String?): LibraryFetch {
        val builder = request(connection, "api/v1/library")
        if (!ifNoneMatch.isNullOrBlank()) builder.header("If-None-Match", ifNoneMatch)
        val client = http.newBuilder()
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val result = client.fetch(builder.get().build())
        if (result.code == 304) {
            return LibraryFetch(
                snapshot = null, etag = result.etag ?: ifNoneMatch, lastLibrarySync = result.lastSync,
                libraryStale = result.libraryStale, libraryStaleReason = result.libraryStaleReason,
            )
        }
        return LibraryFetch(
            decode(result, LibrarySnapshot.serializer()), result.etag, result.lastSync,
            libraryStale = result.libraryStale, libraryStaleReason = result.libraryStaleReason,
        )
    }

    suspend fun setPlayStatus(connection: ServerConnection, appId: Int, status: PlayStatus?, at: Long? = null) {
        val body = json.encodeToString(PlayStatusUpdate.serializer(), PlayStatusUpdate(status, at))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/status").put(body).build()
        executeEmpty(request)
    }

    suspend fun setRating(connection: ServerConnection, appId: Int, rating: Double?, at: Long? = null) {
        val body = json.encodeToString(RatingUpdate.serializer(), RatingUpdate(rating, at))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/rating").put(body).build()
        executeEmpty(request)
    }

    suspend fun setPlaytime(connection: ServerConnection, appId: Int, minutes: Int?) {
        val body = json.encodeToString(PlaytimeUpdate.serializer(), PlaytimeUpdate(minutes))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/playtime").put(body).build()
        executeEmpty(request)
    }

    suspend fun updateHltb(connection: ServerConnection, appId: Int, update: HltbUpdate): HltbInfo? {
        val body = json.encodeToString(HltbUpdate.serializer(), update).toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/hltb").put(body).build()
        return executeJson(request, HltbResponse.serializer()).hltb
    }

    suspend fun searchHltb(connection: ServerConnection, query: String): List<HltbGame> {
        val url = endpoint(connection, "api/v1/hltb/search").newBuilder()
            .addQueryParameter("q", query)
            .build()
        val request = authorizedRequest(connection, url).get().build()
        return executeJson(request, ListSerializer(HltbGame.serializer()))
    }

    suspend fun searchSteam(connection: ServerConnection, query: String): List<SteamStoreMatch> {
        val url = endpoint(connection, "api/v1/steam/search").newBuilder()
            .addQueryParameter("q", query)
            .build()
        val request = authorizedRequest(connection, url).get().build()
        return executeJson(request, ListSerializer(SteamStoreMatch.serializer()), ::steamRateLimited)
    }

    suspend fun updateSteamMatch(connection: ServerConnection, appId: Int, update: SteamMatchUpdate): GameDetailsResponse {
        val body = json.encodeToString(SteamMatchUpdate.serializer(), update).toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/steam").put(body).build()
        return executeJson(request, GameDetailsResponse.serializer(), ::steamRateLimited)
    }

    suspend fun setCustomTitle(connection: ServerConnection, appId: Int, title: String?): CustomTitleResponse {
        val body = json.encodeToString(CustomTitleUpdate.serializer(), CustomTitleUpdate(title)).toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/$appId/title").put(body).build()
        return executeJson(request, CustomTitleResponse.serializer())
    }

    suspend fun ensureDetails(connection: ServerConnection, appId: Int): GameDetailsResponse {
        val request = request(connection, "api/v1/games/$appId/ensure-details")
            .post(EMPTY_BODY)
            .build()
        return executeJson(request, GameDetailsResponse.serializer())
    }

    suspend fun triggerSync(connection: ServerConnection, force: Boolean = false, wait: Boolean = false) {
        val url = endpoint(connection, "api/v1/sync").newBuilder()
            .apply {
                if (force) addQueryParameter("force", "true")
                if (wait) addQueryParameter("wait", "true")
            }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${connection.token}")
            .post(EMPTY_BODY)
            .build()
        val client = if (wait) {
            http.newBuilder()
                .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(50, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        } else {
            http
        }
        val result = client.fetch(request)
        checkStatus(result.code, result.body)
    }

    suspend fun mergeOverrides(connection: ServerConnection, overrides: UserOverridesImport): LibrarySnapshot {
        val body = json.encodeToString(UserOverridesImport.serializer(), overrides)
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/overrides/merge").post(body).build()
        val client = http.newBuilder()
            .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        return executeJson(request, LibrarySnapshot.serializer(), client = client)
    }

    suspend fun backup(connection: ServerConnection): Backup =
        executeJson(request(connection, "api/v1/backup").build(), Backup.serializer(), client = slow)

    suspend fun restore(connection: ServerConnection, backup: Backup, replace: Boolean): Boolean {
        val url = endpoint(connection, "api/v1/backup").newBuilder().addQueryParameter("replace", replace.toString()).build()
        val body = json.encodeToString(Backup.serializer(), backup).toRequestBody(JSON_MEDIA_TYPE)
        val result = slow.fetch(authorizedRequest(connection, url).post(body).build())
        // The server hasn't read the Steam library yet.
        if (result.code == 503) return false
        checkStatus(result.code, result.body)
        return true
    }

    suspend fun historyImport(connection: ServerConnection): ImportSummary? =
        executeJson(request(connection, "api/v1/import").build(), ImportStatus.serializer()).job

    suspend fun startImport(connection: ServerConnection, file: ByteArray): ImportSummary? =
        executeJson(request(connection, "api/v1/import").post(file.toRequestBody(null)).build(), ImportStatus.serializer(), client = slow).job

    suspend fun resumeImport(connection: ServerConnection): ImportSummary? =
        executeJson(request(connection, "api/v1/import/resume").post(EMPTY_BODY).build(), ImportStatus.serializer()).job

    suspend fun applyImport(connection: ServerConnection, choice: ImportChoice): ImportSummary? {
        val body = json.encodeToString(ImportChoice.serializer(), choice).toRequestBody(JSON_MEDIA_TYPE)
        return executeJson(request(connection, "api/v1/import/apply").post(body).build(), ImportStatus.serializer(), client = slow).job
    }

    suspend fun discardImport(connection: ServerConnection): ImportSummary? =
        executeJson(request(connection, "api/v1/import").delete().build(), ImportStatus.serializer()).job

    suspend fun importFamily(connection: ServerConnection, accessToken: String): LibrarySnapshot {
        val body = json.encodeToString(FamilyImportRequest.serializer(), FamilyImportRequest(accessToken))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/family").post(body).build()
        return executeJson(request, LibrarySnapshot.serializer())
    }

    suspend fun removeFamily(connection: ServerConnection): LibrarySnapshot {
        val request = request(connection, "api/v1/family").delete().build()
        return executeJson(request, LibrarySnapshot.serializer())
    }

    suspend fun createList(connection: ServerConnection, name: String): GameList {
        val body = json.encodeToString(CreateListRequest.serializer(), CreateListRequest(name))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/lists").post(body).build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun updateList(connection: ServerConnection, listId: String, update: UpdateListRequest): GameList {
        val body = json.encodeToString(UpdateListRequest.serializer(), update)
            .toRequestBody(JSON_MEDIA_TYPE)
        val url = endpoint(connection, "api/v1/lists").newBuilder().addPathSegment(listId).build()
        val request = authorizedRequest(connection, url).put(body).build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun deleteList(connection: ServerConnection, listId: String) {
        val url = endpoint(connection, "api/v1/lists").newBuilder().addPathSegment(listId).build()
        val request = authorizedRequest(connection, url).delete().build()
        executeEmpty(request)
    }

    suspend fun addGameToList(connection: ServerConnection, listId: String, appId: Int): GameList {
        val url = endpoint(connection, "api/v1/lists").newBuilder()
            .addPathSegment(listId)
            .addPathSegment("games")
            .addPathSegment(appId.toString())
            .build()
        val request = authorizedRequest(connection, url).put(EMPTY_BODY).build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun removeGameFromList(connection: ServerConnection, listId: String, appId: Int): GameList {
        val url = endpoint(connection, "api/v1/lists").newBuilder()
            .addPathSegment(listId)
            .addPathSegment("games")
            .addPathSegment(appId.toString())
            .build()
        val request = authorizedRequest(connection, url).delete().build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun moveGameInList(connection: ServerConnection, listId: String, appId: Int, delta: Int): GameList {
        val body = json.encodeToString(MoveGameRequest.serializer(), MoveGameRequest(delta))
            .toRequestBody(JSON_MEDIA_TYPE)
        val url = endpoint(connection, "api/v1/lists").newBuilder()
            .addPathSegment(listId)
            .addPathSegment("games")
            .addPathSegment(appId.toString())
            .addPathSegment("move")
            .build()
        val request = authorizedRequest(connection, url).post(body).build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun reorderListGames(connection: ServerConnection, listId: String, appIds: List<Int>): GameList {
        val body = json.encodeToString(ReorderListRequest.serializer(), ReorderListRequest(appIds))
            .toRequestBody(JSON_MEDIA_TYPE)
        val url = endpoint(connection, "api/v1/lists").newBuilder()
            .addPathSegment(listId)
            .addPathSegment("reorder")
            .build()
        val request = authorizedRequest(connection, url).post(body).build()
        return executeJson(request, GameList.serializer())
    }

    suspend fun agentTokens(connection: ServerConnection): AgentTokenList =
        executeJson(request(connection, "api/v1/agent-tokens").get().build(), AgentTokenList.serializer())

    suspend fun createAgentToken(connection: ServerConnection, label: String): AgentTokenCreated {
        val body = json.encodeToString(AgentTokenCreateRequest.serializer(), AgentTokenCreateRequest(label))
            .toRequestBody(JSON_MEDIA_TYPE)
        return executeJson(request(connection, "api/v1/agent-tokens").post(body).build(), AgentTokenCreated.serializer())
    }

    suspend fun revokeAgentToken(connection: ServerConnection, id: String) {
        executeEmpty(request(connection, "api/v1/agent-tokens/$id").delete().build())
    }

    suspend fun translateReview(connection: ServerConnection, body: dev.steamshelf.media.ReviewTranslateRequest): dev.steamshelf.media.ReviewTranslateResponse {
        val payload = json.encodeToString(dev.steamshelf.media.ReviewTranslateRequest.serializer(), body)
            .toRequestBody(JSON_MEDIA_TYPE)
        val client = http.newBuilder().callTimeout(90, java.util.concurrent.TimeUnit.SECONDS).build()
        return executeJson(request(connection, "api/v1/translate-review").post(payload).build(),
            dev.steamshelf.media.ReviewTranslateResponse.serializer(), client = client)
    }

    suspend fun serverBuildInfo(connection: ServerConnection): dev.steamshelf.data.server.ServerBuildInfo =
        executeJson(request(connection, "api/v1/meta").get().build(), dev.steamshelf.data.server.ServerBuildInfo.serializer())

    suspend fun achievements(connection: ServerConnection, forceSync: Boolean = false): AchievementsOverview {
        val url = endpoint(connection, "api/v1/achievements").newBuilder()
            .apply { if (forceSync) addQueryParameter("sync", "1") }.build()
        val client = if (forceSync) slow else http
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}").get().build()
        return executeJson(req, AchievementsOverview.serializer(), client = client)
    }

    suspend fun achievementDetails(connection: ServerConnection, appId: Int, refresh: Boolean = false): GameAchievementDetails {
        val url = endpoint(connection, "api/v1/achievements/$appId").newBuilder()
            .addQueryParameter("refresh", refresh.toString()).build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}").get().build()
        return executeJson(req, AchievementDetailsResponse.serializer(), client = slow).details
            ?: GameAchievementDetails(appId = appId)
    }

    suspend fun artworkOverrides(connection: ServerConnection): ArtworkOverridesSnapshot =
        executeJson(request(connection, "api/v1/artwork-overrides").get().build(), ArtworkOverridesSnapshot.serializer())

    suspend fun updateArtwork(connection: ServerConnection, edit: ArtworkOverrideEdit): ArtworkOverridesSnapshot {
        val body = json.encodeToString(ArtworkOverrideEdit.serializer(), edit).toRequestBody(JSON_MEDIA_TYPE)
        val request = request(connection, "api/v1/games/${edit.appId}/artwork").put(body).build()
        return executeJson(request, ArtworkOverridesSnapshot.serializer())
    }

    suspend fun clearArtwork(connection: ServerConnection, appId: Int): ArtworkOverridesSnapshot {
        val request = request(connection, "api/v1/games/$appId/artwork").delete().build()
        return executeJson(request, ArtworkOverridesSnapshot.serializer())
    }

    suspend fun uploadArtwork(
        connection: ServerConnection, appId: Int, slot: ArtworkSlot, bytes: ByteArray,
    ): ArtworkOverridesSnapshot {
        val url = endpoint(connection, "api/v1/games/$appId/artwork/upload").newBuilder()
            .addQueryParameter("slot", slot.name).build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}")
            .header("Content-Type", OCTET_STREAM_TYPE)
            .put(bytes.toRequestBody("application/octet-stream".toMediaType())).build()
        return executeJson(req, ArtworkOverridesSnapshot.serializer(), client = slow)
    }

    suspend fun searchSteamGridDb(connection: ServerConnection, appId: Int, type: SgdbAssetType): List<SgdbAsset> {
        val url = endpoint(connection, "api/v1/sgdb/$appId").newBuilder()
            .addQueryParameter("type", type.name).build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}").get().build()
        return executeJson(req, ListSerializer(SgdbAsset.serializer()))
    }

    suspend fun putSouvenirImage(connection: ServerConnection, imageId: String, bytes: ByteArray) {
        val req = request(connection, "api/v1/souvenirs/$imageId/image")
            .put(bytes.toRequestBody("application/octet-stream".toMediaType())).build()
        executeEmpty(req)
    }

    suspend fun getSouvenirImage(connection: ServerConnection, imageId: String): ByteArray? {
        val result = fetchBinary(request(connection, "api/v1/souvenirs/$imageId/image").get().build(), 4L * 1024 * 1024)
        if (result.code == 404) return null
        if (result.code !in 200..299) {
            checkStatus(result.code, result.body.decodeToString().take(200))
        }
        return result.body
    }

    suspend fun backupBytes(connection: ServerConnection, includeImages: Boolean = false): ByteArray {
        val url = endpoint(connection, "api/v1/backup").newBuilder()
            .addQueryParameter("includeImages", includeImages.toString()).build()
        val result = fetchBinary(request(connection, "api/v1/backup").get().url(url).build(), BackupBundle.MAX_ARCHIVE_BYTES)
        checkStatus(result.code, result.body.decodeToString().take(200))
        return result.body
    }

    suspend fun restoreBackupBytes(connection: ServerConnection, bytes: ByteArray, replace: Boolean): Boolean {
        val url = endpoint(connection, "api/v1/backup/restore").newBuilder()
            .addQueryParameter("replace", replace.toString()).build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}")
            .header("Content-Type", "application/octet-stream")
            .post(bytes.toRequestBody("application/octet-stream".toMediaType())).build()
        val result = fetchBinary(req, MAX_BACKUP_BYTES)
        if (result.code == 503) return false
        checkStatus(result.code, result.body.decodeToString().take(200))
        return true
    }

    private class BinaryBody(val code: Int, val body: ByteArray)

    private suspend fun fetchBinary(request: Request, maxBytes: Long): BinaryBody {
        val response = http.newBuilder().callTimeout(120, java.util.concurrent.TimeUnit.SECONDS).build()
            .newCall(request).await()
        return withContext(kotlinx.coroutines.Dispatchers.IO) {
            response.use { res ->
                val raw = res.body.byteStream()
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = raw.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw java.io.IOException("Binary response exceeded size limit")
                    out.write(buf, 0, read)
                }
                BinaryBody(res.code, out.toByteArray())
            }
        }
    }

    private fun endpoint(connection: ServerConnection, pathSegments: String) =
        connection.url.toHttpUrl().newBuilder()
            .addPathSegments(pathSegments)
            .build()

    private fun authorizedRequest(connection: ServerConnection, url: okhttp3.HttpUrl): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${connection.token}")
            .header("Accept", "application/json")

    private fun request(connection: ServerConnection, pathSegments: String): Request.Builder =
        authorizedRequest(connection, endpoint(connection, pathSegments))

    private suspend fun <T> executeJson(
        request: Request,
        serializer: KSerializer<T>,
        rateLimitError: () -> Throwable = ::HltbRateLimitedException,
        client: OkHttpClient = http,
    ): T {
        return decode(client.fetch(request), serializer, rateLimitError)
    }

    private fun <T> decode(
        result: dev.steamshelf.data.net.HttpResult, serializer: KSerializer<T>,
        rateLimitError: () -> Throwable = ::HltbRateLimitedException,
    ): T {
        checkStatus(result.code, result.body, rateLimitError)
        return try {
            json.decodeFromString(serializer, result.body)
        } catch (e: Exception) {
            throw ServerApiException(ServerApiException.Reason.INVALID_RESPONSE, e.message)
        }
    }

    private suspend fun executeEmpty(request: Request) {
        val result = http.fetch(request)
        checkStatus(result.code, result.body)
    }

    private fun checkStatus(
        code: Int,
        body: String,
        rateLimitError: () -> Throwable = ::HltbRateLimitedException,
    ) {
        if (code in 200..299) return
        when (code) {
            400, 422 -> throw ServerApiException(ServerApiException.Reason.INVALID_INPUT, body.trim().take(200).ifEmpty { null })
            401, 403 -> throw ServerApiException(ServerApiException.Reason.UNAUTHORIZED, code.toString())
            404 -> throw ServerApiException(ServerApiException.Reason.NOT_FOUND, code.toString())
            413 -> throw ServerApiException(
                ServerApiException.Reason.PAYLOAD_TOO_LARGE,
                "Your local library data exceeds the server's migration size limit.",
            )
            429 -> throw rateLimitError()
            else -> throw ServerApiException(ServerApiException.Reason.HTTP_ERROR, code.toString())
        }
    }

    private fun steamRateLimited() = SteamApiException(
        SteamApiException.Reason.RATE_LIMITED,
        "Steam is rate limiting requests. Try again in a few minutes.",
    )

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val EMPTY_BODY = ByteArray(0).toRequestBody(null)
        val OCTET_STREAM_TYPE = "application/octet-stream"
    }
}
