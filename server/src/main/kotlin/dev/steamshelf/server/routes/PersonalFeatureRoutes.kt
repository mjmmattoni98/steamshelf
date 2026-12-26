package dev.steamshelf.server.routes

import dev.steamshelf.media.ArtworkOverrideEdit
import dev.steamshelf.media.Browse
import dev.steamshelf.model.GameRating
import dev.steamshelf.media.MAX_NOTES
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.ReviewTranslateStatus
import dev.steamshelf.media.stableReviewId
import dev.steamshelf.shelf.RecapSvg
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.recapPage
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.uiLocale
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.request.receiveMultipart
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import dev.steamshelf.media.ArtworkSlot
import dev.steamshelf.media.ConflictChoice
import dev.steamshelf.media.ImageBlobStore
import dev.steamshelf.media.ImageQuotaExceededException
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Souvenir
import dev.steamshelf.media.Change
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.views.PageChrome
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Owner-only HTML form endpoints for conflicts, session timer, private souvenirs, custom artwork and agent tokens. */
fun Route.personalFeatureRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    get("/souvenirs/image/{id}") {
        val id = call.parameters["id"].orEmpty()
        val file = container.imageBlobs.fileFor(id) ?: return@get call.respond(HttpStatusCode.NotFound)
        val info = container.imageBlobs.read(id)
        call.response.header("Cache-Control", "private, max-age=86400")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondFile(file)
    }

    // Raw image upload (fetch or API): returns the UUID imageId to attach through the normal form below.
    post("/souvenirs/image") {
        val bytes = receiveRaw(call, 4L * 1024 * 1024L) ?: return@post
        val saved = try {
            container.imageBlobs.save(bytes)
        } catch (e: IllegalArgumentException) {
            return@post call.respondText("Image must be JPEG, PNG or WebP up to 4 MiB.", status = HttpStatusCode.UnprocessableEntity)
        } catch (e: ImageQuotaExceededException) {
            return@post call.respondText("Souvenir storage quota exceeded.", status = HttpStatusCode(507, "Insufficient Storage"))
        }
        val json = buildJsonObject { put("imageId", saved.id) }.toString()
        call.respondText(json, ContentType.Application.Json)
    }

    post("/souvenirs/save") {
        val form = call.receiveParameters()
        val imageId = form["image_id"]?.trim().orEmpty()
        val targetKey = form["target_key"]?.trim().orEmpty()
        val returnTo = safeReturnPath(form["return_to"])
        if (!ImageBlobStore.VALID_ID.matches(imageId) || container.imageBlobs.fileFor(imageId) == null) {
            return@post call.respondText("Choose and upload an image first.", status = HttpStatusCode.UnprocessableEntity)
        }
        val now = container.clock()
        val item = Souvenir(
            id = UUID.randomUUID().toString(),
            targetKey = targetKey,
            title = form["title"]?.trim().orEmpty().take(200),
            caption = form["caption"]?.trim().orEmpty().take(500),
            imageId = imageId,
            createdAt = now,
            updatedAt = now,
        )
        try {
            repository.changeShelf(Change(Operation.SOUVENIR_SAVE, souvenir = item, revision = repository.shelf.value.revision))
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        call.respondRedirect(returnTo)
    }

    post("/souvenirs/delete") {
        val form = call.receiveParameters()
        val id = form["id"].orEmpty()
        repository.deleteSouvenir(id)
        call.respondRedirect(safeReturnPath(form["return_to"]))
    }

    post("/conflicts/resolve") {
        val form = call.receiveParameters()
        val conflictId = form["conflict_id"].orEmpty()
        val choice = when (form["choice"]) {
            "MINE" -> ConflictChoice.MINE
            else -> ConflictChoice.SERVER
        }
        val conflict = repository.shelf.value.conflicts.firstOrNull { it.id == conflictId }
        if (conflict != null) {
            repository.changeShelf(
                Change(
                    Operation.RESOLVE_CONFLICT, key = conflict.targetKey, conflictId = conflict.id,
                    resolutions = mapOf(conflict.group to choice), revision = repository.shelf.value.revision,
                    at = container.clock(),
                ),
            )
        }
        call.respondRedirect(safeReturnPath(form["return_to"]))
    }

    post("/sessions/action") {
        val form = call.receiveParameters()
        val action = form["action"].orEmpty()
        val device = form["device_id"]?.trim()?.takeIf { it.isNotBlank() } ?: "web"
        val shelf = repository.shelf.value
        try {
            val change = when (action) {
                "start" -> {
                    val targetKey = form["target_key"]?.trim().orEmpty()
                    val item = if (targetKey.startsWith("owned-")) {
                        targetKey.removePrefix("owned-").toIntOrNull()?.let { repository.item(it) }
                    } else null
                    val entry = shelf.entries[targetKey]
                    val title = item?.name ?: entry?.work?.title ?: form["title"]?.trim().orEmpty()
                    val kind = if (item != null) Kind.GAME else entry?.work?.kind ?: Kind.GAME
                    Change(
                        Operation.SESSION_START, key = targetKey, name = title, deviceId = device,
                        sessionKind = kind, revision = shelf.revision, at = container.clock(),
                    )
                }
                "pause" -> Change(Operation.SESSION_PAUSE, sessionId = form["session_id"].orEmpty(), deviceId = device, revision = shelf.revision, at = container.clock())
                "resume" -> Change(Operation.SESSION_RESUME, sessionId = form["session_id"].orEmpty(), deviceId = device, revision = shelf.revision, at = container.clock())
                "extend" -> Change(Operation.SESSION_EXTEND, sessionId = form["session_id"].orEmpty(), deviceId = device, revision = shelf.revision, at = container.clock())
                "stop" -> Change(
                    Operation.SESSION_STOP, sessionId = form["session_id"].orEmpty(), deviceId = device,
                    durationMinutes = form["duration_minutes"]?.trim()?.toIntOrNull()?.takeIf { it in 1..1_440 },
                    revision = shelf.revision, at = container.clock(),
                )
                else -> return@post call.respondText("Unknown session action.", status = HttpStatusCode.BadRequest)
            }
            repository.changeShelf(change)
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        call.respondRedirect(safeReturnPath(form["return_to"]))
    }

    post("/games/{appId}/artwork") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val form = call.receiveParameters()
        if (form["reset"] == "1") {
            repository.clearArtworkOverride(appId)
        } else {
            val slot = parseArtworkSlot(form["slot"])
                ?: return@post call.respondText("Invalid slot.", status = HttpStatusCode.BadRequest)
            val clear = form["clear"] == "1"
            val url = form["url"]?.trim()?.takeIf { it.isNotEmpty() }
            try {
                repository.setArtworkSlot(appId, slot, if (clear) null else url)
            } catch (e: IllegalArgumentException) {
                return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            }
        }
        val returnTo = form["return_to"]?.takeIf { it.startsWith("/games/$appId") } ?: "/games/$appId"
        call.respondRedirect(safeReturnPath(returnTo))
    }

    // Raw upload for fetch() based file input (CSRF protected by server Origin check).
    post("/games/{appId}/artwork/upload") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val slot = parseArtworkSlot(call.request.queryParameters["slot"])
            ?: return@post call.respondText("Invalid slot.", status = HttpStatusCode.BadRequest)
        val bytes = receiveRaw(call, 4L * 1024 * 1024L) ?: return@post
        try {
            repository.uploadArtworkSlot(appId, slot, bytes)
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        } catch (e: java.io.IOException) {
            return@post call.respondText("Image upload storage is full.", status = HttpStatusCode.PayloadTooLarge)
        }
        call.respond(HttpStatusCode.NoContent)
    }

    post("/settings/agent-tokens") {
        val label = call.receiveParameters()["label"].orEmpty()
        val (info, token) = container.serverSettings.generateAgentToken(label)
        container.putOneTimeAgentToken(info.label, token)
        call.respondRedirect("/settings#session-agents")
    }

    post("/settings/agent-tokens/revoke") {
        val id = call.receiveParameters()["id"].orEmpty()
        container.serverSettings.revokeAgentToken(id)
        call.respondRedirect("/settings#session-agents")
    }
}

private fun safeReturnPath(raw: String?): String =
    raw?.takeIf { it.startsWith("/") && !it.startsWith("//") && it.length <= 500 && '\r' !in it && '\n' !in it } ?: "/"

// ---- Multipart uploads (plain HTML forms, no JS required), closing prompt, annual recap and review translation ----

private class FormUpload(val fields: Map<String, String>, val bytes: ByteArray?)

private suspend fun ApplicationCall.readFormUpload(maxFileBytes: Long): FormUpload? {
    val fields = mutableMapOf<String, String>()
    var file: ByteArray? = null
    var tooLarge = false
    receiveMultipart(formFieldLimit = 64 * 1024).forEachPart { part ->
        when (part) {
            is PartData.FileItem -> {
                val bytes = part.provider().readBuffer((maxFileBytes + 1).toInt()).readByteArray()
                if (bytes.isNotEmpty()) {
                    if (bytes.size.toLong() > maxFileBytes) tooLarge = true else file = bytes
                }
            }
            is PartData.FormItem -> part.name?.let { fields[it] = part.value.take(8_000) }
            else -> Unit
        }
        part.dispose()
    }
    return if (tooLarge) null else FormUpload(fields, file)
}

fun Route.personalExtraRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    post("/souvenirs/attach") {
        val upload = call.readFormUpload(4L * 1024 * 1024L)
            ?: return@post call.respondText("Image exceeds 4 MiB.", status = HttpStatusCode.PayloadTooLarge)
        val bytes = upload.bytes ?: return@post call.respondText("Choose an image file.", status = HttpStatusCode.UnprocessableEntity)
        val saved = try {
            container.imageBlobs.save(bytes)
        } catch (e: IllegalArgumentException) {
            return@post call.respondText("Image must be JPEG, PNG or WebP up to 4 MiB.", status = HttpStatusCode.UnprocessableEntity)
        } catch (e: ImageQuotaExceededException) {
            return@post call.respondText("Souvenir quota exceeded.", status = HttpStatusCode(507, "Insufficient Storage"))
        }
        val now = container.clock()
        val targetKey = upload.fields["target_key"]?.trim().orEmpty()
        val targetTitle = if (targetKey.startsWith("owned-")) {
            targetKey.removePrefix("owned-").toIntOrNull()?.let { repository.item(it)?.name }.orEmpty()
        } else container.achievements.milestones.value.firstOrNull { it.id == targetKey }?.gameName.orEmpty()
        val item = Souvenir(
            id = UUID.randomUUID().toString(),
            targetKey = targetKey,
            title = (upload.fields["title"]?.takeIf { it.isNotBlank() } ?: targetTitle).take(200),
            caption = upload.fields["caption"]?.trim().orEmpty().take(500),
            imageId = saved.id,
            createdAt = now,
            updatedAt = now,
        )
        try {
            repository.changeShelf(Change(Operation.SOUVENIR_SAVE, souvenir = item, revision = repository.shelf.value.revision))
        } catch (e: IllegalArgumentException) {
            container.imageBlobs.delete(saved.id)
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        call.respondRedirect(safeReturnPath(upload.fields["return_to"]))
    }

    post("/games/{appId}/artwork/upload-form") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val upload = call.readFormUpload(4L * 1024 * 1024L)
            ?: return@post call.respondText("Image exceeds 4 MiB.", status = HttpStatusCode.PayloadTooLarge)
        val slot = parseArtworkSlot(upload.fields["slot"])
            ?: return@post call.respondText("Invalid slot.", status = HttpStatusCode.BadRequest)
        val bytes = upload.bytes ?: return@post call.respondText("Choose an image file.", status = HttpStatusCode.UnprocessableEntity)
        try {
            repository.uploadArtworkSlot(appId, slot, bytes)
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        } catch (e: java.io.IOException) {
            return@post call.respondText("Image storage quota exceeded.", status = HttpStatusCode.PayloadTooLarge)
        }
        call.respondRedirect(safeReturnPath(upload.fields["return_to"]))
    }

    post("/closing-prompt/save") {
        val form = call.receiveParameters()
        val targetKey = form["target_key"]?.trim().orEmpty()
        val rating = try {
            GameRating.parse(form["rating"])
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        val miniReview = form["review"]?.trim().orEmpty().take(2000)
        val shelf = repository.shelf.value
        try {
            if (targetKey.startsWith("owned-")) {
                val appId = targetKey.removePrefix("owned-").toIntOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                if (rating != null) repository.setRating(appId, rating)
                if (miniReview.isNotBlank()) {
                    val existing = shelf.gameLogs[targetKey] ?: dev.steamshelf.media.GameLog.EMPTY
                    val mergedNotes = listOf(existing.notes, miniReview).filter { it.isNotBlank() }.joinToString("\n\n")
                        .take(MAX_NOTES)
                    repository.changeShelf(
                        Change(
                            Operation.GAME, targetKey,
                            game = existing.copy(notes = mergedNotes), revision = repository.shelf.value.revision,
                        ),
                    )
                }
            } else {
                val current = shelf.entries[targetKey]
                if (current != null && (rating != null || miniReview.isNotBlank())) {
                    val mergedNotes = listOf(current.notes, miniReview).filter { it.isNotBlank() }.joinToString("\n\n").take(MAX_NOTES)
                    repository.changeShelf(
                        Change(
                            Operation.SAVE, targetKey, current.copy(rating = rating ?: current.rating, notes = mergedNotes),
                            revision = shelf.revision,
                        ),
                    )
                }
            }
        } catch (e: IllegalArgumentException) {
            return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
        }
        container.dismissFinishPrompt(targetKey)
        call.respondRedirect(refererPath(call))
    }

    post("/closing-prompt/dismiss") {
        val key = call.receiveParameters()["target_key"].orEmpty()
        container.dismissFinishPrompt(key)
        call.respondRedirect(refererPath(call))
    }

    get("/stats/recap") {
        val options = buildRecapOptions(call.request.queryParameters)
        val recap = buildAnnualRecap(container, options)
        val chromeValue = call.chrome()
        call.respondHtmlPage { recapPage(recap, options, chromeValue, recapYears(container)) }
    }

    get("/stats/recap.svg") {
        val options = buildRecapOptions(call.request.queryParameters)
        val recap = buildAnnualRecap(container, options)
        val svg = RecapSvg.render(recap, call.chrome().locale)
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"omnishelf-recap-${options.year}.svg\"")
        call.respondText(svg, ContentType("image", "svg+xml"))
    }

    post("/titles/translate") {
        val form = call.receiveParameters()
        val workKey = form["key"]?.trim().orEmpty()
        val reviewId = form["review_id"]?.trim().orEmpty()
        val layout = call.chrome()
        val back = refererPath(call)
        if (workKey.length > 160 || reviewId.length > 64) {
            return@post call.respondRedirect(back)
        }
        val view = container.media.page(Browse(key = workKey), locale = layout.locale)
        val review = view.results.reviews.firstOrNull { it.stableReviewId() == reviewId }
        if (review == null) return@post call.respondRedirect(back)
        val target = if (layout.locale == MediaLocale.ES) MediaLocale.ES else MediaLocale.EN
        val result = container.integrations.translateOneReview(reviewId, review.text, review.source, target, layout.locale)
        if (result.status == ReviewTranslateStatus.OK && result.text.isNotBlank()) {
            val token = container.putTranslationFlash(reviewId, review.label(target), result.text)
            val sep = if ('?' in back) '&' else '?'
            call.respondRedirect("$back${sep}translation=${token.encodeURLParameter()}#opiniones")
        } else {
            call.respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
                errorPage(
                    layout,
                    if (layout.locale == MediaLocale.ES) "Traducción no disponible" else "Translation unavailable",
                    result.error ?: (if (layout.locale == MediaLocale.ES) "No se pudo traducir." else "Could not translate."),
                    backHref = back,
                )
            }
        }
    }
}

private fun refererPath(call: ApplicationCall): String {
    val ref = call.request.header(HttpHeaders.Referrer) ?: return "/"
    val uri = runCatching { java.net.URI(ref) }.getOrNull() ?: return "/"
    val path = uri.rawPath.orEmpty() + (uri.rawQuery?.let { "?$it" } ?: "")
    return if (path.startsWith("/") && !path.startsWith("//") && '\r' !in path && '\n' !in path) path else "/"
}
