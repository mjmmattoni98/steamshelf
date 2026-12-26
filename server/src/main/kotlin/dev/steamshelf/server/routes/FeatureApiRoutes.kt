package dev.steamshelf.server.routes

import dev.steamshelf.data.BackupBundle
import dev.steamshelf.data.MAX_BACKUP_BYTES
import dev.steamshelf.media.Artwork
import dev.steamshelf.media.ArtworkOverrideEdit
import dev.steamshelf.media.ArtworkOverridesSnapshot
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.ArtworkSlot
import dev.steamshelf.media.ImageBlobStore
import dev.steamshelf.media.ImageQuotaExceededException
import dev.steamshelf.media.SgdbAsset
import dev.steamshelf.media.SgdbAssetType
import dev.steamshelf.media.SteamGridDbException
import dev.steamshelf.media.isResetAll
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.agentPrincipal
import dev.steamshelf.session.SessionReportAck
import dev.steamshelf.session.SessionReportBatch
import dev.steamshelf.session.isValidAgentId
import dev.steamshelf.session.validateSessionReport
import dev.steamshelf.data.server.AchievementDetailsResponse
import dev.steamshelf.data.server.AchievementsOverview
import dev.steamshelf.media.SessionRecord
import dev.steamshelf.media.stableReviewId
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val RAW_IMAGE_LIMIT = 4L * 1024 * 1024L
private const val AGENT_BATCH_LIMIT = 2L * 1024 * 1024L

/** Mounted inside `route("/api/v1")` (API_AUTH). Endpoints used by the Android app and remote web clients. */
fun Route.featureApiRoutes(container: ServerContainer) {
    val json = container.json
    val repository = container.repository

    get("/agent-tokens") {
        val tokens = container.serverSettings.listAgentTokens().map {
            dev.steamshelf.data.server.AgentTokenPublic(it.id, it.label, it.createdAt, it.lastUsedAt)
        }
        call.respondJsonValue(json, dev.steamshelf.data.server.AgentTokenList.serializer(), dev.steamshelf.data.server.AgentTokenList(tokens))
    }

    post("/agent-tokens") {
        val req = try {
            val raw = receiveRaw(call, 4L * 1024L) ?: return@post
            json.decodeFromString(dev.steamshelf.data.server.AgentTokenCreateRequest.serializer(), raw.decodeToString())
        } catch (_: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        val (info, secret) = container.serverSettings.generateAgentToken(req.label)
        call.respondJsonValue(
            json,
            dev.steamshelf.data.server.AgentTokenCreated.serializer(),
            dev.steamshelf.data.server.AgentTokenCreated(
                dev.steamshelf.data.server.AgentTokenPublic(info.id, info.label, info.createdAt, info.lastUsedAt),
                secret,
            ),
        )
    }

    delete("/agent-tokens/{id}") {
        val id = call.parameters["id"].orEmpty()
        if (id.isBlank() || id.length > 80) return@delete call.respond(HttpStatusCode.BadRequest)
        if (!container.serverSettings.revokeAgentToken(id)) return@delete call.respond(HttpStatusCode.NotFound)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/translate-review") {
        val req = try {
            val raw = receiveRaw(call, 32L * 1024L) ?: return@post
            json.decodeFromString(dev.steamshelf.media.ReviewTranslateRequest.serializer(), raw.decodeToString())
        } catch (_: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        if (req.workKey.length > 160 || req.reviewId.length > 64) return@post call.respond(HttpStatusCode.BadRequest)
        val locale = if (req.targetLanguage.equals("en", ignoreCase = true)) dev.steamshelf.media.MediaLocale.EN else dev.steamshelf.media.MediaLocale.ES
        val view = container.media.page(dev.steamshelf.media.Browse(key = req.workKey), locale = locale)
        val review = view.results.reviews.firstOrNull { it.stableReviewId() == req.reviewId }
        if (review == null) return@post call.respond(HttpStatusCode.NotFound)
        val result = container.integrations.translateOneReview(req.reviewId, review.text, review.source, locale, locale)
        call.respondJsonValue(
            json, dev.steamshelf.media.ReviewTranslateResponse.serializer(),
            dev.steamshelf.media.ReviewTranslateResponse(result.status.name, result.text, result.error, result.fromCache),
        )
    }

    get("/achievements") {
        val force = call.request.queryParameters["sync"] == "1"
        if (force && container.syncPrefsState.value.autoAchievements) {
            container.achievements.sync(container.achievementGames(), force = true)
        }
        call.respondJsonValue(
            json,
            AchievementsOverview.serializer(),
            AchievementsOverview(
                container.achievements.summaries.value.values.toList(),
                container.achievements.stats.value,
                container.achievements.milestones.value,
                container.achievements.syncing.value,
            ),
        )
    }

    get("/achievements/{appId}") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)
        val refresh = call.request.queryParameters["refresh"] == "true"
        val details = container.achievements.ensureDetails(appId, container.achievementGames(), force = refresh)
        call.respondJsonValue(json, AchievementDetailsResponse.serializer(), AchievementDetailsResponse(details))
    }

    get("/artwork-overrides") {
        call.respondJsonValue(json, ArtworkOverridesSnapshot.serializer(), container.artworkOverrides.snapshot())
    }

    put("/games/{appId}/artwork") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
        repository.awaitLoaded()
        if (repository.item(appId) == null) return@put call.respond(HttpStatusCode.NotFound)
        val edit = try {
            val raw = receiveRaw(call, SMALL_JSON_BYTES) ?: return@put
            json.decodeFromString(ArtworkOverrideEdit.serializer(), raw.decodeToString())
        } catch (e: SerializationException) {
            return@put call.respond(HttpStatusCode.BadRequest)
        }
        if (edit.appId != appId) return@put call.respond(HttpStatusCode.BadRequest)
        try {
            applyLwwArtworkEdit(container, edit)
        } catch (e: IllegalArgumentException) {
            return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        call.respondJsonValue(json, ArtworkOverridesSnapshot.serializer(), container.artworkOverrides.snapshot())
    }

    delete("/games/{appId}/artwork") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest)
        container.artworkOverrides.clearOverride(appId)
        call.respondJsonValue(json, ArtworkOverridesSnapshot.serializer(), container.artworkOverrides.snapshot())
    }

    put("/games/{appId}/artwork/upload") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
        repository.awaitLoaded()
        if (repository.item(appId) == null) return@put call.respond(HttpStatusCode.NotFound)
        val slot = parseArtworkSlot(call.request.queryParameters["slot"])
            ?: return@put call.respondText("Invalid slot.", status = HttpStatusCode.BadRequest)
        val bytes = receiveRaw(call, RAW_IMAGE_LIMIT) ?: return@put
        try {
            container.artworkOverrides.uploadAndApply(appId, bytes, slot, force = true)
        } catch (e: IllegalArgumentException) {
            return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        } catch (e: java.io.IOException) {
            return@put call.respondText("Artwork storage is full.", status = HttpStatusCode.PayloadTooLarge)
        }
        call.respondJsonValue(json, ArtworkOverridesSnapshot.serializer(), container.artworkOverrides.snapshot())
    }

    get("/sgdb/{appId}") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)
        val type = parseSgdbType(call.request.queryParameters["type"])
            ?: return@get call.respond(HttpStatusCode.BadRequest)
        val key = container.integrations.steamGridDbKey()
        if (key.isNullOrBlank()) {
            return@get call.respondText("Connect SteamGridDB in Settings first.", status = HttpStatusCode.UnprocessableEntity)
        }
        try {
            val assets = container.steamGridDb.search(key, appId, type, limit = 36)
            call.respondJsonValue(json, ListSerializer(SgdbAsset.serializer()), assets)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SteamGridDbException) {
            val status = when (e.kind) {
                SteamGridDbException.Kind.UNAUTHORIZED -> HttpStatusCode.UnprocessableEntity
                SteamGridDbException.Kind.RATE_LIMITED -> HttpStatusCode.TooManyRequests
                else -> HttpStatusCode.BadGateway
            }
            call.respondText(e.message.orEmpty().take(160), status = status)
        }
    }

    put("/souvenirs/{id}/image") {
        val id = call.parameters["id"].orEmpty()
        if (!ImageBlobStore.VALID_ID.matches(id)) return@put call.respond(HttpStatusCode.BadRequest)
        val bytes = receiveRaw(call, RAW_IMAGE_LIMIT) ?: return@put
        try {
            container.imageBlobs.saveWithId(id, bytes)
        } catch (e: IllegalArgumentException) {
            return@put call.respondText("Image must be JPEG, PNG or WebP up to 4 MiB.", status = HttpStatusCode.UnprocessableEntity)
        } catch (e: ImageQuotaExceededException) {
            return@put call.respondText("Souvenir storage quota exceeded.", status = HttpStatusCode(507, "Insufficient Storage"))
        }
        call.respond(HttpStatusCode.NoContent)
    }

    get("/souvenirs/{id}/image") {
        val id = call.parameters["id"].orEmpty()
        val file = container.imageBlobs.fileFor(id) ?: return@get call.respond(HttpStatusCode.NotFound)
        val info = container.imageBlobs.read(id)
        call.response.header("Cache-Control", "private, max-age=86400")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondFile(file)
    }

    // Scoped desktop session agent route is mounted separately under AGENT_AUTH; full API tokens cannot post here.
}

/** Mounted under `authenticate(AGENT_AUTH)`: a scoped agent token can only post reports or ping. */
fun Route.agentSessionRoutes(container: ServerContainer) {
    get("/api/v1/sessions/ping") {
        container.serverSettings.noteAgentTokenUsed(call.agentPrincipal().tokenId, container.clock())
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/v1/sessions/report") {
        val bytes = try {
            call.receiveChannel().readBuffer(AGENT_BATCH_LIMIT + 1).readByteArray()
        } catch (_: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        if (bytes.size.toLong() > AGENT_BATCH_LIMIT) return@post call.respond(HttpStatusCode.PayloadTooLarge)
        val batch = try {
            container.json.decodeFromString(SessionReportBatch.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            return@post call.respondText("Malformed JSON batch.", status = HttpStatusCode.BadRequest)
        }
        // Malformed envelope -> HTTP 400 (agent drops this poison batch). Per-item validation errors -> 200 + errors map.
        if (!isValidAgentId(batch.agentId) || batch.deviceLabel.length > 80 ||
            batch.deviceLabel.any { it.isISOControl() } || batch.reports.size !in 1..100
        ) {
            return@post call.respondText("Invalid batch envelope.", status = HttpStatusCode.BadRequest)
        }
        val now = container.clock()
        val errors = LinkedHashMap<String, String>()
        val validRecords = ArrayList<SessionRecord>(batch.reports.size)
        for (report in batch.reports) {
            try {
                validateSessionReport(report, now)
                val steamId = report.steamAppId?.takeIf { it > 0 }
                val targetKey = when {
                    steamId != null -> "owned-$steamId"
                    else -> report.targetKey.takeIf { it.matches(Regex("[A-Za-z0-9._:-]{1,64}")) }
                }
                if (targetKey == null) {
                    errors[report.id] = "invalid_target"
                    continue
                }
                val record = SessionRecord(
                    id = report.id,
                    targetKey = targetKey,
                    title = report.title,
                    kind = report.kind,
                    startedAt = report.startedAt,
                    endedAt = report.endedAt,
                    durationSeconds = report.durationSeconds,
                    deviceId = "agent",
                    source = "agent",
                    externalRef = ("agent:" + batch.agentId + " · " + report.processName).take(200),
                )
                record.validate()
                validRecords += record
            } catch (e: IllegalArgumentException) {
                // Stable non-sensitive machine reason code.
                errors[report.id] = "validation_failed"
            }
        }
        val (accepted, duplicate) = container.repository.ingestAgentSessions(validRecords)
        container.serverSettings.noteAgentTokenUsed(call.agentPrincipal().tokenId, now)
        call.respondJsonValue(
            container.json,
            SessionReportAck.serializer(),
            SessionReportAck(accepted = accepted, duplicate = duplicate, rejected = errors.size, errors = errors),
        )
    }
}

internal suspend fun applyLwwArtworkEdit(container: ServerContainer, edit: ArtworkOverrideEdit) {
    val manager = container.artworkOverrides
    val existing = manager.overrideFor(edit.appId)
    val at = edit.at ?: container.clock()
    if (existing != null && edit.at != null && at < existing.updatedAt) {
        // Stale offline replay: newer server override already applied, do not overwrite it.
        return
    }
    if (edit.isResetAll()) manager.clearOverride(edit.appId)
    else manager.applyEdit(edit.copy(at = at), force = true)
}

internal suspend fun restoreBackupBytes(container: ServerContainer, bytes: ByteArray, replace: Boolean): Boolean {
    val repository = container.repository
    if (BackupBundle.isZip(bytes)) {
        val unpacked = BackupBundle.unpack(bytes, container.json)
        unpacked.backup.data.shelf?.let { ShelfPreflight.validate(it) }
        val adjusted = BackupBundle.restoreImages(
            unpacked, container.imageBlobs, container.artwork,
        )
        val done = repository.restore(adjusted, replace)
        if (done) cleanupUnusedArtworkUploads(container)
        return done
    }
    val backup = try {
        container.json.decodeFromString(dev.steamshelf.data.Backup.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: Exception) {
        throw IllegalArgumentException("That file isn't an OmniShelf backup.")
    }
    require(backup.app == "OmniShelf") { "That file isn't an OmniShelf backup." }
    val done = repository.restore(backup, replace)
    if (done) cleanupUnusedArtworkUploads(container)
    return done
}

internal suspend fun cleanupUnusedArtworkUploads(container: ServerContainer) {
    val keepUrls = HashSet<okhttp3.HttpUrl>()
    for (o in container.artworkOverrides.overrides.value.values) {
        for (raw in listOfNotNull(o.coverUrl, o.heroUrl, o.logoUrl)) {
            val u = raw.toHttpUrlOrNullSafe() ?: continue
            if (Artwork.isSyntheticUploadUrl(u)) keepUrls += u
        }
    }
    container.artwork.removeUnreferencedUploads(keepUrls)
}

internal fun parseArtworkSlot(raw: String?): ArtworkSlot? = ArtworkSlot.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

internal fun parseSgdbType(raw: String?): SgdbAssetType? = when (raw?.trim()?.uppercase()) {
    "GRID", "COVER" -> SgdbAssetType.GRID
    "HERO" -> SgdbAssetType.HERO
    "LOGO" -> SgdbAssetType.LOGO
    "ICON" -> SgdbAssetType.ICON
    else -> null
}

internal suspend fun receiveRaw(call: ApplicationCall, maxBytes: Long): ByteArray? {
    val bytes = call.receiveChannel().readBuffer(maxBytes + 1).readByteArray()
    if (bytes.size.toLong() > maxBytes) {
        call.respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    return bytes
}

private object ShelfPreflight {
    fun validate(shelf: dev.steamshelf.media.Shelf) {
        // Same preflight validation used by repository.restore: throws before any state is written.
        dev.steamshelf.media.Shelf().merge(shelf) { key -> key }
    }
}

private fun String.toHttpUrlOrNullSafe(): okhttp3.HttpUrl? = toHttpUrlOrNull()

private const val SMALL_JSON_BYTES = 64L * 1024L

private suspend fun <T> ApplicationCall.respondJsonValue(
    json: kotlinx.serialization.json.Json,
    serializer: kotlinx.serialization.KSerializer<T>,
    value: T,
) = respondText(json.encodeToString(serializer, value), ContentType.Application.Json)
