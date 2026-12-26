package dev.steamshelf.server.views

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.media.asEntry
import dev.steamshelf.server.views.shelf.ShelfNav
import dev.steamshelf.server.views.shelf.ShelfPaths
import dev.steamshelf.server.views.shelf.Tx
import dev.steamshelf.server.views.shelf.duration
import dev.steamshelf.server.views.shelf.expandableText
import dev.steamshelf.server.views.shelf.fact
import dev.steamshelf.server.views.shelf.hero
import dev.steamshelf.media.GameLog
import dev.steamshelf.server.views.shelf.gameJournal
import dev.steamshelf.server.views.shelf.relatedPlaceholder
import dev.steamshelf.server.views.shelf.progressBar as shelfProgress
import dev.steamshelf.server.views.shelf.shelfPage
import dev.steamshelf.shelf.ShelfItem
import io.ktor.http.encodeURLParameter

import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbMatcher
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.steam.SteamMatcher
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.model.CustomTitle
import dev.steamshelf.model.DeckCompat
import dev.steamshelf.model.FULL_CONTROLLER_CATEGORY
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.PARTIAL_CONTROLLER_CATEGORY
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.server.Format
import dev.steamshelf.server.PLAYER_CATEGORY_NAMES
import dev.steamshelf.server.label
import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.LibraryView
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.HTMLTag
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.dd
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.header
import kotlinx.html.id
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.small
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.ul
import kotlinx.html.visit
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.roundToInt

/** The game page. While details are still being fetched, #game reloads itself every couple of seconds. */
fun HTML.gamePage(
    item: GameItem,
    tagNames: Map<Int, String>,
    lists: List<GameList>,
    knownAppIds: Set<Int>,
    loading: Boolean,
    chrome: PageChrome,
    now: Long,
    preserveRating: Boolean = false,
    libraryPrefs: LibraryPrefs = LibraryPrefs(),
    log: GameLog = GameLog.EMPTY,
    revision: Long = 0,
    /** Review filters or an AI summary to show, as a query string. */
    reviewQuery: String = "",
    personalExtras: GamePersonalModel? = null,
) {
    shelfPage(item.name, chrome, ShelfNav.LIBRARY, "page-game") { t ->
        gameHero(item, tagNames, t)
        div("s-wrap") {
            gameContent(item, tagNames, lists, knownAppIds, loading, now, preserveRating, libraryPrefs, embedded = true)
            gameJournal(item.appId, item.name, log, item.beaten, revision, t)
            if (personalExtras != null) gamePersonalExtras(personalExtras, t)
            relatedPlaceholder(ShelfItem.ownedKey(item.appId), item.asEntry(tagNames).work, t)
            section("s-section") {
                attributes["aria-label"] = t("Opiniones", "Reviews")
                div {
                    attributes["hx-get"] = "/media?key=owned-${item.appId}&opinions=1" + if (reviewQuery.isEmpty()) "" else "&$reviewQuery"
                    // Coming back from a filter, the reviews are what the reader is waiting for.
                    attributes["hx-trigger"] = if (reviewQuery.isEmpty()) "revealed" else "load"
                    id = "opiniones"
                    attributes["hx-swap"] = "outerHTML"
                    attributes["aria-live"] = "polite"
                    p("s-sub") { +t("Cargando opiniones…", "Loading reviews…") }
                }
            }
        }
        hltbDialog(item)
        if (!item.source.isSteam) steamDialog(item)
    }
}

/** The shared title header with a game's facts and status. Everything a change can touch has an id, see [gameTarget]. */
private fun FlowContent.gameHero(item: GameItem, tagNames: Map<Int, String>, t: Tx) {
    val row = ShelfItem.of(item, tagNames)
    hero(
        Kind.GAME, row, t,
        back = ShelfPaths.LIBRARY to t("Biblioteca", "Library"),
        label = listOfNotNull(
            t("Juego", "Game"),
            item.releaseYear?.toString(),
            item.store?.developers?.firstOrNull(),
            item.source.label + if (item.familyShared) " · Family" else "",
        ).joinToString(" · "),
        title = item.name,
    ) {
        div("s-hero-status") {
            id = "game-summary"
            div("s-facts") {
                fact(t("Jugado", "Played"), if (item.game.playtimeKnown) t.duration(item.game.playtimeForever) else t("Desconocido", "Unknown"))
                item.beatHours?.let { fact(t("Historia principal", "Main story"), t.duration((it * 60).roundToInt()) + if (item.hltbNeedsReview) " ?" else "") }
                row.minutesLeft?.takeIf { it > 0 }?.let { fact(t("Te falta", "Left"), "≈ " + t.duration(it)) }
                when {
                    item.linuxNative -> fact("Linux", t("Nativo", "Native"))
                    item.protonTier != null -> fact("ProtonDB", item.protonTier!!.label)
                }
                if (item.deck != DeckCompat.UNKNOWN) fact("Steam Deck", item.deck.label)
                item.store?.reviewPercent?.let { fact(t("Reseñas de Steam", "Steam reviews"), "$it %") }
                item.rating?.let { fact(t("Tu nota", "Your rating"), "★ " + GameRating.format(it)) }
            }
            row.progress?.takeIf { it > 0f && row.stage == Stage.ACTIVE }?.let {
                shelfProgress(it, t("Parte de una partida típica ya jugada", "Share of a typical main-story run played"))
            }
            statusForm(item, t)
        }
        if (item.customTitle != null) p("s-sub") { +t("Importado como ${item.originalName}", "Imported as ${item.originalName}") }
        item.store?.shortDescription?.takeIf { it.isNotBlank() }?.let { expandableText(it, 320, t) }
    }
}

private fun FlowContent.statusForm(item: GameItem, t: Tx) {
    form(action = "/games/${item.appId}/status", method = FormMethod.post, classes = "s-status") {
        attributes["hx-post"] = "/games/${item.appId}/status"
        gameTarget()
        span("s-label") {
            id = "game-status-label"
            +t("Tu estado", "Your status")
        }
        div("s-row") {
            attributes["role"] = "group"
            attributes["aria-labelledby"] = "game-status-label"
            listOf(null, PlayStatus.PLAYING, PlayStatus.FINISHED, PlayStatus.DROPPED, PlayStatus.HIDDEN).forEach { option ->
                val key = option?.name?.lowercase() ?: "auto"
                button(type = ButtonType.submit, name = "status", classes = "s-chip") {
                    // htmx puts the focus back on the same button after the swap by its id.
                    id = "game-status-$key"
                    value = key
                    attributes["aria-pressed"] = (item.status == option).toString()
                    +when (option) {
                        null -> t("Automático", "Automatic")
                        PlayStatus.PLAYING -> t("Jugando", "Playing")
                        PlayStatus.FINISHED -> t("Terminado", "Finished")
                        PlayStatus.DROPPED -> t("Abandonado", "Dropped")
                        PlayStatus.HIDDEN -> t("Oculto", "Hidden")
                    }
                }
            }
        }
        details {
            summary { +t("Qué hace cada estado", "What each status does") }
            p("s-sub") {
                +t("Automático da el juego por terminado cuando has jugado lo que dura una partida típica. Jugando lo mantiene entre tus pendientes aunque la superes. Terminado y Abandonado mandan sobre eso y lo quitan de los pendientes; Oculto lo quita de la biblioteca, las estadísticas y los picks al azar.",
                    "Automatic counts a game as beaten once you've played a typical main-story run. Playing keeps it on your backlog even after a typical run. Finished and Dropped override that and take the game off your backlog; Hidden removes it from the library, stats and random picks.")
            }
        }
    }
}

fun FlowContent.gameContent(
    item: GameItem,
    tagNames: Map<Int, String>,
    lists: List<GameList>,
    knownAppIds: Set<Int>,
    loading: Boolean,
    now: Long,
    preserveRating: Boolean = false,
    libraryPrefs: LibraryPrefs = LibraryPrefs(),
    /** On the unified title page the hero above already shows the title and the way back. */
    embedded: Boolean = false,
) {
    div("game") {
        id = "game"
        attributes["data-game-name"] = item.name
        attributes["data-hltb-query"] = HltbMatcher.searchQuery(item.name)
        if (!item.source.isSteam) {
            attributes["data-steam-query"] = SteamMatcher.searchQueries(item.name).firstOrNull() ?: item.name
        }
        if (loading) {
            attributes["hx-get"] = "/games/${item.appId}?poll=1"
            attributes["hx-trigger"] = "load delay:1500ms, game-poll-retry"
            attributes["hx-select"] = "#game"
            attributes["hx-select-oob"] = "#game-summary"
            attributes["hx-swap"] = "outerHTML"
            attributes["hx-sync"] = "this:abort"
        }
        if (!embedded) {
            a(href = "/", classes = "back-link") {
                attributes["data-back"] = ""
                icon("arrow-left")
                span { +"Library" }
            }
            gameHeader(item)
        }
        div("game-grid") {
            div("game-column") {
                playtimeCard(item, now, preserve = preserveRating)
                ratingCard(item, preserve = preserveRating)
                listsCard(item, lists, knownAppIds, preserve = preserveRating)
                hltbCard(item, loading)
            }
            val steamAppId = item.steamAppId
            if (steamAppId != null) {
                div("game-column") {
                    protonCard(item, steamAppId, loading)
                    storeCard(item, tagNames, libraryPrefs)
                    div("link-row") {
                        externalLink("https://store.steampowered.com/app/$steamAppId", "Steam store", "btn")
                        externalLink("https://steamdb.info/app/$steamAppId/", "SteamDB", "btn")
                    }
                    if (!item.source.isSteam) {
                        alternativeTitleCard(item, open = item.customTitle != null || item.headerUrls.isEmpty(), preserve = preserveRating)
                    }
                }
            } else if (!item.source.isSteam) {
                div("game-column") {
                    unmatchedSteamCard(item, loading)
                    alternativeTitleCard(item, open = true, preserve = preserveRating)
                }
            }
        }
    }
}

private fun FlowContent.gameHeader(item: GameItem) {
    val hasHero = item.heroUrls.isNotEmpty()
    header(if (hasHero) "game-header has-hero" else "game-header") {
        if (hasHero) {
            div("game-hero-backdrop") {
                attributes["aria-hidden"] = "true"
                steamImage(item.heroUrls, "hero-art", alt = "", lazy = false, fetchPriority = "low")
            }
        }
        steamImage(item.headerUrls, "header-art", alt = item.name, lazy = false, fetchPriority = "high")
        item.logoUrl?.let { logo ->
            img(src = artworkUrl(logo), alt = "", classes = "game-logo") { attributes["loading"] = "eager" }
        }
        div("game-title") {
            h1 { +item.name }
            if (item.customTitle != null) {
                p("hint") { +"Imported as ${item.originalName}" }
            }
            val byline = listOfNotNull(
                item.store?.developers?.firstOrNull(),
                item.store?.releaseDate?.takeIf { it > 0 }?.let { Format.date(it) },
            ).joinToString(" · ")
            if (byline.isNotEmpty()) p("byline") { +byline }
            div("pills") {
                sourcePills(item)
                ratingPill(item.rating)
                protonPill(item.protonTier, linuxNative = false) { "ProtonDB $it" }
                if (item.linuxNative) protonPill(null, linuxNative = true) { "Linux $it" }
                deckPill(item.deck)
                val store = item.store
                val reviewLabel = store?.reviewLabel
                if (store != null && reviewLabel != null && (store.reviewCount ?: 0) > 0) {
                    pill("$reviewLabel · ${store.reviewPercent ?: 0}%", "neutral")
                }
            }
        }
    }
}

private fun FlowContent.card(title: String, classes: String = "", content: FlowContent.() -> Unit) {
    section("card $classes".trim()) {
        h2 { +title }
        content()
    }
}

private fun FlowContent.tile(value: String, label: String, caption: String? = null) {
    div("tile") {
        strong { +value }
        span { +label }
        if (caption != null) small { +caption }
    }
}

/** What the header leaves out: it already has the total, the progress bar and the status. */
private fun FlowContent.playtimeCard(item: GameItem, now: Long, preserve: Boolean = false) {
    val game = item.game
    card("Your playtime") {
        if (item.source.isSteam) div("tiles") {
            tile(Format.hours(game.playtime2Weeks / 60.0), "Last 2 weeks")
            tile(Format.shortRelativeDate(game.lastPlayed, now), "Last played")
        }
        if (game.playtimeDeck > 0 || game.playtimeLinux > 0) {
            div("tiles") {
                tile(Format.hours(game.playtimeDeck / 60.0), "On Steam Deck")
                tile(Format.hours(game.playtimeLinux / 60.0), "On Linux")
            }
        }
        if (!item.source.isSteam) {
            playtimeForm(item, preserve)
        }
        val progress = item.progress
        val beat = item.beatHours
        if (progress != null && beat != null) {
            val remaining = item.remainingHours ?: 0.0
            p("hint") {
                +when {
                    item.status == PlayStatus.FINISHED -> "Marked as finished."
                    item.dropped -> "Marked as dropped, so it isn't counted in your backlog."
                    item.playing -> "Marked as playing."
                    remaining <= 0.0 -> "You've played longer than a typical main-story run (${Format.hours(beat)})."
                    else -> "${(progress * 100).roundToInt()}% of a typical ${Format.hours(beat)} run · about ${Format.hours(remaining)} to go"
                }
            }
        }
    }
}

private fun FlowContent.playtimeForm(item: GameItem, preserve: Boolean) {
    val known = item.game.playtimeKnown
    val hours = if (known) ManualPlaytime.hoursPart(item.game.playtimeForever).toString() else ""
    val minutes = if (known) ManualPlaytime.minutesPart(item.game.playtimeForever).toString() else ""
    form(action = "/games/${item.appId}/playtime", method = FormMethod.post, classes = "inline-form playtime-form") {
        id = "playtime-form-${item.appId}"
        if (preserve) attributes["hx-preserve"] = "true"
        attributes["hx-post"] = "/games/${item.appId}/playtime"
        gameTarget()
        p("hint") { +"Steam doesn't track this library, so you can enter the playtime yourself." }
        div("field-row") {
            label("field narrow") {
                span { +"Hours" }
                input(type = InputType.number, name = "hours") {
                    value = hours
                    min = "0"
                    max = ManualPlaytime.MAX_HOURS.toString()
                    placeholder = "0"
                    attributes["inputmode"] = "numeric"
                    attributes["autocomplete"] = "off"
                }
            }
            label("field narrow") {
                span { +"Minutes" }
                input(type = InputType.number, name = "minutes") {
                    value = minutes
                    min = "0"
                    max = "59"
                    placeholder = "0"
                    attributes["inputmode"] = "numeric"
                    attributes["autocomplete"] = "off"
                }
            }
        }
        div("actions") {
            button(type = ButtonType.submit, classes = "btn primary") {
                span { +(if (known) "Update playtime" else "Save playtime") }
            }
            if (known) {
                button(type = ButtonType.submit, name = "clear", classes = "btn ghost") {
                    value = "1"
                    span { +"Clear playtime" }
                }
            }
        }
    }
}

/** htmx: replace the whole #game block, aborting any in-flight poll and dropping concurrent writes. */
private fun HTMLTag.gameTarget() {
    attributes["hx-target"] = "#game"
    attributes["hx-select"] = "#game"
    attributes["hx-swap"] = "outerHTML"
    // The header sits outside #game; its parts come along so they never disagree with the cards below.
    attributes["hx-select-oob"] = "#title-cover,#title-head,#game-summary,#game-journal-dates"
    attributes["hx-sync"] = "#game:drop"
    attributes["hx-disabled-elt"] = "#game button[type='submit'], #game button[hx-post], dialog button[hx-post]"
}

private fun FlowContent.ratingCard(item: GameItem, preserve: Boolean = false) {
    val current = item.rating
    val initial = current ?: 7.5
    val initialText = GameRating.format(initial)
    section("card") {
        id = "rating-card-${item.appId}"
        if (preserve) attributes["hx-preserve"] = "true"
        h2 { +"Your rating" }
        form(action = "/games/${item.appId}/rating", method = FormMethod.post, classes = "rating-form") {
            attributes["hx-post"] = "/games/${item.appId}/rating"
            gameTarget()
            attributes["data-rating-form"] = ""
            if (current != null) attributes["data-saved-rating"] = GameRating.format(current)
            div("rating-head") {
                label("rating-label") {
                    attributes["for"] = "rating-slider-${item.appId}"
                    +"Score (1 to 10 in 0.5 steps)"
                }
                div("rating-readout") {
                    icon("star")
                    strong {
                        attributes["data-rating-value"] = ""
                        +initialText
                    }
                    span("rating-out-of") { +"/ 10" }
                    span("rating-state") {
                        attributes["data-rating-state"] = ""
                        if (current != null) attributes["hidden"] = "hidden"
                        +"Not saved yet"
                    }
                }
            }
            div("rating-slider-row") {
                button(type = ButtonType.button, classes = "icon-btn small rating-step-btn") {
                    attributes["data-rating-step"] = "-0.5"
                    attributes["aria-label"] = "Decrease rating by 0.5"
                    attributes["title"] = "-0.5"
                    icon("minus")
                }
                input(type = InputType.range, name = "rating", classes = "rating-slider") {
                    id = "rating-slider-${item.appId}"
                    min = "1"
                    max = "10"
                    step = "0.5"
                    value = initialText
                    attributes["data-rating-slider"] = ""
                    attributes["aria-valuetext"] = "$initialText out of 10"
                    attributes["aria-describedby"] = "rating-help-${item.appId}"
                }
                button(type = ButtonType.button, classes = "icon-btn small rating-step-btn") {
                    attributes["data-rating-step"] = "0.5"
                    attributes["aria-label"] = "Increase rating by 0.5"
                    attributes["title"] = "+0.5"
                    icon("plus")
                }
            }
            div("rating-ticks") {
                attributes["aria-hidden"] = "true"
                (1..10).forEach { n -> span { +n.toString() } }
            }
            div("actions") {
                button(type = ButtonType.submit, classes = "btn primary") {
                    attributes["data-rating-submit"] = ""
                    +(if (current == null) "Save rating" else "Update rating")
                }
                if (current != null) {
                    button(type = ButtonType.submit, name = "clear", classes = "btn ghost") {
                        value = "1"
                        +"Clear rating"
                    }
                }
            }
            p("hint") {
                id = "rating-help-${item.appId}"
                +"Personal ratings improve your game recommendations and let you filter or sort your library."
            }
        }
    }
}

private fun FlowContent.listsCard(item: GameItem, lists: List<GameList>, knownAppIds: Set<Int>, preserve: Boolean = false) {
    card("Lists") {
        if (lists.isNotEmpty()) {
            div("chip-list") {
                lists.forEach { list ->
                    val member = item.appId in list.appIds
                    form(action = "/games/${item.appId}/lists/${list.id}", method = FormMethod.post) {
                        attributes["hx-post"] = "/games/${item.appId}/lists/${list.id}"
                        gameTarget()
                        button(type = ButtonType.submit, classes = "chip") {
                            attributes["aria-pressed"] = member.toString()
                            span { +list.name }
                        }
                    }
                }
            }
            val memberships = lists.mapNotNull { list ->
                val visible = list.appIds.filter { it in knownAppIds }
                val index = visible.indexOf(item.appId)
                if (index >= 0) Triple(list, index, visible.size) else null
            }
            if (memberships.isNotEmpty()) {
                ul("custom-list-games") {
                    memberships.forEach { (list, index, total) ->
                        li("custom-list-item") {
                            span("list-game-link") {
                                strong { +list.name }
                                span("hint") { +"#${index + 1} of $total" }
                            }
                            div("list-item-actions") {
                                form(action = "/games/${item.appId}/lists/${list.id}/move", method = FormMethod.post) {
                                    attributes["hx-post"] = "/games/${item.appId}/lists/${list.id}/move"
                                    gameTarget()
                                    input(type = InputType.hidden, name = "dir") { value = "up" }
                                    button(type = ButtonType.submit, classes = "icon-btn small") {
                                        if (index == 0) attributes["disabled"] = "disabled"
                                        attributes["title"] = "Move up in ${list.name}"
                                        attributes["aria-label"] = "Move up in ${list.name}"
                                        icon("arrow-up")
                                    }
                                }
                                form(action = "/games/${item.appId}/lists/${list.id}/move", method = FormMethod.post) {
                                    attributes["hx-post"] = "/games/${item.appId}/lists/${list.id}/move"
                                    gameTarget()
                                    input(type = InputType.hidden, name = "dir") { value = "down" }
                                    button(type = ButtonType.submit, classes = "icon-btn small") {
                                        if (index == total - 1) attributes["disabled"] = "disabled"
                                        attributes["title"] = "Move down in ${list.name}"
                                        attributes["aria-label"] = "Move down in ${list.name}"
                                        icon("arrow-down")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            p("hint") { +"Create a custom list to keep track of the games you want to play next." }
        }
        form(action = "/games/${item.appId}/lists/new", method = FormMethod.post, classes = "inline-form") {
            id = "lists-new-form-${item.appId}"
            if (preserve) attributes["hx-preserve"] = "true"
            attributes["hx-post"] = "/games/${item.appId}/lists/new"
            gameTarget()
            div("list-create-row") {
                label("field") {
                    span("sr-only") { +"New list name" }
                    input(type = InputType.text, name = "name") {
                        placeholder = "New list name…"
                        maxLength = GameList.MAX_NAME_LENGTH.toString()
                        required = true
                        attributes["autocomplete"] = "off"
                    }
                }
                button(type = ButtonType.submit, classes = "btn") {
                    icon("plus")
                    span { +"Add to new list" }
                }
            }
        }
        div("actions") {
            a(href = "/lists", classes = "link-btn") { +"Manage lists" }
        }
    }
}

private fun FlowContent.hltbCard(item: GameItem, loading: Boolean) {
    val info = item.hltb
    card("HowLongToBeat") {
        when {
            info == null && loading -> loadingRow("Searching HowLongToBeat…")
            info == null -> p { +"Not fetched yet. Sync the library, or search manually." }
            info.hltbId == null -> p { +(if (info.manual) "Marked as not on HowLongToBeat." else "No match found on HowLongToBeat.") }
            else -> {
                div("tiles") {
                    tile(Format.seconds(info.mainSeconds) ?: "–", "Main story", polled(info.mainCount))
                    tile(Format.seconds(info.plusSeconds) ?: "–", "Main + extras", polled(info.plusCount))
                    tile(Format.seconds(info.completionistSeconds) ?: "–", "Completionist", polled(info.completionistCount))
                }
                val name = info.name.orEmpty().let { if (info.releaseYear > 0) "$it (${info.releaseYear})" else it }
                p(if (info.needsReview) "match-line warning-text" else "match-line") {
                    if (info.needsReview) icon("warning")
                    span {
                        +when {
                            info.manual -> "Matched by you: $name"
                            info.needsReview -> "Possible match: $name"
                            else -> "Matched: $name"
                        }
                    }
                }
            }
        }
        div("actions") {
            if (info?.needsReview == true) {
                button(type = ButtonType.button, classes = "btn") {
                    attributes["hx-post"] = "/games/${item.appId}/hltb/confirm"
                    gameTarget()
                    icon("check")
                    span { +"It's right" }
                }
            }
            button(type = ButtonType.button, classes = "btn") {
                attributes["data-dialog-open"] = "hltb-dialog"
                icon("edit")
                span { +(if (info?.hltbId != null) "Wrong game?" else "Search HLTB") }
            }
            info?.hltbId?.let { externalLink(HltbApi.pageUrl(it), "Open on HLTB", "btn ghost") }
        }
    }
}

private fun polled(count: Int): String? = count.takeIf { it > 0 }?.let { "${Format.count(it)} polled" }

private fun FlowContent.protonCard(item: GameItem, steamAppId: Int, loading: Boolean) {
    val info = item.proton
    val tier = info?.tier
    card("ProtonDB") {
        when {
            info == null && loading -> loadingRow("Loading ProtonDB rating…")
            info == null -> p { +"Not fetched yet." }
            tier == null -> p { +"No ProtonDB reports for this game yet." }
            else -> {
                div("proton-summary") {
                    pill(tier.label.uppercase(), "tier-${tier.name.lowercase()} large")
                    span {
                        +(info.confidence?.let { "${Format.count(info.total)} reports · $it confidence" } ?: "${Format.count(info.total)} reports")
                    }
                }
                val extra = listOfNotNull(
                    info.trendingTier?.let { "Trending: ${it.label}" },
                    info.bestReportedTier?.let { "Best reported: ${it.label}" },
                ).joinToString(" · ")
                if (extra.isNotEmpty()) p("hint") { +extra }
            }
        }
        if (item.linuxNative) p("native-note") { +"This game has a native Linux version." }
        div("actions") { externalLink(ProtonDbApi.pageUrl(steamAppId), "Open on ProtonDB", "btn ghost") }
    }
}

private fun FlowContent.storeCard(item: GameItem, tagNames: Map<Int, String>, libraryPrefs: LibraryPrefs) {
    val store = item.store ?: return
    if (!store.found) return
    card("Steam") {
        val platforms = listOfNotNull(
            "Windows".takeIf { store.windows },
            "macOS".takeIf { store.mac },
            "Linux".takeIf { store.linux },
        ).joinToString(", ")
        val players = store.playerCategoryIds.mapNotNull { PLAYER_CATEGORY_NAMES[it] }.joinToString(", ")
        val controller = when {
            FULL_CONTROLLER_CATEGORY in store.controllerCategoryIds -> "Full support"
            PARTIAL_CONTROLLER_CATEGORY in store.controllerCategoryIds -> "Partial support"
            else -> null
        }
        dl("info-list") {
            infoLine("Steam Deck", item.deck.label)
            if (platforms.isNotEmpty()) infoLine("Platforms", platforms)
            if (players.isNotEmpty()) infoLine("Players", players)
            controller?.let { infoLine("Controller", it) }
            val reviewCount = store.reviewCount
            if (reviewCount != null && reviewCount > 0) {
                infoLine("Reviews", "${store.reviewLabel.orEmpty()} (${store.reviewPercent ?: 0}% of ${Format.count(reviewCount)})".trim())
            }
            if (store.publishers.isNotEmpty()) infoLine("Publisher", store.publishers.joinToString(", "))
        }
        val tags = store.tagIds.mapNotNull { id -> tagNames[id]?.let { id to it } }
        if (tags.isNotEmpty()) {
            div("pills tags") {
                tags.forEach { (id, name) ->
                    // Every title with this genre or tag, games and media alike.
                    val tagHref = "/library?genre=" + ShelfItem.genreKey(name).encodeURLParameter()
                    a(href = tagHref, classes = "pill muted tag-link") {
                        attributes["title"] = "Show all $name games in library"
                        span { +name }
                    }
                }
            }
        }
        store.shortDescription?.takeIf { it.isNotBlank() }?.let { p("description") { +it } }
        if (!item.source.isSteam) {
            if (store.manual) p("match-line") { span { +"Matched by you on Steam" } }
            div("actions") {
                button(type = ButtonType.button, classes = "btn") {
                    attributes["data-dialog-open"] = "steam-dialog"
                    icon("edit")
                    span { +"Wrong game?" }
                }
            }
        }
    }
}

private fun FlowContent.unmatchedSteamCard(item: GameItem, loading: Boolean) {
    val store = item.store
    card("Steam") {
        when {
            store == null && loading -> loadingRow("Looking up Steam and ProtonDB details…")
            store == null -> p { +"Not fetched yet. Sync the library, or search manually." }
            store.manual -> p { +"Marked as not on Steam." }
            item.headerUrls.isEmpty() -> p {
                +"No Steam match found. Search Steam to add artwork, ProtonDB ratings and store details — or match on HowLongToBeat for cover art."
            }
            else -> p { +"No Steam match found. Search Steam to add Steam artwork, ProtonDB ratings and store details." }
        }
        div("actions") {
            button(type = ButtonType.button, classes = "btn") {
                attributes["data-dialog-open"] = "steam-dialog"
                icon("search")
                span { +"Search Steam" }
            }
        }
    }
}

private fun FlowContent.alternativeTitleCard(item: GameItem, open: Boolean, preserve: Boolean = false) {
    fun FlowContent.body() {
        p("hint") {
            +"Use a different title for display and automatic Steam / HowLongToBeat matching. Imported as “${item.originalName}”."
        }
        form(action = "/games/${item.appId}/title", method = FormMethod.post, classes = "inline-form") {
            id = "alt-title-form-${item.appId}"
            if (preserve) attributes["hx-preserve"] = "true"
            attributes["hx-post"] = "/games/${item.appId}/title"
            gameTarget()
            label("field") {
                span("sr-only") { +"Alternative title" }
                input(type = InputType.text, name = "title") {
                    value = item.customTitle.orEmpty()
                    placeholder = "Enter full or Steam title…"
                    maxLength = CustomTitle.MAX_LENGTH.toString()
                    attributes["autocomplete"] = "off"
                }
            }
            div("actions") {
                button(type = ButtonType.submit, classes = if (item.headerUrls.isEmpty()) "btn primary" else "btn") {
                    span { +"Save & match" }
                }
                if (item.customTitle != null) {
                    button(type = ButtonType.submit, name = "reset", classes = "btn ghost") {
                        value = "1"
                        span { +"Reset" }
                    }
                }
            }
        }
    }
    if (open) {
        card("Alternative title") { body() }
    } else {
        details("card title-details") {
            summary { +"Alternative title" }
            body()
        }
    }
}

private fun kotlinx.html.DL.infoLine(label: String, value: String) {
    dt { +label }
    dd { +value }
}

private fun FlowContent.loadingRow(text: String) {
    p("loading-row") {
        span("spinner") { attributes["aria-hidden"] = "true" }
        span { +text }
    }
}

private fun FlowContent.externalLink(href: String, text: String, classes: String) {
    a(href = href, classes = classes) {
        attributes["target"] = "_blank"
        attributes["rel"] = "noopener noreferrer"
        span { +text }
        icon("external")
    }
}

/** "Match on HowLongToBeat": opening it runs the same automatic searches as the app's dialog. */
private fun FlowContent.hltbDialog(item: GameItem) {
    dialogElement("dialog") {
        id = "hltb-dialog"
        attributes["closedby"] = "any"
        attributes["aria-labelledby"] = "hltb-title"
        attributes["data-query-attr"] = "hltbQuery"
        div("dialog-head") {
            div {
                h1 {
                    id = "hltb-title"
                    +"Match on HowLongToBeat"
                }
                p {
                    attributes["data-dialog-subtitle"] = ""
                    +item.name
                }
            }
            button(type = ButtonType.button, classes = "icon-btn") {
                attributes["data-dialog-close"] = ""
                attributes["aria-label"] = "Close"
                icon("x")
            }
        }
        searchLandmark {
            form(classes = "dialog-search") {
                attributes["hx-get"] = "/games/${item.appId}/hltb/search"
                attributes["hx-target"] = "#hltb-results"
                attributes["hx-swap"] = "innerHTML"
                attributes["hx-trigger"] = "submit, input changed delay:450ms from:#hltb-q"
                attributes["hx-sync"] = "this:replace"
                attributes["hx-indicator"] = "#hltb-dialog"
                label("search") {
                    icon("search")
                    input(type = InputType.search, name = "q") {
                        id = "hltb-q"
                        value = HltbMatcher.searchQuery(item.name)
                        attributes["aria-label"] = "Search HowLongToBeat"
                        attributes["autocomplete"] = "off"
                        noTextCorrection()
                        attributes["enterkeyhint"] = "search"
                    }
                }
            }
        }
        div("match-results") {
            id = "hltb-results"
            attributes["hx-get"] = "/games/${item.appId}/hltb/search?auto=1"
            attributes["hx-trigger"] = "dialog-open"
            attributes["hx-swap"] = "innerHTML"
            attributes["hx-indicator"] = "#hltb-dialog"
            attributes["aria-live"] = "polite"
        }
        div("dialog-actions") {
            button(type = ButtonType.button, classes = "btn") {
                attributes["hx-post"] = "/games/${item.appId}/hltb/none"
                gameTarget()
                +"Not on HLTB"
            }
            button(type = ButtonType.button, classes = "btn") {
                attributes["hx-post"] = "/games/${item.appId}/hltb/auto"
                gameTarget()
                +"Auto-match"
            }
        }
    }
}

/** Results for the match dialog; [shownQuery] is the search that produced them when it differs from the typed one. */
fun hltbResultsFragment(appId: Int, results: List<HltbGame>, error: String?, shownQuery: String?): String = renderFragment {
    when {
        error != null -> p("error-text") { +error }
        results.isEmpty() -> p("muted-text") { +"No results. Try a shorter or different name." }
        else -> div {
            if (shownQuery != null) p("hint") { +"Results for “$shownQuery”" }
            ul("match-list") {
                results.forEach { result ->
                    li {
                        button(type = ButtonType.button, name = "id", classes = "match") {
                            value = result.id.toString()
                            attributes["hx-post"] = "/games/$appId/hltb/pick"
                            gameTarget()
                            steamImage(listOfNotNull(result.imageUrl), "match-art")
                            span("match-info") {
                                strong { +result.name }
                                val meta = listOfNotNull(
                                    result.releaseYear.takeIf { it > 0 }?.toString(),
                                    result.type?.takeIf { it.isNotBlank() && it != "game" }?.uppercase(),
                                    result.platforms?.takeIf { it.isNotBlank() },
                                ).joinToString(" · ")
                                if (meta.isNotEmpty()) span("meta") { +meta }
                                val times = listOfNotNull(
                                    Format.seconds(result.main)?.let { "Main $it" },
                                    Format.seconds(result.plus)?.let { "+Extras $it" },
                                    Format.seconds(result.completionist)?.let { "100% $it" },
                                ).joinToString(" · ")
                                span("times") { +times.ifEmpty { "No times yet" } }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** "Match on Steam": lets the user pick a Steam store entry (artwork, ProtonDB, Deck compat) for an imported game. */
private fun FlowContent.steamDialog(item: GameItem) {
    dialogElement("dialog") {
        id = "steam-dialog"
        attributes["closedby"] = "any"
        attributes["aria-labelledby"] = "steam-title"
        attributes["data-query-attr"] = "steamQuery"
        div("dialog-head") {
            div {
                h1 {
                    id = "steam-title"
                    +"Match on Steam"
                }
                p {
                    attributes["data-dialog-subtitle"] = ""
                    +item.name
                }
            }
            button(type = ButtonType.button, classes = "icon-btn") {
                attributes["data-dialog-close"] = ""
                attributes["aria-label"] = "Close"
                icon("x")
            }
        }
        searchLandmark {
            form(classes = "dialog-search") {
                attributes["hx-get"] = "/games/${item.appId}/steam/search"
                attributes["hx-target"] = "#steam-results"
                attributes["hx-swap"] = "innerHTML"
                attributes["hx-trigger"] = "submit, input changed delay:450ms from:#steam-q"
                attributes["hx-sync"] = "#steam-dialog:replace"
                attributes["hx-indicator"] = "#steam-dialog"
                label("search") {
                    icon("search")
                    input(type = InputType.search, name = "q") {
                        id = "steam-q"
                        value = SteamMatcher.searchQueries(item.name).firstOrNull() ?: item.name
                        attributes["aria-label"] = "Search Steam"
                        attributes["autocomplete"] = "off"
                        noTextCorrection()
                        attributes["enterkeyhint"] = "search"
                    }
                }
            }
        }
        div("match-results") {
            id = "steam-results"
            attributes["hx-get"] = "/games/${item.appId}/steam/search?auto=1"
            attributes["hx-trigger"] = "dialog-open"
            attributes["hx-swap"] = "innerHTML"
            attributes["hx-sync"] = "#steam-dialog:replace"
            attributes["hx-indicator"] = "#steam-dialog"
            attributes["aria-live"] = "polite"
        }
        div("dialog-actions") {
            button(type = ButtonType.button, classes = "btn") {
                attributes["hx-post"] = "/games/${item.appId}/steam/none"
                gameTarget()
                +"Not on Steam"
            }
            button(type = ButtonType.button, classes = "btn") {
                attributes["hx-post"] = "/games/${item.appId}/steam/auto"
                gameTarget()
                +"Auto-match"
            }
        }
    }
}

/** Results for the Steam match dialog; [shownQuery] is the search that produced them when it differs from the typed one. */
fun steamResultsFragment(appId: Int, results: List<SteamStoreMatch>, error: String?, shownQuery: String?): String = renderFragment {
    when {
        error != null -> p("error-text") { +error }
        results.isEmpty() -> p("muted-text") { +"No results. Try a shorter or different name." }
        else -> div {
            if (shownQuery != null) p("hint") { +"Results for “$shownQuery”" }
            ul("match-list") {
                results.forEach { result ->
                    val store = result.store
                    val artUrls = listOfNotNull(
                        store.headerImage,
                        "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/${result.appId}/header.jpg",
                    ).distinct()
                    val year = store.releaseDate?.takeIf { it > 0 }?.let {
                        Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year.toString()
                    }
                    val meta = listOfNotNull(year, store.developers.firstOrNull()).joinToString(" · ")
                    val deck = DeckCompat.of(store.deckCompat)
                    val summary = listOfNotNull(
                        store.reviewPercent?.takeIf { (store.reviewCount ?: 0) > 0 }?.let { "$it% positive" },
                        deck.takeIf { it != DeckCompat.UNKNOWN }?.let { "Deck ${it.label}" },
                    ).joinToString(" · ")
                    li {
                        button(type = ButtonType.button, name = "id", classes = "match") {
                            value = result.appId.toString()
                            attributes["hx-post"] = "/games/$appId/steam/pick"
                            gameTarget()
                            steamImage(artUrls, "match-art steam-match-art")
                            span("match-info") {
                                strong { +result.name }
                                if (meta.isNotEmpty()) span("meta") { +meta }
                                span("times") { +summary.ifEmpty { "Steam AppID ${result.appId}" } }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** kotlinx.html has no <dialog> builder, so this declares one. */
private class DIALOG(consumer: kotlinx.html.TagConsumer<*>, classes: String?) :
    kotlinx.html.HTMLTag("dialog", consumer, kotlinx.html.attributesMapOf("class", classes), null, false, false),
    kotlinx.html.HtmlBlockTag

private fun FlowContent.dialogElement(classes: String, block: DIALOG.() -> Unit) {
    DIALOG(consumer, classes).visit(block)
}
