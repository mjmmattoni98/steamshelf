package dev.steamshelf.server.views.shelf

import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.emptyState
import dev.steamshelf.server.views.icon
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfList
import io.ktor.http.encodeURLParameter
import kotlinx.html.ButtonType
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.input
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary

/**
 * Lists: mixed lists (stored with the media shelf) and game lists (stored with the games library) shown as one
 * set. Each change goes to the store that owns the list; new lists are mixed and can hold any category.
 */
fun HTML.listsPage(
    lists: List<ShelfList>,
    collectionIds: Set<String>,
    selectedId: String?,
    index: ShelfIndex,
    shelfRevision: Long,
    chrome: PageChrome,
) {
    shelfPage(Tx(chrome.locale)("Listas", "Lists"), chrome, ShelfNav.LISTS, "page-lists") { t ->
        div("s-wrap") {
            div("s-title") {
                h1 { +t("Listas", "Lists") }
                span("s-sub") { +t("De cualquier categoría, en el orden que quieras", "Any category, in the order you want them") }
            }
            form(action = "/media/change", method = FormMethod.post, classes = "s-row") {
                hidden("op", "CREATE")
                hidden("revision", shelfRevision.toString())
                input(type = InputType.text, name = "name") {
                    required = true
                    maxLength = "60"
                    placeholder = t("Nueva lista", "New list")
                    attributes["aria-label"] = t("Nombre de la nueva lista", "New list name")
                    attributes["style"] = "max-width:280px;border-radius:999px"
                }
                button(type = ButtonType.submit, classes = "s-btn primary") { icon("plus"); +t("Crear", "Create") }
            }
            if (lists.isEmpty()) {
                emptyState(t("Aún no tienes listas", "No lists yet"), t("Crea una y añade títulos desde sus páginas.", "Create one, then add titles from their pages."))
                return@div
            }
            val selected = lists.firstOrNull { it.id == selectedId } ?: lists.first()
            nav("s-stacks") {
                attributes["aria-label"] = t("Tus listas", "Your lists")
                lists.forEach { list ->
                    a(href = "${ShelfPaths.LISTS}?list=${list.id.encodeURLParameter()}", classes = "s-stack") {
                        if (list.id == selected.id) attributes["aria-current"] = "page"
                        div("s-piles") {
                            attributes["aria-hidden"] = "true"
                            // The first title sits in front; an empty list keeps one blank cover.
                            val firsts = list.keys.asSequence().mapNotNull { index[it] }.take(3).toList()
                            for (i in (firsts.size - 1).coerceAtLeast(0) downTo 0) {
                                span {
                                    attributes["style"] = "left:${i * 40}px;top:${i * 3}px"
                                    firsts.getOrNull(i)?.let {
                                        attributes["data-kind"] = it.kind.name
                                        artwork(it.images)
                                    }
                                }
                            }
                        }
                        strong { +list.name }
                        val left = list.keys.mapNotNull { index[it]?.minutesLeft }.sum()
                        span("s-sub") {
                            +(t("${list.keys.size} títulos", "${list.keys.size} titles") + if (left > 0) " · ≈ ${t.duration(left)}" else "")
                        }
                    }
                }
            }
            selectedList(selected, selected.id in collectionIds, index, shelfRevision, t)
        }
    }
}

private fun FlowContent.selectedList(list: ShelfList, collection: Boolean, index: ShelfIndex, revision: Long, t: Tx) {
    section("s-section") {
        div("s-section-head") {
            h2 { +list.name }
            if (!collection) note(t("Lista de juegos", "Game list"))
            div("s-row") {
                attributes["style"] = "margin-left:auto"
                a(href = ShelfParams.visitUrl(ShelfView(ShelfFilter(listId = list.id))), classes = "s-btn") { +t("Abrir en la Biblioteca", "Open in Library") }
                a(href = "/library/random?list=${list.id.encodeURLParameter()}", classes = "s-btn") { icon("dice"); +t("Al azar", "Random pick") }
                details {
                    summary("s-btn") { icon("edit"); +t("Renombrar", "Rename") }
                    listForm(list, collection, revision, "RENAME", "rename") {
                        input(type = InputType.text, name = "name") {
                            required = true
                            maxLength = "60"
                            value = list.name
                            attributes["aria-label"] = t("Nuevo nombre", "New name")
                        }
                        button(type = ButtonType.submit, classes = "s-btn primary") { +t("Guardar", "Save") }
                    }
                }
                details {
                    summary("s-btn danger") { +t("Eliminar", "Delete") }
                    listForm(list, collection, revision, "DELETE", "delete") {
                        button(type = ButtonType.submit, classes = "s-btn danger") { +t("Eliminar la lista (los títulos se quedan)", "Delete the list (titles stay)") }
                    }
                }
            }
        }
        if (list.keys.isEmpty()) {
            p("s-sub") { +t("Añade títulos desde sus páginas, con el botón Listas.", "Add titles from their pages, with the Lists button.") }
            return@section
        }
        if (collection && list.keys.size > 1) moveForm(list, revision)
        ol("s-rows") {
            // Dragging a row by its handle (app.js) sends this form with the title and its new position.
            if (collection && list.keys.size > 1) attributes["data-reorder"] = "list-move"
            list.keys.forEachIndexed { i, key ->
                val item = index[key] ?: return@forEachIndexed
                li {
                    attributes["data-kind"] = item.kind.name
                    attributes["data-key"] = key
                    attributes["data-position"] = i.toString()
                    if (collection && list.keys.size > 1) span("s-grip") {
                        attributes["aria-hidden"] = "true"
                        attributes["title"] = t("Arrastra para ordenar", "Drag to reorder")
                        icon("grip")
                    }
                    span("s-rank") { +(i + 1).toString() }
                    row(item, t, lazy = i >= 8) {
                        div("s-row") {
                            if (i > 0) itemForm(list, collection, revision, key, "UP") {
                                button(type = ButtonType.submit, classes = "icon-btn") {
                                    attributes["aria-label"] = t("Subir ${item.title}", "Move ${item.title} up")
                                    icon("arrow-up")
                                }
                            }
                            if (i < list.keys.size - 1) itemForm(list, collection, revision, key, "DOWN") {
                                button(type = ButtonType.submit, classes = "icon-btn") {
                                    attributes["aria-label"] = t("Bajar ${item.title}", "Move ${item.title} down")
                                    icon("arrow-down")
                                }
                            }
                            itemForm(list, collection, revision, key, "UNLINK") {
                                button(type = ButtonType.submit, classes = "s-btn") {
                                    attributes["aria-label"] = t("Quitar ${item.title} de ${list.name}", "Remove ${item.title} from ${list.name}")
                                    +t("Quitar", "Remove")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The form a drag submits, filled in by app.js. Without JavaScript the arrows do the same a step at a time. */
private fun FlowContent.moveForm(list: ShelfList, revision: Long) {
    form(action = "/media/change", method = FormMethod.post) {
        attributes["id"] = "list-move"
        attributes["hidden"] = "hidden"
        hidden("op", "MOVE")
        hidden("list", list.id)
        hidden("revision", revision.toString())
        hidden("key", "")
        hidden("value", "")
    }
}

/** A list-level change, posted to the store that owns the list. */
private fun FlowContent.listForm(list: ShelfList, collection: Boolean, revision: Long, op: String, gameAction: String, content: FORM.() -> Unit) {
    val action = if (collection) "/media/change" else "/lists/${list.id.encodeURLParameter()}/$gameAction"
    form(action = action, method = FormMethod.post) {
        attributes["style"] = "display:flex;gap:8px;margin-top:8px"
        if (collection) {
            hidden("op", op)
            hidden("list", list.id)
            hidden("revision", revision.toString())
        }
        content()
    }
}

/** A change to one title in a list. */
private fun FlowContent.itemForm(list: ShelfList, collection: Boolean, revision: Long, key: String, op: String, content: FORM.() -> Unit) {
    val appId = key.removePrefix("owned-").toIntOrNull()
    val action = when {
        collection -> "/media/change"
        op == "UNLINK" -> "/lists/${list.id.encodeURLParameter()}/games/$appId/remove"
        else -> "/lists/${list.id.encodeURLParameter()}/games/$appId/move"
    }
    form(action = action, method = FormMethod.post) {
        if (collection) {
            hidden("op", op)
            hidden("list", list.id)
            hidden("key", key)
            hidden("revision", revision.toString())
        } else if (op != "UNLINK") {
            hidden("dir", if (op == "UP") "up" else "down")
        }
        content()
    }
}

private fun FlowContent.hidden(name: String, value: String) {
    input(type = InputType.hidden, name = name) { this.value = value }
}
