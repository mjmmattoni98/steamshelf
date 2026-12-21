package dev.steamshelf.server.views

import io.ktor.http.encodeURLParameter

import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.GameRecommendation
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.model.RecommendationResult
import dev.steamshelf.model.TasteProfile
import dev.steamshelf.server.Format
import dev.steamshelf.server.format
import dev.steamshelf.server.label
import dev.steamshelf.server.library.LibraryParams
import dev.steamshelf.server.library.LibraryView
import dev.steamshelf.server.library.key
import io.ktor.http.formUrlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.OL
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.ul
import java.util.Locale

data class RecommendationPageModel(
    val result: RecommendationResult,
    val options: RecommendationOptions,
    val availableSources: List<LibrarySource>,
    val hasFamilyGames: Boolean,
    val totalLibraryCount: Int,
    val libraryPrefs: LibraryPrefs = LibraryPrefs(),
) {
    fun queryString(): String {
        val pairs = buildList {
            if (options.mode != RecommendationMode.BACKLOG) add("mode" to options.mode.key)
            options.length?.let { add("length" to it.key) }
            options.source?.let { add("source" to it.key) }
            if (options.linuxOrDeckFriendly) add("compat" to "1")
            if (!options.includeFamily) add("family" to "0")
        }
        return pairs.formUrlEncode()
    }

    fun canonicalUrl(): String {
        val q = queryString()
        return if (q.isEmpty()) "/recommendations" else "/recommendations?$q"
    }
}

fun HTML.recommendationsPage(model: RecommendationPageModel, chrome: PageChrome) {
    page("Recommendations", chrome, "page-recommendations", activeNav = NavSection.RECOMMENDATIONS) {
        div("recommendations") {
            id = "recommendations"
            a(href = "/", classes = "back-link") {
                attributes["data-back"] = ""
                icon("arrow-left")
                span { +"Library" }
            }
            div("rec-page-head") {
                h1 { +"Recommendations" }
                p("hint") {
                    +"Personalized picks from the games you already own, combining your 1–10 ratings, play history, tags, studios, series, game length, compatibility and custom lists."
                }
            }

            if (model.totalLibraryCount == 0) {
                emptyState("No games yet", "Load your library first to get personalized recommendations.") {
                    a(href = "/", classes = "btn primary") { +"Back to library" }
                }
                return@div
            }

            tasteProfileCard(model.result.profile, model.libraryPrefs)

            if (model.result.quickRateCandidates.isNotEmpty()) {
                quickRateCard(model)
            }

            recommendationFilters(model)

            recommendationResults(model)
        }
    }
}

private fun FlowContent.tasteProfileCard(profile: TasteProfile, libraryPrefs: LibraryPrefs) {
    section("card rec-profile") {
        div("rec-profile-head") {
            h2 { +"Your taste profile" }
            span("rec-signal-badge") {
                +when {
                    profile.ratedCount > 0 -> {
                        val avg = profile.averageRating?.let { String.format(Locale.US, "%.1f", it).removeSuffix(".0") }
                        "${Format.number(profile.ratedCount)} ${Format.plural(profile.ratedCount, "game", "games")} rated" +
                            (avg?.let { " · avg $it / 10" } ?: "")
                    }
                    profile.usesPlaytimeFallback -> "Learning from your playtime & lists"
                    else -> "Using community reviews & lists"
                }
            }
        }
        if (profile.ratedCount < 3) {
            p("hint") {
                +if (profile.ratedCount == 0) {
                    "Rate games you've played (1–10) to personalize picks even further. Right now recommendations also draw on your finished games, playtime, dropped titles, lists and reviews."
                } else {
                    "Rate a few more games you've played to sharpen your recommendations further."
                }
            }
        }
        val hasHighlights = profile.topTags.isNotEmpty() || profile.topDevelopers.isNotEmpty() ||
            profile.preferredLengthHours != null || profile.playsOnDeck || profile.playsOnLinux
        if (hasHighlights) {
            div("rec-profile-grid") {
                if (profile.topTags.isNotEmpty()) {
                    div("rec-profile-block") {
                        span("rec-profile-label") { +"Favorite tags" }
                        div("pills") {
                            profile.topTags.take(6).forEach { tag ->
                                // Every title with this genre or tag in the unified Library, games and media alike.
                                val tagHref = "/library?genre=" + dev.steamshelf.shelf.ShelfItem.genreKey(tag.name).encodeURLParameter()
                                a(href = tagHref, classes = "pill neutral tag-link") {
                                    attributes["title"] = "Show ${tag.name} games in library"
                                    span { +tag.name }
                                }
                            }
                        }
                    }
                }
                if (profile.topDevelopers.isNotEmpty()) {
                    div("rec-profile-block") {
                        span("rec-profile-label") { +"Favorite studios" }
                        div("pills") {
                            profile.topDevelopers.take(4).forEach { studio ->
                                val label = studio.averageRating?.let {
                                    "${studio.name} · ${String.format(Locale.US, "%.1f", it).removeSuffix(".0")}"
                                } ?: studio.name
                                pill(label, "neutral")
                            }
                        }
                    }
                }
                if (profile.preferredLengthHours != null || profile.playsOnDeck || profile.playsOnLinux) {
                    div("rec-profile-block") {
                        span("rec-profile-label") { +"Preferences detected" }
                        div("pills") {
                            profile.preferredLengthHours?.let {
                                pill("Usually ~${Format.hours(it)}", "neutral", "clock")
                            }
                            if (profile.playsOnDeck) pill("Steam Deck player", "deck-verified", "check-circle")
                            if (profile.playsOnLinux) pill("Linux player", "native", "terminal")
                        }
                    }
                }
            }
        }
    }
}

private fun FlowContent.quickRateCard(model: RecommendationPageModel) {
    val candidates = model.result.quickRateCandidates
    val openByDefault = model.result.profile.ratedCount < 5
    val query = model.queryString()
    val postUrl = if (query.isEmpty()) "/recommendations/rate" else "/recommendations/rate?$query"

    fun FlowContent.quickRateBody() {
        p("hint") {
            +"Rate games you've already played or dropped (1–10 in 0.5 steps). Recommendations recalculate right away."
        }
        ul("quick-rate-list") {
            candidates.forEach { item ->
                li("quick-rate-row") {
                    a(href = "/games/${item.appId}", classes = "quick-rate-game") {
                        steamImage(item.headerUrls, "quick-rate-art")
                        div("quick-rate-info") {
                            strong("quick-rate-name") { +item.name }
                            span("hint") {
                                +buildQuickRateSubtitle(item)
                            }
                        }
                    }
                    form(action = postUrl, method = FormMethod.post, classes = "quick-rate-form") {
                        attributes["hx-post"] = "/recommendations/rate"
                        attributes["hx-include"] = "#rec-filters"
                        attributes["hx-target"] = "#recommendations"
                        attributes["hx-select"] = "#recommendations"
                        attributes["hx-swap"] = "outerHTML"
                        input(type = InputType.hidden, name = "appId") { value = item.appId.toString() }
                        label("sr-only") {
                            attributes["for"] = "quick-rate-${item.appId}"
                            +"Rating for ${item.name}"
                        }
                        select("quick-rate-select") {
                            id = "quick-rate-${item.appId}"
                            name = "rating"
                            required = true
                            option {
                                value = ""
                                selected = true
                                +"Score…"
                            }
                            GameRating.VALUES.asReversed().forEach { score ->
                                val formatted = GameRating.format(score)
                                option {
                                    value = formatted
                                    +"$formatted / 10"
                                }
                            }
                        }
                        button(type = ButtonType.submit, classes = "btn small") { +"Rate" }
                    }
                }
            }
        }
    }

    if (openByDefault) {
        section("card") {
            h2 { +"Quick-rate games you've played" }
            quickRateBody()
        }
    } else {
        details("card title-details") {
            summary { +"Quick-rate more games you've played (${candidates.size})" }
            quickRateBody()
        }
    }
}

private fun buildQuickRateSubtitle(item: GameItem): String {
    val parts = buildList {
        if (item.status == PlayStatus.FINISHED) add("Finished")
        else if (item.status == PlayStatus.DROPPED) add("Dropped")
        else if (item.status == PlayStatus.PLAYING) add("Playing")
        else if (item.beaten) add("Past main story")
        if (item.game.playtimeKnown && item.game.playtimeForever > 0) {
            add(Format.hours(item.playtimeHours))
        }
    }
    return parts.joinToString(" · ").ifEmpty { item.source.label }
}

private fun FlowContent.recommendationFilters(model: RecommendationPageModel) {
    val opts = model.options
    form(action = "/recommendations", method = FormMethod.get, classes = "card rec-filters") {
        id = "rec-filters"
        attributes["hx-get"] = "/recommendations"
        attributes["hx-target"] = "#rec-results"
        attributes["hx-select"] = "#rec-results"
        attributes["hx-swap"] = "outerHTML"
        attributes["hx-push-url"] = "true"
        attributes["hx-trigger"] = "change, submit"
        attributes["hx-sync"] = "this:replace"
        div("request-bar") { attributes["aria-hidden"] = "true" }

        div("rec-filter-row") {
            fieldSet("rec-filter-group") {
                legend { +"Focus" }
                div("chip-list") {
                    RecommendationMode.entries.forEach { mode ->
                        label("chip") {
                            input(type = InputType.radio, name = "mode") {
                                value = mode.key
                                checked = opts.mode == mode
                            }
                            span { +mode.label }
                        }
                    }
                }
            }
            fieldSet("rec-filter-group") {
                legend { +"Time to beat" }
                div("chip-list") {
                    label("chip") {
                        input(type = InputType.radio, name = "length") {
                            value = ""
                            checked = opts.length == null
                        }
                        span { +"Any" }
                    }
                    listOf(LengthFilter.SHORT, LengthFilter.MEDIUM, LengthFilter.LONG, LengthFilter.VERY_LONG).forEach { len ->
                        label("chip") {
                            input(type = InputType.radio, name = "length") {
                                value = len.key
                                checked = opts.length == len
                            }
                            span { +len.label }
                        }
                    }
                }
            }
        }

        div("rec-filter-row rec-filter-secondary") {
            if (model.availableSources.size > 1) {
                label("field rec-source-field") {
                    span { +"Platform" }
                    select {
                        name = "source"
                        option {
                            value = ""
                            selected = opts.source == null
                            +"All platforms"
                        }
                        model.availableSources.forEach { src ->
                            option {
                                value = src.key
                                selected = opts.source == src
                                +src.label
                            }
                        }
                    }
                }
            }
            div("chip-list") {
                label("chip") {
                    input(type = InputType.checkBox, name = "compat") {
                        value = "1"
                        checked = opts.linuxOrDeckFriendly
                    }
                    span { +"Deck / Linux ready" }
                }
                if (model.hasFamilyGames) {
                    label("chip") {
                        input(type = InputType.checkBox, name = "family") {
                            value = "0"
                            checked = !opts.includeFamily
                        }
                        span { +"Exclude Steam Family" }
                    }
                }
            }
        }
    }
}

private fun FlowContent.recommendationResults(model: RecommendationPageModel) {
    val recs = model.result.recommendations
    section("rec-results") {
        id = "rec-results"
        attributes["aria-label"] = "Recommended games"

        if (recs.isEmpty()) {
            emptyState(
                "No recommendations match these filters",
                "Try widening the length, platform or compatibility filter, or switch to another focus.",
            ) {
                a(href = "/recommendations", classes = "btn") { +"Reset filters" }
            }
            return@section
        }

        p("stats") {
            val showing = Format.number(recs.size)
            val total = Format.number(model.result.totalEligible)
            +if (recs.size < model.result.totalEligible) {
                "Top $showing picks from $total eligible ${Format.plural(model.result.totalEligible, "game", "games")}"
            } else {
                "$showing recommended ${Format.plural(recs.size, "game", "games")}"
            }
        }

        ol("rec-list") {
            recs.forEachIndexed { index, rec ->
                recommendationCard(index + 1, rec)
            }
        }
    }
}

private fun OL.recommendationCard(rank: Int, rec: GameRecommendation) {
    val item = rec.item
    val scoreClass = when {
        rec.matchPercent >= 85 -> "rec-score high"
        rec.matchPercent >= 70 -> "rec-score good"
        else -> "rec-score"
    }
    li(if (rank > 6) "rec-card deferred-card" else "rec-card") {
        a(href = "/games/${item.appId}", classes = "rec-card-link") {
            div("rec-thumb") {
                steamImage(
                    item.headerUrls,
                    "rec-art",
                    lazy = rank > 2,
                    fetchPriority = if (rank == 1) "high" else null,
                )
                span(if (rank <= 3) "list-rank top" else "list-rank") { +"$rank" }
            }
            div("rec-body") {
                div("rec-head") {
                    div("rec-title-wrap") {
                        h3("rec-name") { +item.name }
                        val meta = listOfNotNull(
                            item.store?.developers?.firstOrNull(),
                            item.releaseYear?.toString(),
                            when {
                                item.game.playtimeKnown && item.game.playtimeForever > 0 -> "${Format.hours(item.playtimeHours)} played"
                                item.game.playtimeKnown -> "Never played"
                                else -> null
                            },
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) p("sub") { +meta }
                    }
                    span(scoreClass) {
                        attributes["title"] = "Recommendation match score"
                        +"${rec.matchPercent}% match"
                    }
                }
                div("pills") {
                    sourcePills(item)
                    statusPill(item.status)
                    ratingPill(item.rating)
                    protonPill(item.protonTier, item.linuxNative)
                    deckPill(item.deck, withPrefix = false)
                    hltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
                }
                item.progress?.takeIf { item.game.playtimeForever > 0 }?.let {
                    progressBar(it, label = "Share of a typical main-story run played")
                }
                if (rec.reasons.isNotEmpty()) {
                    ul("rec-reasons") {
                        rec.reasons.forEach { reason ->
                            li { +reason.format() }
                        }
                    }
                }
            }
        }
    }
}
