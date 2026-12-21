package dev.steamshelf.server.routes

import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.LibraryToggle
import dev.steamshelf.server.library.LibraryView
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

fun Route.libraryRoutes() {
    // The old games library's "random game" link: pick from the same games in the unified Library.
    get("/random") {
        call.respondRedirect(legacyLibraryUrl(legacyLibraryView(call.request.queryParameters), "/library/random"))
    }
}

/** Where a games library URL from before the unified Library opens now: the same games in /library (or [path]). */
fun legacyLibraryUrl(view: LibraryView, path: String = "/library"): String {
    val query = LibraryParams.encode(view)
    return "$path?category=game" + if (query.isEmpty()) "" else "&$query"
}

/** The games library view a legacy "/?…" URL describes, quick-chip toggles applied. */
fun legacyLibraryView(params: io.ktor.http.Parameters): LibraryView {
    var view = LibraryParams.parse(params)
    LibraryToggle.of(params[LibraryParams.TOGGLE])?.let { view = it.apply(view) }
    params[LibraryParams.TOGGLE_LIST]?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
        view = view.copy(prefs = view.prefs.copy(filter = view.filter.copy(listId = if (view.filter.listId == id) null else id)))
    }
    return view
}
