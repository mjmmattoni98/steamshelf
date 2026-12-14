package dev.steamshelf.server.views

import dev.steamshelf.media.*
import dev.steamshelf.media.Section
import dev.steamshelf.model.GameRating
import io.ktor.http.encodeURLParameter
import kotlinx.html.*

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

private val kinds = Kind.entries.map { it.name to it.label }
private val stages = Stage.entries.map { it.name to it.label }

fun HTML.mediaPage(chrome: PageChrome, v: View, filters: Filters) {
    page(v.heading, chrome, "page-media", NavSection.MEDIA) {
        nav("om-tabs") {
            attributes["aria-label"] = "Biblioteca multimedia"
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
                    +it.label
                }
            }
        }
        if (v.detail != null) workPage(v, filters) else {
            v.results.warnings.forEach { p("om-alert") { +it } }
            val b = v.browse
            header("om-heading") {
                div {
                    span("om-eyebrow") { +"${v.library.entries.size} obras · ${v.shelf.lists.size} ${if (v.shelf.lists.size == 1) "lista mixta" else "listas mixtas"}" }
                    h1 { +when (b.section) {
                        Section.HOME -> "¿Qué te apetece hoy?"
                        Section.SEARCH -> "Explorar catálogos"
                        else -> v.heading
                    } }
                }
                if (b.section != Section.SEARCH) a("/media?tab=SEARCH", classes = "btn primary") { icon("plus"); +"Añadir obra" }
            }
            when (b.section) {
                Section.HOME, Section.SHELF, Section.SEARCH -> {
                    browseForm(v)
                    if (b.section == Section.HOME) {
                        v.results.analysis?.let { article("om-box om-opinion") { h3 { +"Sugerencia de IA" }; p { +it } } }
                        div("om-form") {
                            v.library.suggestions.forEach { topic ->
                                a("/media?tab=SEARCH&topic=1&q=${topic.encodeURLParameter()}", classes = "btn small") {
                                    +"Descubrir · $topic"
                                }
                            }
                        }
                    }
                    if (b.section == Section.SEARCH) manualForm(v)
                    if (v.groups.all { it.picks.isEmpty() }) {
                        val start = b.section == Section.SEARCH && b.query.isBlank()
                        emptyState(if (start) "Busca tu próxima historia" else "Sin resultados",
                            if (start) "Busca por título, autor o ISBN. Puedes añadir una obra aunque no aparezca en los catálogos."
                            else "Prueba con otros filtros o busca una obra en Explorar.")
                    }
                    v.groups.filter { it.picks.isNotEmpty() }.forEach { group ->
                        h2 { +group.title }
                        div("om-grid") { group.picks.forEach { poster(it, v.library.entries[it.work.key], v.openKey(it.work)) } }
                    }
                    if (v.more || b.page > 0) nav("om-form") {
                        val base = "/media?tab=SHELF&q=${b.query.encodeURLParameter()}&kind=${b.kind?.name.orEmpty()}&stage=${b.stage?.name.orEmpty()}"
                        if (b.page > 0) a("$base&page=${b.page - 1}", classes = "btn") { +"Anterior" }
                        if (v.more) a("$base&page=${b.page + 1}", classes = "btn") { +"Siguiente" }
                    }
                }
                Section.LISTS -> mixedLists(v)
                Section.STATS -> {
                    div("om-metrics") {
                        v.library.stats().forEach { metric -> div { small { +metric.name }; strong { +metric.value } } }
                    }
                    h2 { +"Historial de seguimiento" }
                    if (v.shelf.history.isEmpty()) p { +"Los cambios de progreso aparecerán aquí." }
                    v.shelf.history.take(100).forEach {
                        div("om-row") { small { +day(it.date) }; strong { +it.title }; span { +it.summary } }
                    }
                }
            }
        }
        footer("om-credit") {
            if (v.results.providers.isNotEmpty()) p { +"Fuentes disponibles · ${v.results.providers.joinToString()}" }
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

private fun FlowContent.browseForm(v: View) {
    val b = v.browse
    form(action = "/media", method = FormMethod.get, classes = "om-form om-box") {
        hidden("tab", b.section)
        label("om-field om-expand") {
            span { +if (b.section == Section.HOME) "Recomiéndame algo de mi biblioteca" else "Buscar" }
            input(InputType.search, name = "q") {
                placeholder = if (b.section == Section.HOME) "Ver ciencia ficción en menos de dos horas" else "Título o autor"
                value = b.query
                maxLength = "160"
            }
        }
        field("kind", "Categoría", b.kind?.name.orEmpty(), listOf("" to "Todas") + kinds)
        if (b.section == Section.SHELF) field("stage", "Estado", b.stage?.name.orEmpty(), listOf("" to "Todos") + stages)
        submit(if (b.section == Section.HOME) "Recomendar" else "Buscar", "primary")
        if (b.section == Section.HOME && v.results.modelAvailable) {
            button(type = ButtonType.submit, classes = "btn") {
                attributes["formmethod"] = "post"
                attributes["formaction"] = "/media/guide"
                +"Consultar a la IA"
            }
            small { +"Se enviarán tu petición, temas favoritos y hasta 16 candidatos a ${v.results.aiProvider}." }
        } else if (b.section == Section.HOME) {
            a("/settings/integrations", classes = "om-ai-link") { icon("sparkles"); +"Activar IA gratis" }
        }
    }
}

private fun FlowContent.manualForm(v: View) {
    details("om-manual") {
        summary { +"Añadir manualmente" }
        action(v, Operation.SAVE) {
            hidden("manual", "1")
            field("kind", "Categoría", v.browse.kind?.name ?: "BOOK", kinds)
            label("om-field") { span { +"Título" }; input(name = "title") { required = true; maxLength = "300"; value = v.browse.query } }
            label("om-field") { span { +"Año" }; input(InputType.number, name = "year") {} }
            label("om-field") { span { +"Géneros" }; input(name = "genres") { placeholder = "Drama, historia" } }
            submit("Añadir")
        }
    }
}

private fun FlowContent.art(work: Work) {
    div("om-art om-${work.kind}") {
        span { +work.title.take(1).uppercase() }
        work.image?.takeIf { it.startsWith("https://") }?.let {
            img(src = artworkUrl(it), alt = "") {
                attributes["loading"] = "lazy"
                attributes["referrerpolicy"] = "no-referrer"
            }
        }
    }
}

private fun FlowContent.poster(pick: Pick, entry: Entry?, openKey: String) {
    val w = pick.work
    a("/media?key=$openKey", classes = "om-poster") {
        div("om-cover") {
            art(w)
            w.score?.let { span("om-badge") { icon("star"); +it.label.substringBefore(" · ") } }
        }
        small("om-type") { +listOfNotNull(w.kind.label, w.year).joinToString(" · ") }
        strong { +w.title }
        if (w.by.isNotBlank()) small { +w.by }
        if (entry != null) small { +entry.summary }
        w.criticScore?.let { small { +"Crítica · ${it.source} · ${it.label}" } }
        if (pick.reason.isNotBlank()) span("om-match") { +"${pick.fit}% · ${pick.reason}" }
    }
}

private fun FlowContent.mixedLists(v: View) {
    action(v, Operation.CREATE) {
        input(name = "name") { placeholder = "Nombre de la lista"; required = true; maxLength = "60"; attributes["aria-label"] = "Nombre de la lista" }
        submit("Crear lista", "primary")
    }
    nav("om-form") {
        v.shelf.lists.forEach {
            a("/media?tab=LISTS&list=${it.id}", classes = if (it.id == v.browse.list) "btn primary" else "btn") { +"${it.name} · ${it.keys.size}" }
        }
    }
    val list = v.selectedList
    if (list == null) {
        p { +"Selecciona una lista o crea una nueva. Puedes combinar obras de cualquier categoría desde sus fichas." }
        a("/lists", classes = "btn") { +"Listas de videojuegos" }
        return
    }
    h2 { +list.name }
    div("om-form") {
        action(v, Operation.RENAME, listId = list.id) {
            input(name = "name") { value = list.name; required = true; maxLength = "60"; attributes["aria-label"] = "Nuevo nombre" }
            submit("Renombrar")
        }
        details {
            summary { +"Eliminar" }
            action(v, Operation.DELETE, listId = list.id) { submit("Confirmar eliminación", "danger") }
        }
    }
    list.keys.forEachIndexed { index, key ->
        div("om-row") {
            val entry = v.library.entries[key]
            if (entry == null) span("om-expand") { +"Obra no disponible" }
            else a("/media?key=$key", classes = "om-expand") { +"${index + 1}. ${entry.work.title} · ${entry.work.kind.label}" }
            if (index > 0) action(v, Operation.UP, key, list.id) { submit("Subir", "small") }
            if (index < list.keys.lastIndex) action(v, Operation.DOWN, key, list.id) { submit("Bajar", "small") }
            action(v, Operation.UNLINK, key, list.id) { submit("Quitar", "small") }
        }
    }
}

private fun FlowContent.workPage(v: View, filters: Filters) {
    val pick = requireNotNull(v.detail)
    val w = pick.work
    val current = v.current
    a("/media?tab=SHELF", classes = "om-back") {
        attributes["data-media-back"] = ""
        icon("arrow-left"); +"Volver a la biblioteca"
    }
    section("om-hero") {
        w.image?.takeIf { it.startsWith("https://") }?.let {
            img(src = artworkUrl(it), alt = "", classes = "om-backdrop") { attributes["referrerpolicy"] = "no-referrer" }
        }
        art(w)
        div("om-info") {
            small("om-eyebrow") { +w.subtitle }
            h1 { +w.title }
            div("om-tags") {
                if (pick.reason.isNotBlank()) span("om-affinity") { icon("sparkles"); +"${pick.fit}% de afinidad" }
                w.genres.take(5).forEach { span { +it } }
            }
            if (pick.reason.isNotBlank()) p("om-match") { +pick.reason }
            if (w.description.isNotBlank()) {
                p("om-description") { +w.description.take(390) }
                if (w.description.length > 390) details { summary { +"Leer más" }; p { +w.description.drop(390) } }
            }
            div("om-actions") {
                if (w.gameId != null) {
                    a("/games/${w.gameId}", classes = "btn primary") { icon("gamepad"); +"Gestionar juego" }
                    span { +current?.summary.orEmpty() }
                } else {
                    if (current?.canAdvance == true) action(v, Operation.SAVE, w.key) {
                        hidden("advance", "1")
                        button(type = ButtonType.submit, classes = "btn primary") { icon("check"); +"Visto el episodio ${current.progress + 1}" }
                    }
                    details("om-expandable") {
                        summary("btn" + if (current?.canAdvance == true) "" else " primary") {
                            icon(if (current != null) "edit" else "plus")
                            +(current?.summary ?: "Guardar en mi biblioteca")
                        }
                        div("om-flyout") { trackingForm(v, w, current) }
                    }
                }
                if (current != null) details("om-expandable") {
                    summary("btn") { icon("bookmark"); +"Listas" }
                    div("om-flyout") {
                        h3 { +"Mis listas" }
                        v.shelf.lists.forEach {
                            val member = w.key in it.keys
                            action(v, if (member) Operation.UNLINK else Operation.ADD, w.key, it.id) {
                                button(type = ButtonType.submit, classes = "btn small") {
                                    icon(if (member) "check" else "plus")
                                    +((if (member) "Quitar de " else "Añadir a ") + it.name)
                                }
                            }
                        }
                        a("/media?tab=LISTS", classes = "btn small") { +"Gestionar listas" }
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
            attributes["hx-get"] = "/media?key=${v.browse.key}&opinions=1"
            attributes["hx-trigger"] = "load"
            attributes["hx-swap"] = "outerHTML"
            attributes["aria-live"] = "polite"
        }
        opinionPanel(v, filters)
    }
}

fun FlowContent.opinionPanel(v: View, filters: Filters) {
    val w = requireNotNull(v.detail).work
    val sources = "/settings/integrations?work=${v.browse.key}"
    val scores = v.results.scores
    v.results.warnings.forEach { p("om-alert") { +it } }
    div("om-columns") {
        aside("om-ratings") {
            h2 { +"Valoraciones" }
            if (scores.isEmpty() && !v.loadingOpinions) p("om-subtle") { +"Todavía no hay puntuaciones para esta obra." }
            for (critic in listOf(false, true)) {
                val group = scores.filter { it.critic == critic }
                if (group.isEmpty()) continue
                section("om-box") {
                    h3 { icon(if (critic) "star" else "users"); +if (critic) "Crítica especializada" else "Comunidad" }
                    group.forEach { score ->
                        div("om-score") {
                            div {
                                strong { +score.label.substringBefore(" · ") }
                                span { +score.source }
                            }
                            progress {
                                attributes["value"] = score.value.toString()
                                attributes["max"] = score.scale.toString()
                                attributes["aria-label"] = score.source
                            }
                            score.votes?.let { small { +"$it votos" } }
                        }
                    }
                }
            }
            if ("MDBList" in v.results.providers) a("https://mdblist.com/") { +"Data via MDBList" }
        }
        section("om-reviews") {
            id = "opiniones"
            if (v.loadingOpinions) {
                h2 { +"Opiniones" }
                p("om-subtle") { +"Actualizando valoraciones y opiniones…" }
                a("/media?key=${v.browse.key}&opinions=1#opiniones", classes = "om-ai-link") { +"Cargar opiniones" }
                return@section
            }
            h2 { +"Opiniones "; span("om-count") { +v.results.reviews.size.toString() } }
            if (v.results.reviews.isEmpty()) {
                div("om-box om-empty") {
                    icon("users", "icon om-empty-icon")
                    div {
                        h3 { +if (v.results.needsComments(w)) "Activa los comentarios" else "Sin opiniones disponibles" }
                        p { +v.results.noReviews(w) }
                        if (w.kind in listOf(Kind.MOVIE, Kind.SERIES) && !w.key.startsWith("manual-")) div("om-links") {
                            if (v.results.needsComments(w)) a(sources, classes = "btn primary") { icon("settings"); +"Conectar TMDB o Trakt" }
                            else a(sources, classes = "btn") { +"Revisar conexiones" }
                            w.imdbReviews?.let { a(it, target = "_blank") {
                                rel = "noopener noreferrer"; +"Leer opiniones en IMDb"; icon("external")
                            } }
                        }
                    }
                }
            } else {
                if (v.results.canAnalyze) form(action = "/media/analyze#opiniones", method = FormMethod.post, classes = "om-form") {
                    hidden("key", v.browse.key)
                    button(type = ButtonType.submit, classes = "btn") { icon("sparkles"); +"Analizar opiniones con IA" }
                    small { +"Se enviarán las opiniones habilitadas y tus temas favoritos a ${v.results.aiProvider}." }
                } else a(sources, classes = "om-ai-link") {
                    icon("sparkles"); +if (v.results.modelAvailable) "Revisar permisos de análisis" else "Configurar resúmenes con IA"
                }
                v.results.analysis?.let { article("om-box om-opinion") { h3 { +"Análisis asistido por IA" }; p { +it } } }
                reviewList(v.results.reviews, filters, v.browse.key)
            }
        }
    }
}

private fun FlowContent.trackingForm(v: View, w: Work, current: Entry?) {
    h3 { +"Mi seguimiento" }
    action(v, Operation.SAVE, v.browse.key) {
        field("stage", "Estado", current?.stage?.name ?: "PENDING", stages)
        if (w.kind == Kind.SERIES) label("om-field") { span { +"Temporada" }; input(InputType.number, name = "season") { min = "1"; value = (current?.season ?: 1).toString() } }
        if (w.kind == Kind.BOOK) field("percent", "Unidad", if (current?.percent == true) "1" else "0",
            listOf("0" to "Página", "1" to "Porcentaje"))
        w.kind.progress?.let { unit -> label("om-field") { span { +if (w.kind == Kind.BOOK) "Progreso" else unit }; input(InputType.number, name = "progress") { min = "0"; value = (current?.progress ?: 0).toString() } } }
        field("rating", "Mi nota", current?.rating?.toString().orEmpty(), listOf("" to "Sin nota") + GameRating.VALUES.map { it.toString() to GameRating.format(it) })
        label("om-field om-expand") { span { +"Notas privadas" }; textArea { name = "notes"; maxLength = "2000"; +current?.notes.orEmpty() } }
        submit("Guardar", "primary")
    }
    if (current != null) details {
        summary { +"Quitar de la biblioteca" }
        action(v, Operation.REMOVE, w.key) { submit("Confirmar retirada de la biblioteca y las listas", "danger small") }
    }
}

private fun FlowContent.reviewList(reviews: List<Review>, f: Filters, key: String) {
    form(action = "/media#opiniones", method = FormMethod.get, classes = "om-form om-box") {
        hidden("key", key)
        field("source", "Fuente", f.source, listOf("" to "Todas") + reviews.map { it.source }.distinct().map { it to it })
        field("language", "Idioma", f.language, listOf("" to "Todos") + reviewLanguages(reviews))
        field("opinion", "Valoración", f.opinion, listOf("" to "Todas", "good" to "Positivas", "mixed" to "Intermedias", "bad" to "Negativas"))
        field("sort", "Orden", f.sort, listOf("" to "Destacadas", "helpful" to "Más útiles", "date" to "Recientes", "rating" to "Mejor nota"))
        label { input(InputType.checkBox, name = "spoilers") { value = "1"; checked = f.spoilers }; +" Mostrar spoilers" }
        submit("Filtrar")
    }
    val shown = f.filter(reviews)
    p { +"${shown.size} de ${reviews.size} opiniones · Solo se ocultan los spoilers identificados." }
    if (shown.isEmpty()) a("/media?key=$key#opiniones", classes = "btn") { +"Limpiar filtros" }
    shown.forEach { r ->
        article("om-box om-opinion") {
            a(r.link, target = "_blank") { rel = "noopener noreferrer"; +r.label }
            if (r.spoiler) strong { +" · Spoiler" }
            if (r.text.length <= 640) p { +r.text } else {
                p { +r.text.take(640) }
                details { summary { +"Seguir leyendo" }; p { +r.text.drop(640) } }
            }
        }
    }
}
