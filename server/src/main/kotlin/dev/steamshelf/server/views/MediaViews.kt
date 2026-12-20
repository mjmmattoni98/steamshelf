package dev.steamshelf.server.views

import dev.steamshelf.media.*
import dev.steamshelf.media.Section
import dev.steamshelf.model.GameRating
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

private fun FlowContent.submit(text: String, style: String = "") {
    button(type = ButtonType.submit, classes = "btn $style") { +text }
}

private fun kindsFor(locale: MediaLocale) = Kind.entries.map { it.name to it.label(locale) }
private fun stagesFor(locale: MediaLocale) = Stage.entries.map { it.name to it.label(locale) }

private const val DEFAULT_REVIEW_PAGE_LIMIT = 20

/** Covers loaded eagerly at the top of a media grid: about two rows on a phone, one on a wide screen. */
private const val EAGER_POSTERS = 6

fun HTML.mediaPage(
    chrome: PageChrome,
    v: View,
    filters: Filters,
    draft: TrackingDraft? = null,
    formError: String? = null,
    showAllReviews: Boolean = false,
) {
    val locale = chrome.locale
    val es = locale == MediaLocale.ES
    page(v.heading(locale), chrome, "page-media", NavSection.MEDIA) {
        nav("om-tabs") {
            attributes["aria-label"] = if (es) "Biblioteca multimedia" else "Multimedia library"
            Section.entries.forEach {
                a("/media?tab=$it") {
                    if (it == v.browse.section && v.detail == null) attributes["aria-current"] = "page"
                    icon(when (it) {
                        Section.HOME -> "sparkles"
                        Section.SEARCH -> "search"
                        Section.SHELF -> "grid"
                        Section.LISTS -> "bookmark"
                        Section.STATS -> "chart"
                    })
                    +it.label(locale)
                }
            }
            a("/settings/integrations") {
                icon("settings")
                +(if (es) "IA y opiniones" else "AI & reviews")
            }
        }
        if (v.detail != null) workPage(v, filters, locale, draft, formError, showAllReviews) else {
            v.results.warnings.forEach { p("om-alert") { attributes["role"] = "alert"; +it } }
            val b = v.browse
            header("om-heading") {
                div {
                    val savedLabel = if (es) {
                        "${v.library.savedCount} ${if (v.library.savedCount == 1) "obra guardada" else "obras guardadas"}"
                    } else {
                        "${v.library.savedCount} ${if (v.library.savedCount == 1) "saved work" else "saved works"}"
                    }
                    val gamesLabel = if (es) {
                        "${v.library.ownedGameCount} ${if (v.library.ownedGameCount == 1) "juego" else "juegos"}"
                    } else {
                        "${v.library.ownedGameCount} ${if (v.library.ownedGameCount == 1) "game" else "games"}"
                    }
                    val listsLabel = if (es) {
                        "${v.shelf.lists.size} ${if (v.shelf.lists.size == 1) "lista mixta" else "listas mixtas"}"
                    } else {
                        "${v.shelf.lists.size} ${if (v.shelf.lists.size == 1) "collection" else "collections"}"
                    }
                    span("om-eyebrow") { +"$savedLabel · $gamesLabel · $listsLabel" }
                    h1 { +when (b.section) {
                        Section.HOME -> if (es) "¿Qué te apetece hoy?" else "What are you in the mood for?"
                        Section.SEARCH -> if (es) "Explorar catálogos" else "Explore catalogs"
                        else -> v.heading(locale)
                    } }
                }
                if (b.section != Section.SEARCH) a("/media?tab=SEARCH", classes = "btn primary") {
                    icon("plus"); +(if (es) "Añadir obra" else "Add title")
                }
            }
            when (b.section) {
                Section.HOME, Section.SHELF, Section.SEARCH -> {
                    browseForm(v, locale)
                    if (b.section == Section.HOME) {
                        v.results.analysis?.let {
                            article("om-box om-opinion") {
                                h3 { +(if (es) "Sugerencia de IA" else "AI suggestion") }
                                p { +it }
                            }
                        }
                        div("om-form") {
                            v.library.suggestions.forEach { topic ->
                                a("/media?tab=SEARCH&topic=1&q=${topic.encodeURLParameter()}", classes = "btn small") {
                                    +(if (es) "Descubrir · $topic" else "Discover · ${themeLabel(topic, locale)}")
                                }
                            }
                        }
                    }
                    if (b.section == Section.SHELF && b.kind == null && v.library.ownedGameCount > 0) {
                        div("om-form") {
                            a("/", classes = "btn small") {
                                icon("gamepad")
                                +(if (es) "Ir a Juegos (${v.library.ownedGameCount}) →" else "Open Games (${v.library.ownedGameCount}) →")
                            }
                        }
                    }
                    if (b.section == Section.SEARCH) manualForm(v, locale)
                    if (v.groups.all { it.picks.isEmpty() }) {
                        val start = b.section == Section.SEARCH && b.query.isBlank()
                        emptyState(
                            if (start) (if (es) "Busca tu próxima historia" else "Find your next title")
                            else (if (es) "Sin resultados" else "No results"),
                            if (start) (if (es) "Busca por título, autor o ISBN. Puedes añadir una obra aunque no aparezca en los catálogos."
                            else "Search by title, author, or ISBN. You can also add a title manually.")
                            else (if (es) "Prueba con otros filtros o busca una obra en Explorar."
                            else "Try different filters or search for a title in Explore."),
                        )
                    }
                    // Only the first row or two of covers start in view: load those eagerly, the first one first.
                    var shown = 0
                    v.groups.filter { it.picks.isNotEmpty() }.forEach { group ->
                        h2 { +group.title }
                        div("om-grid") {
                            group.picks.forEach {
                                poster(
                                    it, v.library.entries[it.work.key], v.openKey(it.work), locale,
                                    lazy = shown >= EAGER_POSTERS,
                                    fetchPriority = if (shown == 0) "high" else null,
                                )
                                shown++
                            }
                        }
                    }
                    if (v.more || b.page > 0) nav("om-form") {
                        val base = "/media?tab=SHELF&q=${b.query.encodeURLParameter()}&kind=${b.kind?.name.orEmpty()}&stage=${b.stage?.name.orEmpty()}"
                        if (b.page > 0) a("$base&page=${b.page - 1}", classes = "btn") { +(if (es) "Anterior" else "Previous") }
                        if (v.more) a("$base&page=${b.page + 1}", classes = "btn") { +(if (es) "Siguiente" else "Next") }
                    }
                }
                Section.LISTS -> mixedLists(v, locale)
                Section.STATS -> statsDashboard(v, locale)
            }
        }
        footer("om-credit") {
            if (v.results.providers.isNotEmpty()) p {
                +(if (es) "Fuentes disponibles · ${v.results.providers.joinToString()}" else "Available sources · ${v.results.providers.joinToString()}")
            }
            a("https://www.tvmaze.com/api") { +"TVmaze" }; +" · "
            a("https://es.wikipedia.org/") { +"Wikipedia" }; +" · "
            a("https://creativecommons.org/licenses/by-sa/4.0/") { +"CC BY-SA" }
            if ("TMDB" in v.results.providers) p {
                a("https://www.themoviedb.org/") { img(src = "/static/tmdb.svg", alt = "TMDB") { width = "110" } }
                +" · This product uses the TMDB API but is not endorsed or certified by TMDB."
            }
        }
    }
}

private fun FlowContent.browseForm(v: View, locale: MediaLocale) {
    val es = locale == MediaLocale.ES
    val b = v.browse
    searchLandmark {
        form(action = "/media", method = FormMethod.get, classes = "om-form om-box") {
            hidden("tab", b.section)
            label("om-field om-expand") {
                span {
                    +if (b.section == Section.HOME) {
                        if (es) "Recomiéndame algo de mi biblioteca" else "Recommend something from my library"
                    } else {
                        if (es) "Buscar" else "Search"
                    }
                }
                input(InputType.search, name = "q") {
                    placeholder = if (b.section == Section.HOME) {
                        if (es) "Ver ciencia ficción en menos de dos horas" else "Watch sci-fi in under two hours"
                    } else {
                        if (es) "Título o autor" else "Title or author"
                    }
                    value = b.query
                    maxLength = "160"
                    noTextCorrection()
                }
            }
            field("kind", if (es) "Categoría" else "Category", b.kind?.name.orEmpty(), listOf("" to (if (es) "Todas" else "All")) + kindsFor(locale))
            if (b.section == Section.SHELF) field("stage", if (es) "Estado" else "Status", b.stage?.name.orEmpty(), listOf("" to (if (es) "Todos" else "All")) + stagesFor(locale))
            submit(
                if (b.section == Section.HOME) (if (es) "Recomendar" else "Recommend")
                else (if (es) "Buscar" else "Search"),
                "primary",
            )
            if (b.section == Section.HOME && v.results.modelAvailable) {
                button(type = ButtonType.submit, classes = "btn") {
                    attributes["formmethod"] = "post"
                    attributes["formaction"] = "/media/guide"
                    attributes["data-ai-submit"] = "1"
                    +(if (es) "Consultar a la IA" else "Ask AI")
                }
                small {
                    +(if (es) "Se enviarán tu petición, temas favoritos y hasta 16 candidatos a ${v.results.aiProvider}."
                    else "Your request, favorite themes, and up to 16 candidates will be sent to ${v.results.aiProvider}.")
                }
            } else if (b.section == Section.HOME) {
                a("/settings/integrations", classes = "om-ai-link") {
                    icon("sparkles"); +(if (es) "Activar IA gratis" else "Enable free AI")
                }
            }
        }
    }
}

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

/**
 * Cover art. Images that start in view load eagerly ([lazy] = false), and the page's main image also gets
 * [fetchPriority] "high" so it isn't queued behind everything else.
 */
private fun FlowContent.art(work: Work, lazy: Boolean = true, fetchPriority: String? = null) {
    div("om-art om-${work.kind}") {
        span { +work.title.take(1).uppercase() }
        work.image?.takeIf { it.startsWith("https://") }?.let {
            img(src = artworkUrl(it), alt = "") {
                if (lazy && fetchPriority != "high") attributes["loading"] = "lazy"
                if (fetchPriority != null) attributes["fetchpriority"] = fetchPriority
                attributes["referrerpolicy"] = "no-referrer"
            }
        }
    }
}

private fun FlowContent.poster(
    pick: Pick,
    entry: Entry?,
    openKey: String,
    locale: MediaLocale,
    lazy: Boolean = true,
    fetchPriority: String? = null,
) {
    val es = locale == MediaLocale.ES
    val w = pick.work
    a("/media?key=$openKey", classes = "om-poster") {
        div("om-cover") {
            art(w, lazy, fetchPriority)
            w.score?.let { span("om-badge") { icon("star"); +it.label(locale).substringBefore(" · ") } }
        }
        small("om-type") { +listOfNotNull(w.kind.label(locale), w.year).joinToString(" · ") }
        strong { +w.title }
        if (w.by.isNotBlank()) small { +w.by }
        if (entry != null) small { +entry.summary(locale) }
        w.criticScore?.let { small { +(if (es) "Crítica · ${it.source} · ${it.label(locale)}" else "Critics · ${it.source} · ${it.label(locale)}") } }
        if (pick.reason.isNotBlank()) span("om-match") { +"${pick.fit}% · ${pick.reason}" }
    }
}

private fun FlowContent.mixedLists(v: View, locale: MediaLocale) {
    val es = locale == MediaLocale.ES
    action(v, Operation.CREATE) {
        input(name = "name") {
            placeholder = if (es) "Nombre de la colección" else "Collection name"
            required = true
            maxLength = "60"
            attributes["aria-label"] = if (es) "Nombre de la colección" else "Collection name"
        }
        submit(if (es) "Crear lista" else "Create collection", "primary")
    }
    nav("om-form") {
        v.shelf.lists.forEach {
            a("/media?tab=LISTS&list=${it.id}", classes = if (it.id == v.browse.list) "btn primary" else "btn") { +"${it.name} · ${it.keys.size}" }
        }
    }
    val list = v.selectedList
    if (list == null) {
        p {
            +(if (es) "Selecciona una lista mixta o crea una nueva. Puedes combinar obras de cualquier categoría desde sus fichas."
            else "Select a mixed collection or create a new one. You can combine titles across any category from their detail pages.")
        }
        a("/lists", classes = "btn") { +(if (es) "Listas de videojuegos" else "Game lists") }
        return
    }
    h2 { +list.name }
    div("om-form") {
        action(v, Operation.RENAME, listId = list.id) {
            input(name = "name") { value = list.name; required = true; maxLength = "60"; attributes["aria-label"] = if (es) "Nuevo nombre" else "New name" }
            submit(if (es) "Renombrar" else "Rename")
        }
        details {
            summary { +(if (es) "Eliminar" else "Delete") }
            action(v, Operation.DELETE, listId = list.id) {
                submit(if (es) "Confirmar eliminación" else "Confirm delete", "danger")
            }
        }
    }
    list.keys.forEachIndexed { index, key ->
        div("om-row") {
            val entry = v.library.entries[key]
            if (entry == null) span("om-expand") { +(if (es) "Obra no disponible" else "Title unavailable") }
            else a("/media?key=$key", classes = "om-expand") { +"${index + 1}. ${entry.work.title} · ${entry.work.kind.label(locale)}" }
            if (index > 0) action(v, Operation.UP, key, list.id) { submit(if (es) "Subir" else "Up", "small") }
            if (index < list.keys.lastIndex) action(v, Operation.DOWN, key, list.id) { submit(if (es) "Bajar" else "Down", "small") }
            action(v, Operation.UNLINK, key, list.id) { submit(if (es) "Quitar" else "Remove", "small") }
        }
    }
}

private fun FlowContent.workPage(
    v: View,
    filters: Filters,
    locale: MediaLocale,
    draft: TrackingDraft? = null,
    formError: String? = null,
    showAllReviews: Boolean = false,
) {
    val es = locale == MediaLocale.ES
    val pick = requireNotNull(v.detail)
    val w = pick.work
    val current = v.current
    a("/media?tab=SHELF", classes = "om-back") {
        attributes["data-media-back"] = ""
        icon("arrow-left"); +(if (es) "Volver a la biblioteca" else "Back to library")
    }
    if (formError != null) {
        div("om-feedback error") {
            attributes["role"] = "alert"
            icon("warning")
            span { +formError }
        }
    }
    section("om-hero") {
        // The blurred backdrop is the same URL as the poster, so the poster's high priority covers both.
        w.image?.takeIf { it.startsWith("https://") }?.let {
            img(src = artworkUrl(it), alt = "", classes = "om-backdrop") { attributes["referrerpolicy"] = "no-referrer" }
        }
        art(w, lazy = false, fetchPriority = "high")
        div("om-info") {
            small("om-eyebrow") { +w.subtitle(locale) }
            h1 { +w.title }
            div("om-tags") {
                if (pick.reason.isNotBlank()) span("om-affinity") {
                    icon("sparkles")
                    +(if (es) "${pick.fit}% de afinidad" else "${pick.fit}% match")
                }
                w.genres.take(5).forEach { span { +it } }
            }
            if (pick.reason.isNotBlank()) p("om-match") { +pick.reason }
            if (w.description.isNotBlank()) {
                p("om-description") { +w.description.take(390) }
                if (w.description.length > 390) details { summary { +(if (es) "Leer más" else "Read more") }; p { +w.description.drop(390) } }
            }
            div("om-actions") {
                if (w.gameId != null) {
                    a("/games/${w.gameId}", classes = "btn primary") {
                        icon("gamepad"); +(if (es) "Gestionar juego" else "Manage game")
                    }
                    span { +current?.summary(locale).orEmpty() }
                } else {
                    if (current?.canAdvance == true) action(v, Operation.SAVE, w.key) {
                        hidden("advance", "1")
                        button(type = ButtonType.submit, classes = "btn primary") {
                            icon("check")
                            +(if (es) "Visto el episodio ${current.progress + 1}" else "Watched episode ${current.progress + 1}")
                        }
                    }
                    details("om-expandable") {
                        if (draft != null || formError != null) open = true
                        summary("btn" + if (current?.canAdvance == true) "" else " primary") {
                            icon(if (current != null) "edit" else "plus")
                            +(current?.summary(locale) ?: (if (es) "Guardar en mi biblioteca" else "Save to library"))
                        }
                        div("om-flyout") { trackingForm(v, w, current, locale, draft) }
                    }
                }
                if (current != null) details("om-expandable") {
                    summary("btn") { icon("bookmark"); +(if (es) "Listas" else "Collections") }
                    div("om-flyout") {
                        h3 { +(if (es) "Mis listas" else "My collections") }
                        v.shelf.lists.forEach {
                            val member = w.key in it.keys
                            action(v, if (member) Operation.UNLINK else Operation.ADD, w.key, it.id) {
                                button(type = ButtonType.submit, classes = "btn small") {
                                    icon(if (member) "check" else "plus")
                                    +(if (es) ((if (member) "Quitar de " else "Añadir a ") + it.name)
                                    else ((if (member) "Remove from " else "Add to ") + it.name))
                                }
                            }
                        }
                        a("/media?tab=LISTS", classes = "btn small") { +(if (es) "Gestionar listas" else "Manage collections") }
                    }
                }
            }
            div("om-links") {
                w.links().forEach { (name, url) -> a(url, target = "_blank") { rel = "noopener noreferrer"; +name; icon("external") } }
            }
        }
    }
    div {
        if (v.loadingOpinions) {
            attributes["hx-get"] = "/media?key=${v.browse.key.encodeURLParameter()}&opinions=1"
            attributes["hx-trigger"] = "load"
            attributes["hx-swap"] = "outerHTML"
            attributes["aria-live"] = "polite"
        }
        opinionPanel(v, filters, locale, showAllReviews)
    }
}

fun FlowContent.opinionPanel(v: View, filters: Filters, locale: MediaLocale = MediaLocale.ES, showAllReviews: Boolean = false) {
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
                reviewList(v.results.reviews, filters, v.browse.key, locale, showAllReviews)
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
            if (r.text.length <= 640) p { +r.text } else {
                p { +r.text.take(640) }
                details { summary { +(if (es) "Seguir leyendo" else "Read more") }; p { +r.text.drop(640) } }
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

private val seasonPart = Regex("^T(\\d+)$")

/** History summaries are stored in Spanish; translate their progress fragments for English pages. */
private fun activityDetail(part: String, kind: Kind, locale: MediaLocale): String {
    if (locale == MediaLocale.ES) return part
    val label = kind.progress
    return when {
        label != null && part.startsWith("$label ") -> "${kind.progressLabel(locale)} ${part.removePrefix("$label ")}"
        kind == Kind.SERIES && seasonPart.matches(part) -> part.replaceFirst("T", "S")
        part.endsWith("% leído") -> part.replace("% leído", "% read")
        else -> part
    }
}

private fun javaLocale(locale: MediaLocale): Locale = if (locale == MediaLocale.EN) Locale.ENGLISH else Locale.forLanguageTag("es")

private fun percent(part: Int, total: Int): Int = if (total == 0) 0 else (part * 100.0 / total).toInt()

private fun FlowContent.kpi(iconName: String, label: String, value: String, note: String?) {
    div("om-kpi") {
        span("om-kpi-icon") { icon(iconName) }
        div {
            small { +label }
            strong { +value }
            note?.let { span { +it } }
        }
    }
}

/** One 100%-stacked bar showing how [stages] split across tracking states. */
private fun FlowContent.stageBar(stages: Map<Stage, Int>, locale: MediaLocale) {
    val total = stages.values.sum()
    div("om-stack") {
        attributes["role"] = "img"
        attributes["aria-label"] = Stage.entries.filter { (stages[it] ?: 0) > 0 }
            .joinToString { "${it.label(locale)} ${stages[it]}" }
        Stage.entries.forEach { stage ->
            val n = stages[stage] ?: 0
            if (n > 0) span("om-seg om-seg-$stage") {
                style = "--n: $n"
                title = "${stage.label(locale)} · $n (${percent(n, total)}%)"
            }
        }
    }
}

private fun FlowContent.statsDashboard(v: View, locale: MediaLocale) {
    val es = locale == MediaLocale.ES
    val s = v.library.summary()
    if (s.total == 0) {
        emptyState(
            if (es) "Aún no hay estadísticas" else "No stats yet",
            if (es) "Guarda obras o sincroniza tus juegos para ver aquí tu progreso." else "Save titles or sync your games to see your progress here.",
        )
        return
    }
    val hours = s.minutes / 60
    div("om-kpis") {
        kpi(
            "check-circle", if (es) "Terminadas" else "Completed", s.count(Stage.DONE).toString(),
            if (es) "${percent(s.count(Stage.DONE), s.total)}% · ${s.count(Stage.ACTIVE)} en curso"
            else "${percent(s.count(Stage.DONE), s.total)}% · ${s.count(Stage.ACTIVE)} in progress",
        )
        kpi(
            "clock", if (es) "Horas estimadas" else "Estimated hours", "%,d".format(javaLocale(locale), hours),
            if (hours >= 48) (if (es) "≈ ${hours / 24} días de juego y visionado" else "≈ ${hours / 24} days played & watched")
            else (if (es) "De juego y visionado" else "Played & watched"),
        )
        kpi(
            "star", if (es) "Mi nota media" else "Average rating",
            s.averageRating?.let { "%.1f".format(javaLocale(locale), it) } ?: "—",
            if (s.rated == 0) (if (es) "Sin valoraciones" else "No ratings yet")
            else if (es) "${s.rated} valoraciones" else "${s.rated} ratings",
        )
        kpi(
            "grid", if (es) "En biblioteca" else "In library", s.total.toString(),
            if (es) "${s.saved} obras · ${s.ownedGames} juegos" else "${s.saved} titles · ${s.ownedGames} games",
        )
    }

    div("om-stats") {
        section("om-box om-panel om-kinds") {
            div("om-panel-head") {
                h2 { +(if (es) "Por categoría" else "By category") }
                ul("om-legend") {
                    Stage.entries.filter { s.count(it) > 0 }.forEach { stage ->
                        li { span("om-swatch om-seg-$stage"); +"${stage.label(locale)} · ${s.count(stage)}" }
                    }
                }
            }
            s.kinds.forEach { k ->
                div("om-kind") {
                    div("om-kind-head") {
                        span("om-dot om-${k.kind}")
                        strong { +k.kind.label(locale) }
                        span("om-kind-total") { +k.total.toString() }
                        small {
                            val done = k.stages[Stage.DONE] ?: 0
                            +(if (es) "$done terminadas · ${percent(done, k.total)}%" else "$done completed · ${percent(done, k.total)}%")
                        }
                    }
                    stageBar(k.stages, locale)
                }
            }
        }

        if (s.themes.isNotEmpty()) section("om-box om-panel") {
            h2 { +(if (es) "Temas favoritos" else "Favorite themes") }
            p("om-panel-note") { +(if (es) "Según tus notas y lo que terminas." else "Based on your ratings and what you finish.") }
            div("om-tags") {
                s.themes.forEachIndexed { i, theme ->
                    a("/media?tab=SEARCH&topic=1&q=${theme.encodeURLParameter()}", classes = if (i < 3) "om-affinity" else null) {
                        +themeLabel(theme, locale)
                    }
                }
            }
        }

        if (s.monthly.isNotEmpty()) section("om-box om-panel") {
            h2 { +(if (es) "Nota media por mes" else "Average rating by month") }
            val fmt = DateTimeFormatter.ofPattern("MMM yy", javaLocale(locale))
            div("om-months") {
                attributes["role"] = "list"
                s.monthly.forEach { m ->
                    val label = runCatching { YearMonth.parse(m.month).format(fmt) }.getOrDefault(m.month)
                    val value = "%.1f".format(javaLocale(locale), m.average)
                    div("om-month") {
                        attributes["role"] = "listitem"
                        title = if (es) "$label · $value · ${m.count} valoraciones" else "$label · $value · ${m.count} ratings"
                        small { +value }
                        span("om-month-track") { span("om-month-bar") { style = "--v: ${"%.2f".format(Locale.ROOT, m.average.coerceIn(0.0, 10.0))}" } }
                        span("om-month-label") { +label }
                    }
                }
            }
        }

        if (s.topRated.isNotEmpty()) section("om-box om-panel") {
            h2 { +(if (es) "Mejor valoradas" else "Top rated") }
            ol("om-top") {
                s.topRated.forEach { entry ->
                    li {
                        a("/media?key=${v.openKey(entry.work).encodeURLParameter()}") {
                            span("om-dot om-${entry.work.kind}")
                            span("om-top-title") { +entry.work.title }
                            small { +entry.work.kind.label(locale) }
                        }
                        ratingPill(entry.rating)
                    }
                }
            }
        }
    }

    h2 { +(if (es) "Historial de seguimiento" else "Activity history") }
    if (v.shelf.history.isEmpty()) {
        p("om-panel-note") { +(if (es) "Los cambios de progreso aparecerán aquí." else "Progress updates will appear here.") }
        return
    }
    val dayFmt = DateTimeFormatter.ofPattern(if (es) "EEEE, d 'de' MMMM yyyy" else "EEEE, MMMM d, yyyy", javaLocale(locale))
    val today = LocalDate.now()
    div("om-timeline") {
        v.shelf.history.take(100).groupBy { day(it.date) }.forEach { (date, events) ->
            section("om-day") {
                val parsed = runCatching { LocalDate.parse(date) }.getOrNull()
                h3 {
                    +when (parsed) {
                        today -> if (es) "Hoy" else "Today"
                        today.minusDays(1) -> if (es) "Ayer" else "Yesterday"
                        null -> date
                        else -> parsed.format(dayFmt).replaceFirstChar { it.titlecase(javaLocale(locale)) }
                    }
                }
                ul {
                    events.forEach { event ->
                        val parts = event.summary.split(" · ").filterNot { it.startsWith("★") }
                        val stage = Stage.entries.firstOrNull { it.label == parts.firstOrNull() || it.label(MediaLocale.EN) == parts.firstOrNull() }
                        val detail = (if (stage != null) parts.drop(1) else parts)
                            .joinToString(" · ") { activityDetail(it, event.kind, locale) }
                        li("om-event") {
                            span("om-dot om-${event.kind}") { title = event.kind.label(locale) }
                            div("om-event-main") {
                                strong { +event.title }
                                small { +listOf(event.kind.label(locale), detail).filter { it.isNotBlank() }.joinToString(" · ") }
                            }
                            div("om-event-meta") {
                                if (stage != null) span("pill om-stage om-seg-$stage") { +stage.label(locale) }
                                ratingPill(event.rating)
                            }
                        }
                    }
                }
            }
        }
    }
}
