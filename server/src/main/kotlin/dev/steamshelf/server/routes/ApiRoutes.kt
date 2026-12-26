package dev.steamshelf.server.routes

import dev.steamshelf.data.Backup
import dev.steamshelf.data.MAX_BACKUP_BYTES
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.server.CreateListRequest
import dev.steamshelf.data.server.CustomTitleResponse
import dev.steamshelf.data.server.CustomTitleUpdate
import dev.steamshelf.data.server.FamilyImportRequest
import dev.steamshelf.data.server.GameDetailsResponse
import dev.steamshelf.data.server.HltbAction
import dev.steamshelf.data.server.HltbResponse
import dev.steamshelf.data.server.HltbUpdate
import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.LIBRARY_STALE_HEADER
import dev.steamshelf.data.server.LIBRARY_STALE_REASON_HEADER
import dev.steamshelf.data.BackupBundle
import dev.steamshelf.media.ImageQuotaExceededException
import dev.steamshelf.media.SESSION_OPERATIONS
import dev.steamshelf.media.Operation
import dev.steamshelf.media.CHANGE_SCHEMA
import io.ktor.http.HttpHeaders
import dev.steamshelf.data.server.MoveGameRequest
import dev.steamshelf.data.server.PlayStatusUpdate
import dev.steamshelf.data.server.PlaytimeUpdate
import dev.steamshelf.data.server.RatingUpdate
import dev.steamshelf.data.server.ReorderListRequest
import dev.steamshelf.data.server.SteamMatchAction
import dev.steamshelf.data.server.SteamMatchUpdate
import dev.steamshelf.data.server.UpdateListRequest
import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.*
import dev.steamshelf.model.GameList
import dev.steamshelf.server.userMessage
import dev.steamshelf.server.owner
import dev.steamshelf.server.ServerContainer
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private const val SMALL_BODY_LIMIT = 16 * 1024L
private const val OVERRIDES_BODY_LIMIT = 16 * 1024 * 1024L

/** JSON API for the Android app and other tailnet clients using the server as their shared source of truth. */
fun Route.apiRoutes(container: ServerContainer) {
    val repository = container.repository
    val details = container.details
    val json = container.json

    route("/api/v1") {
        featureApiRoutes(container)
        get("/integrations") {
            call.respondJson(json, IntegrationState.serializer(), container.integrations.status())
        }
        post("/integrations") {
            val edit = call.receiveJson(json, IntegrationEdit.serializer(), SMALL_BODY_LIMIT) ?: return@post
            try {
                val result = container.integrations.update(call.owner().account.steamId, edit)
                container.media.invalidateProviderStatus()
                call.respondJson(json, IntegrationState.serializer(), result)
            } catch (e: IllegalArgumentException) {
                call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            }
        }
        get("/media") {
            repository.awaitLoaded()
            val shelf = repository.shelf.value
            call.response.header("ETag", shelf.etag)
            if (call.request.headers["If-None-Match"] == shelf.etag) call.respond(HttpStatusCode.NotModified)
            else call.respondJson(json, Shelf.serializer(), shelf)
        }
        post("/media/change") {
            val sent = call.receiveJson(json, Change.serializer(), 64 * 1024L) ?: return@post
            repository.awaitLoaded()
            val change = sent.upgraded(repository.shelf.value)
            try {
                val result = repository.changeShelfWithResult(change)
                if (call.request.headers[MEDIA_DELTA_HEADER] == "1" &&
                    change.schema < CHANGE_SCHEMA &&
                    change.op !in SESSION_OPERATIONS &&
                    change.op != Operation.RESOLVE_CONFLICT &&
                    change.op != Operation.SOUVENIR_SAVE &&
                    change.op != Operation.SOUVENIR_DELETE &&
                    result.shelf.conflicts.isEmpty() &&
                    result.beforeRevision == change.revision &&
                    result.shelf.revision == change.revision + 1
                ) {
                    call.response.header(MEDIA_DELTA_HEADER, "1")
                    call.respondJson(
                        json,
                        ShelfChangeAck.serializer(),
                        ShelfChangeAck(
                            revision = result.shelf.revision,
                            changedAt = if (change.op == Operation.SAVE || change.op == Operation.GAME) result.changedAt else null,
                            createdListId = result.createdListId,
                        ),
                    )
                } else {
                    call.respondJson(json, Shelf.serializer(), result.shelf)
                }
            } catch (e: IllegalArgumentException) {
                call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            }
        }
        post("/media/lookup") {
            val query = call.receiveJson(json, Lookup.serializer(), 64 * 1024L) ?: return@post
            try {
                call.respondJson(json, Results.serializer(), container.integrations.lookup(query))
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest)
            }
        }

        get("/library") {
            val library = repository.versionedSnapshot() ?: return@get call.respond(HttpStatusCode.ServiceUnavailable)
            call.response.header(LIBRARY_STALE_HEADER, if (library.snapshot.libraryStale) "1" else "0")
            library.snapshot.libraryStaleReason?.let { call.response.header(LIBRARY_STALE_REASON_HEADER, it) }
            call.response.header("ETag", library.etag)
            call.response.header(LAST_SYNC_HEADER, library.snapshot.lastLibrarySync.toString())
            if (call.request.headers["If-None-Match"] == library.etag) {
                return@get call.respond(HttpStatusCode.NotModified)
            }
            call.respondJson(json, LibrarySnapshot.serializer(), library.snapshot)
        }

        put("/games/{appId}/status") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            val body = call.receiveJson(json, PlayStatusUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            repository.setPlayStatus(appId, body.status, body.at)
            call.respond(HttpStatusCode.NoContent)
        }

        put("/games/{appId}/rating") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            val body = call.receiveJson(json, RatingUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            try {
                repository.setRating(appId, body.rating, body.at)
            } catch (e: IllegalArgumentException) {
                return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
            }
            call.respond(HttpStatusCode.NoContent)
        }

        put("/games/{appId}/playtime") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            val item = details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            if (item.source.isSteam) {
                return@put call.respondText("Playtime can only be set for imported games.", status = HttpStatusCode.BadRequest)
            }
            val body = call.receiveJson(json, PlaytimeUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            try {
                repository.setImportedPlaytime(appId, body.minutes)
            } catch (e: IllegalArgumentException) {
                return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
            } catch (_: NoSuchElementException) {
                return@put call.respond(HttpStatusCode.NotFound)
            }
            call.respond(HttpStatusCode.NoContent)
        }

        put("/games/{appId}/hltb") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            val body = call.receiveJson(json, HltbUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            when (body.action) {
                HltbAction.CONFIRM -> repository.confirmHltbMatch(appId)
                HltbAction.NONE -> repository.setNoHltbMatch(appId)
                HltbAction.AUTO -> try {
                    repository.rematchHltb(appId)
                } catch (_: HltbRateLimitedException) {
                    return@put call.respond(HttpStatusCode.TooManyRequests)
                }
                HltbAction.PICK -> {
                    val match = body.match ?: return@put call.respond(HttpStatusCode.BadRequest)
                    repository.setHltbMatch(appId, match)
                }
            }
            val updated = details.item(appId)?.hltb
            call.respondJson(json, HltbResponse.serializer(), HltbResponse(updated))
        }

        get("/hltb/search") {
            val query = call.request.queryParameters["q"]?.trim().orEmpty()
            if (query.isEmpty()) {
                return@get call.respondJson(json, ListSerializer(HltbGame.serializer()), emptyList())
            }
            val results = try {
                repository.searchHltb(query)
            } catch (_: HltbRateLimitedException) {
                return@get call.respond(HttpStatusCode.TooManyRequests)
            }
            call.respondJson(json, ListSerializer(HltbGame.serializer()), results)
        }

        get("/steam/search") {
            val query = call.request.queryParameters["q"]?.trim().orEmpty()
            if (query.isEmpty()) {
                return@get call.respondJson(json, ListSerializer(SteamStoreMatch.serializer()), emptyList())
            }
            val results = try {
                repository.searchSteam(query)
            } catch (e: SteamApiException) {
                val status = if (e.reason == SteamApiException.Reason.RATE_LIMITED) {
                    HttpStatusCode.TooManyRequests
                } else {
                    HttpStatusCode.BadGateway
                }
                return@get call.respondText(e.userMessage(), status = status)
            }
            call.respondJson(json, ListSerializer(SteamStoreMatch.serializer()), results)
        }

        put("/games/{appId}/steam") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            val item = details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            if (item.source.isSteam) {
                return@put call.respondText("Steam games already have a fixed Steam AppID.", status = HttpStatusCode.BadRequest)
            }
            val body = call.receiveJson(json, SteamMatchUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            try {
                when (body.action) {
                    SteamMatchAction.NONE -> repository.setNoSteamMatch(appId)
                    SteamMatchAction.AUTO -> repository.rematchSteam(appId)
                    SteamMatchAction.PICK -> {
                        val match = body.match?.takeIf { it.appId > 0 }
                            ?: return@put call.respond(HttpStatusCode.BadRequest)
                        repository.setSteamMatch(appId, match)
                    }
                }
            } catch (e: SteamApiException) {
                val status = if (e.reason == SteamApiException.Reason.RATE_LIMITED) {
                    HttpStatusCode.TooManyRequests
                } else {
                    HttpStatusCode.BadGateway
                }
                return@put call.respondText(e.userMessage(), status = status)
            } catch (e: IllegalArgumentException) {
                return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
            }
            val updated = details.item(appId)
            call.respondJson(
                json,
                GameDetailsResponse.serializer(),
                GameDetailsResponse(updated?.store, updated?.proton, updated?.hltb),
            )
        }

        put("/games/{appId}/title") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)
            val item = details.item(appId) ?: return@put call.respond(HttpStatusCode.NotFound)
            if (item.source.isSteam) {
                return@put call.respondText("Alternative titles are only supported for imported games.", status = HttpStatusCode.BadRequest)
            }
            val body = call.receiveJson(json, CustomTitleUpdate.serializer(), SMALL_BODY_LIMIT) ?: return@put
            try {
                repository.setCustomTitle(appId, body.title)
            } catch (e: IllegalArgumentException) {
                return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
            }
            val updated = details.item(appId)
            call.respondJson(
                json,
                CustomTitleResponse.serializer(),
                CustomTitleResponse(updated?.customTitle, updated?.store, updated?.proton, updated?.hltb),
            )
        }

        post("/games/{appId}/ensure-details") {
            val appId = call.parameters["appId"]?.toIntOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest)
            details.item(appId) ?: return@post call.respond(HttpStatusCode.NotFound)
            repository.ensureDetails(appId)
            val updated = details.item(appId)
            call.respondJson(
                json,
                GameDetailsResponse.serializer(),
                GameDetailsResponse(updated?.store, updated?.proton, updated?.hltb),
            )
        }

        post("/sync") {
            val force = call.request.queryParameters["force"] == "true"
            val wait = call.request.queryParameters["wait"] == "true"
            val handle = repository.requestSyncHandle(force = force)
            if (wait) repository.waitForLibraryPhase(handle.libraryPhase, 20_000L)
            call.respond(HttpStatusCode.Accepted)
        }

        post("/overrides/merge") {
            val body = call.receiveJson(json, UserOverridesImport.serializer(), OVERRIDES_BODY_LIMIT) ?: return@post
            val merged = try {
                repository.mergeUserOverrides(body)
            } catch (_: IllegalArgumentException) {
                return@post call.respond(HttpStatusCode.BadRequest)
            }
            if (!merged) {
                return@post call.respond(HttpStatusCode.ServiceUnavailable)
            }
            val snapshot = repository.snapshot() ?: return@post call.respond(HttpStatusCode.ServiceUnavailable)
            call.respondJson(json, LibrarySnapshot.serializer(), snapshot)
        }

        get("/backup") {
            if (call.request.queryParameters["includeImages"] == "true") {
                val zipBytes = BackupBundle.pack(
                    repository.backup(), json, container.imageBlobs, container.artwork,
                    container.artworkOverrides.overrides.value.values,
                )
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"omnishelf-backup.zip\"")
                call.response.header(HttpHeaders.ContentType, "application/zip")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.respond(zipBytes)
            } else {
                call.respondJson(json, Backup.serializer(), repository.backup())
            }
        }

        post("/backup/restore") {
            val bytes = receiveRaw(call, BackupBundle.MAX_ARCHIVE_BYTES) ?: return@post
            try {
                val done = restoreBackupBytes(container, bytes, call.request.queryParameters["replace"] == "true")
                call.respond(if (done) HttpStatusCode.NoContent else HttpStatusCode.ServiceUnavailable)
            } catch (e: IllegalArgumentException) {
                call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            } catch (e: ImageQuotaExceededException) {
                call.respondText("Not enough image storage quota for this backup.", status = HttpStatusCode(507, "Insufficient Storage"))
            }
        }

        post("/backup") {
            val backup = call.receiveJson(json, Backup.serializer(), MAX_BACKUP_BYTES) ?: return@post
            try {
                val done = repository.restore(backup, replace = call.request.queryParameters["replace"] == "true")
                call.respond(if (done) HttpStatusCode.NoContent else HttpStatusCode.ServiceUnavailable)
            } catch (e: IllegalArgumentException) {
                call.respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            }
        }

        // Every answer is the import as it is now, so the phone draws the same thing the web page does.
        route("/import") {
            suspend fun ApplicationCall.respondImport() =
                respondJson(json, ImportStatus.serializer(), ImportStatus(container.importer.job.value?.summary()))
            suspend fun ApplicationCall.changing(action: suspend () -> Unit) = try {
                action()
                respondImport()
            } catch (e: IllegalArgumentException) {
                respondText(e.message.orEmpty(), status = HttpStatusCode.UnprocessableEntity)
            }
            get { call.respondImport() }
            post {
                val bytes = call.receiveChannel().readBuffer(HistoryFiles.MAX_BYTES + 1).readByteArray()
                if (bytes.size > HistoryFiles.MAX_BYTES) return@post call.respond(HttpStatusCode.PayloadTooLarge)
                call.changing { container.importer.start(bytes) }
            }
            post("/resume") { call.changing { container.importer.resume() } }
            post("/apply") {
                val choice = call.receiveJson(json, ImportChoice.serializer(), 256 * 1024L) ?: return@post
                call.changing { container.importer.apply(choice) }
            }
            delete { call.changing { container.importer.discard() } }
        }

        route("/family") {
            post {
                val body = call.receiveJson(json, FamilyImportRequest.serializer(), SMALL_BODY_LIMIT) ?: return@post
                try {
                    repository.importFamilyLibrary(body.accessToken)
                } catch (e: SteamApiException) {
                    return@post call.respondText(e.userMessage(), status = HttpStatusCode.UnprocessableEntity)
                } catch (_: IllegalStateException) {
                    return@post call.respond(HttpStatusCode.ServiceUnavailable)
                }
                val snapshot = repository.snapshot() ?: return@post call.respond(HttpStatusCode.ServiceUnavailable)
                call.respondJson(json, LibrarySnapshot.serializer(), snapshot)
            }

            delete {
                repository.removeFamilyLibrary()
                val snapshot = repository.snapshot() ?: return@delete call.respond(HttpStatusCode.ServiceUnavailable)
                call.respondJson(json, LibrarySnapshot.serializer(), snapshot)
            }
        }

        route("/lists") {
            post {
                val body = call.receiveJson(json, CreateListRequest.serializer(), SMALL_BODY_LIMIT) ?: return@post
                val created = try {
                    repository.createList(body.name)
                } catch (e: IllegalArgumentException) {
                    return@post call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
                }
                call.respondJson(json, GameList.serializer(), created, HttpStatusCode.Created)
            }

            route("/{listId}") {
                put {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@put call.respond(HttpStatusCode.BadRequest)
                    val body = call.receiveJson(json, UpdateListRequest.serializer(), OVERRIDES_BODY_LIMIT) ?: return@put
                    val newName = body.name
                    val newAppIds = body.appIds
                    if (newName == null && newAppIds == null) {
                        return@put call.respond(HttpStatusCode.BadRequest)
                    }
                    var updated: GameList? = null
                    try {
                        if (newName != null) updated = repository.renameList(listId, newName)
                        if (newAppIds != null) updated = repository.setListGames(listId, newAppIds)
                    } catch (_: NoSuchElementException) {
                        return@put call.respond(HttpStatusCode.NotFound)
                    } catch (e: IllegalArgumentException) {
                        return@put call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
                    }
                    call.respondJson(json, GameList.serializer(), checkNotNull(updated))
                }

                delete {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@delete call.respond(HttpStatusCode.BadRequest)
                    if (!repository.deleteList(listId)) return@delete call.respond(HttpStatusCode.NotFound)
                    call.respond(HttpStatusCode.NoContent)
                }

                put("/games/{appId}") {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@put call.respond(HttpStatusCode.BadRequest)
                    val appId = call.parameters["appId"]?.toIntOrNull()
                        ?: return@put call.respond(HttpStatusCode.BadRequest)
                    val updated = try {
                        repository.addGameToList(listId, appId)
                    } catch (_: NoSuchElementException) {
                        return@put call.respond(HttpStatusCode.NotFound)
                    }
                    call.respondJson(json, GameList.serializer(), updated)
                }

                delete("/games/{appId}") {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@delete call.respond(HttpStatusCode.BadRequest)
                    val appId = call.parameters["appId"]?.toIntOrNull()
                        ?: return@delete call.respond(HttpStatusCode.BadRequest)
                    val updated = try {
                        repository.removeGameFromList(listId, appId)
                    } catch (_: NoSuchElementException) {
                        return@delete call.respond(HttpStatusCode.NotFound)
                    }
                    call.respondJson(json, GameList.serializer(), updated)
                }

                post("/games/{appId}/move") {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@post call.respond(HttpStatusCode.BadRequest)
                    val appId = call.parameters["appId"]?.toIntOrNull()
                        ?: return@post call.respond(HttpStatusCode.BadRequest)
                    val body = call.receiveJson(json, MoveGameRequest.serializer(), SMALL_BODY_LIMIT) ?: return@post
                    if (body.delta != -1 && body.delta != 1) {
                        return@post call.respondText("Move delta must be -1 or 1.", status = HttpStatusCode.BadRequest)
                    }
                    val updated = try {
                        repository.moveGameInList(listId, appId, body.delta)
                    } catch (_: NoSuchElementException) {
                        return@post call.respond(HttpStatusCode.NotFound)
                    }
                    call.respondJson(json, GameList.serializer(), updated)
                }

                post("/reorder") {
                    val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                        ?: return@post call.respond(HttpStatusCode.BadRequest)
                    val body = call.receiveJson(json, ReorderListRequest.serializer(), OVERRIDES_BODY_LIMIT) ?: return@post
                    val updated = try {
                        repository.reorderListGames(listId, body.appIds)
                    } catch (_: NoSuchElementException) {
                        return@post call.respond(HttpStatusCode.NotFound)
                    }
                    call.respondJson(json, GameList.serializer(), updated)
                }
            }
        }
    }
}

private suspend fun <T> ApplicationCall.respondJson(
    json: Json,
    serializer: KSerializer<T>,
    value: T,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    respondText(json.encodeToString(serializer, value), ContentType.Application.Json, status)
}

private suspend fun <T> ApplicationCall.receiveJson(
    json: Json,
    serializer: KSerializer<T>,
    maxBytes: Long,
): T? {
    val bytes = receiveChannel().readBuffer(maxBytes + 1).readByteArray()
    if (bytes.size > maxBytes) {
        respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    return try {
        json.decodeFromString(serializer, bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        respond(HttpStatusCode.BadRequest)
        null
    } catch (_: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest)
        null
    }
}
