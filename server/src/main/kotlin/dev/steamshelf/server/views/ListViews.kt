package dev.steamshelf.server.views

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibraryStats
import dev.steamshelf.server.Format
import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.LibraryView
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.HTMLTag
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.ul

data class ListCardModel(
    val list: GameList,
    val items: List<GameItem>,
    val renameError: String? = null,
)

private fun HTMLTag.listsTarget() {
    attributes["hx-target"] = "#lists"
    attributes["hx-select"] = "#lists"
    attributes["hx-swap"] = "outerHTML"
}

fun HTML.listsPage(lists: List<ListCardModel>, chrome: PageChrome, createError: String? = null) {
    page("Lists", chrome, "page-settings", activeNav = NavSection.LISTS) {
        div("settings") {
            id = "lists"
            a(href = "/", classes = "back-link") {
                attributes["data-back"] = ""
                icon("arrow-left")
                span { +"Library" }
            }
            h1 { +"Custom lists" }
            p("hint") {
                +"Create prioritized lists of the games you want to play next. Drag games to reorder them anytime or filter your library by any list."
            }

            section("card") {
                h2 { +"New list" }
                form(action = "/lists", method = FormMethod.post, classes = "inline-form") {
                    attributes["hx-post"] = "/lists"
                    listsTarget()
                    div("list-create-row") {
                        label("field") {
                            span("sr-only") { +"List name" }
                            input(type = InputType.text, name = "name") {
                                placeholder = "e.g. Play next, Weekend games, Steam Deck"
                                maxLength = GameList.MAX_NAME_LENGTH.toString()
                                required = true
                                attributes["autocomplete"] = "off"
                            }
                        }
                        button(type = ButtonType.submit, classes = "btn primary") {
                            icon("plus")
                            span { +"Create list" }
                        }
                    }
                    if (createError != null) p("error-text") { +createError }
                }
            }

            if (lists.isEmpty()) {
                emptyState(
                    "No custom lists yet",
                    "Create a list above (for example \"Play next\") and add the games you want to tackle first.",
                )
            } else {
                lists.forEach { model -> listCard(model) }
            }
        }
    }
}

private fun FlowContent.listCard(model: ListCardModel) {
    val list = model.list
    val stats = LibraryStats.of(model.items)
    section("card list-card") {
        id = "list-${list.id}"
        div("list-card-head") {
            div("list-card-meta") {
                h2 { +list.name }
                div("list-stats") {
                    span("list-stat") {
                        icon("gamepad")
                        span { +"${Format.number(model.items.size)} ${Format.plural(model.items.size, "game", "games")}" }
                    }
                    if (stats.withHltb > 0) {
                        span("list-stat") {
                            icon("clock")
                            span { +"≈ ${Format.hours(stats.remainingHours)} left" }
                        }
                    }
                    if (stats.playedHours > 0) {
                        span("list-stat") {
                            span { +"${Format.hours(stats.playedHours)} played" }
                        }
                    }
                }
            }
            if (model.items.isNotEmpty()) {
                div("actions") {
                    a(
                        href = LibraryParams.url(LibraryView(LibraryPrefs(filter = LibraryFilter(listId = list.id)))),
                        classes = "btn",
                    ) { +"Open in library" }
                }
            }
        }

        if (model.items.isEmpty()) {
            p("hint") { +"No games in this list yet. Add one below or from any game's page." }
        } else {
            ol("custom-list-games") {
                attributes["data-list-id"] = list.id
                attributes["data-reorder-url"] = "/lists/${list.id}/reorder"
                val canReorder = model.items.size > 1
                model.items.forEachIndexed { index, item ->
                    li("custom-list-item") {
                        attributes["data-app-id"] = item.appId.toString()
                        if (canReorder) {
                            span("drag-handle") {
                                attributes["title"] = "Drag to reorder"
                                attributes["aria-hidden"] = "true"
                                icon("grip")
                            }
                        }
                        a(href = "/games/${item.appId}", classes = "list-game-link") {
                            div("list-thumb") {
                                steamImage(item.headerUrls, "list-art")
                                span(if (index == 0) "list-rank top" else "list-rank") { +"${index + 1}" }
                            }
                            div("list-game-info") {
                                strong("list-game-name") { +item.name }
                                div("pills") {
                                    sourcePills(item)
                                    statusPill(item.status)
                                    ratingPill(item.rating)
                                    hltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
                                }
                                item.progress?.takeIf { item.game.playtimeForever > 0 || item.status != null }?.let {
                                    progressBar(it, label = "Share of a typical main-story run played")
                                }
                            }
                        }
                        div("list-item-actions") {
                            form(action = "/lists/${list.id}/games/${item.appId}/move", method = FormMethod.post) {
                                attributes["hx-post"] = "/lists/${list.id}/games/${item.appId}/move"
                                listsTarget()
                                input(type = InputType.hidden, name = "dir") { value = "up" }
                                button(type = ButtonType.submit, classes = "icon-btn small") {
                                    attributes["data-move-dir"] = "up"
                                    if (index == 0) attributes["disabled"] = "disabled"
                                    attributes["title"] = "Move up"
                                    attributes["aria-label"] = "Move ${item.name} up"
                                    icon("arrow-up")
                                }
                            }
                            form(action = "/lists/${list.id}/games/${item.appId}/move", method = FormMethod.post) {
                                attributes["hx-post"] = "/lists/${list.id}/games/${item.appId}/move"
                                listsTarget()
                                input(type = InputType.hidden, name = "dir") { value = "down" }
                                button(type = ButtonType.submit, classes = "icon-btn small") {
                                    attributes["data-move-dir"] = "down"
                                    if (index == model.items.lastIndex) attributes["disabled"] = "disabled"
                                    attributes["title"] = "Move down"
                                    attributes["aria-label"] = "Move ${item.name} down"
                                    icon("arrow-down")
                                }
                            }
                            form(action = "/lists/${list.id}/games/${item.appId}/remove", method = FormMethod.post) {
                                attributes["hx-post"] = "/lists/${list.id}/games/${item.appId}/remove"
                                listsTarget()
                                button(type = ButtonType.submit, classes = "icon-btn small") {
                                    attributes["title"] = "Remove from list"
                                    attributes["aria-label"] = "Remove ${item.name} from ${list.name}"
                                    icon("x")
                                }
                            }
                        }
                    }
                }
            }
        }

        div("list-card-controls") {
            details("list-add-game") {
                summary("btn") {
                    icon("plus")
                    span { +"Add game" }
                }
                div("list-add-body") {
                    label("search small") {
                        icon("search")
                        input(type = InputType.search, name = "q") {
                            placeholder = "Search your library to add…"
                            attributes["aria-label"] = "Search games to add to ${list.name}"
                            attributes["autocomplete"] = "off"
                            noTextCorrection()
                            attributes["hx-get"] = "/lists/${list.id}/search"
                            attributes["hx-trigger"] = "input changed delay:250ms, search"
                            attributes["hx-sync"] = "this:replace"
                            attributes["hx-target"] = "#list-search-${list.id}"
                            attributes["hx-swap"] = "innerHTML"
                        }
                    }
                    div("list-search-results") { id = "list-search-${list.id}" }
                }
            }

            details("list-edit") {
                if (model.renameError != null) attributes["open"] = "open"
                summary("btn ghost") { +"Rename / Delete" }
                form(action = "/lists/${list.id}/rename", method = FormMethod.post, classes = "inline-form") {
                    attributes["hx-post"] = "/lists/${list.id}/rename"
                    listsTarget()
                    div("list-create-row") {
                        label("field") {
                            span("sr-only") { +"New name" }
                            input(type = InputType.text, name = "name") {
                                value = list.name
                                maxLength = GameList.MAX_NAME_LENGTH.toString()
                                required = true
                                attributes["autocomplete"] = "off"
                            }
                        }
                        button(type = ButtonType.submit, classes = "btn primary") { +"Save name" }
                    }
                    if (model.renameError != null) p("error-text") { +model.renameError }
                }
                form(action = "/lists/${list.id}/delete", method = FormMethod.post) {
                    attributes["hx-post"] = "/lists/${list.id}/delete"
                    attributes["hx-confirm"] = "Delete the list \"${list.name}\"? Your games stay in your library."
                    listsTarget()
                    button(type = ButtonType.submit, classes = "btn danger") { +"Delete list" }
                }
            }
        }
    }
}

fun listSearchResultsFragment(listId: String, matches: List<GameItem>, query: String): String = renderFragment {
    if (query.isEmpty()) return@renderFragment
    if (matches.isEmpty()) {
        p("hint") { +"No matching games found." }
        return@renderFragment
    }
    ul("list-picker") {
        matches.forEach { item ->
            li {
                form(action = "/lists/$listId/games", method = FormMethod.post) {
                    attributes["hx-post"] = "/lists/$listId/games"
                    listsTarget()
                    input(type = InputType.hidden, name = "appId") { value = item.appId.toString() }
                    button(type = ButtonType.submit, classes = "btn ghost list-pick-btn") {
                        icon("plus")
                        span { +item.name }
                    }
                }
            }
        }
    }
}
