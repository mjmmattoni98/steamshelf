package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Filters
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Stage
import dev.steamshelf.media.View
import dev.steamshelf.media.links
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.TrackingDraft
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.mediaAction
import dev.steamshelf.server.views.mediaTrackingForm
import dev.steamshelf.server.views.opinionPanel
import dev.steamshelf.shelf.PlanAction
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.TonightPlan
import dev.steamshelf.shelf.TonightPlanner
import io.ktor.http.encodeURLParameter
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.input
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.summary
import kotlinx.html.ul

/** The title page of a movie, series, anime or book (saved or a search preview). Games use /games/{appId}. */
fun HTML.shelfTitlePage(
    v: View,
    chrome: PageChrome,
    now: Long,
    draft: TrackingDraft? = null,
    formError: String? = null,
    filters: Filters = Filters(),
    showAllReviews: Boolean = false,
) {
    val pick = requireNotNull(v.detail)
    val work = pick.work
    val current = v.current
    val item = ShelfItem.of(current ?: Entry(work))
    shelfPage(work.title, chrome, if (current != null) ShelfNav.LIBRARY else ShelfNav.EXPLORE, "page-title") { t ->
        if (formError != null) {
            div("om-feedback error") {
                attributes["role"] = "alert"
                icon("warning")
                span { +formError }
            }
        }
        section("s-hero") {
            attributes["data-kind"] = work.kind.name
            div("s-hero-inner") {
                cover(item, lazy = false, fetchPriority = "high")
                div("s-hero-text") {
                    if (current != null) a(href = ShelfPaths.LIBRARY, classes = "s-sub") { +("← " + t("Biblioteca", "Library")) }
                    else a(href = ShelfPaths.EXPLORE, classes = "s-sub") { +("← " + t("Explorar", "Explore")) }
                    p("s-label") { +work.subtitle(chrome.locale) }
                    h1 { +work.title }
                    if (pick.reason.isNotBlank()) p("s-sub") { +"${pick.fit}% · ${pick.reason}" }
                    if (work.genres.isNotEmpty()) div("s-row") { work.genres.take(6).forEach { span("s-chip") { +it } } }
                    if (work.description.isNotBlank()) {
                        p { +work.description.take(390) }
                        if (work.description.length > 390) details {
                            summary { +t("Leer más", "Read more") }
                            p { +work.description.drop(390) }
                        }
                    }
                    facts(item, current, v, t, chrome)
                    item.progress?.takeIf { it > 0f && item.stage == Stage.ACTIVE }?.let { progressBar(it) }
                    div("s-row") {
                        if (current?.canAdvance == true) mediaAction(v, Operation.SAVE, work.key) {
                            input(InputType.hidden, name = "advance") { value = "1" }
                            input(InputType.hidden, name = "return") { value = "title" }
                            button(type = ButtonType.submit, classes = "s-btn primary") {
                                icon("check")
                                +t("Visto el episodio ${current.progress + 1}", "Watched episode ${current.progress + 1}")
                            }
                        }
                        details("om-expandable") {
                            if (draft != null || formError != null) open = true
                            summary(if (current?.canAdvance == true) "s-btn" else "s-btn primary") {
                                icon(if (current != null) "edit" else "plus")
                                +(if (current != null) t("Mi seguimiento", "My tracking") else t("Guardar en la biblioteca", "Save to library"))
                            }
                            div("om-flyout") { mediaTrackingForm(v, work, current, chrome.locale, draft) }
                        }
                        if (current != null && v.shelf.lists.isNotEmpty()) details("om-expandable") {
                            summary("s-btn") { icon("bookmark"); +t("Listas", "Lists") }
                            div("om-flyout") {
                                h3 { +t("Mis listas", "My lists") }
                                v.shelf.lists.forEach { list ->
                                    val member = work.key in list.keys
                                    mediaAction(v, if (member) Operation.UNLINK else Operation.ADD, work.key, list.id) {
                                        input(InputType.hidden, name = "return") { value = "title" }
                                        button(type = ButtonType.submit, classes = "s-btn") {
                                            icon(if (member) "check" else "plus")
                                            +((if (member) t("Quitar de ", "Remove from ") else t("Añadir a ", "Add to ")) + list.name)
                                        }
                                    }
                                }
                                a(ShelfPaths.LISTS, classes = "s-btn") { +t("Gestionar listas", "Manage lists") }
                            }
                        }
                        work.links().forEach { (name, url) ->
                            a(url, target = "_blank", classes = "s-btn") {
                                rel = "noopener noreferrer"
                                +name
                                icon("external")
                            }
                        }
                    }
                }
            }
        }
        div("s-wrap") {
            if (current != null && current.stage != Stage.DONE && current.stage != Stage.DROPPED) tonightBox(item, t, now)
            div {
                if (v.loadingOpinions) {
                    attributes["hx-get"] = "/media?key=${v.browse.key.encodeURLParameter()}&opinions=1"
                    attributes["hx-trigger"] = "load"
                    attributes["hx-swap"] = "outerHTML"
                    attributes["aria-live"] = "polite"
                }
                opinionPanel(v, filters, chrome.locale, showAllReviews)
            }
        }
    }
}

private fun FlowContent.facts(item: ShelfItem, current: Entry?, v: View, t: Tx, chrome: PageChrome) {
    div("s-facts") {
        if (current != null) fact(t("Progreso", "Progress"), t.progressLine(item))
        item.minutesLeft?.takeIf { it > 0 }?.let { fact(t("Te falta", "Left"), "≈ " + t.duration(it)) }
            ?: item.minutesToFinish?.let { fact(t("Duración", "Length"), t.duration(it)) }
        item.community?.let { fact(t("Comunidad · ", "Community · ") + it.source, it.label(chrome.locale).substringBefore(" · ")) }
        item.critics?.let { fact(t("Crítica · ", "Critics · ") + it.source, it.label(chrome.locale).substringBefore(" · ")) }
        current?.rating?.let { fact(t("Tu nota", "Your rating"), "★ " + dev.steamshelf.model.GameRating.format(it)) }
    }
}

private fun FlowContent.fact(label: String, value: String) {
    div {
        span("s-label") { +label }
        span("s-big") { +value }
    }
}

/** “Fits tonight?”: what this title gives in half an hour, an hour or two hours. */
private fun FlowContent.tonightBox(item: ShelfItem, t: Tx, now: Long) {
    val plans = listOf(30, 60, 120).mapNotNull { budget -> TonightPlanner.planFor(item, budget, now)?.let { budget to it } }
    if (plans.isEmpty()) return
    section("s-box") {
        h2 { +t("¿Cabe esta noche?", "Fits tonight?") }
        ul("s-row") {
            attributes["style"] = "list-style:none;margin:0;padding:0;gap:24px"
            plans.forEach { (budget, plan) ->
                li {
                    span("s-label") { +t.duration(budget) }
                    p("s-big") { +t.planText(plan) }
                }
            }
        }
    }
}

fun Tx.planText(plan: TonightPlan): String = when (plan.action) {
    PlanAction.FINISH -> this("Terminarlo", "Finish it") + " · " + duration(plan.minutes)
    PlanAction.EPISODES -> this("${plan.count} episodios", "${plan.count} episodes").let { if (plan.count == 1) this("1 episodio", "1 episode") else it }
    PlanAction.PAGES -> this("${plan.count} páginas", "${plan.count} pages")
    PlanAction.SESSION -> this("Una sesión", "A session") + " · " + duration(plan.minutes)
}
