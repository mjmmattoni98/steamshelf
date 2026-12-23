package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.GameLog
import dev.steamshelf.media.Kind
import dev.steamshelf.media.MAX_NOTES
import dev.steamshelf.media.NextEpisode
import dev.steamshelf.media.Run
import dev.steamshelf.media.SavedView
import dev.steamshelf.media.Stage
import dev.steamshelf.media.UpNext
import dev.steamshelf.model.GameRating
import dev.steamshelf.server.library.ShelfPage
import dev.steamshelf.server.library.ShelfParams
import dev.steamshelf.server.library.ShelfView
import dev.steamshelf.server.views.icon
import dev.steamshelf.server.views.renderFragment
import dev.steamshelf.shelf.Diary
import dev.steamshelf.shelf.DiaryEntry
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.Upcoming
import dev.steamshelf.shelf.YearReview
import dev.steamshelf.shelf.count
import dev.steamshelf.shelf.logState
import dev.steamshelf.shelf.nextStep
import dev.steamshelf.shelf.open
import io.ktor.http.encodeURLParameter
import kotlinx.html.*
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private val Tx.javaLocale: Locale get() = if (es) Locale.forLanguageTag("es") else Locale.ENGLISH

fun localDate(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()

fun Tx.date(date: LocalDate): String = date.format(DateTimeFormatter.ofPattern(if (es) "d MMM yyyy" else "MMM d, yyyy", javaLocale))

/** "S2 · E6 · Fri 25 Dec". */
fun Tx.airs(next: NextEpisode, kind: Kind): String {
    val day = localDate(next.airs).format(DateTimeFormatter.ofPattern(if (es) "EEE d MMM" else "EEE, MMM d", javaLocale))
    return (if (kind == Kind.SERIES) this("T", "S") + "${next.season} · E${next.episode}" else this("Ep. ", "Ep ") + next.episode) + " · $day"
}

/** What a tap on [step] says it does. */
fun Tx.step(item: ShelfItem, step: LogStep): String = when (step.action) {
    LogAction.EPISODES -> if (step.count > 1) this("Vistos ${step.count} episodios", "Watched ${step.count} episodes") else
        item.entry?.upcoming?.let { (season, episode) ->
            if (item.kind == Kind.SERIES) this("Visto T$season · E$episode", "Watched S$season · E$episode") else this("Visto el $episode", "Watched ep $episode")
        } ?: this("Visto", "Watched")
    LogAction.PAGES -> this("Leídas ${step.count} páginas", "Read ${step.count} pages")
    LogAction.PAGE -> this("Guardar página", "Save page")
    LogAction.FINISH -> when (item.kind) {
        Kind.MOVIE -> this("Vista", "Watched")
        Kind.BOOK -> this("Leído", "Finished")
        else -> this("Terminado", "Finished")
    }
    LogAction.AGAIN -> when (item.kind) {
        Kind.MOVIE -> this("Vista otra vez", "Watched again")
        Kind.BOOK -> this("Volver a leer", "Read again")
        Kind.GAME -> this("Volver a jugar", "Play again")
        else -> this("Volver a ver", "Watch again")
    }
}

/** Posts one log step. With htmx the closest `[data-log]` is replaced by its new state; without, the page reloads. */
fun FlowContent.logForm(item: ShelfItem, step: LogStep, t: Tx, view: String, classes: String = "s-btn") {
    form(action = "/log", method = FormMethod.post, classes = "s-log") {
        logRequest(item, step.action, view)
        input(InputType.hidden, name = "count") { value = step.count.toString() }
        button(type = ButtonType.submit, classes = classes) {
            icon("check")
            +t.step(item, step)
            span("sr-only") { +": ${item.title}" }
        }
    }
}

internal const val TITLE_VIEW = "title"

private fun FORM.logRequest(item: ShelfItem, action: LogAction, view: String) {
    // On a title's own page everything can change, so that one reloads.
    if (view != TITLE_VIEW) {
        attributes["hx-post"] = "/log"
        attributes["hx-target"] = "closest [data-log]"
        attributes["hx-select"] = "[data-log]"
        attributes["hx-swap"] = "outerHTML"
        attributes["hx-disabled-elt"] = "find button"
    }
    input(InputType.hidden, name = "key") { value = item.key }
    input(InputType.hidden, name = "do") { value = action.name }
    input(InputType.hidden, name = "at") { value = item.logState }
    input(InputType.hidden, name = "view") { value = view }
}

/** "I'm on page __" for a book, with what it is now filled in. */
fun FlowContent.pageForm(item: ShelfItem, t: Tx, view: String) {
    val entry = item.entry ?: return
    val fieldId = "page-$view-${item.key}"
    form(action = "/log", method = FormMethod.post, classes = "s-log") {
        logRequest(item, LogAction.PAGE, view)
        label {
            attributes["for"] = fieldId
            +(if (entry.percent) "%" else t("Página", "Page"))
            span("sr-only") { +" · ${item.title}" }
        }
        input(InputType.number, name = "count") {
            id = fieldId
            min = "0"
            max = if (entry.percent) "100" else entry.work.total?.toString() ?: "100000"
            value = entry.progress.toString()
            required = true
            attributes["inputmode"] = "numeric"
            attributes["enterkeyhint"] = "done"
        }
        button(type = ButtonType.submit, classes = "s-btn") { +t("Guardar", "Save") }
    }
}

/** The controls that fit [item] now; nothing for what only its own page can say. */
fun FlowContent.quickLog(item: ShelfItem, t: Tx, view: String) {
    val step = item.nextStep
    if (step != null) logForm(item, step, t, view)
    else if (item.kind == Kind.BOOK && item.entry != null && item.stage == Stage.ACTIVE) pageForm(item, t, view)
    // The line above already says it is up to date.
    else if (item.entry?.caughtUp == true) item.entry?.work?.next?.let { span("s-sub") { +t("Próximo: ", "Next: "); +t.airs(it, item.kind) } }
}

/** A card in “Pick up where you left off”; after a log it comes back with its new state. */
fun FlowContent.continueCard(item: ShelfItem, t: Tx, lazy: Boolean) {
    div("s-card s-continue") {
        attributes["data-kind"] = item.kind.name
        attributes["data-log"] = ""
        a(href = ShelfPaths.title(item.key)) {
            cover(item, lazy = lazy, wide = true, progress = true, badge = t.kind(item.kind))
            span("s-name") { +item.title }
            span("s-meta") { +t.progressLine(item) }
        }
        if (item.stage == Stage.DONE) finishedNote(item, t) else quickLog(item, t, "continue")
    }
}

/** What takes a card's place after a log from it. */
fun loggedFragment(item: ShelfItem, plan: Boolean, t: Tx, saved: Boolean = true): String = renderFragment {
    div {
        if (plan) div("s-plan-card") {
            attributes["data-kind"] = item.kind.name
            attributes["data-log"] = ""
            div("s-plan") {
                div("s-plan-text") {
                    strong { a(href = ShelfPaths.title(item.key)) { +item.title } }
                    span("s-sub") { +t.progressLine(item) }
                    if (item.stage == Stage.DONE) finishedNote(item, t) else if (saved) p("s-log s-sub") { icon("check-circle"); +t("Guardado", "Saved") }
                }
            }
        } else continueCard(item, t, lazy = false)
    }
}

/** Just finished: the moment to rate it. */
fun FlowContent.finishedNote(item: ShelfItem, t: Tx) {
    p("s-log s-sub") {
        icon("check-circle")
        +t("Terminado. ", "Finished. ")
        if (item.rating == null) a(href = ShelfPaths.title(item.key)) { +t("Ponle nota", "Rate it") }
    }
}

fun FlowContent.upNextLane(next: List<UpNext>, index: ShelfIndex, t: Tx, revision: Long) {
    if (next.isEmpty()) return
    section("s-section") {
        div("s-section-head") {
            h2 { +t("Sigue tus sagas", "Continue your sagas") }
            span("s-sub") { +t("Lo siguiente a lo último que terminaste", "What comes after the last one you finished") }
        }
        ul("s-lane") {
            next.forEach { li { upNextCard(it, index, t, revision) } }
        }
    }
}

private fun FlowContent.upNextCard(next: UpNext, index: ShelfIndex, t: Tx, revision: Long) {
    val saved = index[next.work.key]
    val item = saved ?: ShelfItem.of(Entry(next.work))
    div("s-card") {
        attributes["data-kind"] = item.kind.name
        div("s-card-main") {
            val body: FlowContent.() -> Unit = {
                cover(item, badge = t("${next.done} de ${next.total}", "${next.done} of ${next.total}"))
                span("s-name") { +(next.position?.let { "$it. " }.orEmpty() + item.title) }
                span("s-meta") { +(next.saga.ifEmpty { t("Después de ", "After ") + next.after }) }
            }
            if (saved != null) a(href = ShelfPaths.title(item.key)) { body() }
            else a(href = "${ShelfPaths.EXPLORE}?q=${next.work.title.encodeURLParameter()}&kind=${next.work.kind.name}") { body() }
        }
        div("s-row") {
            if (saved == null) form(action = "/next", method = FormMethod.post) {
                input(InputType.hidden, name = "key") { value = next.work.key }
                input(InputType.hidden, name = "do") { value = "save" }
                button(type = ButtonType.submit, classes = "s-btn") {
                    icon("plus")
                    +t("Guardar", "Save")
                    span("sr-only") { +": ${item.title}" }
                }
            }
            form(action = "/next", method = FormMethod.post) {
                input(InputType.hidden, name = "key") { value = next.work.key }
                input(InputType.hidden, name = "do") { value = "dismiss" }
                input(InputType.hidden, name = "revision") { value = revision.toString() }
                button(type = ButtonType.submit, classes = "icon-btn") {
                    val label = t("No sugerir ${item.title}", "Don't suggest ${item.title}")
                    attributes["title"] = label
                    attributes["aria-label"] = label
                    icon("x")
                }
            }
        }
    }
}

fun FlowContent.upcomingLane(upcoming: List<Upcoming>, t: Tx, now: Long) {
    if (upcoming.isEmpty()) return
    section("s-section") {
        div("s-section-head") { h2 { +t("Próximos episodios", "Coming up") } }
        ul("s-rows") {
            upcoming.forEach { up ->
                li {
                    attributes["data-kind"] = up.item.kind.name
                    div("s-thumb") { cover(up.item) }
                    div("s-info") {
                        a(href = ShelfPaths.title(up.item.key)) { +up.item.title }
                        span("s-sub") {
                            +listOfNotNull(up.next?.let { t.airs(it, up.item.kind) },
                                t("${up.unseen} sin ver", "${up.unseen} not watched").takeIf { up.unseen > 0 }).joinToString(" · ")
                        }
                    }
                    up.next?.let { next ->
                        val days = (localDate(next.airs).toEpochDay() - localDate(now).toEpochDay()).toInt()
                        note(when (days) { 0 -> t("Hoy", "Today"); 1 -> t("Mañana", "Tomorrow"); else -> t("En $days días", "In $days days") })
                    } ?: note(t("Episodios nuevos", "New episodes"))
                }
            }
        }
    }
}

// ---- Saved views in the Library ----

fun FlowContent.savedViews(page: ShelfPage, views: List<SavedView>, index: ShelfIndex, t: Tx) {
    div("s-row s-views") {
        id = "shelf-views"
        viewChips(page, views, index, t, oob = false)
        details("om-expandable") {
            summary("s-chip") { icon("plus"); +t("Guardar esta vista", "Save this view") }
            // This is inside the filter form, and a form can't hold another: `form` says which one each control is for.
            div("s-box") {
                div("s-row") {
                    label {
                        attributes["for"] = "view-name"
                        +t("Nombre", "Name")
                    }
                    input(InputType.text, name = "name") {
                        id = "view-name"
                        attributes["form"] = "save-view"
                        required = true
                        maxLength = "60"
                        attributes["autocomplete"] = "off"
                    }
                    button(type = ButtonType.submit, classes = "s-btn primary") { attributes["form"] = "save-view"; +t("Guardar vista", "Save view") }
                }
                p("s-sub") { +t("Guarda los filtros, la búsqueda y el orden de ahora. El mismo nombre la sustituye.", "Keeps the filters, search and order you have now. The same name replaces it.") }
                views.forEach { view ->
                    div("s-row") {
                        span { +view.name }
                        button(type = ButtonType.submit, name = "id", classes = "s-btn danger") {
                            attributes["form"] = "delete-view"
                            value = view.id
                            +t("Eliminar", "Delete")
                            span("sr-only") { +" ${view.name}" }
                        }
                    }
                }
            }
        }
    }
}

/** Apart from the rest, so a filter change can mark another view without touching a name being typed. */
fun FlowContent.viewChips(page: ShelfPage, views: List<SavedView>, index: ShelfIndex, t: Tx, oob: Boolean) {
    div("s-view-chips") {
        id = "shelf-view-chips"
        if (oob) attributes["hx-swap-oob"] = "true"
        views.forEach { view ->
            val state = view.open()
            if (state == null) note(view.name + t(" (hecha con una versión más nueva)", " (made with a newer version)"))
            else a(href = ShelfParams.url(ShelfView(state.filter, state.sort, page.view.layout, state.query)), classes = "s-chip") {
                if (state.filter == page.view.filter && state.query == page.view.query && state.sort == page.view.sort) attributes["aria-current"] = "true"
                icon("bookmark")
                +view.name
                span("s-sub") { +state.count(index, page.lists).toString() }
            }
        }
    }
}

// ---- Title pages: dates, earlier times and length ----

private fun FlowContent.dateField(name: String, caption: String, time: Long?, form: String?) {
    label("om-field") {
        span { +caption }
        input(InputType.date, name = name) {
            if (form != null) attributes["form"] = form
            value = time?.let { localDate(it).toString() }.orEmpty()
            max = LocalDate.now().plusDays(1).toString()
        }
    }
}

/** The two dates, for the tracking form and the game's. */
internal fun FlowContent.dateFields(started: Long?, finished: Long?, kind: Kind, t: Tx, form: String? = null) {
    if (kind != Kind.MOVIE) dateField("started", t("Empezado", "Started"), started, form)
    dateField("finished", if (kind == Kind.MOVIE) t("Vista el", "Watched on") else t("Terminado", "Finished"), finished, form)
}

fun Tx.times(started: Long?, finished: Long?, runs: List<Run>): String? {
    val now = when {
        finished != null && started != null -> "${date(localDate(started))} – ${date(localDate(finished))}"
        finished != null -> date(localDate(finished))
        started != null -> this("desde el ", "since ") + date(localDate(started))
        else -> null
    }
    val before = runs.size.takeIf { it > 0 }?.let { n ->
        val dates = runs.mapNotNull { it.finished }.joinToString { date(localDate(it)) }
        this("antes: $n ${if (n == 1) "vez" else "veces"}", "before: $n ${if (n == 1) "time" else "times"}") + if (dates.isEmpty()) "" else " ($dates)"
    }
    return listOfNotNull(now, before).joinToString(" · ").ifEmpty { null }
}

/** What the catalog doesn't know or has wrong. Titles added by hand can be edited whole. */
fun FlowContent.detailsForm(entry: Entry, revision: Long, t: Tx) {
    val work = entry.work
    val byHand = work.key.startsWith("manual-")
    form(action = "/titles/${work.key}/details", method = FormMethod.post, classes = "om-form") {
        attributes["aria-label"] = t("Datos de ${work.title}", "Details of ${work.title}")
        input(InputType.hidden, name = "revision") { value = revision.toString() }
        fun text(name: String, caption: String, current: String, type: InputType = InputType.text, hint: String? = null, limit: Int = 300) = label("om-field") {
            span { +caption }
            input(type, name = name) {
                value = current
                if (type == InputType.number) min = "1" else maxLength = limit.toString()
                if (name == "title") required = true
            }
            if (hint != null) small("s-sub") { +hint }
        }
        if (byHand) {
            text("title", t("Título", "Title"), work.title)
            text("by", if (work.kind == Kind.BOOK) t("Autoría", "Author") else t("Dirección o estudio", "Director or studio"), work.by)
            text("year", t("Año", "Year"), work.year?.toString().orEmpty())
            text("genres", t("Géneros, separados por comas", "Genres, separated by commas"), work.genres.joinToString())
        }
        when (work.kind) {
            Kind.BOOK -> text("total", t("Páginas", "Pages"), work.total?.toString().orEmpty(), InputType.number)
            Kind.MOVIE, Kind.GAME -> text("minutes", t("Duración en minutos", "Length in minutes"), work.minutes?.toString().orEmpty(), InputType.number)
            Kind.SERIES, Kind.ANIME -> {
                text("minutes", t("Minutos por episodio", "Minutes an episode"), work.minutes?.toString().orEmpty(), InputType.number)
                text("total", t("Episodios", "Episodes"), if (work.seasons.isNotEmpty()) work.seasons.joinToString(", ") else work.total?.toString().orEmpty(),
                    hint = if (work.kind == Kind.SERIES) t("De cada temporada, separados por comas: 9, 10", "In each season, separated by commas: 9, 10") else null)
            }
        }
        if (byHand) {
            text("image", t("Portada (dirección https)", "Cover (https address)"), work.image.orEmpty(), InputType.url, limit = 1024)
            label("om-field om-expand") {
                span { +t("Descripción", "Description") }
                textArea { name = "description"; maxLength = "2000"; +work.description }
            }
        }
        button(type = ButtonType.submit, classes = "btn primary") { +t("Guardar datos", "Save details") }
        if (!byHand && (work.ownLength || work.ownMinutes)) button(type = ButtonType.submit, name = "reset", classes = "btn") {
            value = "1"
            +t("Volver a los datos del catálogo", "Go back to the catalog's")
        }
    }
}

/**
 * Notes and dates of an owned game. Changing its status or rating redraws the dates, which it may set, and leaves the
 * notes being written alone; both are sent together.
 */
fun FlowContent.gameJournal(appId: Int, title: String, log: GameLog, finished: Boolean, revision: Long, t: Tx) {
    val formId = "game-journal"
    section("card") {
        h2 { +t("Notas y fechas", "Notes and dates") }
        div("om-form") {
            id = "game-journal-dates"
            input(InputType.hidden, name = "revision") { attributes["form"] = formId; value = revision.toString() }
            dateFields(log.started, log.finished, Kind.GAME, t, formId)
            t.times(log.started, log.finished, log.runs)?.let { p("s-sub") { +it } }
            if (finished) form(action = "/games/$appId/again", method = FormMethod.post) {
                button(type = ButtonType.submit, classes = "btn") { icon("refresh"); +t("Volver a jugarlo", "Play it again") }
            }
        }
        form(action = "/games/$appId/journal", method = FormMethod.post, classes = "om-form") {
            id = formId
            attributes["aria-label"] = t("Notas y fechas de $title", "Notes and dates of $title")
            label("om-field om-expand") {
                span { +t("Notas privadas", "Private notes") }
                textArea { name = "notes"; maxLength = "$MAX_NOTES"; +log.notes }
                small("s-sub") { +t("Opciones de lanzamiento, mods, dónde lo dejaste… No se envían a ninguna IA.", "Launch options, mods, where you left off… Never sent to any AI.") }
            }
            button(type = ButtonType.submit, classes = "btn primary") { +t("Guardar", "Save") }
        }
    }
}

// ---- Diary and year in review ----

private const val DIARY_PAGE = 60

fun FlowContent.diarySection(diary: Diary, year: Year?, all: Boolean, t: Tx) {
    section("s-section") {
        id = "diary"
        div("s-section-head") {
            h2 { +t("Diario", "Diary") }
            nav("s-row") {
                attributes["aria-label"] = t("Año", "Year")
                (listOf(null) + diary.years).forEach { option ->
                    a(href = "${ShelfPaths.STATS}${option?.let { "?year=$it" }.orEmpty()}#diary", classes = "s-chip") {
                        if (option == year) attributes["aria-current"] = "true"
                        +(option?.toString() ?: t("Todos los años", "All years"))
                    }
                }
            }
        }
        if (diary.entries.isEmpty()) p("s-sub") {
            +t("Cuando termines algo quedará aquí con su fecha.", "What you finish will be kept here with its date.")
        }
        if (year != null) yearReview(diary.review(year), t)
        val entries = diary.of(year)
        val shown = if (all) entries else entries.take(DIARY_PAGE)
        shown.groupBy { java.time.YearMonth.from(it.date) }.forEach { (month, finished) ->
            div("s-diary-month") {
                h3 { +"${month.month.getDisplayName(TextStyle.FULL_STANDALONE, t.javaLocale).replaceFirstChar(Char::titlecase)} ${month.year}" }
                ol("s-rows") { finished.forEach { li { diaryRow(it, t) } } }
            }
        }
        if (shown.size < entries.size) a(href = "${ShelfPaths.STATS}?all=1${year?.let { "&year=$it" }.orEmpty()}#diary", classes = "s-btn") {
            +t("Ver los ${entries.size}", "Show all ${entries.size}")
        }
        if (year == null && diary.undated > 0) p("s-sub") {
            +t("${diary.undated} títulos terminados no tienen fecha. Puedes ponerla en la ficha de cada uno.", "${diary.undated} finished titles have no date. You can set it on each title's page.")
        }
    }
}

private fun ordinal(n: Int) = n.toString() + when {
    n % 100 in 11..13 -> "th"
    n % 10 == 1 -> "st"
    n % 10 == 2 -> "nd"
    n % 10 == 3 -> "rd"
    else -> "th"
}

private fun LI.diaryRow(entry: DiaryEntry, t: Tx) {
    val item = entry.item
    attributes["data-kind"] = item.kind.name
    span("s-rank s-day") {
        attributes["aria-hidden"] = "true"
        +entry.date.dayOfMonth.toString()
    }
    div("s-thumb") { cover(item) }
    div("s-info") {
        a(href = ShelfPaths.title(item.key)) { +item.title }
        span("s-sub") {
            +listOfNotNull(t.kind(item.kind), t.date(entry.date), entry.days?.takeIf { it > 1 }?.let { t("$it días", "$it days") },
                t("${entry.time}.ª vez", ordinal(entry.time) + " time").takeIf { entry.again }).joinToString(" · ")
        }
    }
    item.rating?.let { span("s-sub") { +"★ ${GameRating.format(it)}" } }
}

private fun FlowContent.yearReview(review: YearReview, t: Tx) {
    div("s-columns") {
        div("s-box") {
            h3 { +t("Tu ${review.year}", "Your ${review.year}") }
            div("s-facts") {
                fact(t("Terminados", "Finished"), t.number(review.finished))
                if (review.minutes > 0) fact(t("Tiempo", "Time"), t.duration(review.minutes))
                if (review.pages > 0) fact(t("Páginas", "Pages"), t.number(review.pages))
                review.averageRating?.let { fact(t("Nota media", "Average rating"), String.format(t.javaLocale, "%.1f", it)) }
                if (review.again > 0) fact(t("Repetidos", "Again"), t.number(review.again))
            }
            p("s-sub") { +review.byKind.entries.joinToString(" · ") { (kind, count) -> "${t.kinds(kind)}: $count" } }
            review.longest?.let {
                p("s-sub") {
                    +t("Lo más largo: ", "Longest: ")
                    a(href = ShelfPaths.title(it.item.key)) { +it.item.title }
                    +" (${t.duration(it.item.minutesToFinish ?: 0)})"
                }
            }
            if (review.best.isNotEmpty()) {
                h4 { +t("Lo que más te gustó", "What you liked most") }
                ol("s-plain") {
                    review.best.forEach { li { strong { +GameRating.format(it.item.rating!!) }; +" "; a(href = ShelfPaths.title(it.item.key)) { +it.item.title } } }
                }
            }
        }
        div("s-box") {
            h3 { +t("Terminados por mes", "Finished by month") }
            val most = review.months.maxOf { (_, kinds) -> kinds.values.sum() }.coerceAtLeast(1)
            ol("s-cols s-year") {
                review.months.forEach { (month, kinds) ->
                    val total = kinds.values.sum()
                    val name = month.month.getDisplayName(TextStyle.FULL_STANDALONE, t.javaLocale)
                    li {
                        attributes["title"] = "$name: $total" + if (total == 0) "" else kinds.entries.joinToString(prefix = " (", postfix = ")") { (kind, n) -> "${t.kinds(kind)} $n" }
                        span("s-col-value") { +(if (total == 0) "\u00A0" else total.toString()) }
                        span("s-col-track") {
                            // One colour per category, as on their covers; the text above and the title say the numbers.
                            span("s-col-stack") {
                                attributes["style"] = "height:${total * 100 / most}%"
                                kinds.forEach { (kind, n) -> span { attributes["data-kind"] = kind.name; attributes["style"] = "flex-grow:$n" } }
                            }
                        }
                        span("s-col-label") {
                            attributes["aria-label"] = name
                            +month.month.getDisplayName(TextStyle.NARROW_STANDALONE, t.javaLocale)
                        }
                    }
                }
            }
            div("s-row") { review.byKind.keys.forEach { kind -> span("s-sub") { attributes["data-kind"] = kind.name; span("s-sw s-sw-kind"); +t.kinds(kind) } } }
        }
    }
}

/** The date a form sent for [name]: the same instant while the day is the same, midday UTC for a new one. */
internal fun postedDate(value: String?, before: Long?): Long? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    val date = requireNotNull(runCatching { LocalDate.parse(text) }.getOrNull()) { "Enter a valid date." }
    if (before != null && localDate(before) == date) return before
    return date.atTime(12, 0).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
}
