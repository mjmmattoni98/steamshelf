package dev.steamshelf.server.routes

import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbMatcher
import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamMatcher
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.userMessage
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.gamePage
import dev.steamshelf.server.views.hltbResultsFragment
import dev.steamshelf.server.views.respondHtmlFragment
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.views.steamResultsFragment
import dev.steamshelf.media.GameLog
import io.ktor.http.HttpStatusCode
import io.ktor.http.formUrlEncode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException

private val REVIEW_PARAMETERS = setOf("source", "language", "opinion", "sort", "spoilers", "all", "ai")

fun Route.gameRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository
    val details = container.details

    /** Renders the game page; htmx requests select #game from it. */
    suspend fun RoutingContext.respondGame(
        item: GameItem,
        closeDialog: Boolean = false,
        toast: String? = null,
        preserveRating: Boolean = false,
    ) {
        val byId = repository.itemsById()
        val fresh = byId[item.appId] ?: item
        if (closeDialog || toast != null) call.response.header("HX-Trigger", hxTrigger(closeDialog, toast))
        val chromeValue = call.chrome()
        val libraryPrefs = container.currentLibraryPrefs()
        val log = repository.shelf.value.gameLogs["owned-${item.appId}"] ?: GameLog.EMPTY
        // Filters and AI summaries of the reviews come back to this page as parameters, for the part that loads them.
        val reviews = call.request.queryParameters.entries().filter { it.key in REVIEW_PARAMETERS }
            .flatMap { (name, values) -> values.map { name to it } }.formUrlEncode()
        val personalModel = buildGamePersonalModel(container, fresh, call.request.queryParameters, chromeValue.locale)
        call.respondHtmlPage {
            gamePage(
                fresh,
                repository.tagNames.value,
                repository.lists.value,
                byId.keys,
                details.loading(fresh),
                chromeValue,
                container.clock(),
                preserveRating = preserveRating,
                libraryPrefs = libraryPrefs,
                log = log,
                revision = repository.shelf.value.revision,
                reviewQuery = reviews,
                personalExtras = personalModel,
            )
        }
    }

    route("/games/{appId}") {
        /** The game, or a 404 page (and null) when it isn't in the library. */
        suspend fun RoutingContext.game(): GameItem? {
            val item = call.parameters["appId"]?.toIntOrNull()?.let { details.item(it) }
            if (item == null) {
                val chromeValue = call.chrome()
                call.respondHtmlPage(HttpStatusCode.NotFound) {
                    errorPage(chromeValue, "Game not found", "That game isn't in your library (any more).")
                }
            }
            return item
        }

        get {
            val item = game() ?: return@get
            respondGame(item, preserveRating = call.request.queryParameters["poll"] == "1")
        }

        post("/status") {
            val item = game() ?: return@post
            val raw = call.receiveParameters()["status"]?.trim()?.lowercase()
            val status = when (raw) {
                "playing" -> PlayStatus.PLAYING
                "finished" -> PlayStatus.FINISHED
                "dropped" -> PlayStatus.DROPPED
                "hidden" -> PlayStatus.HIDDEN
                "", "auto", null -> null
                else -> return@post call.respond(HttpStatusCode.BadRequest)
            }
            repository.setPlayStatus(item.appId, status)
            if (status == PlayStatus.FINISHED) container.setFinishPrompt("owned-${item.appId}", item.name)
            respondGame(item)
        }

        post("/playtime") {
            val item = game() ?: return@post
            if (item.source.isSteam) {
                return@post respondGame(item, toast = "Playtime can only be set for imported games.")
            }
            val params = call.receiveParameters()
            val toast = try {
                if (params["clear"] == "1") {
                    repository.setImportedPlaytime(item.appId, null)
                    "Playtime cleared."
                } else {
                    val minutes = ManualPlaytime.parse(params["hours"], params["minutes"])
                    repository.setImportedPlaytime(item.appId, minutes)
                    "Playtime saved."
                }
            } catch (e: IllegalArgumentException) {
                e.message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.userMessage()
            }
            respondGame(item, toast = toast)
        }

        post("/rating") {
            val item = game() ?: return@post
            val params = call.receiveParameters()
            val rating = if (params["clear"] == "1") {
                null
            } else {
                try {
                    GameRating.parse(params["rating"])
                } catch (_: IllegalArgumentException) {
                    return@post call.respond(HttpStatusCode.BadRequest)
                }
            }
            repository.setRating(item.appId, rating)
            val toast = if (rating == null) "Rating cleared." else "Rated ${GameRating.format(rating)} / 10."
            respondGame(item, toast = toast)
        }

        post("/lists/new") {
            val item = game() ?: return@post
            val name = call.receiveParameters()["name"].orEmpty()
            try {
                val created = repository.createList(name)
                repository.addGameToList(created.id, item.appId)
                respondGame(item, toast = "Added to \"${created.name}\".")
            } catch (e: IllegalArgumentException) {
                respondGame(item, toast = e.message)
            }
        }

        post("/lists/{listId}") {
            val item = game() ?: return@post
            val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() } ?: return@post respondGame(item)
            val existing = repository.lists.value.firstOrNull { it.id == listId }
            if (existing == null) return@post respondGame(item, toast = "That list no longer exists.")
            val toast = try {
                if (item.appId in existing.appIds) {
                    repository.removeGameFromList(listId, item.appId)
                    "Removed from \"${existing.name}\"."
                } else {
                    repository.addGameToList(listId, item.appId)
                    "Added to \"${existing.name}\"."
                }
            } catch (_: NoSuchElementException) {
                "That list no longer exists."
            }
            respondGame(item, toast = toast)
        }

        post("/lists/{listId}/move") {
            val item = game() ?: return@post
            val listId = call.parameters["listId"]?.takeIf { it.isNotBlank() } ?: return@post respondGame(item)
            val delta = when (call.receiveParameters()["dir"]) {
                "up" -> -1
                "down" -> 1
                else -> return@post respondGame(item)
            }
            val toast = try {
                repository.moveGameInList(listId, item.appId, delta)
                null
            } catch (_: NoSuchElementException) {
                "That list no longer exists."
            }
            respondGame(item, toast = toast)
        }

        post("/hltb/confirm") {
            val item = game() ?: return@post
            repository.confirmHltbMatch(item.appId)
            respondGame(item)
        }

        post("/hltb/none") {
            val item = game() ?: return@post
            repository.setNoHltbMatch(item.appId)
            respondGame(item, closeDialog = true)
        }

        post("/hltb/auto") {
            val item = game() ?: return@post
            val failure = try {
                repository.rematchHltb(item.appId)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.userMessage()
            }
            respondGame(item, closeDialog = failure == null, toast = failure)
        }

        post("/hltb/pick") {
            val item = game() ?: return@post
            val match = call.receiveParameters()["id"]?.toIntOrNull()?.let(details::searchResult)
            if (match == null) {
                respondGame(item, toast = "That search result expired. Search again and pick it once more.")
                return@post
            }
            repository.setHltbMatch(item.appId, match)
            respondGame(item, closeDialog = true)
        }

        /** Typed searches use q; the dialog opening uses auto=1, which tries the app's queries until one finds something. */
        get("/hltb/search") {
            val item = game() ?: return@get
            val typed = call.request.queryParameters["q"]?.trim().orEmpty()
            val queries = if (call.request.queryParameters["auto"] == "1") {
                listOf(HltbMatcher.searchQuery(item.name)) + HltbMatcher.fallbackQueries(item.name)
            } else {
                listOf(typed)
            }.filter { it.isNotBlank() }.distinct()

            var results = emptyList<HltbGame>()
            var used: String? = null
            var error: String? = null
            try {
                for (query in queries) {
                    results = details.search(query)
                    used = query
                    if (results.isNotEmpty()) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HltbRateLimitedException) {
                error = e.userMessage()
            } catch (e: Exception) {
                error = "Search failed: ${e.userMessage()}"
            }
            // Say which search found these when the automatic one had to fall back to another name.
            val shown = used?.takeIf { it != queries.firstOrNull() }
            call.respondHtmlFragment(hltbResultsFragment(item.appId, results, error, shown))
        }

        post("/title") {
            val item = game() ?: return@post
            if (item.source.isSteam) {
                return@post respondGame(item, toast = "Alternative titles are only supported for imported games.")
            }
            val params = call.receiveParameters()
            val raw = if (params["reset"] == "1") null else params["title"]
            val toast = try {
                val saved = repository.setCustomTitle(item.appId, raw)
                if (saved == null) "Reset to original title." else "Title updated."
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                e.message
            } catch (e: Exception) {
                e.userMessage()
            }
            respondGame(item, toast = toast)
        }

        post("/steam/none") {
            val item = game() ?: return@post
            if (item.source.isSteam) return@post respondGame(item)
            repository.setNoSteamMatch(item.appId)
            respondGame(item, closeDialog = true)
        }

        post("/steam/auto") {
            val item = game() ?: return@post
            if (item.source.isSteam) return@post respondGame(item)
            val failure = try {
                repository.rematchSteam(item.appId)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.userMessage()
            }
            respondGame(item, closeDialog = failure == null, toast = failure)
        }

        post("/steam/pick") {
            val item = game() ?: return@post
            if (item.source.isSteam) return@post respondGame(item)
            val match = call.receiveParameters()["id"]?.toIntOrNull()?.let(details::steamSearchResult)
            if (match == null) {
                respondGame(item, toast = "That search result expired. Search again and pick it once more.")
                return@post
            }
            repository.setSteamMatch(item.appId, match)
            respondGame(item, closeDialog = true)
        }

        get("/steam/search") {
            val item = game() ?: return@get
            if (item.source.isSteam) {
                call.respond(HttpStatusCode.BadRequest)
                return@get
            }
            val typed = call.request.queryParameters["q"]?.trim().orEmpty()
            val queries = if (call.request.queryParameters["auto"] == "1") {
                SteamMatcher.searchQueries(item.name)
            } else {
                listOf(typed)
            }.filter { it.isNotBlank() }.distinct()

            var results = emptyList<SteamStoreMatch>()
            var used: String? = null
            var error: String? = null
            try {
                for (query in queries) {
                    results = details.searchSteam(query)
                    used = query
                    if (results.isNotEmpty()) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SteamApiException) {
                error = e.userMessage()
            } catch (e: Exception) {
                error = "Search failed: ${e.userMessage()}"
            }
            val shown = used?.takeIf { it != queries.firstOrNull() }
            call.respondHtmlFragment(steamResultsFragment(item.appId, results, error, shown))
        }
    }
}

/** An HX-Trigger header value. Header values must be ASCII, so everything else is escaped as JSON \u sequences. */
fun hxTrigger(closeDialog: Boolean = false, toast: String? = null, undo: String? = null, undoLabel: String = "Undo"): String {
    val parts = buildList {
        if (closeDialog) add("\"dialog-close\":true")
        if (toast != null && undo != null) {
            add("\"undo-toast\":{\"message\":\"${jsonEscape(toast)}\",\"id\":\"${jsonEscape(undo)}\",\"label\":\"${jsonEscape(undoLabel)}\"}")
        } else if (toast != null) add("\"toast\":\"${jsonEscape(toast)}\"")
    }
    return parts.joinToString(",", "{", "}")
}

private fun jsonEscape(text: String): String = buildString {
    text.forEach { c ->
        when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' || c.code > 126 -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
    }
}
