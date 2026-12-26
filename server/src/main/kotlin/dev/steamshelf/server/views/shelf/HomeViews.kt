package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Results
import dev.steamshelf.media.Stage
import dev.steamshelf.media.UpNext
import dev.steamshelf.shelf.Upcoming
import dev.steamshelf.shelf.done
import dev.steamshelf.model.GameRecommendation
import dev.steamshelf.server.format
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.library.key
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.homePersonalBanners
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.noTextCorrection
import dev.steamshelf.server.views.renderFragment
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.TonightPlan
import dev.steamshelf.shelf.TonightPlanner
import dev.steamshelf.shelf.TonightTime
import dev.steamshelf.shelf.TonightWhat
import dev.steamshelf.shelf.TonightWhere
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.article
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.em
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.small
import kotlinx.html.span
import kotlinx.html.strong

/** What the three “Tonight I have …” answers are. */
data class Tonight(
    val time: TonightTime = TonightTime.TWO_HOURS,
    val what: TonightWhat = TonightWhat.ANYTHING,
    val where: TonightWhere = TonightWhere.ANYWHERE,
)

/** One pick in the For you lane, from either recommender, with the reason in words. */
data class ForYou(val item: ShelfItem, val reason: String)

data class HomeModel(
    val index: ShelfIndex,
    val tonight: Tonight,
    val plans: List<TonightPlan>,
    val continuing: List<ShelfItem>,
    val forYou: List<ForYou>,
    val ask: String,
    val matches: List<ForYou>,
    val results: Results,
    val now: Long = 0,
    val revision: Long = 0,
    val upNext: List<UpNext> = emptyList(),
    val upcoming: List<Upcoming> = emptyList(),
    val conflicts: List<dev.steamshelf.media.FieldConflict> = emptyList(),
    val activeSessions: List<dev.steamshelf.media.ActiveSession> = emptyList(),
)

fun HTML.homePage(model: HomeModel, chrome: PageChrome) {
    shelfPage(null, chrome, ShelfNav.HOME, "page-home") { t ->
        div("s-wrap") {
            homePersonalBanners(model.conflicts, model.activeSessions, if (model.now > 0) model.now else System.currentTimeMillis(), t)
            form(action = ShelfPaths.HOME, method = FormMethod.get) {
                id = "tonight"
                attributes["hx-get"] = ShelfPaths.HOME
                attributes["hx-target"] = "#tonight-results"
                attributes["hx-select"] = "#tonight-results"
                attributes["hx-swap"] = "outerHTML"
                attributes["hx-push-url"] = "true"
                attributes["hx-trigger"] = "change"
                attributes["hx-sync"] = "this:replace"
                sentence(model.tonight, t, oob = false)
                pickers(model.tonight, t)
            }
            // Next to the form, not in it: each plan has a form of its own to log it.
            tonightResults(model, t)
            askForm(model, t)
            model.results.analysis?.let { analysis ->
                article("s-box") {
                    h2 { +t("Sugerencia de IA", "AI suggestion") }
                    p { +analysis }
                    small("s-sub") { +t("El modelo puede equivocarse.", "The model can be wrong.") }
                }
            }
            if (model.ask.isNotBlank()) {
                lane(t("Tus coincidencias", "Your matches"), null, t) {
                    if (model.matches.isEmpty()) p("s-sub") { +t("Nada en tu biblioteca encaja con eso. Prueba en Explorar.", "Nothing in your library fits that. Try Explore.") }
                    model.matches.forEach { forYouCard(it, t) }
                }
            }
            if (model.continuing.isNotEmpty()) {
                lane(t("Retoma lo que dejaste", "Pick up where you left off"),
                    ShelfParams.visitUrl(ShelfView(dev.steamshelf.shelf.ShelfFilter(stages = setOf(Stage.ACTIVE)))), t) {
                    model.continuing.forEachIndexed { i, item -> continueCard(item, t, lazy = i >= 4) }
                }
            }
            upcomingLane(model.upcoming, t, model.now)
            upNextLane(model.upNext, model.index, t, model.revision)
            if (model.forYou.isNotEmpty()) {
                lane(t("Para ti", "For you"), "/recommendations", t, t("Más juegos que te encajan", "More games that fit you")) {
                    model.forYou.forEach { forYouCard(it, t) }
                }
            }
            shelves(model.index, t)
        }
    }
}

/** htmx answer when a picker changes: the plans plus the sentence, out of band. */
fun tonightFragment(model: HomeModel, chrome: PageChrome): String = renderFragment {
    val t = Tx(chrome.locale)
    div {
        tonightResults(model, t)
        sentence(model.tonight, t, oob = true)
    }
}

private fun Tx.timePhrase(time: TonightTime) = when (time) {
    TonightTime.HALF_HOUR -> this("media hora", "half an hour")
    TonightTime.HOUR -> this("una hora", "an hour")
    TonightTime.TWO_HOURS -> this("2 horas", "2 hours")
    TonightTime.EVENING -> this("toda la tarde", "an evening")
    TonightTime.ANY -> this("todo el tiempo", "all the time")
}

private fun Tx.whatPhrase(what: TonightWhat) = when (what) {
    TonightWhat.ANYTHING -> this("para lo que sea", "for anything")
    TonightWhat.PLAY -> this("para jugar", "to play")
    TonightWhat.WATCH -> this("para ver algo", "to watch something")
    TonightWhat.READ -> this("para leer", "to read")
}

private fun Tx.wherePhrase(where: TonightWhere) = when (where) {
    TonightWhere.ANYWHERE -> this("donde sea", "anywhere")
    TonightWhere.STEAM_DECK -> this("en la Steam Deck", "on the Steam Deck")
    TonightWhere.LINUX -> this("en mi PC con Linux", "on my Linux PC")
}

private fun FlowContent.sentence(tonight: Tonight, t: Tx, oob: Boolean) {
    h1("s-tonight") {
        id = "tonight-sentence"
        if (oob) attributes["hx-swap-oob"] = "true"
        +t("Esta noche tengo ", "Tonight I have ")
        em { +t.timePhrase(tonight.time) }
        +" "
        em { +t.whatPhrase(tonight.what) }
        +", "
        em { +t.wherePhrase(tonight.where) }
    }
}

private fun FlowContent.pickers(tonight: Tonight, t: Tx) {
    div("s-pickers") {
        fieldSet {
            legend { +t("Tiempo", "Time") }
            div("s-row s-scroll") { listOf(
                TonightTime.HALF_HOUR to "30 min", TonightTime.HOUR to "1 h", TonightTime.TWO_HOURS to "2 h",
                TonightTime.EVENING to t("Una tarde", "An evening"), TonightTime.ANY to t("Sin límite", "No limit"),
            ).forEach { (time, label) -> pickerChip("t", time.key, label, tonight.time == time) } }
        }
        fieldSet {
            legend { +t("Qué", "What") }
            div("s-row s-scroll") { listOf(
                TonightWhat.ANYTHING to t("Lo que sea", "Anything"), TonightWhat.PLAY to t("Jugar", "Play"),
                TonightWhat.WATCH to t("Ver", "Watch"), TonightWhat.READ to t("Leer", "Read"),
            ).forEach { (what, label) -> pickerChip("what", what.key, label, tonight.what == what) } }
        }
        fieldSet {
            legend {
                +t("Dónde", "Where")
                span("s-aside") { +t(" (solo juegos)", " (games only)") }
            }
            div("s-row s-scroll") { listOf(
                TonightWhere.ANYWHERE to t("Donde sea", "Anywhere"), TonightWhere.STEAM_DECK to "Steam Deck",
                TonightWhere.LINUX to "Linux",
            ).forEach { (where, label) -> pickerChip("where", where.key, label, tonight.where == where) } }
        }
    }
}

private fun FlowContent.pickerChip(name: String, value: String, label: String, checked: Boolean) {
    label("s-chip") {
        input(type = InputType.radio, name = name) {
            this.value = value
            this.checked = checked
        }
        +label
    }
}

private fun FlowContent.tonightResults(model: HomeModel, t: Tx) {
    val tonight = model.tonight
    section("s-section") {
        id = "tonight-results"
        attributes["aria-live"] = "polite"
        val filter = TonightPlanner.filterFor(tonight.what, tonight.where)
        div("s-section-head") {
            h2 {
                +when (model.plans.size) {
                    0 -> t("No cabe nada", "Nothing fits")
                    1 -> t("Cabe 1 cosa", "1 thing fits")
                    else -> t("Caben ${model.plans.size} cosas", "${model.plans.size} things fit")
                }
            }
            span("s-sub") { +t("Lo que más aprovecha el tiempo primero, alternando categorías", "What uses the time best first, alternating categories") }
        }
        div("s-row s-scope") {
            span("s-sub") { +t("Elegido entre", "Picked from") }
            note(t("pendiente o en curso", "pending or in progress"))
            if (filter.kinds.isNotEmpty()) note(filter.kinds.joinToString(", ") { t.kinds(it) })
            if (filter.games.deck.isNotEmpty()) note("Deck Verified", tag = t("Juegos", "Games"))
            if (filter.games.proton.isNotEmpty()) note(t("Listo para Linux", "Linux-ready"), tag = t("Juegos", "Games"))
            a(href = ShelfParams.visitUrl(ShelfView(filter)), classes = "s-more") { +t("Verlos todos en la Biblioteca", "See all of them in Library") }
        }
        if (model.plans.isEmpty()) {
            p("s-sub") { +t("Prueba con más tiempo o con “lo que sea”.", "Try more time or “anything”.") }
        } else {
            val budget = if (tonight.time.limited) tonight.time.minutes else model.plans.maxOf { it.minutes }.coerceAtLeast(1)
            div("s-plans") {
                model.plans.forEachIndexed { i, plan -> planCard(plan, budget, t, lazy = i >= 8) }
            }
        }
    }
}

private fun FlowContent.planCard(plan: TonightPlan, budget: Int, t: Tx, lazy: Boolean) {
    val item = plan.item
    div("s-plan-card") {
        attributes["data-kind"] = item.kind.name
        attributes["data-log"] = ""
        a(href = ShelfPaths.title(item.key), classes = "s-plan") {
            attributes["data-kind"] = item.kind.name
            // The card already carries the title and the category colour, so without artwork it's all text.
            if (item.images.isNotEmpty()) span("s-plan-art") { artwork(item.images, lazy) }
            span("s-plan-text") {
                span("s-label") { +"${t.kind(item.kind)} · ${t.duration(plan.minutes)}" }
                strong { +item.title }
                span { +t.planText(plan) }
                progressBar((plan.minutes.toFloat() / budget).coerceIn(0.02f, 1f), t("Parte del tiempo que ocupa", "Share of the time it takes"))
                span("s-sub") { +t.progressLine(item) }
            }
        }
        plan.done?.let { logForm(item, it, t, "plan") }
    }
}

private fun FlowContent.askForm(model: HomeModel, t: Tx) {
    form(action = ShelfPaths.HOME, method = FormMethod.get, classes = "s-row") {
        label("s-search") {
            attributes["style"] = "max-width:none;flex:1 1 420px"
            span("s-sub") { +t("O pide", "Or ask") }
            input(type = InputType.search, name = "ask") {
                value = model.ask
                maxLength = "160"
                placeholder = t("Ciencia ficción en menos de dos horas", "Sci-fi I can finish in under two hours")
                attributes["aria-label"] = t("Describe lo que te apetece", "Describe what you want")
                noTextCorrection()
            }
        }
        button(type = ButtonType.submit, classes = "s-btn primary") { +t("Recomendar", "Recommend") }
        if (model.results.modelAvailable) {
            button(type = ButtonType.submit, classes = "s-btn") {
                attributes["formmethod"] = "post"
                attributes["formaction"] = "/home/ask"
                attributes["data-ai-submit"] = "1"
                icon("sparkles")
                +t("Preguntar a la IA", "Ask AI")
            }
            small("s-sub") {
                attributes["style"] = "flex-basis:100%"
                +t("Se enviarán tu petición, tus temas favoritos y hasta 16 candidatos a ${model.results.aiProvider}. Tus notas privadas no.",
                    "Your request, favorite themes and up to 16 candidates will be sent to ${model.results.aiProvider}. Private notes are not.")
            }
        } else {
            a(href = "/settings/integrations", classes = "s-btn") {
                icon("sparkles")
                +t("Activar IA gratis", "Enable free AI")
            }
        }
    }
}

private fun FlowContent.lane(
    title: String, more: String?, t: Tx, moreLabel: String = t("Ver como lista", "Open as list"), content: FlowContent.() -> Unit,
) {
    section("s-section") {
        div("s-section-head") {
            h2 { +title }
            if (more != null) a(href = more, classes = "s-more") { +moreLabel }
        }
        div("s-lane") { content() }
    }
}

private fun FlowContent.forYouCard(pick: ForYou, t: Tx) {
    div("s-card") {
        attributes["data-kind"] = pick.item.kind.name
        a(href = ShelfPaths.title(pick.item.key)) {
            cover(pick.item, badge = t.badge(pick.item))
            span("s-name") { +pick.item.title }
            span("s-meta") { +"${t.kind(pick.item.kind)} · ${pick.reason}" }
        }
    }
}

private fun FlowContent.shelves(index: ShelfIndex, t: Tx) {
    val visible = index.items.filterNot { it.hidden }
    if (visible.isEmpty()) return
    section("s-section") {
        div("s-section-head") { h2 { +t("Tus estanterías", "Your shelves") } }
        div("s-shelves") {
            visible.groupBy { it.kind }.toSortedMap().forEach { (kind, items) ->
                val active = items.count { it.stage == Stage.ACTIVE }
                val pending = items.count { it.stage == Stage.PENDING }
                val left = items.sumOf { (if (it.stage == Stage.DROPPED) 0 else it.minutesLeft ?: 0).toLong() }
                a(href = ShelfParams.visitUrl(ShelfView(dev.steamshelf.shelf.ShelfFilter(kinds = setOf(kind)))), classes = "s-shelf") {
                    attributes["data-kind"] = kind.name
                    span("s-kind") { +t.kinds(kind) }
                    strong("s-kpi") { +t.number(items.size) }
                    span("s-sub") {
                        +listOfNotNull(
                            t("$active en curso", "$active in progress").takeIf { active > 0 },
                            t("$pending pendientes", "$pending pending").takeIf { pending > 0 },
                            ("≈ " + t.duration(left)).takeIf { left > 0 },
                        ).joinToString(" · ")
                    }
                }
            }
        }
    }
}

/** A game recommendation's first reason, in the page's language where we have one. */
fun Tx.reason(rec: GameRecommendation): String =
    rec.reasons.firstOrNull()?.format()?.let { "${rec.matchPercent}% · $it" } ?: "${rec.matchPercent}%"
