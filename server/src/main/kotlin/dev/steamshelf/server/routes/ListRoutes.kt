package dev.steamshelf.server.routes

import dev.steamshelf.model.TextNormalizer
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.views.ListCardModel
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.listSearchResultsFragment
import dev.steamshelf.server.views.listsPage
import dev.steamshelf.server.views.respondHtmlFragment
import dev.steamshelf.server.views.respondHtmlPage
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.listRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    suspend fun RoutingContext.respondLists(
        status: HttpStatusCode = HttpStatusCode.OK,
        toast: String? = null,
        createError: String? = null,
        renameError: Pair<String, String>? = null,
    ) {
        val byId = repository.itemsById()
        if (toast != null) call.response.header("HX-Trigger", hxTrigger(toast = toast))
        val models = repository.lists.value.map { list ->
            ListCardModel(
                list = list,
                items = list.appIds.mapNotNull(byId::get),
                renameError = renameError?.takeIf { it.first == list.id }?.second,
            )
        }
        val chromeValue = call.chrome()
        call.respondHtmlPage(status) { listsPage(models, chromeValue, createError) }
    }

    route("/lists") {
        get { respondLists() }

        post {
            val name = call.receiveParameters()["name"].orEmpty()
            try {
                val created = repository.createList(name)
                respondLists(toast = "Created \"${created.name}\".")
            } catch (e: IllegalArgumentException) {
                respondLists(status = HttpStatusCode.UnprocessableEntity, createError = e.message)
            }
        }

        route("/{listId}") {
            post("/rename") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val name = call.receiveParameters()["name"].orEmpty()
                try {
                    val updated = repository.renameList(listId, name)
                    respondLists(toast = "Renamed to \"${updated.name}\".")
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                } catch (e: IllegalArgumentException) {
                    respondLists(status = HttpStatusCode.UnprocessableEntity, renameError = listId to e.message.orEmpty())
                }
            }

            post("/delete") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                if (!repository.deleteList(listId)) return@post call.respond(HttpStatusCode.NotFound)
                respondLists(toast = "List deleted.")
            }

            get("/search") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                repository.awaitLoaded()
                val list = repository.lists.value.firstOrNull { it.id == listId }
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                val needle = TextNormalizer.normalize(call.request.queryParameters["q"].orEmpty())
                val existing = list.appIds.toSet()
                val matches = if (needle.isEmpty()) {
                    emptyList()
                } else {
                    repository.currentItems()
                        .asSequence()
                        .filter { !it.hidden && it.appId !in existing && it.searchKey.contains(needle) }
                        .sortedWith(compareBy<dev.steamshelf.model.GameItem> { !it.searchKey.startsWith(needle) }.thenBy { it.name.lowercase() })
                        .take(15)
                        .toList()
                }
                call.respondHtmlFragment(listSearchResultsFragment(list.id, matches, needle))
            }

            post("/games") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val appId = call.receiveParameters()["appId"]?.toIntOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                try {
                    repository.addGameToList(listId, appId)
                    respondLists(toast = "Added to list.")
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                }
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
                    respondLists()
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
                    respondLists(toast = "Removed from list.")
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                }
            }

            post("/reorder") {
                val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                val params = call.receiveParameters()
                val rawIds = params.getAll("appId")
                    ?.takeIf { it.isNotEmpty() }
                    ?: params["appIds"]?.split(',')?.filter { it.isNotBlank() }
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                val appIds = rawIds.map { it.trim().toIntOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest) }
                try {
                    repository.reorderListGames(listId, appIds)
                    if (call.request.header("X-SteamShelf-Reorder") == "1") {
                        call.respond(HttpStatusCode.NoContent)
                    } else {
                        respondLists()
                    }
                } catch (_: NoSuchElementException) {
                    call.respond(HttpStatusCode.NotFound)
                }
            }
        }
    }
}
