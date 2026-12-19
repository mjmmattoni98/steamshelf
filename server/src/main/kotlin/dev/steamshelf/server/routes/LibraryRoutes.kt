package dev.steamshelf.server.routes

import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.library.LibraryPage
import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.LibraryToggle
import dev.steamshelf.server.library.LibraryView
import dev.steamshelf.server.views.LibrarySwap
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.libraryHtmxFragment
import dev.steamshelf.server.views.libraryItemsFragment
import dev.steamshelf.server.views.libraryPage
import dev.steamshelf.server.views.libraryStatsLine
import dev.steamshelf.server.views.respondHtmlFragment
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.views.sheetCountLabel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

@Serializable
private data class LibraryStatusResponse(
    val appId: Int,
    val status: String?,
    val previousStatus: String?,
    val statsLine: String,
    val sheetCount: String,
    val itemCount: Int,
    val reviewCount: Int,
    val stillVisible: Boolean,
    val showHidden: Boolean,
)

fun Route.libraryRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val repository = container.repository

    get("/") {
        val params = call.request.queryParameters
        val saved = container.settings.libraryPrefs.first()
        var view = if (LibraryParams.hasState(params)) LibraryParams.parse(params) else LibraryView(saved)
        val toggle = LibraryToggle.of(params[LibraryParams.TOGGLE])
        if (toggle != null) view = toggle.apply(view)
        val toggledList = params[LibraryParams.TOGGLE_LIST]?.trim()?.takeIf { it.isNotEmpty() }
        if (toggledList != null) {
            val next = if (view.filter.listId == toggledList) null else toggledList
            view = view.copy(prefs = view.prefs.copy(filter = view.filter.copy(listId = next)))
        }
        val htmx = call.request.header("HX-Request") == "true"
        // htmx re-requests the page when you go Back; that's not choosing a view.
        val restoring = call.request.header("HX-History-Restore-Request") == "true"
        val partial = htmx && !restoring
        val filtersChanged = (toggle != null && toggle != LibraryToggle.DIRECTION) || toggledList != null
        val page = LibraryPage.build(repository, view, includeTags = !partial || filtersChanged)
        // Like the app, the last view is remembered: a bare "/" opens it again.
        if (page.view.prefs != saved && !restoring) container.settings.saveLibraryPrefs(page.view.prefs)

        // The form's URL carries "toggle" and hidden fields; show the canonical one instead. A background
        // refresh (app.js) and a Back restore mustn't add a history entry at all.
        if (partial && call.request.header("X-SteamShelf-Refresh") == null) {
            call.response.header("HX-Push-Url", LibraryParams.url(page.view))
        }
        if (htmx && toggle == LibraryToggle.CLEAR) call.response.header("HX-Trigger", """{"clear-search":true}""")
        val swap = LibrarySwap(htmx = partial, filtersChanged = filtersChanged)
        if (partial) {
            call.response.header(HttpHeaders.Vary, "HX-Request")
            call.respondHtmlFragment(libraryHtmxFragment(page, repository.sync.value, swap, container.clock()))
        } else {
            val chromeValue = call.chrome()
            call.respondHtmlPage { libraryPage(page, chromeValue, repository.sync.value, swap, container.clock()) }
        }
    }

    get("/library/items") {
        val params = call.request.queryParameters
        val offset = params["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val (view, items) = LibraryPage.itemsPage(repository, LibraryParams.parse(params))
        call.respondHtmlFragment(libraryItemsFragment(view, items, offset, container.clock()))
    }

    get("/random") {
        val params = call.request.queryParameters
        val view = if (LibraryParams.hasState(params)) LibraryParams.parse(params) else LibraryView(container.settings.libraryPrefs.first())
        val pick = LibraryPage.randomPick(repository, view)
        call.respondRedirect(if (pick != null) "/games/${pick.appId}" else LibraryParams.url(view))
    }

    post("/library/games/{appId}/status") {
        val appId = call.parameters["appId"]?.toIntOrNull()
            ?: return@post call.respond(HttpStatusCode.BadRequest)
        val existing = repository.item(appId)
            ?: return@post call.respond(HttpStatusCode.NotFound)
        val rawStatus = call.receiveParameters()["status"]?.trim()?.lowercase()
        val targetStatus = when (rawStatus) {
            "hidden" -> PlayStatus.HIDDEN
            "playing" -> PlayStatus.PLAYING
            "finished" -> PlayStatus.FINISHED
            "dropped" -> PlayStatus.DROPPED
            "", "auto", null -> null
            else -> return@post call.respond(HttpStatusCode.BadRequest)
        }
        val previousStatus = existing.status?.name?.lowercase()
        repository.setPlayStatus(appId, targetStatus)

        val query = call.request.queryParameters
        val view = if (LibraryParams.hasState(query)) LibraryParams.parse(query)
        else LibraryView(container.settings.libraryPrefs.first())
        if (call.request.header(HttpHeaders.Accept)?.contains("application/json") == true) {
            val summary = LibraryPage.summary(repository, view, appId)
            val payload = LibraryStatusResponse(
                appId = appId,
                status = targetStatus?.name?.lowercase(),
                previousStatus = previousStatus,
                statsLine = libraryStatsLine(summary.itemCount, summary.shownTotal, summary.stats),
                sheetCount = sheetCountLabel(summary.itemCount),
                itemCount = summary.itemCount,
                reviewCount = summary.reviewCount,
                stillVisible = summary.targetVisible,
                showHidden = summary.view.filter.showHidden,
            )
            call.respondText(
                container.json.encodeToString(LibraryStatusResponse.serializer(), payload),
                ContentType.Application.Json,
            )
        } else {
            call.respondRedirect(LibraryParams.url(view))
        }
    }
}
