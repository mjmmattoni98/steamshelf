package dev.steamshelf.server.views

import dev.steamshelf.media.*
import dev.steamshelf.media.Section
import dev.steamshelf.model.GameRating
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.dateFields
import dev.steamshelf.server.views.shelf.postedDate
import dev.steamshelf.server.views.shelf.expandableText
import io.ktor.http.encodeURLParameter
import kotlinx.html.*
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

data class TrackingDraft(
    val stage: String,
    val progress: String,
    val season: String,
    val rating: String,
    val notes: String,
    val percent: Boolean,
    /** Null when the form had no such field, which isn't the same as an emptied one. */
    val started: String? = null,
    val finished: String? = null,
)

private fun FlowContent.hidden(key: String, data: Any) = input(InputType.hidden, name = key) { value = data.toString() }

private fun FlowContent.field(key: String, caption: String, current: String, options: List<Pair<String, String>>) {
    label("om-field") {
        span { +caption }
        select { name = key
            options.forEach { (id, text) -> option { value = id; selected = current == id; +text } }
        }
    }
}

private fun FlowContent.action(v: View, op: Operation, key: String = "", listId: String = "",
                               content: FORM.() -> Unit) {
    form(action = "/media/change", method = FormMethod.post, classes = "om-form") {
        hidden("op", op)
        hidden("revision", v.shelf.revision)
        if (key.isNotEmpty()) hidden("key", key)
        if (listId.isNotEmpty()) hidden("list", listId)
        if (v.detail != null) hidden("detail", "1")
        content()
    }
}

/** The "add manually" form, for Explore. */
internal fun FlowContent.mediaManualForm(v: View, locale: MediaLocale) = manualForm(v, locale)

/** A /media/change form, for the title page. */
internal fun FlowContent.mediaAction(v: View, op: Operation, key: String = "", listId: String = "", content: FORM.() -> Unit) =
    action(v, op, key, listId, content)

/** The tracking form (status, progress, rating, notes, remove), for the title page. */
internal fun FlowContent.mediaTrackingForm(v: View, w: Work, current: Entry?, locale: MediaLocale, draft: TrackingDraft? = null) =
    trackingForm(v, w, current, locale, draft)

private fun FlowContent.submit(text: String, style: String = "") {
    button(type = ButtonType.submit, classes = "btn $style") { +text }
}

private fun kindsFor(locale: MediaLocale) = Kind.entries.map { it.name to it.label(locale) }
private fun stagesFor(locale: MediaLocale) = Stage.entries.map { it.name to it.label(locale) }

private const val DEFAULT_REVIEW_PAGE_LIMIT = 20

private fun FlowContent.manualForm(v: View, locale: MediaLocale) {
    val es = locale == MediaLocale.ES
    details("om-manual") {
        summary { +(if (es) "Añadir manualmente" else "Add manually") }
        action(v, Operation.SAVE) {
            hidden("manual", "1")
            field("kind", if (es) "Categoría" else "Category", v.browse.kind?.name ?: "BOOK", kindsFor(locale))
            label("om-field") { span { +(if (es) "Título" else "Title") }; input(name = "title") { required = true; maxLength = "300"; value = v.browse.query } }
            label("om-field") { span { +(if (es) "Año" else "Year") }; input(InputType.number, name = "year") {} }
            label("om-field") { span { +(if (es) "Géneros" else "Genres") }; input(name = "genres") { placeholder = if (es) "Drama, historia" else "Drama, history" } }
            submit(if (es) "Añadir" else "Add")
        }
    }
}

data class TranslationViewData(val reviewId: String, val sourceLabel: String, val text: String)

fun FlowContent.opinionPanel(
    v: View, filters: Filters, locale: MediaLocale = MediaLocale.ES, showAllReviews: Boolean = false,
    translation: TranslationViewData? = null,
) {
    val es = locale == MediaLocale.ES
    val w = requireNotNull(v.detail).work
    val sources = "/settings/integrations?work=${v.browse.key.encodeURLParameter()}"
    val scores = v.results.scores
    v.results.warnings.forEach { p("om-alert") { attributes["role"] = "alert"; +it } }
    div("om-columns") {
        aside("om-ratings") {
            h2 { +(if (es) "Valoraciones" else "Ratings") }
            if (scores.isEmpty() && !v.loadingOpinions) p("om-subtle") {
                +(if (es) "Todavía no hay puntuaciones para esta obra." else "No ratings available for this title yet.")
            }
            for (critic in listOf(false, true)) {
                val group = scores.filter { it.critic == critic }
                if (group.isEmpty()) continue
                section("om-box") {
                    h3 {
                        icon(if (critic) "star" else "users")
                        +if (critic) (if (es) "Crítica especializada" else "Critics") else (if (es) "Comunidad" else "Community")
                    }
                    group.forEach { score ->
                        div("om-score") {
                            div {
                                strong { +score.label(locale).substringBefore(" · ") }
                                span { +score.source }
                            }
                            progress {
                                attributes["value"] = score.value.toString()
                                attributes["max"] = score.scale.toString()
                                attributes["aria-label"] = score.source
                            }
                            score.votes?.let { small { +(if (es) "$it votos" else "$it votes") } }
                        }
                    }
                }
            }
            if ("MDBList" in v.results.providers) a("https://mdblist.com/") { +"Data via MDBList" }
        }
        section("om-reviews") {
            id = "opiniones"
            if (v.loadingOpinions) {
                h2 { +(if (es) "Opiniones" else "Reviews") }
                p("om-subtle") { +(if (es) "Actualizando valoraciones y opiniones…" else "Loading ratings and reviews…") }
                a("/media?key=${v.browse.key.encodeURLParameter()}&opinions=1#opiniones", classes = "om-ai-link") {
                    +(if (es) "Cargar opiniones" else "Load reviews")
                }
                return@section
            }
            h2 { +(if (es) "Opiniones " else "Reviews "); span("om-count") { +v.results.reviews.size.toString() } }
            if (v.results.reviews.isEmpty()) {
                div("om-box om-empty") {
                    icon("users", "icon om-empty-icon")
                    div {
                        h3 {
                            +if (v.results.needsComments(w)) {
                                if (es) "Activa los comentarios" else "Enable reviews"
                            } else {
                                if (es) "Sin opiniones disponibles" else "No reviews available"
                            }
                        }
                        p { +v.results.noReviews(w, locale) }
                        if (v.results.needsBookReviews(w)) div("om-links") {
                            a("$sources#hardcover", classes = "btn primary") {
                                icon("settings"); +(if (es) "Conectar Hardcover" else "Connect Hardcover")
                            }
                        }
                        if (w.kind in listOf(Kind.MOVIE, Kind.SERIES) && !w.key.startsWith("manual-")) div("om-links") {
                            if (v.results.needsComments(w)) a(sources, classes = "btn primary") {
                                icon("settings"); +(if (es) "Conectar TMDB o Trakt" else "Connect TMDB or Trakt")
                            } else a(sources, classes = "btn") { +(if (es) "Revisar conexiones" else "Review connections") }
                            w.imdbReviews?.let { a(it, target = "_blank") {
                                rel = "noopener noreferrer"
                                +(if (es) "Leer opiniones en IMDb" else "Read reviews on IMDb")
                                icon("external")
                            } }
                        }
                    }
                }
            } else {
                if (v.results.canAnalyze) form(action = "/media/analyze#opiniones", method = FormMethod.post, classes = "om-form") {
                    hidden("key", v.browse.key)
                    button(type = ButtonType.submit, classes = "btn") {
                        attributes["data-ai-submit"] = "1"
                        icon("sparkles"); +(if (es) "Analizar opiniones con IA" else "Analyze reviews with AI")
                    }
                    small {
                        +(if (es) "Se enviarán las opiniones habilitadas y tus temas favoritos a ${v.results.aiProvider}."
                        else "Enabled review excerpts and your favorite themes will be sent to ${v.results.aiProvider}.")
                    }
                } else a(sources, classes = "om-ai-link") {
                    icon("sparkles")
                    +if (v.results.modelAvailable) {
                        if (es) "Revisar permisos de análisis" else "Review analysis permissions"
                    } else {
                        if (es) "Configurar resúmenes con IA" else "Configure AI summaries"
                    }
                }
                v.results.analysis?.let {
                    article("om-box om-opinion") {
                        h3 { +(if (es) "Análisis asistido por IA" else "AI-assisted summary") }
                        p { +it }
                    }
                }
                reviewList(v.results.reviews, filters, v.browse.key, locale, showAllReviews, canTranslate = v.results.modelAvailable, translation = translation)
            }
        }
    }
}

private fun FlowContent.trackingForm(v: View, w: Work, current: Entry?, locale: MediaLocale, draft: TrackingDraft? = null) {
    val es = locale == MediaLocale.ES
    h3 { +(if (es) "Mi seguimiento" else "My tracking") }
    action(v, Operation.SAVE, v.browse.key) {
        field("stage", if (es) "Estado" else "Status", draft?.stage ?: current?.stage?.name ?: "PENDING", stagesFor(locale))
        if (w.kind == Kind.SERIES) label("om-field") {
            span { +(if (es) "Temporada" else "Season") }
            input(InputType.number, name = "season") { min = "1"; value = draft?.season ?: (current?.season ?: 1).toString() }
        }
        if (w.kind == Kind.BOOK) field(
            "percent",
            if (es) "Unidad" else "Unit",
            if (draft?.percent ?: (current?.percent == true)) "1" else "0",
            listOf("0" to (if (es) "Página" else "Page"), "1" to (if (es) "Porcentaje" else "Percentage")),
        )
        w.kind.progressLabel(locale)?.let { unit ->
            label("om-field") {
                span { +if (w.kind == Kind.BOOK) (if (es) "Progreso" else "Progress") else unit }
                input(InputType.number, name = "progress") { min = "0"; value = draft?.progress ?: (current?.progress ?: 0).toString() }
            }
        }
        field(
            "rating",
            if (es) "Mi nota" else "My rating",
            draft?.rating ?: current?.rating?.toString().orEmpty(),
            listOf("" to (if (es) "Sin nota" else "Unrated")) + GameRating.VALUES.map { it.toString() to GameRating.format(it) },
        )
        fun draftDate(text: String?, saved: Long?) = if (text == null) saved else runCatching { postedDate(text, saved) }.getOrNull()
        dateFields(draftDate(draft?.started, current?.started), draftDate(draft?.finished, current?.finished), w.kind, Tx(locale))
        label("om-field om-expand") {
            span { +(if (es) "Notas privadas" else "Private notes") }
            textArea { name = "notes"; maxLength = "2000"; +(draft?.notes ?: current?.notes.orEmpty()) }
        }
        submit(if (es) "Guardar" else "Save", "primary")
    }
    if (current != null) details {
        summary { +(if (es) "Quitar de la biblioteca" else "Remove from library") }
        action(v, Operation.REMOVE, w.key) {
            submit(if (es) "Confirmar retirada de la biblioteca y las listas" else "Confirm removal from library and collections", "danger small")
        }
    }
}

private fun FlowContent.reviewList(
    reviews: List<Review>,
    f: Filters,
    key: String,
    locale: MediaLocale,
    showAll: Boolean = false,
    canTranslate: Boolean = false,
    translation: TranslationViewData? = null,
) {
    val es = locale == MediaLocale.ES
    form(action = "/media#opiniones", method = FormMethod.get, classes = "om-form om-box") {
        hidden("key", key)
        field("source", if (es) "Fuente" else "Source", f.source, listOf("" to (if (es) "Todas" else "All")) + reviews.map { it.source }.distinct().map { it to it })
        field("language", if (es) "Idioma" else "Language", f.language, listOf("" to (if (es) "Todos" else "All")) + reviewLanguages(reviews, locale))
        field(
            "opinion",
            if (es) "Valoración" else "Sentiment",
            f.opinion,
            listOf(
                "" to (if (es) "Todas" else "All"),
                "good" to (if (es) "Positivas" else "Positive"),
                "mixed" to (if (es) "Intermedias" else "Mixed"),
                "bad" to (if (es) "Negativas" else "Negative"),
            ),
        )
        field(
            "sort",
            if (es) "Orden" else "Sort",
            f.sort,
            listOf(
                "" to (if (es) "Destacadas" else "Highlights"),
                "helpful" to (if (es) "Más útiles" else "Most helpful"),
                "date" to (if (es) "Recientes" else "Newest"),
                "rating" to (if (es) "Mejor nota" else "Highest rated"),
            ),
        )
        label { input(InputType.checkBox, name = "spoilers") { value = "1"; checked = f.spoilers }; +(if (es) " Mostrar spoilers" else " Show spoilers") }
        submit(if (es) "Filtrar" else "Filter")
    }
    val shown = f.filter(reviews)
    p {
        +(if (es) "${shown.size} de ${reviews.size} opiniones · Solo se ocultan los spoilers identificados."
        else "${shown.size} of ${reviews.size} reviews · Only tagged spoilers are hidden.")
    }
    if (shown.isEmpty()) a("/media?key=${key.encodeURLParameter()}#opiniones", classes = "btn") {
        +(if (es) "Limpiar filtros" else "Clear filters")
    }
    val displayed = if (showAll) shown else shown.take(DEFAULT_REVIEW_PAGE_LIMIT)
    displayed.forEach { r ->
        article("om-box om-opinion") {
            a(r.link, target = "_blank") { rel = "noopener noreferrer"; +r.label(locale) }
            if (r.spoiler) strong { +" · Spoiler" }
            if (translation != null && translation.reviewId == r.stableReviewId()) {
                details {
                    open = true
                    summary { +(if (es) "Traducción · ${translation.sourceLabel} (el original sigue abajo)" else "Translation · ${translation.sourceLabel} (original below)") }
                    p { +translation.text }
                }
            }
            expandableText(r.text, 640, Tx(locale))
            if (canTranslate) {
                form(action = "/titles/translate", method = FormMethod.post) {
                    input(InputType.hidden, name = "key") { this.value = key }
                    input(InputType.hidden, name = "review_id") { this.value = r.stableReviewId() }
                    submit(if (es) "Traducir esta opinión" else "Translate this review", "ghost small")
                }
            }
        }
    }
    if (!showAll && shown.size > DEFAULT_REVIEW_PAGE_LIMIT) {
        val qs = buildList {
            add("key=${key.encodeURLParameter()}")
            if (f.source.isNotEmpty()) add("source=${f.source.encodeURLParameter()}")
            if (f.language.isNotEmpty()) add("language=${f.language.encodeURLParameter()}")
            if (f.opinion.isNotEmpty()) add("opinion=${f.opinion.encodeURLParameter()}")
            if (f.sort.isNotEmpty()) add("sort=${f.sort.encodeURLParameter()}")
            if (f.spoilers) add("spoilers=1")
            add("all=1")
        }.joinToString("&")
        a("/media?$qs#opiniones", classes = "btn") {
            +(if (es) "Mostrar todas las opiniones (${shown.size})" else "Show all ${shown.size} reviews")
        }
    }
}

