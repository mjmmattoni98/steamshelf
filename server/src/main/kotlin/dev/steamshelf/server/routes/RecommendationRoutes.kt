package dev.steamshelf.server.routes

import dev.steamshelf.model.GameRating
import dev.steamshelf.model.GameRecommender
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.RecommendationPageModel
import dev.steamshelf.server.views.recommendationsPage
import dev.steamshelf.server.views.respondHtmlPage
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

fun Route.recommendationRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    fun parseOptions(params: Parameters): RecommendationOptions {
        val mode = params["mode"]?.let { raw ->
            RecommendationMode.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        } ?: RecommendationMode.BACKLOG
        val length = params["length"]?.let { raw ->
            LengthFilter.entries.firstOrNull { it != LengthFilter.UNKNOWN && it.name.equals(raw.trim(), ignoreCase = true) }
        }
        val source = params["source"]?.let { raw ->
            LibrarySource.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        }
        val compat = params["compat"].let { it == "1" || it == "on" || it == "true" }
        val includeFamily = params["family"] != "0"
        return RecommendationOptions(
            mode = mode,
            length = length,
            source = source,
            linuxOrDeckFriendly = compat,
            includeFamily = includeFamily,
        )
    }

    suspend fun RoutingContext.respondRecommendations(options: RecommendationOptions, toast: String? = null) {
        val items = repository.currentItems()
        val tagNames = repository.tagNames.value
        val lists = repository.lists.value
        val libraryPrefs = container.settings.libraryPrefs.first()
        val model = withContext(Dispatchers.Default) {
            val result = GameRecommender.recommend(items, tagNames, lists, options)
            val sources = items.asSequence()
                .filterNot { it.hidden }
                .map { it.source }
                .distinct()
                .sortedBy { it.ordinal }
                .toList()
            val hasFamily = items.any { !it.hidden && it.familyShared }
            RecommendationPageModel(
                result = result,
                options = options,
                availableSources = sources,
                hasFamilyGames = hasFamily,
                totalLibraryCount = items.size,
                libraryPrefs = libraryPrefs,
            )
        }
        if (call.request.header("HX-Request") == "true" && call.request.header("HX-History-Restore-Request") != "true") {
            call.response.header("HX-Push-Url", model.canonicalUrl())
        }
        if (toast != null) call.response.header("HX-Trigger", hxTrigger(toast = toast))
        val chromeValue = call.chrome()
        call.respondHtmlPage { recommendationsPage(model, chromeValue) }
    }

    route("/recommendations") {
        get {
            val options = parseOptions(call.request.queryParameters)
            respondRecommendations(options)
        }

        post("/rate") {
            val params = call.receiveParameters()
            val appId = params["appId"]?.toIntOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest)
            val item = repository.item(appId)
                ?: return@post call.respond(HttpStatusCode.NotFound)
            val rating = try {
                GameRating.parse(params["rating"])
            } catch (_: IllegalArgumentException) {
                return@post call.respond(HttpStatusCode.BadRequest)
            } ?: return@post call.respond(HttpStatusCode.BadRequest)

            repository.setRating(appId, rating)
            val options = if (params.contains("mode") || params.contains("length") || params.contains("source") ||
                params.contains("compat") || params.contains("family")
            ) {
                parseOptions(params)
            } else {
                parseOptions(call.request.queryParameters)
            }
            respondRecommendations(
                options,
                toast = "Rated \"${item.name}\" ${GameRating.format(rating)} / 10 — recommendations updated.",
            )
        }
    }
}
