package dev.steamshelf.server.routes

import dev.steamshelf.media.*
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.owner
import io.ktor.server.response.header
import dev.steamshelf.server.views.*
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.*
import kotlinx.html.div

private inline fun <reified T : Enum<T>> Parameters.choice(key: String) =
    get(key)?.takeIf(String::isNotEmpty)?.let { enumValueOf<T>(it) }

fun Route.mediaRoutes(c: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    suspend fun ApplicationCall.invalid(reason: String?) {
        val layout = chrome()
        respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
            errorPage(layout, "No se pudo completar la operación", reason ?: "Comprueba los datos y vuelve a intentarlo.")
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
        val message = when (p["saved"]) {
            "remove" -> "Credencial eliminada."
            "consent" -> "Preferencias de análisis guardadas."
            "key" -> "Conexión comprobada y guardada en el servidor."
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
            require(consent || action == "remove" || action == "key") { "Acción no válida." }
            val provider = if (consent) null else requireNotNull(Integration.entries.find { it.name == p["provider"] })
            val update = IntegrationEdit(requireNotNull(p["revision"]?.toLongOrNull()), provider, p["secret"].orEmpty(),
                action == "remove", if (consent) p.getAll("sources").orEmpty().toSet() else null)
            c.integrations.update(call.owner().account.steamId, update)
            call.respondRedirect("/settings/integrations?saved=$action&work=$key")
        } catch (e: IllegalArgumentException) {
            call.integrationsPage(key, e.message ?: "Comprueba los datos.", true)
        }
    }

    get("/media") {
        val p = call.request.queryParameters
        val layout = call.chrome()
        try {
            val b = Browse(p.choice<Section>("tab") ?: Section.HOME, p["q"].orEmpty().trim(),
                p.choice<Kind>("kind"), p.choice<Stage>("stage"), p["key"].orEmpty(), p["list"].orEmpty(),
                p["page"]?.toIntOrNull() ?: 0, topic = p["topic"] == "1")
            val view = c.media.page(b, deferOpinions = p.names() == setOf("key"))
            val filters = Filters(p["source"].orEmpty(), p["language"].orEmpty(), p["opinion"].orEmpty(),
                p["sort"].orEmpty(), p["spoilers"] == "1")
            if (view.detail != null && p["opinions"] == "1" && call.request.headers["HX-Request"] == "true") {
                call.respondHtmlFragment(renderFragment { div { opinionPanel(view, filters) } })
            } else call.respondHtmlPage { mediaPage(layout, view, filters) }
        } catch (_: NoSuchElementException) {
            call.respondHtmlPage(HttpStatusCode.NotFound) {
                errorPage(layout, "Obra no disponible", "La búsqueda ha caducado o la obra ya no existe. Vuelve a buscarla en Explorar.")
            }
        } catch (e: IllegalArgumentException) {
            call.invalid("Comprueba los filtros de búsqueda.")
        }
    }

    post("/media/guide") {
        val p = call.receiveParameters()
        val layout = call.chrome()
        try {
            val view = c.media.page(Browse(query = p["q"].orEmpty().trim(), kind = p.choice<Kind>("kind")), analyze = true)
            call.respondHtmlPage { mediaPage(layout, view, Filters()) }
        } catch (_: IllegalArgumentException) {
            call.invalid("Comprueba los criterios de búsqueda.")
        }
    }

    post("/media/analyze") {
        val key = call.receiveParameters()["key"].orEmpty()
        if (key.isEmpty()) return@post call.invalid(null)
        val layout = call.chrome()
        try {
            val view = c.media.page(Browse(key = key), analyze = true)
            call.respondHtmlPage { mediaPage(layout, view, Filters()) }
        } catch (_: NoSuchElementException) {
            call.invalid("Vuelve a buscar la obra.")
        }
    }

    post("/media/change") {
        val p = call.receiveParameters()
        try {
            val op = requireNotNull(p.choice<Operation>("op"))
            val entry = if (op == Operation.SAVE && p["advance"] == "1") {
                val current = requireNotNull(c.repository.shelf.value.entries[p["key"]])
                current.advance()
            } else if (op == Operation.SAVE) {
                val work = if (p["manual"] == "1") {
                    manual(requireNotNull(p.choice<Kind>("kind")), p["title"].orEmpty(), p["year"].orEmpty(), p["genres"].orEmpty())
                } else requireNotNull(c.media.resolve(p["key"].orEmpty())) { "La búsqueda ha caducado. Vuelve a buscar el título." }
                tracking(work, p.choice<Stage>("stage") ?: Stage.PENDING, p["progress"].orEmpty(),
                    p["season"].orEmpty(), p["rating"].orEmpty(), p["notes"].orEmpty(), p["percent"] == "1")
            } else null
            val change = Change(op, entry?.work?.key ?: p["key"].orEmpty(), entry, p["list"].orEmpty(),
                p["name"].orEmpty(), requireNotNull(p["revision"]?.toLongOrNull()))
            c.repository.changeShelf(change)
            val url = when {
                op == Operation.REMOVE -> "/media?tab=SHELF"
                op == Operation.SAVE || p["detail"] == "1" -> "/media?key=${change.key.encodeURLParameter()}"
                op == Operation.CREATE || op == Operation.DELETE -> "/media?tab=LISTS"
                else -> "/media?tab=LISTS&list=${change.list.encodeURLParameter()}"
            }
            call.respondRedirect(url)
        } catch (e: IllegalArgumentException) {
            call.invalid(e.message)
        }
    }
}
