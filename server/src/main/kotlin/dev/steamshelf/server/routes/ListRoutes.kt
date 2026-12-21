package dev.steamshelf.server.routes

import dev.steamshelf.media.MediaLocale
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.views.shelf.ShelfPaths
import dev.steamshelf.server.views.shelf.listsPage
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.listRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    /** Game-list changes come from the Lists page's plain forms: send them back to it (Post/Redirect/Get). */
    suspend fun RoutingContext.backToLists() {
        val listId = call.parameters["listId"]?.takeIf { repository.lists.value.any { l -> l.id == it } }
        call.respondRedirect(ShelfPaths.LISTS + (listId?.let { "?list=${it.encodeURLParameter()}" } ?: ""))
    }

    /** A rejected name must not look like it was saved: say why instead of redirecting. */
    suspend fun RoutingContext.listNotSaved(message: String?) {
        val layout = call.chrome()
        val es = layout.locale == MediaLocale.ES
        call.respondHtmlPage(HttpStatusCode.UnprocessableEntity) {
            errorPage(
                layout,
                if (es) "No se pudo guardar la lista" else "Could not save the list",
                message?.takeIf { it.isNotBlank() } ?: if (es) "Comprueba el nombre e inténtalo de nuevo." else "Check the name and try again.",
                backHref = ShelfPaths.LISTS,
                backLabel = if (es) "Volver a Listas" else "Back to Lists",
            )
        }
    }

    route("/lists") {
        get {
            val layout = call.chrome()
            val shelf = repository.shelf.value
            val lists = container.shelf.lists()
            val index = container.shelf.index()
            call.respondHtmlPage {
                listsPage(lists, shelf.lists.mapTo(HashSet()) { it.id }, call.request.queryParameters["list"], index, shelf.revision, layout)
            }
        }

        route("/{listId}") {
            post("/rename") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val name = call.receiveParameters()["name"].orEmpty()
                try {
                    repository.renameList(listId, name)
                    backToLists()
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                } catch (e: IllegalArgumentException) {
                    listNotSaved(e.message)
                }
            }

            post("/delete") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                if (!repository.deleteList(listId)) return@post call.respond(HttpStatusCode.NotFound)
                backToLists()
            }

            post("/games/{appId}/move") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val appId = call.parameters["appId"]?.toIntOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                val delta = when (call.receiveParameters()["dir"]) {
                    "up" -> -1
                    "down" -> 1
                    else -> return@post call.respond(HttpStatusCode.BadRequest)
                }
                try {
                    repository.moveGameInList(listId, appId, delta)
                    backToLists()
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                }
            }

            post("/games/{appId}/remove") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val appId = call.parameters["appId"]?.toIntOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                try {
                    repository.removeGameFromList(listId, appId)
                    backToLists()
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                }
            }
        }
    }
}
