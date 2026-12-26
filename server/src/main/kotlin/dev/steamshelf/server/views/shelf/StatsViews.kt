package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Activity
import dev.steamshelf.media.Stage
import dev.steamshelf.media.StatsSummary
import dev.steamshelf.media.themeLabel
import dev.steamshelf.model.GameRating
import dev.steamshelf.server.Format
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.views.PageChrome
import dev.steamshelf.server.views.statsPersonalExtras
import dev.steamshelf.server.views.emptyState
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfStats
import io.ktor.http.encodeURLParameter
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul
import dev.steamshelf.shelf.Diary
import java.time.Year
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

private val STAGE_ORDER = listOf(Stage.DONE, Stage.ACTIVE, Stage.PENDING, Stage.DROPPED)

private fun stageClass(stage: Stage) = when (stage) {
    Stage.DONE -> "st-done"
    Stage.ACTIVE -> "st-active"
    Stage.PENDING -> "st-pending"
    Stage.DROPPED -> "st-dropped"
}

fun HTML.statsPage(summary: StatsSummary, totals: ShelfStats, history: List<Activity>, chrome: PageChrome, now: Long,
    diary: Diary, year: Year?, allDiary: Boolean, known: Set<String>, personalStats: dev.steamshelf.server.views.StatsPersonalModel? = null) {
    shelfPage(Tx(chrome.locale)("Estadísticas", "Stats"), chrome, ShelfNav.STATS, "page-stats") { t ->
        div("s-wrap") {
            h1("s-display") {
                attributes["style"] = "margin:0;font-size:clamp(36px,5vw,52px);line-height:1"
                +t("Tus estanterías en números", "Your shelves in numbers")
            }
            if (personalStats != null) statsPersonalExtras(personalStats, t)
            if (summary.total == 0) {
                emptyState(t("Aún no hay estadísticas", "No stats yet"), t("Guarda títulos o sincroniza tus juegos para ver aquí tu progreso.", "Save titles or sync your games to see your progress here."))
                return@div
            }
            val done = summary.count(Stage.DONE)
            section {
                attributes["aria-label"] = t("Resumen", "Summary")
                attributes["style"] = "display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:16px"
                kpi(t("Terminados", "Completed"), t.number(done), t("${pct(done, summary.total)} % · ${summary.count(Stage.ACTIVE)} en curso", "${pct(done, summary.total)} % · ${summary.count(Stage.ACTIVE)} in progress"))
                val hours = totals.minutesSpent / 60
                kpi(t("Horas estimadas", "Estimated hours"), t.number(hours), if (hours >= 48) t("≈ ${hours / 24} días jugando, viendo y leyendo", "≈ ${hours / 24} days played, watched and read") else t("Jugando, viendo y leyendo", "Played, watched and read"))
                kpi(t("Tu nota media", "Average rating"), summary.averageRating?.let { String.format(if (t.es) Locale.forLanguageTag("es") else Locale.ENGLISH, "%.1f", it) } ?: "—",
                    if (summary.rated == 0) t("Sin valoraciones", "No ratings yet") else t("${summary.rated} valoraciones", "${summary.rated} ratings"))
                kpi(t("En la biblioteca", "In library"), t.number(summary.total), t("${summary.saved} títulos · ${summary.ownedGames} juegos", "${summary.saved} titles · ${summary.ownedGames} games"))
            }
            div("s-columns") {
                section("s-box") {
                    h2 { +t("Por categoría", "By category") }
                    div("s-row") {
                        attributes["aria-label"] = t("Leyenda", "Legend")
                        STAGE_ORDER.forEach { stage -> span("s-sub") { span("s-sw ${stageClass(stage)}"); +t.stage(stage) } }
                    }
                    summary.kinds.forEach { k ->
                        div {
                            attributes["style"] = "display:flex;flex-direction:column;gap:6px"
                            div("s-row") {
                                attributes["style"] = "justify-content:space-between"
                                a(href = ShelfParams.visitUrl(ShelfView(ShelfFilter(kinds = setOf(k.kind))))) { strong { +t.kinds(k.kind) } }
                                span("s-sub") { +t.number(k.total) }
                            }
                            div("s-bar") {
                                STAGE_ORDER.forEach { stage ->
                                    val n = k.stages[stage] ?: 0
                                    if (n > 0) span(stageClass(stage)) {
                                        attributes["style"] = "width:${"%.1f".format(Locale.ROOT, n * 100.0 / k.total)}%"
                                        attributes["title"] = "${t.kinds(k.kind)} · ${t.stage(stage)}: $n"
                                    }
                                }
                            }
                            span("s-sub") { +STAGE_ORDER.joinToString(" · ") { "${k.stages[it] ?: 0} ${t.stage(it).lowercase()}" } }
                        }
                    }
                }
                section("s-box") {
                    h2 { +t("Nota media por mes", "Average rating by month") }
                    if (summary.monthly.isEmpty()) {
                        p("s-sub") { +t("Valora títulos para ver la evolución.", "Rate titles to see how it changes.") }
                    } else {
                        val best = summary.monthly.maxBy { it.average }
                        p("s-sub") { +t("La más alta: ${t.month(best.month)} · ${fmt(best.average)}", "Highest: ${t.month(best.month)} · ${fmt(best.average)}") }
                        // Value, bar and month share a column, so a label can't drift away from its bar.
                        ol("s-cols") {
                            summary.monthly.forEach { m ->
                                li {
                                    attributes["title"] = "${t.month(m.month)} · ${fmt(m.average)} · ${m.count}"
                                    span("s-col-value") { +fmt(m.average) }
                                    span("s-col-track") {
                                        span { attributes["style"] = "height:${(m.average * 10).roundToInt().coerceIn(2, 100)}%" }
                                    }
                                    span("s-col-label") { +t.month(m.month, year = false) }
                                }
                            }
                        }
                    }
                }
            }
            diarySection(diary, year, allDiary, t)
            div("s-columns") {
                section("s-box") {
                    h2 { +t("Temas favoritos", "Favorite themes") }
                    p("s-sub") { +t("Según tus notas y lo que terminas.", "From your ratings and what you finish.") }
                    div("s-row") {
                        summary.themes.forEach { theme ->
                            a(href = "${ShelfPaths.EXPLORE}?topic=1&q=${theme.encodeURLParameter()}", classes = "s-chip") { +themeLabel(theme, chrome.locale) }
                        }
                    }
                }
                section("s-box") {
                    h2 { +t("Mejor valorados", "Top rated") }
                    ol {
                        attributes["style"] = "margin:0;padding:0;list-style:none;display:flex;flex-direction:column;gap:10px"
                        summary.topRated.forEach { entry ->
                            li {
                                strong { +(entry.rating?.let(GameRating::format) ?: "") }
                                +" "
                                a(href = ShelfPaths.title(entry.work.key)) { +entry.work.title }
                                span("s-sub") { +" · ${t.kind(entry.work.kind)}" }
                            }
                        }
                    }
                }
                section("s-box") {
                    h2 { +t("Historial", "Activity history") }
                    if (history.isEmpty()) p("s-sub") { +t("Los cambios de progreso aparecerán aquí.", "Progress updates will appear here.") }
                    ul {
                        attributes["style"] = "margin:0;padding:0;list-style:none;display:flex;flex-direction:column;gap:10px"
                        history.take(12).forEach { event ->
                            li {
                                if (event.key in known) a(href = ShelfPaths.title(event.key)) { +event.title } else strong { +event.title }
                                span("s-sub") { +" · ${event.describe(chrome.locale)} · ${Format.relativeTime(event.date, now)}" }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** "2026-08" as "Aug 2026", or "Aug" without the [year]. */
private fun Tx.month(key: String, year: Boolean = true): String {
    val month = runCatching { YearMonth.parse(key) }.getOrNull() ?: return key
    val name = month.month.getDisplayName(TextStyle.SHORT_STANDALONE, if (es) Locale.forLanguageTag("es") else Locale.ENGLISH)
    return if (year) "$name ${month.year}" else name
}

private fun FlowContent.kpi(label: String, value: String, note: String) {
    div("s-box") {
        attributes["style"] = "gap:8px"
        span("s-label") { +label }
        span("s-kpi") { +value }
        span("s-sub") { +note }
    }
}

private fun pct(part: Int, total: Int) = if (total == 0) 0 else (part * 100.0 / total).roundToInt()

private fun fmt(value: Double) = String.format(Locale.ROOT, "%.1f", value)
