package dev.steamshelf.server.routes

import dev.steamshelf.server.views.shelf.postedDate
import dev.steamshelf.server.views.shelf.ShelfPaths
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.lateDescription
import dev.steamshelf.server.views.shelf.shelfTitlePage
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.formUrlEncode

import dev.steamshelf.media.*
import dev.steamshelf.server.AiResults
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.owner
import io.ktor.server.response.header
import dev.steamshelf.server.views.*
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.*
import kotlinx.html.div
import java.util.UUID

private inline fun <reified T : Enum<T>> Parameters.choice(key: String) =
    get(key)?.takeIf(String::isNotEmpty)?.let { enumValueOf<T>(it) }

fun Route.mediaRoutes(c: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    fun storeAiResult(scopeKey: String, results: Results): String = c.aiResults.store(scopeKey, results)

    fun readAiResult(id: String?, scopeKey: String): Results? = c.aiResults.read(id, scopeKey)

    suspend fun ApplicationCall.invalid(reason: String?) {
        val layout = chrome()
        val es = layout.locale == MediaLocale.ES
        respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
            errorPage(
                layout,
                if (es) "No se pudo completar la operación" else "Could not complete request",
                reason ?: (if (es) "Comprueba los datos y vuelve a intentarlo." else "Check your input and try again."),
                backHref = ShelfPaths.HOME,
                activeNav = NavSection.MEDIA,
            )
        }
    }

    fun String?.returnKey() = this?.takeIf { it.matches(Regex("[a-zA-Z0-9-]{1,64}(~[a-f0-9-]{36})?")) }.orEmpty()

    suspend fun ApplicationCall.integrationsPage(key: String, message: String?, failed: Boolean) {
        val chrome = chrome()
        val state = c.integrations.status()
        response.header("Cache-Control", "no-store")
        respondHtmlPage(if (failed) HttpStatusCode.UnprocessableEntity else HttpStatusCode.OK) {
            integrationPage(chrome, state, key, message, failed)
        }
    }

    get("/settings/integrations") {
        val p = call.request.queryParameters
        val layout = call.chrome()
        val es = layout.locale == MediaLocale.ES
        val message = when (p["saved"]) {
            "remove" -> if (es) "Credencial eliminada." else "Credential removed."
            "consent" -> if (es) "Preferencias de análisis guardadas." else "Analysis preferences saved."
            "key" -> if (es) "Conexión comprobada y guardada en el servidor." else "Connection verified and saved on the server."
            else -> null
        }
        call.integrationsPage(p["work"].returnKey(), message, false)
    }

    post("/settings/integrations") {
        val p = call.receiveParameters()
        val key = p["work"].returnKey()
        try {
            val action = p["action"]
            val consent = action == "consent"
            require(consent || action == "remove" || action == "key") { "Invalid action." }
            val provider = if (consent) null else requireNotNull(Integration.entries.find { it.name == p["provider"] }) { "Unknown provider." }
            val update = IntegrationEdit(requireNotNull(p["revision"]?.toLongOrNull()) { "Missing revision." }, provider, p["secret"].orEmpty(),
                action == "remove", if (consent) p.getAll("sources").orEmpty().toSet() else null)
            c.integrations.update(call.owner().account.steamId, update)
            c.media.invalidateProviderStatus()
            call.respondRedirect("/settings/integrations?saved=$action&work=$key")
        } catch (e: IllegalArgumentException) {
            call.integrationsPage(key, e.message ?: "Check your input.", true)
        }
    }

    get("/media") {
        val p = call.request.queryParameters
        // The multimedia pages moved: everything but the reviews fragment of a title page redirects there.
        if (!(p["opinions"] == "1" && call.request.headers["HX-Request"] == "true")) {
            val key = p["key"].orEmpty()
            val forwarded = p.entries().filter { (name, _) -> name !in setOf("key", "tab", "opinions") }
                .flatMap { (name, values) -> values.map { name to it } }.formUrlEncode()
            val target = when {
                key.isNotBlank() -> ShelfPaths.title(key) + if (forwarded.isEmpty()) "" else "?$forwarded"
                p["tab"] == "SEARCH" || p["topic"] == "1" -> ShelfPaths.EXPLORE + if (forwarded.isEmpty()) "" else "?$forwarded"
                p["tab"] == "SHELF" -> ShelfPaths.LIBRARY + "?" + listOfNotNull(
                    p["kind"]?.takeIf { it.isNotBlank() }?.let { "category=${it.lowercase()}" },
                    p["stage"]?.takeIf { it.isNotBlank() }?.let { "status=${it.lowercase()}" },
                    p["q"]?.takeIf { it.isNotBlank() }?.let { "q=${it.encodeURLParameter()}" },
                ).joinToString("&").ifEmpty { "view=grid" }
                p["tab"] == "LISTS" -> ShelfPaths.LISTS + (p["list"]?.takeIf { it.isNotBlank() }?.let { "?list=${it.encodeURLParameter()}" } ?: "")
                p["tab"] == "STATS" -> ShelfPaths.STATS
                else -> ShelfPaths.HOME + (p["q"]?.takeIf { it.isNotBlank() }?.let { "?ask=${it.encodeURLParameter()}" + (p["ai"]?.let { id -> "&ai=$id" } ?: "") } ?: "")
            }
            return@get call.respondRedirect(target)
        }
        val layout = call.chrome()
        val locale = layout.locale
        val es = locale == MediaLocale.ES
        try {
            val b = Browse(p.choice<Section>("tab") ?: Section.HOME, p["q"].orEmpty().trim(),
                p.choice<Kind>("kind"), p.choice<Stage>("stage"), p["key"].orEmpty(), p["list"].orEmpty(),
                p["page"]?.toIntOrNull() ?: 0, topic = p["topic"] == "1")
            val aiId = p["ai"]
            val aiScopeKey = if (b.key.isNotBlank()) "analyze:${b.key}" else "guide:${b.query}:${b.kind?.name.orEmpty()}"
            val cachedAi = readAiResult(aiId, aiScopeKey)
            val isOpinionFragment = p["opinions"] == "1" && call.request.headers["HX-Request"] == "true"
            val hasReviewFilter = p["opinions"] == "1" ||
                !p["source"].isNullOrEmpty() || !p["language"].isNullOrEmpty() ||
                !p["opinion"].isNullOrEmpty() || !p["sort"].isNullOrEmpty() ||
                p["spoilers"] == "1" || p["all"] == "1"
            // Skip live opinion fetches when a cached AI result will immediately supply the full panel.
            val defer = b.key.isNotBlank() && (cachedAi != null || !hasReviewFilter)
            var view = c.media.page(b, deferOpinions = defer, locale = locale)
            if (cachedAi != null) {
                view = view.copy(results = cachedAi, loadingOpinions = false)
            }
            val filters = Filters(p["source"].orEmpty(), p["language"].orEmpty(), p["opinion"].orEmpty(),
                p["sort"].orEmpty(), p["spoilers"] == "1")
            val showAll = p["all"] == "1"
            if (view.detail != null && isOpinionFragment) {
                call.respondHtmlFragment(renderFragment {
                    div { opinionPanel(view, filters, locale, showAll, translation = c.translationViewData(p["translation"])) }
                    if (p["about"] == "1") lateDescription(requireNotNull(view.detail).work, Tx(locale))
                })
            } else call.respondRedirect(ShelfPaths.HOME)
        } catch (_: NoSuchElementException) {
            call.respondHtmlPage(HttpStatusCode.NotFound) {
                errorPage(
                    layout,
                    if (es) "Obra no disponible" else "Title unavailable",
                    if (es) "La búsqueda ha caducado o la obra ya no existe. Vuelve a buscarla en Explorar."
                    else "This search result expired or the title no longer exists. Search for it again in Explore.",
                    backHref = ShelfPaths.HOME,
                    activeNav = NavSection.MEDIA,
                )
            }
        } catch (_: IllegalArgumentException) {
            call.invalid(if (es) "Comprueba los filtros de búsqueda." else "Check your search filters.")
        }
    }

    post("/media/guide") {
        val p = call.receiveParameters()
        val layout = call.chrome()
        val es = layout.locale == MediaLocale.ES
        try {
            val q = p["q"].orEmpty().trim()
            val kind = p.choice<Kind>("kind")
            val view = c.media.page(Browse(query = q, kind = kind), analyze = true, locale = layout.locale)
            val aiId = storeAiResult(AiResults.home(q), view.results)
            val target = "${ShelfPaths.HOME}?ask=${q.encodeURLParameter()}&ai=$aiId"
            // Post/Redirect/Get prevents accidental browser refresh from re-running an 85 s AI call.
            call.response.header(HttpHeaders.Location, target)
            call.respond(HttpStatusCode.SeeOther)
        } catch (_: IllegalArgumentException) {
            call.invalid(if (es) "Comprueba los criterios de búsqueda." else "Check your recommendation criteria.")
        }
    }

    post("/media/analyze") {
        val key = call.receiveParameters()["key"].orEmpty()
        if (key.isEmpty()) return@post call.invalid(null)
        val layout = call.chrome()
        val es = layout.locale == MediaLocale.ES
        try {
            val view = c.media.page(Browse(key = key), analyze = true, locale = layout.locale)
            val aiId = storeAiResult(AiResults.analyze(key), view.results)
            val target = "${ShelfPaths.title(key)}?ai=$aiId#opiniones"
            call.response.header(HttpHeaders.Location, target)
            call.respond(HttpStatusCode.SeeOther)
        } catch (_: NoSuchElementException) {
            call.invalid(if (es) "Vuelve a buscar la obra." else "Search for the title again.")
        }
    }

    post("/media/change") {
        val p = call.receiveParameters()
        val rawOp = p["op"]
        val rawKey = p["key"].orEmpty()
        try {
            val op = requireNotNull(p.choice<Operation>("op")) { "Invalid operation." }
            val entry = if (op == Operation.SAVE && p["advance"] == "1") {
                val current = requireNotNull(c.repository.shelf.value.entries[rawKey]) { "Title is not in your library." }
                current.advance()
            } else if (op == Operation.SAVE) {
                val work = if (p["manual"] == "1") {
                    manual(requireNotNull(p.choice<Kind>("kind")) { "Select a category." }, p["title"].orEmpty(), p["year"].orEmpty(), p["genres"].orEmpty())
                } else requireNotNull(c.media.resolve(rawKey)) { "Search result expired. Search for the title again." }
                tracking(work, p.choice<Stage>("stage") ?: Stage.PENDING, p["progress"].orEmpty(),
                    p["season"].orEmpty(), p["rating"].orEmpty(), p["notes"].orEmpty(), p["percent"] == "1")
                    .let { saved ->
                        val before = c.repository.shelf.value.entries[saved.work.key]
                        // A page opened before there were dates doesn't send them.
                        val dated = if (p["finished"] == null) saved.copy(started = before?.started, finished = before?.finished) else saved.copy(
                            // The film form has no start.
                            started = if (p["started"] == null) before?.started else postedDate(p["started"], before?.started),
                            finished = postedDate(p["finished"], before?.finished))
                        // The form has no hidden field, earlier times or length: keep whatever the library says.
                        if (before == null) dated else dated.copy(hidden = before.hidden, runs = before.runs,
                            work = if (before.work.ownLength) dated.work.withLengthOf(before.work) else dated.work)
                    }
            } else null
            val change = Change(op, entry?.work?.key ?: rawKey, entry, p["list"].orEmpty(),
                p["name"].orEmpty(), requireNotNull(p["revision"]?.toLongOrNull()) { "Missing shelf revision." },
                value = if (op == Operation.MOVE) p["value"]?.toIntOrNull() else null)
            c.repository.changeShelf(change)
            // Forms on the unified title page go back to it (or to the Library after a removal).
            val fromTitle = call.request.headers[HttpHeaders.Referrer]?.let { runCatching { Url(it).encodedPath }.getOrNull() }
                ?.let { it.startsWith("/titles/") || it == ShelfPaths.EXPLORE } == true || p["return"] == "title"
            val fromLists = call.request.headers[HttpHeaders.Referrer]?.let { runCatching { Url(it).encodedPath }.getOrNull() } == ShelfPaths.LISTS
            val listAfter = if (op == Operation.CREATE) c.repository.shelf.value.lists.lastOrNull()?.id else change.list.takeIf { op != Operation.DELETE }
            val url = when {
                fromLists -> ShelfPaths.LISTS + (listAfter?.takeIf { it.isNotEmpty() }?.let { "?list=${it.encodeURLParameter()}" } ?: "")
                fromTitle && op == Operation.REMOVE -> ShelfPaths.LIBRARY
                fromTitle && change.key.isNotEmpty() -> ShelfPaths.title(change.key)
                op == Operation.REMOVE -> ShelfPaths.LIBRARY
                op == Operation.SAVE || p["detail"] == "1" -> ShelfPaths.title(change.key)
                op == Operation.CREATE || op == Operation.DELETE -> ShelfPaths.LISTS
                else -> ShelfPaths.LISTS + "?list=${change.list.encodeURLParameter()}"
            }
            call.respondRedirect(url)
        } catch (e: IllegalArgumentException) {
            // Preserve typed tracking notes and fields inline on conflict/validation errors instead of losing input.
            if (rawOp == Operation.SAVE.name && p["manual"] != "1" && p["advance"] != "1" && rawKey.isNotBlank()) {
                val layout = call.chrome()
                val view = runCatching { c.media.page(Browse(key = rawKey), deferOpinions = true, locale = layout.locale) }.getOrNull()
                if (view?.detail != null) {
                    val draft = TrackingDraft(
                        stage = p["stage"].orEmpty().ifBlank { "PENDING" },
                        progress = p["progress"].orEmpty(),
                        season = p["season"].orEmpty(),
                        rating = p["rating"].orEmpty(),
                        notes = p["notes"].orEmpty(),
                        percent = p["percent"] == "1",
                        started = p["started"],
                        finished = p["finished"],
                    )
                    return@post call.respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
                        shelfTitlePage(
                            view, layout, c.clock(), draft = draft, formError = e.message ?: "Check your input and try again.",
                            translation = c.translationViewData(call.request.queryParameters["translation"]),
                        )
                    }
                }
            }
            call.invalid(e.message)
        }
    }
}
