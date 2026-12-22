package dev.steamshelf.server.library

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.UserRatingFilter
import dev.steamshelf.shelf.GamePack
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfSort
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.TimeBucket
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.formUrlEncode

enum class ShelfLayout { GRID, LIST }

/** What the unified Library shows. A null [sort] groups titles by status. */
data class ShelfView(
    val filter: ShelfFilter = ShelfFilter(),
    val sort: ShelfSort? = null,
    val layout: ShelfLayout = ShelfLayout.GRID,
    val query: String = "",
) {
    val grouped: Boolean get() = sort == null
}

/**
 * The Library view as URL parameters, so a view can be bookmarked and Back works. Values are lower case and a
 * group repeats its parameter (`status=active&status=pending`). The game parameters keep the names the games
 * library used, so its old URLs open the same games here.
 */
object ShelfParams {
    const val QUERY = "q"
    const val CATEGORY = "category"
    const val STATUS = "status"
    const val TIME = "time"
    const val LENGTH = "length"
    const val RATING = "rating"
    const val COMMUNITY = "community"
    const val CRITICS = "critics"
    const val LIST = "list"
    const val GENRE = "genre"
    const val HIDDEN = "hidden"
    const val PLAY = "play"
    const val PROTON = "proton"
    const val DECK = "deck"
    const val PLAYERS = "players"
    const val CONTROLLER = "controller"
    const val REVIEW = "review"
    const val HLTB_REVIEW = "hltb_review"
    const val SOURCE = "source"
    const val TAG = "tag"
    const val SORT = "sort"
    const val DESCENDING = "desc"
    const val VIEW = "view"

    /** The sort the page was showing, so choosing another starts in its natural direction. */
    const val PREVIOUS_SORT = "sorted"

    /** `flip:name=value[,value…]`, `clear` or `direction`: one-step changes from chips; never in a canonical URL. */
    const val TOGGLE = "toggle"

    /** Marks a link into the Library from another page: a one-off look that doesn't replace the saved view. */
    const val VISIT = "visit"

    val SCORE_THRESHOLDS = listOf(70, 80, 90)
    val LINUX_READY = listOf(ProtonFilter.NATIVE, ProtonFilter.PLATINUM, ProtonFilter.GOLD)

    private val stateKeys = setOf(
        QUERY, CATEGORY, STATUS, TIME, LENGTH, RATING, COMMUNITY, CRITICS, LIST, GENRE, HIDDEN, PLAY, PROTON, DECK, PLAYERS,
        CONTROLLER, REVIEW, HLTB_REVIEW, SOURCE, TAG, SORT, DESCENDING, VIEW,
    )

    /** Old names for sort fields in games library URLs. */
    private val legacySorts = mapOf(
        "last_played" to ShelfSortField.LAST_ACTIVITY,
        "time_to_beat" to ShelfSortField.TIME_TO_FINISH,
        "reviews" to ShelfSortField.STEAM_REVIEWS,
    )

    /** Whether the URL describes a view at all; a bare `/library` opens the saved one. */
    fun hasState(params: Parameters): Boolean = params.names().any { it in stateKeys }

    /** Applies a `toggle` from a chip to the raw parameters, before parsing. */
    fun applyToggle(params: Parameters): Parameters {
        val toggle = params[TOGGLE]?.trim().orEmpty()
        val builder = ParametersBuilder()
        params.names().filter { it != TOGGLE }.forEach { name -> builder.appendAll(name, params.getAll(name).orEmpty()) }
        when {
            toggle == "clear" -> {
                val keep = listOf(SORT, DESCENDING, VIEW)
                val kept = ParametersBuilder()
                keep.forEach { name -> params.getAll(name)?.let { kept.appendAll(name, it) } }
                return kept.build()
            }
            toggle == "direction" -> {
                val field = sortField(params[SORT])
                val descending = params[DESCENDING]?.let { it == "1" } ?: field?.defaultDescending ?: true
                builder.remove(DESCENDING)
                builder.append(DESCENDING, if (descending) "0" else "1")
            }
            toggle.startsWith("flip:") && '=' in toggle -> {
                val name = toggle.removePrefix("flip:").substringBefore('=')
                val values = toggle.substringAfter('=').split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                if (name in stateKeys && values.isNotEmpty()) {
                    val current = builder.getAll(name).orEmpty().map { it.lowercase() }
                    val next = if (current.containsAll(values)) current - values.toSet() else (current + values).distinct()
                    builder.remove(name)
                    // A single-choice group (list, rating, scores) takes the new value instead of adding to it.
                    val single = name in setOf(LIST, RATING, COMMUNITY, REVIEW)
                    builder.appendAll(name, if (single && !current.containsAll(values)) values else next)
                    // Checking HowLongToBeat matches only makes sense for games.
                    if (name == HLTB_REVIEW && !current.containsAll(values)) {
                        builder.remove(CATEGORY)
                        builder.append(CATEGORY, Kind.GAME.key)
                    }
                }
            }
        }
        return builder.build()
    }

    fun parse(params: Parameters): ShelfView {
        val time = params.enums(TIME, TimeBucket.entries) +
            params.enums(LENGTH, LengthFilter.entries).map { TimeBucket.of(it) }
        val games = GamePack(
            playStates = params.enums(PLAY, PlayStateFilter.entries),
            proton = params.enums(PROTON, ProtonFilter.entries),
            deck = params.enums(DECK, DeckFilter.entries),
            playerModes = params.enums(PLAYERS, PlayerModeFilter.entries),
            fullControllerSupport = params.flag(CONTROLLER),
            minReviewPercent = params[REVIEW]?.toIntOrNull()?.takeIf { it in SCORE_THRESHOLDS } ?: 0,
            hltbNeedsReview = params.flag(HLTB_REVIEW),
            sources = params.enums(SOURCE, LibrarySource.entries),
            tags = params.getAll(TAG).orEmpty().mapNotNull { it.toIntOrNull() }.toSet(),
        )
        val filter = ShelfFilter(
            kinds = params.enums(CATEGORY, Kind.entries),
            stages = params.enums(STATUS, Stage.entries),
            showHidden = params.flag(HIDDEN),
            time = time,
            userRating = params[RATING]?.let { enumOf(it, UserRatingFilter.entries) },
            minCommunity = params[COMMUNITY]?.toIntOrNull()?.takeIf { it in SCORE_THRESHOLDS } ?: 0,
            wellReviewed = params.flag(CRITICS),
            listId = params[LIST]?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 },
            genres = params.getAll(GENRE).orEmpty().map { ShelfItem.genreKey(it) }.filter { it.isNotEmpty() }.take(20).toSet(),
            games = games,
        )
        val field = params[SORT]?.let(::sortField)
        val previous = params[PREVIOUS_SORT]?.let(::sortField)
        val sort = field?.let {
            val descending = when {
                previous != null && previous != it -> it.defaultDescending
                else -> params[DESCENDING]?.let { d -> d == "1" } ?: it.defaultDescending
            }
            ShelfSort(it, descending)
        }
        val layout = if (params[VIEW].equals("list", ignoreCase = true)) ShelfLayout.LIST else ShelfLayout.GRID
        return ShelfView(filter, sort, layout, params[QUERY].orEmpty().trim().take(200))
    }

    /** The canonical query string (without "?"), leaving out defaults. */
    fun encode(view: ShelfView, withQuery: Boolean = true): String {
        val f = view.filter
        val g = f.games
        val pairs = buildList {
            if (withQuery && view.query.isNotBlank()) add(QUERY to view.query)
            f.kinds.sorted().forEach { add(CATEGORY to it.key) }
            f.stages.sorted().forEach { add(STATUS to it.key) }
            f.time.sorted().forEach { add(TIME to it.key) }
            f.userRating?.let { add(RATING to it.key) }
            if (f.minCommunity > 0) add(COMMUNITY to f.minCommunity.toString())
            if (f.wellReviewed) add(CRITICS to "1")
            f.listId?.let { add(LIST to it) }
            f.genres.sorted().forEach { add(GENRE to it) }
            if (f.showHidden) add(HIDDEN to "1")
            g.playStates.sorted().forEach { add(PLAY to it.key) }
            g.proton.sorted().forEach { add(PROTON to it.key) }
            g.deck.sorted().forEach { add(DECK to it.key) }
            g.playerModes.sorted().forEach { add(PLAYERS to it.key) }
            if (g.fullControllerSupport) add(CONTROLLER to "1")
            if (g.minReviewPercent > 0) add(REVIEW to g.minReviewPercent.toString())
            if (g.hltbNeedsReview) add(HLTB_REVIEW to "1")
            g.sources.sorted().forEach { add(SOURCE to it.key) }
            g.tags.sorted().forEach { add(TAG to it.toString()) }
            view.sort?.let {
                add(SORT to it.field.key)
                if (it.descending != it.field.defaultDescending) add(DESCENDING to if (it.descending) "1" else "0")
            }
            if (view.layout == ShelfLayout.LIST) add(VIEW to "list")
        }
        return pairs.formUrlEncode()
    }

    /** `/library?…`. The default view is spelled out as `?view=grid`, because a bare path opens the saved view. */
    fun url(view: ShelfView, path: String = "/library"): String = "$path?" + encode(view).ifEmpty { "$VIEW=grid" }

    /** [url] for links on other pages (Home, Lists, Stats): it opens the view without remembering it. */
    fun visitUrl(view: ShelfView): String = url(view) + "&$VISIT=1"

    /** The same view with [change] applied to its filter. */
    fun url(view: ShelfView, change: (ShelfFilter) -> ShelfFilter): String = url(view.copy(filter = change(view.filter)))

    private fun sortField(value: String?): ShelfSortField? {
        val v = value?.trim()?.lowercase() ?: return null
        return legacySorts[v] ?: ShelfSortField.entries.firstOrNull { it.key == v }
    }

    private fun <E : Enum<E>> Parameters.enums(name: String, entries: List<E>): Set<E> =
        getAll(name).orEmpty().mapNotNull { enumOf(it, entries) }.toCollection(LinkedHashSet())

    private fun Parameters.flag(name: String): Boolean = this[name].let { it == "1" || it == "on" || it == "true" }

    private fun <E : Enum<E>> enumOf(value: String, entries: List<E>): E? =
        entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
}
