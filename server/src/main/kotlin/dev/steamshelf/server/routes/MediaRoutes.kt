package dev.steamshelf.server.routes

import dev.steamshelf.media.*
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

private data class CachedAiView(
    val scopeKey: String,
    val results: Results,
    val expiresAt: Long,
)

fun Route.mediaRoutes(c: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val aiCacheLock = Any()
    val aiCache = object : LinkedHashMap<String, CachedAiView>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedAiView>) = size > 64
    }

    fun storeAiResult(scopeKey: String, results: Results): String {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val expires = c.clock() + 5 * 60 * 1000L
        synchronized(aiCacheLock) { aiCache[id] = CachedAiView(scopeKey, results, expires) }
        return id
    }

    fun readAiResult(id: String?, scopeKey: String): Results? {
        if (id.isNullOrBlank()) return null
        val now = c.clock()
        return synchronized(aiCacheLock) {
            aiCache[id]?.takeIf { it.scopeKey == scopeKey && it.expiresAt > now }?.results
        }
    }

    suspend fun ApplicationCall.invalid(reason: String?) {
        val layout = chrome()
        val es = layout.locale == MediaLocale.ES
        respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
            errorPage(
                layout,
                if (es) "No se pudo completar la operación" else "Could not complete request",
                reason ?: (if (es) "Comprueba los datos y vuelve a intentarlo." else "Check your input and try again."),
                backHref = "/media",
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
                call.respondHtmlFragment(renderFragment { div { opinionPanel(view, filters, locale, showAll) } })
            } else call.respondHtmlPage { mediaPage(layout, view, filters, showAllReviews = showAll) }
        } catch (_: NoSuchElementException) {
            call.respondHtmlPage(HttpStatusCode.NotFound) {
                errorPage(
                    layout,
                    if (es) "Obra no disponible" else "Title unavailable",
                    if (es) "La búsqueda ha caducado o la obra ya no existe. Vuelve a buscarla en Explorar."
                    else "This search result expired or the title no longer exists. Search for it again in Explore.",
                    backHref = "/media",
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
            val aiId = storeAiResult("guide:$q:${kind?.name.orEmpty()}", view.results)
            val target = buildString {
                append("/media?q=").append(q.encodeURLParameter())
                if (kind != null) append("&kind=").append(kind.name)
                append("&ai=").append(aiId)
            }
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
            val aiId = storeAiResult("analyze:$key", view.results)
            val target = "/media?key=${key.encodeURLParameter()}&ai=$aiId#opiniones"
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
            } else null
            val change = Change(op, entry?.work?.key ?: rawKey, entry, p["list"].orEmpty(),
                p["name"].orEmpty(), requireNotNull(p["revision"]?.toLongOrNull()) { "Missing shelf revision." })
            c.repository.changeShelf(change)
            val url = when {
                op == Operation.REMOVE -> "/media?tab=SHELF"
                op == Operation.SAVE || p["detail"] == "1" -> "/media?key=${change.key.encodeURLParameter()}"
                op == Operation.CREATE || op == Operation.DELETE -> "/media?tab=LISTS"
                else -> "/media?tab=LISTS&list=${change.list.encodeURLParameter()}"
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
                    )
                    return@post call.respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
                        mediaPage(layout, view, Filters(), draft = draft, formError = e.message ?: "Check your input and try again.")
                    }
                }
            }
            call.invalid(e.message)
        }
    }
}
