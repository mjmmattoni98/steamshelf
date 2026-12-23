package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.model.UserRatingFilter
import dev.steamshelf.server.library.ShelfLayout
import dev.steamshelf.server.library.ShelfPage
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.library.key
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.emptyState
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.noTextCorrection
import dev.steamshelf.server.views.renderFragment
import dev.steamshelf.server.views.searchLandmark
import dev.steamshelf.media.SavedView
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.TimeBucket
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.dialog
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul

/** How a Library request changes the page: a partial htmx swap, and whether the drawer must be redrawn. */
data class ShelfSwap(val htmx: Boolean = false, val filtersChanged: Boolean = false)

fun HTML.shelfLibraryPage(page: ShelfPage, chrome: PageChrome, sync: SyncStatus, swap: ShelfSwap, tagNames: Map<Int, String>, views: List<SavedView> = emptyList(), index: ShelfIndex = ShelfIndex.EMPTY) {
    shelfPage(Tx(chrome.locale)("Biblioteca", "Library"), chrome, ShelfNav.LIBRARY, "page-shelf-library") { t ->
        div("s-wrap") {
            form(action = ShelfPaths.LIBRARY, method = FormMethod.get) {
                id = "shelf"
                attributes["hx-get"] = ShelfPaths.LIBRARY
                attributes["hx-target"] = "#shelf-results"
                attributes["hx-select"] = "#shelf-results"
                attributes["hx-swap"] = "outerHTML"
                attributes["hx-push-url"] = "true"
                attributes["hx-trigger"] = "change[target.name && target.id !== 'shelf-q' && target.form && target.form.id === 'shelf'], input changed delay:300ms from:#shelf-q, submit"
                attributes["hx-sync"] = "this:replace"
                div("s-title") {
                    h1 { +t("Biblioteca", "Library") }
                    countLine(page, t, swap)
                }
                filterBar(page, t, swap)
                savedViews(page, views, index, t)
                drawer(page, t, swap, tagNames)
                results(page, t, sync, tagNames)
            }
            // The controls sit in the filter bar's form; these are what they submit.
            form(action = "/views", method = FormMethod.post) { id = "save-view" }
            form(action = "/views/delete", method = FormMethod.post) { id = "delete-view" }
        }
    }
}

/** htmx answer for /library: the results plus out-of-band counts (and the drawer when a chip changed it). */
fun shelfLibraryFragment(page: ShelfPage, chrome: PageChrome, sync: SyncStatus, swap: ShelfSwap, tagNames: Map<Int, String>, views: List<SavedView>, index: ShelfIndex): String =
    renderFragment {
        val t = Tx(chrome.locale)
        div {
            results(page, t, sync, tagNames)
            countLine(page, t, swap)
            kindCounts(page, t, swap)
            filterCount(page, t, swap)
            showCount(page, t, swap)
            viewChips(page, views, index, t, oob = true)
            if (swap.filtersChanged) drawerBody(page, t, swap, tagNames)
        }
    }

/** GET /library/more: the next page of a flat list, plus the loader for the page after it. */
fun shelfItemsFragment(view: ShelfView, items: List<ShelfItem>, offset: Int, chrome: PageChrome): String = renderFragment {
    val t = Tx(chrome.locale)
    ul("page") { items(view, items, offset, t) }
}

/** POST /library/hide: the title's list item again, with its new state. */
fun shelfItemFragment(item: ShelfItem, layout: String, chrome: PageChrome, restore: String? = null): String = renderFragment {
    val t = Tx(chrome.locale)
    ul("page") { if (layout == "list") rowItem(item, t, lazy = false, restore = restore) else cardItem(item, t, lazy = false, restore = restore) }
}

private fun kotlinx.html.HTMLTag.oob(swap: ShelfSwap) {
    if (swap.htmx) attributes["hx-swap-oob"] = "true"
}

private fun FlowContent.countLine(page: ShelfPage, t: Tx, swap: ShelfSwap) {
    span("s-sub") {
        id = "shelf-count"
        oob(swap)
        val n = page.items.size
        val count = if (n == page.shownTotal) t.number(n) else t("${t.number(n)} de ${t.number(page.shownTotal)}", "${t.number(n)} of ${t.number(page.shownTotal)}")
        +count
        if (page.stats.withTime > 0) +" · ≈ ${t.duration(page.stats.minutesLeft)}${t(" restantes", " left")}"
    }
}

private fun FlowContent.filterBar(page: ShelfPage, t: Tx, swap: ShelfSwap) {
    val view = page.view
    searchLandmark("s-filterbar") {
        label("s-search") {
            icon("search")
            input(type = InputType.search, name = ShelfParams.QUERY) {
                id = "shelf-q"
                value = view.query
                placeholder = t("Buscar títulos, autores, notas", "Search titles, authors, notes")
                attributes["aria-label"] = t("Buscar en la biblioteca", "Search the library")
                attributes["autocomplete"] = "off"
                attributes["enterkeyhint"] = "search"
                attributes["aria-keyshortcuts"] = "/"
                noTextCorrection()
            }
        }
        div("s-row s-scroll") {
            attributes["role"] = "group"
            attributes["aria-label"] = t("Categoría", "Category")
            Kind.entries.forEach { kind ->
                label("s-chip") {
                    attributes["data-kind"] = kind.name
                    input(type = InputType.checkBox, name = ShelfParams.CATEGORY) {
                        value = kind.key
                        checked = kind in view.filter.kinds
                    }
                    +t.kinds(kind)
                    kindCount(page, kind, swap)
                }
            }
        }
        button(type = ButtonType.button, classes = "s-chip accent") {
            attributes["data-dialog-open"] = "shelf-filters"
            attributes["aria-haspopup"] = "dialog"
            icon("filter")
            +t("Todos los filtros", "All filters")
            filterCount(page, t, swap)
        }
        input(type = InputType.hidden, name = ShelfParams.PREVIOUS_SORT) { value = view.sort?.field?.key.orEmpty() }
        label {
            span("sr-only") { +t("Ordenar por", "Sort by") }
            select("s-select") {
                name = ShelfParams.SORT
                option {
                    value = ""
                    selected = view.sort == null
                    +t("Por estado", "By status")
                }
                ShelfSortField.entries.forEach { field ->
                    option {
                        value = field.key
                        selected = view.sort?.field == field
                        +t.sort(field)
                    }
                }
            }
        }
        view.sort?.let { sort ->
            if (sort.descending != sort.field.defaultDescending) input(type = InputType.hidden, name = ShelfParams.DESCENDING) { value = if (sort.descending) "1" else "0" }
            button(type = ButtonType.submit, classes = "icon-btn") {
                name = ShelfParams.TOGGLE
                value = "direction"
                val label = if (sort.descending) t("Descendente", "Descending") else t("Ascendente", "Ascending")
                attributes["title"] = label
                attributes["aria-label"] = t("Dirección: ", "Direction: ") + label
                icon(if (sort.descending) "arrow-down" else "arrow-up")
            }
        }
        div("segmented") {
            attributes["role"] = "radiogroup"
            attributes["aria-label"] = t("Vista", "Layout")
            listOf(ShelfLayout.GRID to "grid", ShelfLayout.LIST to "list").forEach { (layout, iconName) ->
                label {
                    attributes["title"] = if (layout == ShelfLayout.GRID) t("Cuadrícula", "Grid") else t("Lista", "List")
                    input(type = InputType.radio, name = ShelfParams.VIEW) {
                        value = iconName
                        checked = view.layout == layout
                    }
                    icon(iconName)
                    span("sr-only") { +(if (layout == ShelfLayout.GRID) t("Cuadrícula", "Grid") else t("Lista", "List")) }
                }
            }
        }
    }
}

private fun FlowContent.kindCount(page: ShelfPage, kind: Kind, swap: ShelfSwap) {
    span("s-sub") {
        id = "shelf-kind-${kind.key}"
        oob(swap)
        +(page.kindCounts[kind] ?: 0).toString()
    }
}

private fun FlowContent.kindCounts(page: ShelfPage, t: Tx, swap: ShelfSwap) {
    Kind.entries.forEach { kindCount(page, it, swap) }
}

private fun FlowContent.filterCount(page: ShelfPage, t: Tx, swap: ShelfSwap) {
    // As many as there are chips for, so the number can be checked at a glance.
    val n = activeFilters(page, t).size
    span(if (n > 0) "s-count" else "s-count sr-only") {
        id = "shelf-filter-count"
        oob(swap)
        +(if (n > 0) n.toString() else t("ninguno", "none"))
    }
}

private fun FlowContent.showCount(page: ShelfPage, t: Tx, swap: ShelfSwap) {
    span {
        id = "shelf-show-count"
        oob(swap)
        +t("Ver ${t.number(page.items.size)} títulos", "Show ${t.number(page.items.size)} titles")
    }
}

// ---- The All filters drawer ----

private fun FlowContent.drawer(page: ShelfPage, t: Tx, swap: ShelfSwap, tagNames: Map<Int, String>) {
    dialog("s-drawer") {
        id = "shelf-filters"
        attributes["closedby"] = "any"
        attributes["aria-labelledby"] = "shelf-filters-title"
        div("s-drawer-head") {
            h2 {
                id = "shelf-filters-title"
                +t("Todos los filtros", "All filters")
            }
            button(type = ButtonType.submit, classes = "s-btn s-reset") {
                name = ShelfParams.TOGGLE
                value = "clear"
                +t("Restablecer", "Reset")
            }
            button(type = ButtonType.button, classes = "icon-btn") {
                attributes["data-dialog-close"] = ""
                attributes["aria-label"] = t("Cerrar filtros", "Close filters")
                icon("x")
            }
        }
        drawerBody(page, t, swap, tagNames)
        div("s-drawer-foot") {
            button(type = ButtonType.submit, classes = "s-btn primary large") {
                attributes["data-dialog-close"] = ""
                showCount(page, t, swap)
            }
        }
    }
}

private fun FlowContent.drawerBody(page: ShelfPage, t: Tx, swap: ShelfSwap, tagNames: Map<Int, String>) {
    val f = page.view.filter
    val g = f.games
    val packCount = activeFilters(page, t).count { it.pack }
    div("s-drawer-body") {
        id = "shelf-filters-body"
        oob(swap)
        group(t("Estado", "Status")) {
            // Opening the drawer focuses its first filter.
            Stage.entries.forEachIndexed { i, stage -> checkChip(ShelfParams.STATUS, stage.key, t.stage(stage), stage in f.stages, autofocus = i == 0) }
            checkChip(ShelfParams.HIDDEN, "1", t("Ocultos", "Hidden"), f.showHidden)
        }
        group(t("Tiempo para terminarlo", "Time to finish")) {
            TimeBucket.entries.forEach { checkChip(ShelfParams.TIME, it.key, t.time(it), it in f.time) }
        }
        group(t("Tu nota", "Your rating")) {
            radioChip(ShelfParams.RATING, "", t("Cualquiera", "Any"), f.userRating == null)
            UserRatingFilter.entries.forEach { radioChip(ShelfParams.RATING, it.key, t.rating(it), f.userRating == it) }
        }
        group(t("Opiniones", "Reviews")) {
            radioChip(ShelfParams.COMMUNITY, "", t("Comunidad: cualquiera", "Community: any"), f.minCommunity == 0)
            ShelfParams.SCORE_THRESHOLDS.forEach {
                radioChip(ShelfParams.COMMUNITY, it.toString(), t("Comunidad $it %+", "Community $it %+"), f.minCommunity == it)
            }
            checkChip(ShelfParams.CRITICS, "1", t("Crítica 75 %+", "Critics 75 %+"), f.wellReviewed)
        }
        if (page.lists.isNotEmpty()) {
            group(t("Listas", "Lists")) {
                radioChip(ShelfParams.LIST, "", t("Toda la biblioteca", "Whole library"), f.listId == null)
                page.lists.forEach { radioChip(ShelfParams.LIST, it.id, "${it.name} · ${it.keys.size}", f.listId == it.id) }
            }
        }
        div(if (f.gamesPaused) "s-pack paused" else "s-pack") {
            div("s-pack-head") {
                strong { +t("Juegos", "Games") }
                span("s-sub") {
                    +when {
                        f.gamesPaused -> t("en pausa: no hay juegos en la categoría elegida", "paused: games aren't in the chosen category")
                        packCount > 0 -> t("solo acota los juegos · $packCount activos", "only narrows games · $packCount on")
                        else -> t("solo acota los juegos", "only narrows games")
                    }
                }
            }
            group(t("¿Funcionará?", "Will it run")) {
                ProtonFilter.entries.forEach { checkChip(ShelfParams.PROTON, it.key, t.proton(it), it in g.proton) }
                DeckFilter.entries.forEach { checkChip(ShelfParams.DECK, it.key, "Deck · " + t.deck(it), it in g.deck) }
            }
            group(t("Partida", "Play")) {
                PlayStateFilter.entries.forEach { checkChip(ShelfParams.PLAY, it.key, t.play(it), it in g.playStates) }
                PlayerModeFilter.entries.forEach { checkChip(ShelfParams.PLAYERS, it.key, t.players(it), it in g.playerModes) }
                checkChip(ShelfParams.CONTROLLER, "1", t("Mando completo", "Full controller"), g.fullControllerSupport)
            }
            group(t("Tienda, reseñas y datos", "Store, reviews and data")) {
                LibrarySource.entries.forEach { checkChip(ShelfParams.SOURCE, it.key, t.source(it), it in g.sources) }
                radioChip(ShelfParams.REVIEW, "", t("Steam: cualquiera", "Steam: any"), g.minReviewPercent == 0)
                ShelfParams.SCORE_THRESHOLDS.forEach {
                    radioChip(ShelfParams.REVIEW, it.toString(), "Steam $it %+", g.minReviewPercent == it)
                }
                checkChip(ShelfParams.HLTB_REVIEW, "1", t("Revisar HowLongToBeat · ${page.reviewCount}", "HLTB needs review · ${page.reviewCount}"), g.hltbNeedsReview)
                g.tags.forEach { checkChip(ShelfParams.TAG, it.toString(), tagNames[it] ?: "Tag $it", true) }
            }
        }
        if (page.genres.isNotEmpty()) {
            group(t("Géneros y etiquetas", "Genres and tags")) {
                div("s-row s-tags") {
                    if (page.genres.size > 12) attributes["data-collapsed"] = ""
                    id = "shelf-genres"
                    val selected = page.genres.filter { it.key in f.genres }
                    (selected + page.genres.filterNot { it.key in f.genres }).forEach {
                        checkChip(ShelfParams.GENRE, it.key, "${it.label} · ${it.count}", it.key in f.genres)
                    }
                }
                if (page.genres.size > 12) {
                    button(type = ButtonType.button, classes = "link-btn") {
                        attributes["onclick"] = "var l=document.getElementById('shelf-genres');var c=l.toggleAttribute('data-collapsed');this.setAttribute('aria-expanded',String(!c));"
                        attributes["aria-expanded"] = "false"
                        attributes["aria-controls"] = "shelf-genres"
                        +t("Ver los ${page.genres.size}", "Show all ${page.genres.size}")
                    }
                }
            }
        }
    }
}

private fun FlowContent.group(title: String, content: FlowContent.() -> Unit) {
    fieldSet("s-group") {
        legend { +title }
        div("s-row") { content() }
    }
}

private fun FlowContent.checkChip(name: String, value: String, label: String, checked: Boolean, autofocus: Boolean = false) {
    label("s-chip") {
        input(type = InputType.checkBox, name = name) {
            this.value = value
            this.checked = checked
            if (autofocus) attributes["autofocus"] = ""
        }
        +label
    }
}

private fun FlowContent.radioChip(name: String, value: String, label: String, checked: Boolean) {
    label("s-chip") {
        input(type = InputType.radio, name = name) {
            this.value = value
            this.checked = checked
        }
        +label
    }
}

// ---- Results ----

private fun FlowContent.results(page: ShelfPage, t: Tx, sync: SyncStatus, tagNames: Map<Int, String>) {
    section {
        id = "shelf-results"
        attributes["aria-label"] = t("Resultados", "Results")
        // Belongs to the "Save this view" form, and stays true as filters replace this part of the page.
        input(type = InputType.hidden, name = "state") {
            attributes["form"] = "save-view"
            value = ShelfParams.encode(page.view)
        }
        filterChips(page, t, tagNames)
        when {
            page.shownTotal == 0 && sync.running -> emptyState(
                t("Cargando tu biblioteca…", "Loading your library…"),
                t("Tarda unos segundos. Las notas y tiempos llegan después.", "This takes a few seconds. Ratings and times follow in the background."),
            )
            page.shownTotal == 0 -> emptyState(
                t("Aún no hay nada", "Nothing here yet"),
                t("Sincroniza tus juegos o añade una película, serie o libro desde Explorar.", "Sync your games or add a movie, series or book from Explore."),
            ) {
                a(href = ShelfPaths.EXPLORE, classes = "s-btn primary") { +t("Ir a Explorar", "Go to Explore") }
            }
            page.items.isEmpty() -> emptyState(
                t("Nada coincide", "No titles match"),
                t("Quita un filtro o cambia la búsqueda.", "Try removing a filter or changing the search."),
            ) {
                button(type = ButtonType.submit, classes = "s-btn") {
                    name = ShelfParams.TOGGLE
                    value = "clear"
                    +t("Quitar filtros", "Clear filters")
                }
            }
            else -> {
                div("s-summary") {
                    p("s-sub") { +splitLine(page, t) }
                    a(href = "/library/random?" + ShelfParams.encode(page.view), classes = "s-btn") {
                        attributes["title"] = t("Elige uno al azar entre estos", "Pick one of these at random")
                        icon("dice")
                        +t("Al azar", "Random pick")
                    }
                }
                if (page.grouped) {
                    page.sections.forEach { section(page, it, t) }
                } else {
                    val view = page.view
                    ul(if (view.layout == ShelfLayout.LIST) "s-rows" else "s-grid") { items(view, page.items, 0, t) }
                }
            }
        }
    }
}

private fun splitLine(page: ShelfPage, t: Tx): String {
    val parts = page.stats.byKind.entries.filter { it.value.minutesLeft > 0 }.sortedByDescending { it.value.minutesLeft }
    if (parts.size < 2) return t("Tiempo estimado con lo que falta de cada título.", "Time left adds up what remains of each title.")
    return t("Tiempo restante: ", "Time left: ") + parts.joinToString(" · ") { (kind, totals) -> "${t.kinds(kind)} ${t.duration(totals.minutesLeft)}" }
}

private fun FlowContent.section(page: ShelfPage, section: dev.steamshelf.server.library.ShelfSection, t: Tx) {
    section("s-section") {
        div("s-section-head") {
            h2 { +"${t.stage(section.stage)} · ${t.number(section.total)}" }
            if (section.total > section.items.size) {
                a(href = ShelfParams.url(page.view) { it.copy(stages = setOf(section.stage)) }, classes = "s-more") {
                    +t("Ver los ${t.number(section.total)}", "Show all ${t.number(section.total)}")
                }
            }
        }
        val list = page.view.layout == ShelfLayout.LIST
        ul(if (list) "s-rows" else "s-grid") {
            section.items.forEachIndexed { i, item ->
                if (list) rowItem(item, t, lazy = i >= 6, query = page.view.query)
                else cardItem(item, t, lazy = i >= 8, fetchPriority = if (i == 0 && section.stage == Stage.ACTIVE) "high" else null, query = page.view.query)
            }
        }
    }
}

private fun UL.items(view: ShelfView, items: List<ShelfItem>, offset: Int, t: Tx) {
    val start = offset.coerceIn(0, items.size)
    val end = (start + ShelfPage.PAGE_SIZE).coerceAtMost(items.size)
    val list = view.layout == ShelfLayout.LIST
    for (i in start until end) {
        val lazy = offset > 0 || i >= 8
        if (list) rowItem(items[i], t, lazy, query = view.query) else cardItem(items[i], t, lazy, if (i == 0 && offset == 0) "high" else null, query = view.query)
    }
    if (end < items.size) {
        li("s-more-row") {
            attributes["hx-get"] = "/library/more?" + ShelfParams.encode(view).let { if (it.isEmpty()) "" else "$it&" } + "offset=$end"
            attributes["hx-trigger"] = "revealed"
            attributes["hx-select"] = ".page > li"
            attributes["hx-swap"] = "outerHTML"
            span("spinner") { attributes["aria-hidden"] = "true" }
            span("sr-only") { +t("Cargando más títulos", "Loading more titles") }
        }
    }
}

/** One filter that is on: what turns it off (`name=value[,value…]`), its label, and whether it's from the Games pack. */
private data class ActiveFilter(val flip: String, val label: String, val pack: Boolean = false)

private fun activeFilters(page: ShelfPage, t: Tx, tagNames: Map<Int, String> = emptyMap()): List<ActiveFilter> {
    val f = page.view.filter
    val g = f.games
    return buildList {
        f.stages.forEach { add(ActiveFilter("${ShelfParams.STATUS}=${it.key}", t.stage(it))) }
        f.time.forEach { add(ActiveFilter("${ShelfParams.TIME}=${it.key}", t.time(it))) }
        f.userRating?.let { add(ActiveFilter("${ShelfParams.RATING}=${it.key}", t("Tu nota ", "Your rating ") + t.rating(it))) }
        if (f.minCommunity > 0) add(ActiveFilter("${ShelfParams.COMMUNITY}=${f.minCommunity}", t("Comunidad ", "Community ") + "${f.minCommunity} %+"))
        if (f.wellReviewed) add(ActiveFilter("${ShelfParams.CRITICS}=1", t("Crítica 75 %+", "Critics 75 %+")))
        f.listId?.let { id -> page.lists.firstOrNull { it.id == id }?.let { add(ActiveFilter("${ShelfParams.LIST}=$id", t("Lista: ", "List: ") + it.name)) } }
        f.genres.forEach { key -> add(ActiveFilter("${ShelfParams.GENRE}=$key", page.genres.firstOrNull { it.key == key }?.label ?: key)) }
        if (f.showHidden) add(ActiveFilter("${ShelfParams.HIDDEN}=1", t("Incluye ocultos", "Including hidden")))
        if (g.proton.containsAll(ShelfParams.LINUX_READY)) {
            add(ActiveFilter(LINUX_READY_FLIP, t("Listo para Linux", "Linux-ready"), pack = true))
            (g.proton - ShelfParams.LINUX_READY.toSet()).forEach { add(ActiveFilter("${ShelfParams.PROTON}=${it.key}", t.proton(it), pack = true)) }
        } else {
            g.proton.forEach { add(ActiveFilter("${ShelfParams.PROTON}=${it.key}", "ProtonDB " + t.proton(it), pack = true)) }
        }
        g.deck.forEach { add(ActiveFilter("${ShelfParams.DECK}=${it.key}", "Deck " + t.deck(it), pack = true)) }
        g.playStates.forEach { add(ActiveFilter("${ShelfParams.PLAY}=${it.key}", t.play(it), pack = true)) }
        g.playerModes.forEach { add(ActiveFilter("${ShelfParams.PLAYERS}=${it.key}", t.players(it), pack = true)) }
        if (g.fullControllerSupport) add(ActiveFilter("${ShelfParams.CONTROLLER}=1", t("Mando completo", "Full controller"), pack = true))
        if (g.minReviewPercent > 0) add(ActiveFilter("${ShelfParams.REVIEW}=${g.minReviewPercent}", "Steam ${g.minReviewPercent} %+", pack = true))
        if (g.hltbNeedsReview) add(ActiveFilter(HLTB_FLIP, t("Revisar HowLongToBeat", "Check HLTB matches"), pack = true))
        g.sources.forEach { add(ActiveFilter("${ShelfParams.SOURCE}=${it.key}", t.source(it), pack = true)) }
        g.tags.forEach { add(ActiveFilter("${ShelfParams.TAG}=$it", tagNames[it] ?: "Tag $it", pack = true)) }
    }
}

private val LINUX_READY_FLIP = "${ShelfParams.PROTON}=" + ShelfParams.LINUX_READY.joinToString(",") { it.key }
private const val HLTB_FLIP = "${ShelfParams.HLTB_REVIEW}=1"

/** A filter that is always at hand: the same chip turns it on and off. */
private data class QuickFilter(val flip: String, val label: String, val on: Boolean, val pack: Boolean = false, val warning: Boolean = false) {
    /** The single `name=value` filters this chip stands for. */
    val covers: List<String> get() = flip.substringBefore('=').let { name -> flip.substringAfter('=').split(',').map { "$name=$it" } } + flip
}

private fun quickFilters(page: ShelfPage, t: Tx): List<QuickFilter> {
    val f = page.view.filter
    val g = f.games
    val underFifteen = listOf(TimeBucket.SHORT, TimeBucket.MEDIUM)
    return buildList {
        add(QuickFilter("${ShelfParams.STATUS}=${Stage.ACTIVE.key}", t("En curso", "In progress"), Stage.ACTIVE in f.stages))
        add(QuickFilter("${ShelfParams.STATUS}=${Stage.PENDING.key}", t("Pendientes", "Pending"), Stage.PENDING in f.stages))
        add(QuickFilter("${ShelfParams.TIME}=${TimeBucket.UNDER_2H.key}", t("Menos de 2 h", "Under 2 h"), TimeBucket.UNDER_2H in f.time))
        add(QuickFilter("${ShelfParams.TIME}=" + underFifteen.joinToString(",") { it.key }, t("Menos de 15 h", "Under 15 h"), f.time.containsAll(underFifteen)))
        add(QuickFilter(LINUX_READY_FLIP, t("Listo para Linux", "Linux-ready"), g.proton.containsAll(ShelfParams.LINUX_READY), pack = true))
        add(QuickFilter("${ShelfParams.DECK}=${DeckFilter.VERIFIED.key}", "Deck Verified", DeckFilter.VERIFIED in g.deck, pack = true))
        if (page.reviewCount > 0 || g.hltbNeedsReview) {
            val label = t("Revisar HowLongToBeat", "Check HLTB matches")
            add(QuickFilter(HLTB_FLIP, if (page.reviewCount > 0) "$label · ${page.reviewCount}" else label, g.hltbNeedsReview, pack = true, warning = true))
        }
    }
}

/**
 * One row of chips: the filters that are on and have no quick chip, then the quick ones, which show their own
 * state. Each filter that is on appears exactly once.
 */
private fun FlowContent.filterChips(page: ShelfPage, t: Tx, tagNames: Map<Int, String>) {
    val active = activeFilters(page, t, tagNames)
    val quick = quickFilters(page, t)
    val covered = quick.filter { it.on }.flatMapTo(HashSet()) { it.covers }
    val paused = page.view.filter.gamesPaused
    div("s-row s-scroll s-filters") {
        attributes["role"] = "group"
        attributes["aria-label"] = t("Filtros", "Filters")
        active.filterNot { it.flip in covered }.forEach { filter ->
            val off = filter.pack && paused
            button(type = ButtonType.submit, classes = if (off) "s-chip paused" else if (filter.pack) "s-chip pack on" else "s-chip on") {
                name = ShelfParams.TOGGLE
                value = "flip:${filter.flip}"
                attributes["aria-label"] = t("Quitar filtro: ", "Remove filter: ") + filter.label + if (off) t(" (en pausa)", " (paused)") else ""
                chipLabel(filter.label, filter.pack, off, t)
                icon("x")
            }
        }
        quick.forEach { filter ->
            val off = filter.on && filter.pack && paused
            val classes = when {
                off -> "s-chip paused"
                filter.warning -> "s-chip warning"
                filter.pack -> "s-chip pack"
                else -> "s-chip"
            }
            button(type = ButtonType.submit, classes = classes) {
                name = ShelfParams.TOGGLE
                value = "flip:${filter.flip}"
                attributes["aria-pressed"] = filter.on.toString()
                if (filter.warning) icon("warning")
                chipLabel(filter.label, filter.pack && !filter.warning, off, t)
                if (filter.on) icon("x")
            }
        }
        if (active.isNotEmpty()) button(type = ButtonType.submit, classes = "link-btn") {
            name = ShelfParams.TOGGLE
            value = "clear"
            +t("Quitar todos", "Clear all")
        }
    }
}

private fun FlowContent.chipLabel(label: String, pack: Boolean, paused: Boolean, t: Tx) {
    if (pack) span("s-tag") { +t("Juegos", "Games") }
    +label
    if (paused) span("s-sub") { +t(" en pausa", " paused") }
}
