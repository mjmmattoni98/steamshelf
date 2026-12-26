package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Filters
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Stage
import dev.steamshelf.media.View
import dev.steamshelf.media.Work
import dev.steamshelf.media.links
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.TrackingDraft
import dev.steamshelf.server.views.titleSessionControls
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.mediaAction
import dev.steamshelf.server.views.mediaTrackingForm
import dev.steamshelf.server.views.opinionPanel
import dev.steamshelf.shelf.DEFAULT_PAGES_PER_HOUR
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.nextStep
import dev.steamshelf.shelf.PlanAction
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.TonightPlan
import dev.steamshelf.shelf.TonightPlanner
import io.ktor.http.encodeURLParameter
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.TagConsumer
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.id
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
    translation: dev.steamshelf.server.views.TranslationViewData? = null,
) {
    val pick = requireNotNull(v.detail)
    val work = pick.work
    val current = v.current
    val pagesPerHour = v.shelf.pagesPerHour ?: DEFAULT_PAGES_PER_HOUR
    val item = ShelfItem.of(current ?: Entry(work), pagesPerHour)
    // An answer from the AI brings the title as the catalogs describe it, which can say more than the saved one.
    val about = work.description.ifBlank { v.results.matches.firstOrNull { it.key == work.key }?.description.orEmpty() }
    val late = about.isBlank() && v.loadingOpinions
    shelfPage(work.title, chrome, if (current != null) ShelfNav.LIBRARY else ShelfNav.EXPLORE, "page-title") { t ->
        if (formError != null) {
            div("om-feedback error") {
                attributes["role"] = "alert"
                icon("warning")
                span { +formError }
            }
        }
        hero(
            work.kind, item, t,
            back = if (current != null) ShelfPaths.LIBRARY to t("Biblioteca", "Library") else ShelfPaths.EXPLORE to t("Explorar", "Explore"),
            label = work.subtitle(chrome.locale), title = work.title,
        ) {
            facts(item, current, v, t, chrome)
            item.progress?.takeIf { it > 0f && item.stage == Stage.ACTIVE }?.let { progressBar(it, t("Parte ya hecha", "Share already done")) }
            if (current != null) t.times(current.started, current.finished, current.runs)?.let { p("s-sub") { +it } }
            if (current != null) {
                titleSessionControls(
                    targetKey = work.key,
                    returnTo = ShelfPaths.title(work.key),
                    session = v.shelf.activeSessions.firstOrNull { it.targetKey == work.key },
                    now = now,
                    t = t,
                )
            }
            work.next?.takeIf { it.airs >= now }?.let { p("s-sub") { +t("Próximo episodio: ", "Next episode: "); +t.airs(it, work.kind) } }
            div("s-row s-actions") {
                if (current?.canAdvance == true) mediaAction(v, Operation.SAVE, work.key) {
                    input(InputType.hidden, name = "advance") { value = "1" }
                    input(InputType.hidden, name = "return") { value = "title" }
                    button(type = ButtonType.submit, classes = "s-btn primary") {
                        icon("check")
                        +(item.nextStep?.let { t.step(item, it) } ?: t("Visto el siguiente", "Watched the next one"))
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
                if (current != null && current.stage != Stage.DONE && current.stage != Stage.DROPPED && !current.canAdvance)
                    logForm(item, LogStep(LogAction.FINISH), t, TITLE_VIEW)
                if (current?.stage == Stage.DONE) logForm(item, LogStep(LogAction.AGAIN), t, TITLE_VIEW)
                if (current != null) details("om-expandable") {
                    summary("s-btn") { icon("clock"); +(if (work.key.startsWith("manual-")) t("Editar datos", "Edit details") else t("Corregir duración", "Correct length")) }
                    div("om-flyout") { detailsForm(current, v.shelf.revision, t) }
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
            }
            if (pick.reason.isNotBlank()) p("s-sub") { +"${pick.fit}% · ${pick.reason}" }
            if (late) div {
                id = TITLE_ABOUT
                p("s-sub") { +t("Buscando la descripción…", "Looking for a description…") }
            } else if (about.isNotBlank()) expandableText(about, ABOUT_CHARS, t)
            if (work.genres.isNotEmpty()) div("s-row") { work.genres.take(6).forEach { note(it) } }
            div("s-row") {
                work.links().forEach { (name, url) ->
                    a(url, target = "_blank", classes = "s-btn") {
                        rel = "noopener noreferrer"
                        +name
                        icon("external")
                    }
                }
            }
        }
        div("s-wrap") {
            if (current != null && current.stage != Stage.DONE && current.stage != Stage.DROPPED) tonightBox(item, t, now, pagesPerHour)
            relatedPlaceholder(v.browse.key, work, t)
            div {
                if (v.loadingOpinions) {
                    attributes["hx-get"] = "/media?key=${v.browse.key.encodeURLParameter()}&opinions=1" + if (late) "&about=1" else ""
                    attributes["hx-trigger"] = "load"
                    attributes["hx-swap"] = "outerHTML"
                    attributes["aria-live"] = "polite"
                }
                opinionPanel(v, filters, chrome.locale, showAllReviews, translation = translation)
            }
        }
    }
}

private const val TITLE_ABOUT = "title-about"
private const val ABOUT_CHARS = 390

/** Sent along with the reviews to a page that opened without a description; empty when no catalog has one. */
internal fun TagConsumer<*>.lateDescription(work: Work, t: Tx) {
    div {
        id = TITLE_ABOUT
        attributes["hx-swap-oob"] = "true"
        if (work.description.isNotBlank()) expandableText(work.description, ABOUT_CHARS, t)
    }
}

/**
 * The header every title shares, games included: cover, way back and name, then [body]. The body starts with where
 * you are and what you can do about it; the description comes after.
 */
internal fun FlowContent.hero(
    kind: Kind,
    item: ShelfItem,
    t: Tx,
    back: Pair<String, String>,
    label: String,
    title: String,
    body: FlowContent.() -> Unit,
) {
    section("s-hero") {
        attributes["data-kind"] = kind.name
        div("s-hero-inner") {
            div("s-hero-cover") {
                id = "title-cover"
                cover(item, lazy = false, fetchPriority = "high", wide = kind == Kind.GAME)
            }
            div("s-hero-head") {
                id = "title-head"
                a(href = back.first, classes = "s-sub") {
                    attributes["data-back"] = ""
                    +"← ${back.second}"
                }
                p("s-label") { +label }
                h1 { +title }
            }
            div("s-hero-body") { body() }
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

internal fun FlowContent.fact(label: String, value: String) {
    div {
        span("s-label") { +label }
        span("s-big") { +value }
    }
}

/** “Fits tonight?”: what this title gives in half an hour, an hour or two hours. */
private fun FlowContent.tonightBox(item: ShelfItem, t: Tx, now: Long, pagesPerHour: Int) {
    val plans = listOf(30, 60, 120).mapNotNull { budget -> TonightPlanner.planFor(item, budget, now, pagesPerHour)?.let { budget to it } }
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
