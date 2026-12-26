package dev.steamshelf.server.routes

import dev.steamshelf.data.Backup
import dev.steamshelf.data.LibraryCsv
import dev.steamshelf.data.MAX_BACKUP_BYTES
import dev.steamshelf.media.*
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ownedAppId
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.historyImportFragment
import dev.steamshelf.server.views.historyImportPage
import dev.steamshelf.server.views.respondHtmlFragment
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.views.shelf.ShelfPaths
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.loggedFragment
import dev.steamshelf.server.views.shelf.postedDate
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.ViewState
import dev.steamshelf.shelf.logState
import dev.steamshelf.shelf.logged
import dev.steamshelf.shelf.savedView
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import java.time.LocalDate
import java.util.UUID

/** How to take back a one-tap log, kept a while. */
class UndoLog(private val clock: () -> Long) {
    private class Step(val expires: Long, val change: Change)
    private val steps = LinkedHashMap<String, Step>()

    @Synchronized fun remember(change: Change): String {
        val id = UUID.randomUUID().toString()
        steps[id] = Step(clock() + 10 * 60_000, change)
        while (steps.size > 50) steps.remove(steps.keys.first())
        return id
    }

    @Synchronized fun take(id: String): Change? = steps.remove(id)?.takeIf { it.expires > clock() }?.change
}

/** The one file of a multipart form and its other fields; null when the file is over [limit]. */
private suspend fun ApplicationCall.receiveUpload(limit: Long): Pair<ByteArray, Map<String, String>>? {
    var file = ByteArray(0)
    var tooLarge = false
    val fields = mutableMapOf<String, String>()
    receiveMultipart(formFieldLimit = limit + 1024).forEachPart { part ->
        when (part) {
            is PartData.FileItem -> {
                val bytes = part.provider().readBuffer((limit + 1).toInt()).readByteArray()
                if (bytes.size > limit) tooLarge = true else file = bytes
            }
            is PartData.FormItem -> part.name?.let { fields[it] = part.value }
            else -> Unit
        }
        part.dispose()
    }
    return if (tooLarge) null else file to fields
}

/** The shelf's revision when the form was drawn. Without it, an old tab would overwrite newer edits. */
private fun io.ktor.http.Parameters.revision(): Long = requireNotNull(this["revision"]?.toLongOrNull()) { "Refresh the page before saving." }

private fun ApplicationCall.isHtmx() = request.header("HX-Request") == "true"

/** Where the form was, if that is a page of this app; only its path is used. */
private fun ApplicationCall.backTo(default: String): String = request.header(HttpHeaders.Referrer)
    ?.let { runCatching { Url(it).encodedPathAndQuery }.getOrNull() }?.takeIf { it.startsWith("/") && !it.startsWith("//") } ?: default

/** One-tap logging, diary details, saved views, backups and imported histories. */
fun Route.journalRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    suspend fun ApplicationCall.invalid(message: String?, back: String) {
        val layout = chrome()
        val t = Tx(layout.locale)
        respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
            errorPage(layout, t("No se ha guardado", "Not saved"), message.orEmpty().ifEmpty { t("Comprueba los datos.", "Check the data.") }, backHref = back)
        }
    }

    post("/log") {
        val p = call.receiveParameters()
        val key = p["key"].orEmpty()
        val layout = call.chrome()
        val t = Tx(layout.locale)
        val item = container.shelf.item(key) ?: return@post call.respond(HttpStatusCode.NotFound)
        val action = LogAction.entries.firstOrNull { it.name == p["do"] } ?: return@post call.respond(HttpStatusCode.BadRequest)
        val step = LogStep(action, p["count"]?.trim()?.toIntOrNull()?.takeIf { it in 0..100_000 } ?: return@post call.respond(HttpStatusCode.BadRequest))
        val shelf = repository.shelf.value
        val appId = item.ownedAppId()
        // The card may be older than the title: a second tab, or the phone. Then it is shown again instead of logged.
        if (p["at"] != null && p["at"] != item.logState) {
            if (!call.isHtmx()) return@post call.respondRedirect(call.backTo(ShelfPaths.title(key)))
            call.response.header("HX-Trigger", hxTrigger(toast = t("${item.title} ha cambiado. Compruébalo y vuelve a tocar.", "${item.title} has changed. Check it, then tap again.")))
            return@post call.respondHtmlFragment(loggedFragment(item, plan = p["view"] == "plan", t, saved = false))
        }
        try {
            when {
                appId == null -> {
                    val entry = shelf.entries[key] ?: return@post call.respond(HttpStatusCode.NotFound)
                    repository.changeShelf(Change(Operation.SAVE, key, entry.logged(step, container.clock()), revision = shelf.revision))
                }
                action == LogAction.FINISH -> repository.setPlayStatus(appId, PlayStatus.FINISHED)
                action == LogAction.AGAIN -> repository.replayGame(appId)
                else -> return@post call.respond(HttpStatusCode.BadRequest)
            }
        } catch (e: IllegalArgumentException) {
            if (!call.isHtmx()) return@post call.invalid(e.message, ShelfPaths.title(key))
            call.response.header("HX-Trigger", hxTrigger(toast = e.message))
            call.response.header("HX-Reswap", "none")
            return@post call.respondHtmlFragment("")
        }
        val updated = container.shelf.item(key) ?: item
        if (action == LogAction.FINISH || (updated.stage == Stage.DONE && item.stage != Stage.DONE)) {
            container.setFinishPrompt(key, updated.title)
        }
        val undo = container.undo.remember(Change(Operation.UNDO, key, shelf.entries[key], game = shelf.gameLogs[key], status = item.game?.status,
            revision = repository.shelf.value.entryRevisions[key] ?: repository.shelf.value.revision))
        if (!call.isHtmx()) return@post call.respondRedirect(call.backTo(ShelfPaths.title(key)))
        val message = t("Guardado: ", "Saved: ") + updated.title + if (updated.stage == Stage.DONE) t(", terminado", ", finished") else ""
        call.response.header("HX-Trigger", hxTrigger(toast = message, undo = undo, undoLabel = t("Deshacer", "Undo")))
        call.respondHtmlFragment(loggedFragment(updated, plan = p["view"] == "plan", t))
    }

    post("/log/undo") {
        val id = call.receiveParameters()["id"].orEmpty()
        val change = container.undo.take(id) ?: return@post call.respond(HttpStatusCode.Gone)
        try {
            repository.changeShelf(change)
            call.respond(HttpStatusCode.NoContent)
        } catch (_: IllegalArgumentException) {
            // It has changed since: undoing would lose that.
            call.respond(HttpStatusCode.Gone)
        }
    }

    post("/titles/{key}/details") {
        val key = call.parameters["key"].orEmpty()
        val p = call.receiveParameters()
        val shelf = repository.shelf.value
        val entry = shelf.entries[key] ?: return@post call.respond(HttpStatusCode.NotFound)
        try {
            val work = entry.work.withDetails { p[it] }
            val progress = if (work.kind == Kind.ANIME && work.total != null) entry.progress.coerceAtMost(work.total!!) else entry.progress
            repository.changeShelf(Change(Operation.SAVE, key, entry.copy(work = work, progress = progress), revision = p.revision()))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, ShelfPaths.title(key))
        }
        call.respondRedirect(ShelfPaths.title(key))
    }

    post("/games/{appId}/journal") {
        val appId = call.parameters["appId"]?.toIntOrNull() ?: return@post call.respond(HttpStatusCode.NotFound)
        val p = call.receiveParameters()
        val shelf = repository.shelf.value
        val key = "owned-$appId"
        val before = shelf.gameLogs[key] ?: GameLog.EMPTY
        try {
            repository.changeShelf(Change(Operation.GAME, key, revision = p.revision(), game = before.copy(
                notes = p["notes"].orEmpty().trim(), started = postedDate(p["started"], before.started), finished = postedDate(p["finished"], before.finished))))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, "/games/$appId")
        }
        call.respondRedirect("/games/$appId")
    }

    post("/games/{appId}/again") {
        val appId = call.parameters["appId"]?.toIntOrNull()
        val item = appId?.let { repository.item(it) } ?: return@post call.respond(HttpStatusCode.NotFound)
        if (item.beaten) repository.replayGame(item.appId)
        call.respondRedirect("/games/$appId")
    }

    /** Saves or dismisses the suggested next title of a saga. */
    post("/next") {
        val p = call.receiveParameters()
        val shelf = repository.shelf.value
        val next = shelf.upNext.firstOrNull { it.work.key == p["key"] } ?: return@post call.respondRedirect(ShelfPaths.HOME)
        try {
            if (p["do"] == "save") repository.changeShelf(Change(Operation.SAVE, next.work.key, Entry(next.work), revision = shelf.revision))
            else repository.changeShelf(Change(Operation.DISMISS, next.work.key, revision = shelf.revision))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, ShelfPaths.HOME)
        }
        call.respondRedirect(if (p["do"] == "save") ShelfPaths.title(next.work.key) else ShelfPaths.HOME)
    }

    post("/views") {
        val p = call.receiveParameters()
        val name = p["name"].orEmpty()
        val view = ShelfParams.parse(parseQueryString(p["state"].orEmpty().take(4000)))
        try {
            repository.changeShelf(Change(Operation.VIEW, view = savedView(name, ViewState(view.filter, view.sort, view.query)), revision = repository.shelf.value.revision))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, ShelfPaths.LIBRARY)
        }
        call.respondRedirect(ShelfParams.url(view))
    }

    post("/views/delete") {
        val id = call.receiveParameters()["id"].orEmpty()
        repository.changeShelf(Change(Operation.VIEW_DELETE, list = id, revision = repository.shelf.value.revision))
        call.respondRedirect(ShelfPaths.LIBRARY)
    }

    post("/settings/pace") {
        val raw = call.receiveParameters()["pages"]?.trim().orEmpty()
        try {
            val pages = if (raw.isEmpty()) null else requireNotNull(raw.toIntOrNull()) { "Enter a whole number." }
            repository.changeShelf(Change(Operation.PACE, value = pages, revision = repository.shelf.value.revision))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, "/settings#reading")
        }
        call.respondRedirect("/settings#reading")
    }

    // ---- Backups ----

    fun ApplicationCall.attach(name: String) = response.header(HttpHeaders.ContentDisposition,
        ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, name).toString())

    get("/settings/backup") {
        if (call.request.queryParameters["includeImages"] in setOf("1", "true")) {
            val bytes = dev.steamshelf.data.BackupBundle.pack(
                repository.backup(), container.json, container.imageBlobs, container.artwork,
                container.artworkOverrides.overrides.value.values,
            )
            call.attach("omnishelf-${LocalDate.now()}.zip")
            call.response.header(HttpHeaders.ContentType, "application/zip")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respond(bytes)
        } else {
            call.attach("omnishelf-${LocalDate.now()}.json")
            call.respondText(container.json.encodeToString(Backup.serializer(), repository.backup()), ContentType.Application.Json)
        }
    }

    get("/settings/library.csv") {
        val csv = LibraryCsv.export(container.shelf.index(), container.shelf.lists())
        call.attach("omnishelf-${LocalDate.now()}.csv")
        // Without the mark, Excel reads the accents wrong.
        call.respondText("\uFEFF$csv", ContentType.Text.CSV)
    }

    post("/settings/restore") {
        val t = Tx(call.chrome().locale)
        val (file, fields) = call.receiveUpload(dev.steamshelf.data.BackupBundle.MAX_ARCHIVE_BYTES) ?: return@post call.invalid(t("El archivo es demasiado grande.", "The file is too large."), "/settings#data")
        val done = try {
            restoreBackupBytes(container, file, fields["mode"] == "replace")
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, "/settings#data")
        } catch (e: ImageQuotaExceededException) {
            return@post call.invalid(t("No hay espacio suficiente para las imágenes del paquete.", "Not enough storage quota for the package images."), "/settings#data")
        }
        if (!done) return@post call.invalid(t("Espera a que termine la primera sincronización con Steam y vuelve a intentarlo.",
            "Wait for the first Steam sync to finish, then try again."), "/settings#data")
        call.respondRedirect(ShelfPaths.LIBRARY)
    }

    // ---- Imported histories ----

    get("/settings/import") {
        val layout = call.chrome()
        val job = container.importer.job.value
        if (call.isHtmx()) call.respondHtmlFragment(historyImportFragment(job, Tx(layout.locale)))
        else call.respondHtmlPage { historyImportPage(job, layout) }
    }

    post("/settings/import") {
        val layout = call.chrome()
        val t = Tx(layout.locale)
        val error = try {
            val upload = call.receiveUpload(HistoryFiles.MAX_BYTES.toLong())
            if (upload == null) t("El archivo es demasiado grande.", "The file is too large.") else {
                container.importer.start(upload.first)
                null
            }
        } catch (e: IllegalArgumentException) {
            e.message
        }
        if (error == null) call.respondRedirect("/settings/import")
        else call.respondHtmlPage(HttpStatusCode.UnprocessableEntity) { historyImportPage(container.importer.job.value, layout, error) }
    }

    post("/settings/import/resume") { container.importer.resume(); call.respondRedirect("/settings/import") }
    post("/settings/import/discard") { container.importer.discard(); call.respondRedirect("/settings/import") }

    post("/settings/import/apply") {
        val p = call.receiveParameters()
        try {
            container.importer.apply(ImportChoice(p["id"].orEmpty(), p.getAll("accept").orEmpty().mapNotNull { it.toIntOrNull() }.toSet(), p["missing"] == "1"))
        } catch (e: IllegalArgumentException) {
            return@post call.invalid(e.message, "/settings/import")
        }
        call.respondRedirect("/settings/import")
    }
}

