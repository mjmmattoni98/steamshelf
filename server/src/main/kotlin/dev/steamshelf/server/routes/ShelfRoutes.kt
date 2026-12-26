package dev.steamshelf.server.routes

import dev.steamshelf.media.Browse
import dev.steamshelf.media.Filters
import dev.steamshelf.server.AiResults
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Results
import dev.steamshelf.shelf.ShelfStats
import dev.steamshelf.server.views.shelf.explorePage
import dev.steamshelf.server.views.shelf.statsPage
import dev.steamshelf.media.Section
import dev.steamshelf.media.Stage
import dev.steamshelf.model.GameRecommender
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.server.library.key
import dev.steamshelf.server.views.shelf.HomeModel
import dev.steamshelf.server.views.shelf.ForYou
import dev.steamshelf.server.views.shelf.Tonight
import dev.steamshelf.server.views.shelf.homePage
import dev.steamshelf.server.views.shelf.progressLine
import dev.steamshelf.server.views.shelf.reason
import dev.steamshelf.server.views.shelf.relatedFragment
import dev.steamshelf.server.views.shelf.tonightFragment
import dev.steamshelf.shelf.Diary
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.upcoming
import dev.steamshelf.shelf.TonightPlanner
import dev.steamshelf.shelf.TonightTime
import dev.steamshelf.shelf.TonightWhat
import dev.steamshelf.shelf.TonightWhere
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.steamshelf.media.Change
import dev.steamshelf.media.Operation
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.ServerContainer
import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.ShelfPage
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.library.ownedAppId
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.errorPage
import dev.steamshelf.server.views.shelf.shelfTitlePage
import dev.steamshelf.server.views.respondHtmlFragment
import dev.steamshelf.server.views.respondHtmlPage
import dev.steamshelf.server.views.shelf.ShelfPaths
import dev.steamshelf.server.views.shelf.ShelfSwap
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.shelfItemFragment
import dev.steamshelf.server.views.shelf.shelfItemsFragment
import dev.steamshelf.server.views.shelf.shelfLibraryFragment
import dev.steamshelf.server.views.shelf.shelfLibraryPage
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.Year

/** The unified Library (`/library`): games and media together, with the Games filter pack. */
fun Route.shelfRoutes(container: ServerContainer, chrome: suspend ApplicationCall.() -> PageChrome) {
    val service = container.shelf

    suspend fun ApplicationCall.currentView(): ShelfView {
        val params = request.queryParameters
        if (ShelfParams.hasState(params) || params[ShelfParams.TOGGLE] != null) {
            return ShelfParams.parse(ShelfParams.applyToggle(params))
        }
        val saved = container.serverSettings.shelfView()?.let { runCatching { parseQueryString(it) }.getOrNull() }
        return saved?.let(ShelfParams::parse) ?: ShelfView()
    }

    // ---- Home ----

    fun tonightOf(params: Parameters) = Tonight(
        time = TonightTime.entries.firstOrNull { it.key == params["t"]?.lowercase() } ?: TonightTime.TWO_HOURS,
        what = TonightWhat.entries.firstOrNull { it.key == params["what"]?.lowercase() } ?: TonightWhat.ANYTHING,
        where = TonightWhere.entries.firstOrNull { it.key == params["where"]?.lowercase() } ?: TonightWhere.ANYWHERE,
    )

    suspend fun ApplicationCall.homeModel(tonight: Tonight, ask: String, aiId: String?, full: Boolean): HomeModel {
        val index = service.index()
        val now = container.clock()
        val plans = withContext(Dispatchers.Default) { TonightPlanner.plan(index, tonight.time, tonight.what, tonight.where, now) }
        val shelf = container.repository.shelf.value
        if (!full) return HomeModel(index, tonight, plans, emptyList(), emptyList(), ask, emptyList(), Results(), now = now, revision = shelf.revision, conflicts = shelf.conflicts, activeSessions = shelf.activeSessions)
        val locale = chrome().locale
        val t = Tx(locale)
        val view = container.media.page(Browse(section = Section.HOME, query = ask), locale = locale)
        val cached = container.aiResults.read(aiId, AiResults.home(ask))
        val results = if (cached != null) view.results.copy(analysis = cached.analysis) else view.results
        val mediaPicks = view.groups.lastOrNull()?.picks.orEmpty()
            .mapNotNull { pick -> index[pick.work.key]?.let { ForYou(it, pick.reason.ifBlank { t.progressLine(it) }) } }
        val continuing = index.items.filter { it.stage == Stage.ACTIVE && !it.hidden }.sortedByDescending { it.lastActivity }.take(12)
        if (ask.isNotBlank()) return HomeModel(index, tonight, plans, continuing, emptyList(), ask, mediaPicks.take(16), results, now, shelf.revision, conflicts = shelf.conflicts, activeSessions = shelf.activeSessions)
        val games = withContext(Dispatchers.Default) {
            GameRecommender.recommend(
                container.repository.currentItems(), container.repository.tagNames.value, container.repository.lists.value,
                RecommendationOptions(limit = 8),
            ).recommendations.mapNotNull { rec -> index[ShelfItem.ownedKey(rec.item.appId)]?.let { ForYou(it, t.reason(rec)) } }
        }
        val media = mediaPicks.filterNot { it.item.isGame }.take(8)
        val mixed = (0 until maxOf(games.size, media.size)).flatMap { i -> listOfNotNull(media.getOrNull(i), games.getOrNull(i)) }
        return HomeModel(index, tonight, plans, continuing, mixed.distinctBy { it.item.key }.take(16), ask, emptyList(), results,
            now, shelf.revision, shelf.upNext, index.upcoming(now), shelf.conflicts, shelf.activeSessions)
    }

    get(ShelfPaths.HOME) {
        val params = call.request.queryParameters
        // Bookmarks of the old games library at "/" open the same games in the unified Library.
        if (LibraryParams.hasState(params) || params[LibraryParams.TOGGLE] != null || params[LibraryParams.TOGGLE_LIST] != null) {
            return@get call.respondRedirect(legacyLibraryUrl(legacyLibraryView(params)))
        }
        val tonight = tonightOf(params)
        val ask = params["ask"].orEmpty().trim().take(160)
        val htmx = call.request.header("HX-Request") == "true" && call.request.header("HX-History-Restore-Request") != "true"
        if (htmx) {
            val model = call.homeModel(tonight, ask, null, full = false)
            val query = listOfNotNull(
                ("t=" + tonight.time.key).takeIf { tonight.time != TonightTime.TWO_HOURS },
                ("what=" + tonight.what.key).takeIf { tonight.what != TonightWhat.ANYTHING },
                ("where=" + tonight.where.key).takeIf { tonight.where != TonightWhere.ANYWHERE },
            ).joinToString("&")
            call.response.header("HX-Push-Url", ShelfPaths.HOME + if (query.isEmpty()) "" else "?$query")
            return@get call.respondHtmlFragment(tonightFragment(model, call.chrome()))
        }
        val model = call.homeModel(tonight, ask, params["ai"], full = true)
        val layout = call.chrome()
        call.respondHtmlPage { homePage(model, layout) }
    }

    post("/home/ask") {
        val p = call.receiveParameters()
        val ask = p["ask"].orEmpty().trim().take(160)
        val layout = call.chrome()
        val view = try {
            container.media.page(Browse(section = Section.HOME, query = ask), analyze = true, locale = layout.locale)
        } catch (_: IllegalArgumentException) {
            return@post call.respondRedirect(ShelfPaths.HOME)
        }
        val id = container.aiResults.store(AiResults.home(ask), view.results)
        // Post/Redirect/Get, so a refresh doesn't run a slow AI call again.
        call.response.header(HttpHeaders.Location, "${ShelfPaths.HOME}?ask=${ask.encodeURLParameter()}&ai=$id")
        call.respond(HttpStatusCode.SeeOther)
    }

    get(ShelfPaths.LIBRARY) {
        val params = call.request.queryParameters
        val view = call.currentView()
        val htmx = call.request.header("HX-Request") == "true"
        val restoring = call.request.header("HX-History-Restore-Request") == "true"
        val partial = htmx && !restoring
        val toggled = params[ShelfParams.TOGGLE] != null
        val page = ShelfPage.build(service, view)
        val canonical = ShelfParams.encode(page.view)
        // A link from another page, or a background refresh of one, is a visit: the saved view stays as it was.
        val visit = params[ShelfParams.VISIT] == "1" || call.request.header("X-SteamShelf-Refresh") != null
        if (!restoring && !visit) container.serverSettings.saveShelfView(canonical)
        val swap = ShelfSwap(htmx = partial, filtersChanged = toggled)
        val sync = container.repository.sync.value
        val tagNames = container.repository.tagNames.value
        if (partial) {
            if (call.request.header("X-SteamShelf-Refresh") == null) call.response.header("HX-Push-Url", ShelfParams.url(page.view))
            call.response.header(HttpHeaders.Vary, "HX-Request")
            call.respondHtmlFragment(shelfLibraryFragment(page, call.chrome(), sync, swap, tagNames, container.repository.shelf.value.views, service.index()))
        } else {
            val layout = call.chrome()
            val index = service.index()
            call.respondHtmlPage { shelfLibraryPage(page, layout, sync, swap, tagNames, container.repository.shelf.value.views, index) }
        }
    }

    get("/library/more") {
        val params = call.request.queryParameters
        val offset = params["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val (view, items) = ShelfPage.items(service, ShelfParams.parse(params))
        call.respondHtmlFragment(shelfItemsFragment(view, items, offset, call.chrome()))
    }

    get("/library/random") {
        val view = call.currentView()
        val (normalized, items) = ShelfPage.items(service, view)
        val pick = items.randomOrNull()
        call.respondRedirect(if (pick != null) ShelfPaths.title(pick.key) else ShelfParams.url(normalized))
    }

    get("/titles/{key}") {
        val key = call.parameters["key"].orEmpty()
        key.takeIf { it.startsWith("owned-") }?.removePrefix("owned-")?.toIntOrNull()?.let {
            return@get call.respondRedirect("/games/$it")
        }
        val layout = call.chrome()
        val t = Tx(layout.locale)
        val p = call.request.queryParameters
        val filters = Filters(p["source"].orEmpty(), p["language"].orEmpty(), p["opinion"].orEmpty(), p["sort"].orEmpty(), p["spoilers"] == "1")
        val showAll = p["all"] == "1"
        val reviewFilter = filters != Filters() || showAll
        val cachedAi = container.aiResults.read(p["ai"], AiResults.analyze(key))
        val view = try {
            container.media.page(Browse(key = key), deferOpinions = cachedAi != null || !reviewFilter, locale = layout.locale)
                .let { if (cachedAi != null) it.copy(results = cachedAi, loadingOpinions = false) else it }
        } catch (_: NoSuchElementException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (view?.detail == null) {
            return@get call.respondHtmlPage(HttpStatusCode.NotFound) {
                errorPage(
                    layout,
                    t("Título no disponible", "Title unavailable"),
                    t("La búsqueda ha caducado o el título ya no existe. Búscalo de nuevo en Explorar.",
                        "This search result expired or the title no longer exists. Search for it again in Explore."),
                    backHref = ShelfPaths.EXPLORE,
                )
            }
        }
        call.respondHtmlPage {
            shelfTitlePage(
                view, layout, container.clock(), filters = filters, showAllReviews = showAll,
                translation = container.translationViewData(call.request.queryParameters["translation"]),
            )
        }
    }

    get("/titles/{key}/related") {
        val key = call.parameters["key"].orEmpty()
        if (call.request.header("HX-Request") != "true") return@get call.respondRedirect(ShelfPaths.title(key))
        val layout = call.chrome()
        val view = try {
            container.media.related(Browse(key = key), layout.locale)
        } catch (_: NoSuchElementException) {
            return@get call.respond(HttpStatusCode.NotFound)
        }
        call.respondHtmlFragment(relatedFragment(view, service.index(), Tx(layout.locale)))
    }

    fun searchOf(p: Parameters) = Browse(Section.SEARCH, p["q"].orEmpty().trim().take(160),
        p["kind"]?.takeIf { it.isNotBlank() }?.let { raw -> Kind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } },
        topic = p["topic"] == "1")

    get(ShelfPaths.EXPLORE + "/sagas") {
        if (call.request.header("HX-Request") != "true") return@get call.respondRedirect(ShelfPaths.EXPLORE)
        val layout = call.chrome()
        val view = container.media.related(searchOf(call.request.queryParameters), layout.locale)
        call.respondHtmlFragment(relatedFragment(view, service.index(), Tx(layout.locale)))
    }

    get(ShelfPaths.EXPLORE) {
        val layout = call.chrome()
        val view = container.media.page(searchOf(call.request.queryParameters), locale = layout.locale)
        val index = service.index()
        call.respondHtmlPage { explorePage(view, index, layout) }
    }

    get(ShelfPaths.STATS) {
        val layout = call.chrome()
        val view = container.media.page(Browse(Section.STATS), locale = layout.locale)
        val index = service.index()
        val totals = withContext(Dispatchers.Default) { ShelfStats.of(index.items.filterNot { it.hidden }) }
        val diary = withContext(Dispatchers.Default) { Diary.of(index) }
        val year = call.request.queryParameters["year"]?.toIntOrNull()?.let { Year.of(it.coerceIn(1900, 3000)) }?.takeIf { it in diary.years }
        call.respondHtmlPage {
            statsPage(view.library.summary(), totals, view.shelf.history, layout, container.clock(), diary, year,
                allDiary = call.request.queryParameters["all"] == "1", known = index.byKey.keys,
                personalStats = buildStatsPersonalModel(container))
        }
    }

    post("/library/hide") {
        val p = call.receiveParameters()
        val key = p["key"].orEmpty()
        val hidden = p["hidden"] == "true"
        val layout = if (p["layout"] == "list") "list" else "grid"
        val item = service.item(key) ?: return@post call.respond(HttpStatusCode.NotFound)
        val appId = item.ownedAppId()
        // Hiding a game replaces its status; the answer remembers the old one so unhiding gives it back.
        val previous = item.game?.status?.takeIf { hidden && it != PlayStatus.HIDDEN }
        if (appId != null) {
            val restored = p["restore"]?.let { raw -> PlayStatus.entries.firstOrNull { it.name == raw && it != PlayStatus.HIDDEN } }
            container.repository.setPlayStatus(appId, if (hidden) PlayStatus.HIDDEN else restored)
        } else {
            val shelf = container.repository.shelf.value
            val entry = shelf.entries[key] ?: return@post call.respond(HttpStatusCode.NotFound)
            container.repository.changeShelf(Change(Operation.SAVE, key, entry.copy(hidden = hidden), revision = shelf.revision))
        }
        val updated = service.item(key) ?: item
        val layoutChrome = call.chrome()
        val t = Tx(layoutChrome.locale)
        val message = if (hidden) t("“${item.title}” oculto. Actívalo en Todos los filtros › Ocultos.", "“${item.title}” hidden. Show it from All filters › Hidden.")
        else t("“${item.title}” vuelve a la biblioteca.", "“${item.title}” is back in the library.")
        call.response.header("HX-Trigger", hxTrigger(toast = message))
        call.respondHtmlFragment(shelfItemFragment(updated, layout, layoutChrome, previous?.name))
    }
}
