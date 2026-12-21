package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.View
import dev.steamshelf.media.themeLabel
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.emptyState
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.mediaManualForm
import dev.steamshelf.server.views.noTextCorrection
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import io.ktor.http.encodeURLParameter
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.ul
import kotlinx.html.li

/** Explore: one search across every catalog, grouped by category, with what's already in the library marked. */
fun HTML.explorePage(v: View, index: ShelfIndex, chrome: PageChrome) {
    shelfPage(Tx(chrome.locale)("Explorar", "Explore"), chrome, ShelfNav.EXPLORE, "page-explore") { t ->
        div("s-wrap") {
            v.results.warnings.forEach { p("om-alert") { attributes["role"] = "alert"; +it } }
            section("s-section") {
                h1("s-display") {
                    attributes["style"] = "margin:0;font-size:clamp(36px,5vw,52px);line-height:1"
                    +t("Encuentra lo siguiente", "Find your next one")
                }
                form(action = ShelfPaths.EXPLORE, method = FormMethod.get, classes = "s-section") {
                    div("s-row") {
                        label("s-search") {
                            attributes["style"] = "max-width:none;flex:1 1 420px;min-height:52px"
                            icon("search")
                            input(type = InputType.search, name = "q") {
                                value = v.browse.query
                                maxLength = "160"
                                placeholder = t("Título, autor o ISBN", "Title, author or ISBN")
                                attributes["aria-label"] = t("Título, autor o ISBN", "Title, author or ISBN")
                                noTextCorrection()
                            }
                        }
                        button(type = ButtonType.submit, classes = "s-btn primary large") { +t("Buscar", "Search") }
                    }
                    div("s-row") {
                        attributes["role"] = "radiogroup"
                        attributes["aria-label"] = t("Categoría", "Category")
                        val counts = v.groups.associate { group -> group.picks.firstOrNull()?.work?.kind to group.picks.size }
                        label("s-chip") {
                            input(type = InputType.radio, name = "kind") { value = ""; checked = v.browse.kind == null; attributes["onchange"] = "this.form.requestSubmit()" }
                            +t("Todo", "Everything")
                        }
                        Kind.entries.forEach { kind ->
                            label("s-chip") {
                                attributes["data-kind"] = kind.name
                                input(type = InputType.radio, name = "kind") {
                                    value = kind.name
                                    checked = v.browse.kind == kind
                                    attributes["onchange"] = "this.form.requestSubmit()"
                                }
                                +t.kinds(kind)
                                counts[kind]?.let { span("s-sub") { +it.toString() } }
                            }
                        }
                    }
                }
                p("s-sub") {
                    +t("Busca en Steam, Open Library, TMDB, TVmaze, Kitsu y Wikipedia, en español e inglés. Abrir un resultado no cambia tu biblioteca.",
                        "Searches Steam, Open Library, TMDB, TVmaze, Kitsu and Wikipedia in Spanish and English. Opening a result never changes your library.")
                }
            }

            val groups = v.groups.filter { it.picks.isNotEmpty() }
            if (groups.isEmpty()) {
                val start = v.browse.query.isBlank()
                emptyState(
                    if (start) t("Busca tu próxima historia", "Find your next title") else t("Sin resultados", "No results"),
                    if (start) t("Busca por título, autor o ISBN. También puedes añadir un título a mano.", "Search by title, author or ISBN. You can also add a title by hand.")
                    else t("Prueba con otro título o categoría.", "Try another title or category."),
                )
            }
            groups.forEach { group ->
                section("s-section") {
                    div("s-section-head") { h2 { +group.title } }
                    ul("s-grid") {
                        group.picks.forEach { pick ->
                            val work = pick.work
                            val owned = index[work.key]
                            val item = owned ?: ShelfItem.of(Entry(work))
                            val badge = when {
                                work.gameId != null -> t("Tuyo", "Owned") + " · " + t.stage(item.stage)
                                owned != null -> t("En tu biblioteca", "In your library") + " · " + t.stage(owned.stage)
                                else -> null
                            }
                            li {
                                div("s-card") {
                                    attributes["data-kind"] = work.kind.name
                                    a(href = ShelfPaths.title(v.openKey(work))) {
                                        cover(item, badge = badge)
                                        span("s-name") { +work.title }
                                        span("s-meta") {
                                            +work.subtitle(chrome.locale)
                                            if (pick.reason.isNotBlank()) +" · ${pick.fit}% · ${pick.reason}"
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            div("s-columns") {
                if (v.library.suggestions.isNotEmpty()) section("s-box") {
                    h2 { +t("Descubrir por tema", "Discover by theme") }
                    p("s-sub") { +t("Según lo que valoras y terminas. Los resultados vienen de fuera de tu biblioteca.", "From what you rate highly and finish. Results come from outside your library.") }
                    div("s-row") {
                        v.library.suggestions.forEach { topic ->
                            a(href = "${ShelfPaths.EXPLORE}?topic=1&q=${topic.encodeURLParameter()}", classes = "s-chip") { +themeLabel(topic, chrome.locale) }
                        }
                    }
                }
                section("s-box") {
                    h2 { +t("¿No está? Añádelo", "Not here? Add it yourself") }
                    p("s-sub") { +t("Un título añadido a mano no puede importar reseñas.", "A title added by hand can't import reviews.") }
                    mediaManualForm(v, chrome.locale)
                }
                section("s-box") {
                    h2 { +t("Trae tus bibliotecas de juegos", "Bring in game libraries") }
                    p("s-sub") { +t("Steam se sincroniza solo. GOG, Epic, Ubisoft, EA, Battle.net, PlayStation y Switch se importan desde Ajustes.", "Steam syncs on its own. GOG, Epic, Ubisoft, EA, Battle.net, PlayStation and Switch are imported from Settings.") }
                    a(href = ShelfPaths.SETTINGS, classes = "s-btn") { +t("Ir a Ajustes", "Open Settings") }
                }
            }
            footer("s-sub") {
                if (v.results.providers.isNotEmpty()) p { +(t("Fuentes disponibles · ", "Available sources · ") + v.results.providers.joinToString()) }
                p {
                    a("https://www.tvmaze.com/api") { +"TVmaze" }; +" · "
                    a("https://es.wikipedia.org/") { +"Wikipedia" }; +" · "
                    a("https://creativecommons.org/licenses/by-sa/4.0/") { +"CC BY-SA" }
                }
                if ("TMDB" in v.results.providers) p {
                    a("https://www.themoviedb.org/") { img(src = "/static/tmdb.svg", alt = "TMDB") { width = "110" } }
                    +" · This product uses the TMDB API but is not endorsed or certified by TMDB."
                }
            }
        }
    }
}
