package dev.steamshelf.server.views.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.UserRatingFilter
import dev.steamshelf.server.views.artworkUrl
import dev.steamshelf.server.views.icon
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.TimeBucket
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.img
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.progress
import kotlinx.html.span
import kotlinx.html.summary
import kotlinx.html.UL
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

// ---- Text ----

fun Tx.kind(kind: Kind): String = when (kind) {
    Kind.GAME -> this("Juego", "Game")
    Kind.MOVIE -> this("Película", "Movie")
    Kind.SERIES -> this("Serie", "Series")
    Kind.ANIME -> this("Anime", "Anime")
    Kind.BOOK -> this("Libro", "Book")
}

fun Tx.kinds(kind: Kind): String = kind.label(locale)

fun Tx.stage(stage: Stage): String = stage.label(locale)

fun Tx.number(value: Long): String = NumberFormat.getIntegerInstance(if (es) Locale.forLanguageTag("es") else Locale.ENGLISH).format(value)

fun Tx.number(value: Int): String = number(value.toLong())

/** "45 min", "3 h 20 min", "1,234 h". */
fun Tx.duration(minutes: Long): String = when {
    minutes < 60 -> "$minutes min"
    minutes < 600 -> {
        val h = minutes / 60
        val m = ((minutes % 60) / 5) * 5
        if (m == 0L) "$h h" else "$h h $m min"
    }
    else -> "${number((minutes / 60.0).roundToInt().toLong())} h"
}

fun Tx.duration(minutes: Int): String = duration(minutes.toLong())

fun Tx.time(bucket: TimeBucket): String = when (bucket) {
    TimeBucket.UNDER_2H -> this("Menos de 2 h", "Under 2 h")
    TimeBucket.SHORT -> this("Menos de 5 h", "Under 5 h")
    TimeBucket.MEDIUM -> "5–15 h"
    TimeBucket.LONG -> "15–40 h"
    TimeBucket.VERY_LONG -> "40 h+"
    TimeBucket.UNKNOWN -> this("Sin datos", "No data")
}

fun Tx.rating(filter: UserRatingFilter): String = when (filter) {
    UserRatingFilter.RATED -> this("Valorados", "Rated")
    UserRatingFilter.UNRATED -> this("Sin valorar", "Unrated")
    UserRatingFilter.AT_LEAST_6 -> "6+"
    UserRatingFilter.AT_LEAST_7 -> "7+"
    UserRatingFilter.AT_LEAST_8 -> "8+"
    UserRatingFilter.AT_LEAST_9 -> "9+"
}

fun Tx.play(state: PlayStateFilter): String = when (state) {
    PlayStateFilter.UNPLAYED -> this("Nunca jugado", "Never played")
    PlayStateFilter.TRIED -> this("Jugado < 2 h", "Played < 2 h")
    PlayStateFilter.IN_PROGRESS -> this("Empezado, sin terminar", "Started, not beaten")
    PlayStateFilter.PLAYING -> this("Jugando", "Playing")
    PlayStateFilter.BEATEN -> this("Historia principal superada", "Past main story")
    PlayStateFilter.FINISHED -> this("Terminado", "Finished")
    PlayStateFilter.RECENT -> this("Últimas 2 semanas", "Last 2 weeks")
    PlayStateFilter.DROPPED -> this("Abandonado", "Dropped")
}

fun Tx.proton(filter: ProtonFilter): String = when (filter) {
    ProtonFilter.NATIVE -> this("Linux nativo", "Native Linux")
    ProtonFilter.PLATINUM -> "Platinum"
    ProtonFilter.GOLD -> "Gold"
    ProtonFilter.SILVER -> "Silver"
    ProtonFilter.BRONZE -> "Bronze"
    ProtonFilter.BORKED -> "Borked"
    ProtonFilter.NO_REPORTS -> this("Sin informes", "No reports")
}

fun Tx.deck(filter: DeckFilter): String = when (filter) {
    DeckFilter.VERIFIED -> this("Verificado", "Verified")
    DeckFilter.PLAYABLE -> this("Jugable", "Playable")
    DeckFilter.UNSUPPORTED -> this("No compatible", "Unsupported")
    DeckFilter.UNKNOWN -> this("Desconocido", "Unknown")
}

fun Tx.players(filter: PlayerModeFilter): String = when (filter) {
    PlayerModeFilter.SINGLE -> this("Un jugador", "Single-player")
    PlayerModeFilter.COOP -> this("Cooperativo", "Co-op")
    PlayerModeFilter.MULTIPLAYER -> this("Multijugador", "Multiplayer")
    PlayerModeFilter.SPLIT_SCREEN -> this("Pantalla dividida", "Local / split screen")
}

fun Tx.source(source: LibrarySource): String = source.label

fun Tx.sort(field: ShelfSortField): String = when (field) {
    ShelfSortField.LAST_ACTIVITY -> this("Actividad reciente", "Last activity")
    ShelfSortField.NAME -> this("Nombre", "Name")
    ShelfSortField.TIME_TO_FINISH -> this("Duración", "Time to finish")
    ShelfSortField.TIME_LEFT -> this("Tiempo restante", "Time left")
    ShelfSortField.USER_RATING -> this("Tu nota", "Your rating")
    ShelfSortField.COMMUNITY -> this("Nota de la comunidad", "Community score")
    ShelfSortField.RELEASE -> this("Fecha de estreno", "Release date")
    ShelfSortField.PLAYTIME -> this("Tiempo jugado (juegos)", "Playtime (games)")
    ShelfSortField.PROTONDB -> this("ProtonDB (juegos)", "ProtonDB (games)")
    ShelfSortField.STEAM_REVIEWS -> this("Reseñas de Steam (juegos)", "Steam reviews (games)")
}

/** The short line under a title: where it's at, in its own terms. */
fun Tx.progressLine(item: ShelfItem): String {
    val entry = item.entry
    val game = item.game
    return when {
        game != null -> {
            val played = if (!game.game.playtimeKnown) this("Tiempo de juego desconocido", "Playtime unknown")
            else if (game.game.playtimeForever == 0) this("Sin jugar", "Never played")
            else duration(game.game.playtimeForever)
            // "3 h of ~12 h" needs a known playtime; otherwise the length stands on its own.
            val unplayed = !game.game.playtimeKnown || game.game.playtimeForever == 0
            listOfNotNull(
                played + (game.beatHours?.let {
                    if (unplayed) " · ~" + duration((it * 60).roundToInt()) else this(" de ~", " of ~") + duration((it * 60).roundToInt())
                } ?: ""),
                item.minutesLeft?.takeIf { it > 0 && item.stage == Stage.ACTIVE }?.let { "≈ " + duration(it) + this(" restantes", " left") },
            ).joinToString(" · ")
        }
        entry != null -> when (item.kind) {
            Kind.SERIES -> if (entry.progress > 0) this("T", "S") + "${entry.season} · E${entry.progress}" +
                (entry.work.seasons.getOrNull(entry.season - 1)?.takeIf { it > 0 }?.let { this(" de ", " of ") + it } ?: "") +
                (if (entry.caughtUp) this(" · al día", " · up to date") else "") else stage(item.stage)
            Kind.ANIME -> if (entry.progress > 0) this("Ep. ", "Ep ") + entry.progress + (entry.work.total?.let { " / $it" } ?: "") else stage(item.stage)
            Kind.BOOK -> when {
                entry.percent && entry.progress > 0 -> "${entry.progress} %"
                entry.progress > 0 -> this("p. ", "p. ") + entry.progress + (entry.work.total?.let { " / $it" } ?: "")
                else -> listOfNotNull(item.creator.ifBlank { null }, entry.work.total?.let { "$it " + this("págs.", "pages") }).joinToString(" · ")
            }
            Kind.MOVIE -> listOfNotNull(item.year?.toString(), entry.work.minutes?.let { "$it min" }).joinToString(" · ")
            Kind.GAME -> if (entry.progress > 0) duration(entry.progress) else stage(item.stage)
        }
        else -> ""
    }.ifBlank { stage(item.stage) }
}

// ---- Covers and cards ----

/** The first of [urls] that loads; app.js tries the rest in order and hides the image when none does. */
fun FlowContent.artwork(urls: List<String>, lazy: Boolean = true, fetchPriority: String? = null, classes: String? = null) {
    val first = urls.firstOrNull() ?: return
    img(src = artworkUrl(first), alt = "", classes = classes) {
        if (lazy && fetchPriority != "high") attributes["loading"] = "lazy"
        if (fetchPriority != null) attributes["fetchpriority"] = fetchPriority
        attributes["decoding"] = "async"
        attributes["referrerpolicy"] = "no-referrer"
        if (urls.size > 1) attributes["data-fallback"] = urls.drop(1).joinToString(" ", transform = ::artworkUrl)
    }
}

/** A typeset cover in the category colour, with the stored artwork on top when there is one. */
fun FlowContent.cover(
    item: ShelfItem,
    lazy: Boolean = true,
    badge: String? = null,
    wide: Boolean = false,
    progress: Boolean = false,
    fetchPriority: String? = null,
) {
    div(if (wide) "s-cover wide" else "s-cover") {
        attributes["data-kind"] = item.kind.name
        span("s-cover-title") { +item.title }
        val header = item.game?.headerUrls
        if (wide && header == null) {
            // Only games have landscape art. A poster keeps its shape, over a blurred copy that fills the sides.
            artwork(item.images, lazy, classes = "s-cover-blur")
            artwork(item.images, lazy, fetchPriority, "s-cover-poster")
        } else {
            artwork(if (wide) header.orEmpty() else item.images, lazy, fetchPriority)
        }
        item.game?.logoUrl?.let { logo ->
            img(src = artworkUrl(logo), alt = "", classes = "s-cover-logo") { attributes["loading"] = if (lazy) "lazy" else "eager" }
        }
        if (badge != null) span("s-badge") { +badge }
        if (progress) item.progress?.takeIf { it > 0f && item.stage != Stage.DONE }?.let { progressBar(it) }
    }
}

/** A plain label: it says something about a title or a list but does nothing, so it doesn't look like a chip. */
fun FlowContent.note(text: String, tag: String? = null) {
    span("s-note") {
        if (tag != null) span("s-tag") { +tag }
        +text
    }
}

/** [text], or its beginning up to a whole word with the rest one tap away. */
fun FlowContent.expandableText(text: String, limit: Int, t: Tx) {
    if (text.length <= limit) {
        p { +text }
        return
    }
    p("s-excerpt") { +excerpt(text, limit) }
    details("s-full") {
        summary {
            span("s-when-closed") { +t("Leer más", "Read more") }
            span("s-when-open") { +t("Leer menos", "Read less") }
        }
        p { +text }
    }
}

/** At most [limit] characters of [text], ending on a whole word. */
internal fun excerpt(text: String, limit: Int): String {
    if (text.length <= limit) return text
    val cut = text.take(limit + 1).indexOfLast { it.isWhitespace() }.takeIf { it > limit / 2 } ?: limit
    return text.take(cut).trimEnd { !it.isLetterOrDigit() } + "…"
}

/** A native progress bar in the category colour (Modern Web Guidance: style <progress>, don't rebuild it). */
fun FlowContent.progressBar(fraction: Float, label: String? = null) {
    progress("s-progress") {
        attributes["max"] = "100"
        attributes["value"] = (fraction * 100).roundToInt().coerceIn(0, 100).toString()
        if (label != null) attributes["aria-label"] = label
        +"${(fraction * 100).roundToInt()} %"
    }
}

fun Tx.badge(item: ShelfItem): String? = when {
    item.hidden -> this("Oculto", "Hidden")
    item.rating != null -> "★ ${GameRating.format(item.rating!!)}"
    else -> null
}

/** Why a search found a title whose name doesn't match. */
private fun FlowContent.noteExcerpt(item: ShelfItem, query: String, t: Tx) {
    if (query.isNotBlank()) item.noteExcerpt(query)?.let { span("s-meta s-found") { +t("En tus notas: ", "In your notes: "); +it } }
}

/** A poster card that links to the title page. */
fun FlowContent.card(item: ShelfItem, t: Tx, lazy: Boolean = true, fetchPriority: String? = null, hideButton: Boolean = false, restore: String? = null, query: String = "") {
    div("s-card") {
        attributes["data-kind"] = item.kind.name
        a(href = ShelfPaths.title(item.key)) {
            cover(item, lazy = lazy, badge = t.badge(item), progress = true, fetchPriority = fetchPriority)
            span("s-name") { +item.title }
            span("s-meta") { +"${t.kind(item.kind)} · ${t.progressLine(item)}" }
            noteExcerpt(item, query, t)
        }
        if (hideButton) hideButton(item, t, restore = restore)
    }
}

fun UL.cardItem(item: ShelfItem, t: Tx, lazy: Boolean, fetchPriority: String? = null, restore: String? = null, query: String = "") {
    li { card(item, t, lazy, fetchPriority, hideButton = true, restore = restore, query = query) }
}

/** Hides or unhides any title without leaving the page (POST /library/hide answers with the new list item). */
/** [restore] is the game status to give back when unhiding, while the page still knows it (the old Undo). */
fun FlowContent.hideButton(item: ShelfItem, t: Tx, layout: String = "grid", restore: String? = null) {
    val label = if (item.hidden) t("Mostrar ", "Unhide ") + item.title else t("Ocultar ", "Hide ") + item.title
    button(type = ButtonType.button, classes = "icon-btn small s-hide") {
        attributes["hx-post"] = "/library/hide"
        attributes["hx-vals"] = """{"key":"${item.key.replace("\"", "")}","hidden":"${!item.hidden}","layout":"$layout"${restore?.let { ",\"restore\":\"$it\"" } ?: ""}}"""
        attributes["hx-target"] = "closest li"
        attributes["hx-swap"] = "outerHTML"
        attributes["data-hidden"] = item.hidden.toString()
        attributes["title"] = label
        attributes["aria-label"] = label
        icon(if (item.hidden) "eye" else "eye-off")
    }
}

/** A list row: thumbnail, title, progress, then [extra] actions. */
fun FlowContent.row(item: ShelfItem, t: Tx, lazy: Boolean = true, query: String = "", extra: (FlowContent.() -> Unit)? = null) {
    div("s-thumb") { cover(item, lazy = lazy) }
    div("s-info") {
        a(href = ShelfPaths.title(item.key)) { +item.title }
        span("s-sub") { +"${t.kind(item.kind)} · ${t.progressLine(item)}" }
        noteExcerpt(item, query, t)
        item.progress?.takeIf { it > 0f && item.stage == Stage.ACTIVE }?.let { progressBar(it) }
    }
    t.badge(item)?.let { span("s-sub") { +it } }
    extra?.invoke(this)
}

fun UL.rowItem(item: ShelfItem, t: Tx, lazy: Boolean, restore: String? = null, query: String = "") {
    li {
        attributes["data-kind"] = item.kind.name
        row(item, t, lazy, query) { hideButton(item, t, "list", restore) }
    }
}

fun FlowContent.kindLink(href: String, label: String, classes: String = "s-chip") {
    a(href = href, classes = classes) { +label }
}
