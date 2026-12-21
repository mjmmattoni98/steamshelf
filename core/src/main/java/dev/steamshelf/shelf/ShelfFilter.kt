package dev.steamshelf.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.media.plainText
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.UserRatingFilter
import kotlinx.serialization.Serializable

/** Time to finish, in minutes. Buckets may overlap ([UNDER_2H] is inside [SHORT]); a group is OR-ed. */
@Serializable
enum class TimeBucket(val minMinutes: Int, val maxMinutes: Int) {
    UNDER_2H(0, 120),
    SHORT(0, 300),
    MEDIUM(300, 900),
    LONG(900, 2400),
    VERY_LONG(2400, Int.MAX_VALUE),
    UNKNOWN(-1, -1);

    fun matches(item: ShelfItem): Boolean {
        val minutes = item.minutesToFinish
        return if (this == UNKNOWN) minutes == null else minutes != null && minutes >= minMinutes && minutes < maxMinutes
    }

    companion object {
        fun of(length: LengthFilter): TimeBucket = when (length) {
            LengthFilter.SHORT -> SHORT
            LengthFilter.MEDIUM -> MEDIUM
            LengthFilter.LONG -> LONG
            LengthFilter.VERY_LONG -> VERY_LONG
            LengthFilter.UNKNOWN -> UNKNOWN
        }
    }
}

/**
 * Filters that only make sense for games. A game must pass them; any other kind ignores them, so turning one
 * on narrows the games without hiding movies, series, anime or books.
 */
@Serializable
data class GamePack(
    val playStates: Set<PlayStateFilter> = emptySet(),
    val proton: Set<ProtonFilter> = emptySet(),
    val deck: Set<DeckFilter> = emptySet(),
    val playerModes: Set<PlayerModeFilter> = emptySet(),
    val fullControllerSupport: Boolean = false,
    val minReviewPercent: Int = 0,
    val hltbNeedsReview: Boolean = false,
    val sources: Set<LibrarySource> = emptySet(),
    /** Steam tag IDs; every one must match. */
    val tags: Set<Int> = emptySet(),
) {
    val activeCount: Int
        get() = listOf(playStates, proton, deck, playerModes, sources, tags).count { it.isNotEmpty() } +
            listOf(fullControllerSupport, minReviewPercent > 0, hltbNeedsReview).count { it }

    val isActive: Boolean get() = activeCount > 0

    /** The same checks as the games library, with hidden games left to the universal filter. */
    private val asLibraryFilter: LibraryFilter by lazy {
        LibraryFilter(
            playStates = playStates, proton = proton, deck = deck, playerModes = playerModes,
            minReviewPercent = minReviewPercent, tags = tags, fullControllerSupport = fullControllerSupport,
            hltbNeedsReview = hltbNeedsReview, showHidden = true, sources = sources,
        )
    }

    fun matches(game: GameItem): Boolean = !isActive || asLibraryFilter.matches(game)

    companion object {
        fun of(filter: LibraryFilter) = GamePack(
            playStates = filter.playStates, proton = filter.proton, deck = filter.deck,
            playerModes = filter.playerModes, fullControllerSupport = filter.fullControllerSupport,
            minReviewPercent = filter.minReviewPercent, hltbNeedsReview = filter.hltbNeedsReview,
            sources = filter.sources, tags = filter.tags,
        )
    }
}

/** Within a group, options are OR-ed; groups are AND-ed; genres must all match. */
@Serializable
data class ShelfFilter(
    val kinds: Set<Kind> = emptySet(),
    val stages: Set<Stage> = emptySet(),
    val showHidden: Boolean = false,
    val time: Set<TimeBucket> = emptySet(),
    val userRating: UserRatingFilter? = null,
    /** Community score at least this share of its scale; 0 for any. */
    val minCommunity: Int = 0,
    /** Critic score of at least [WELL_REVIEWED_PERCENT]. */
    val wellReviewed: Boolean = false,
    val listId: String? = null,
    /** Normalised genre and tag names (see [ShelfItem.genreKey]). */
    val genres: Set<String> = emptySet(),
    val games: GamePack = GamePack(),
) {
    /** Groups that are on, counting the Games pack's groups one by one. Category is not counted. */
    val activeCount: Int
        get() = listOf(stages, time, genres).count { it.isNotEmpty() } +
            listOf(showHidden, userRating != null, minCommunity > 0, wellReviewed, listId != null).count { it } +
            games.activeCount

    /** Games are out of scope, so the Games pack is paused rather than applied. */
    val gamesPaused: Boolean get() = games.isActive && kinds.isNotEmpty() && Kind.GAME !in kinds

    fun matches(item: ShelfItem, list: ShelfList? = null): Boolean {
        if (item.hidden && !showHidden) return false
        if (kinds.isNotEmpty() && item.kind !in kinds) return false
        if (stages.isNotEmpty() && item.stage !in stages) return false
        if (list != null && item.key !in list.keySet) return false
        if (time.isNotEmpty() && time.none { it.matches(item) }) return false
        if (userRating != null && !userRating.matchesRating(item.rating)) return false
        if (minCommunity > 0 && (item.communityPercent ?: -1) < minCommunity) return false
        if (wellReviewed && (item.criticPercent ?: -1) < WELL_REVIEWED_PERCENT) return false
        if (genres.isNotEmpty() && !item.genreKeys.containsAll(genres)) return false
        if (item.isGame && games.isActive) {
            val game = item.game ?: return false
            if (!games.matches(game)) return false
        }
        return true
    }

    companion object {
        /** The games library's saved filter, as a view of games in the unified library. */
        fun ofGames(filter: LibraryFilter): ShelfFilter = ShelfFilter(
            kinds = setOf(Kind.GAME),
            showHidden = filter.showHidden,
            time = filter.length.mapTo(LinkedHashSet()) { TimeBucket.of(it) },
            userRating = filter.userRating,
            listId = filter.listId,
            games = GamePack.of(filter),
        )
    }
}

fun UserRatingFilter.matchesRating(rating: Double?): Boolean = when (this) {
    UserRatingFilter.RATED -> rating != null
    UserRatingFilter.UNRATED -> rating == null
    UserRatingFilter.AT_LEAST_6 -> (rating ?: 0.0) >= 6.0
    UserRatingFilter.AT_LEAST_7 -> (rating ?: 0.0) >= 7.0
    UserRatingFilter.AT_LEAST_8 -> (rating ?: 0.0) >= 8.0
    UserRatingFilter.AT_LEAST_9 -> (rating ?: 0.0) >= 9.0
}

@Serializable
enum class ShelfSortField(val defaultDescending: Boolean, val gamesOnly: Boolean = false) {
    LAST_ACTIVITY(true),
    NAME(false),
    TIME_TO_FINISH(false),
    TIME_LEFT(false),
    USER_RATING(true),
    COMMUNITY(true),
    RELEASE(true),
    PLAYTIME(true, gamesOnly = true),
    PROTONDB(true, gamesOnly = true),
    STEAM_REVIEWS(true, gamesOnly = true),
}

@Serializable
data class ShelfSort(val field: ShelfSortField = ShelfSortField.LAST_ACTIVITY, val descending: Boolean = field.defaultDescending)

data class GenreOption(val key: String, val label: String, val count: Int)

/** Per-kind totals for the "N of M · ≈ X h left" line. */
data class KindTotals(val count: Int = 0, val minutesSpent: Long = 0, val minutesLeft: Long = 0)

data class ShelfStats(
    val count: Int,
    val minutesSpent: Long,
    val minutesLeft: Long,
    val withTime: Int,
    val byKind: Map<Kind, KindTotals>,
) {
    companion object {
        fun of(items: List<ShelfItem>): ShelfStats {
            var spent = 0L
            var left = 0L
            var withTime = 0
            val byKind = HashMap<Kind, KindTotals>()
            for (item in items) {
                spent += item.minutesSpent
                val itemLeft = item.minutesLeft
                if (itemLeft != null) {
                    left += itemLeft
                    withTime++
                }
                val totals = byKind[item.kind] ?: KindTotals()
                byKind[item.kind] = KindTotals(
                    totals.count + 1,
                    totals.minutesSpent + item.minutesSpent,
                    totals.minutesLeft + (itemLeft ?: 0),
                )
            }
            return ShelfStats(items.size, spent, left, withTime, byKind)
        }
    }
}

object ShelfQuery {

    fun filter(
        index: ShelfIndex,
        filter: ShelfFilter,
        query: String = "",
        lists: List<ShelfList> = emptyList(),
    ): List<ShelfItem> {
        val list = filter.listId?.let { id -> lists.firstOrNull { it.id == id } }
        val needle = plainText(query)
        return index.items.filter { item ->
            (needle.isEmpty() || item.searchKey.contains(needle)) && filter.matches(item, list)
        }
    }

    fun apply(
        index: ShelfIndex,
        filter: ShelfFilter,
        query: String,
        sort: ShelfSort,
        lists: List<ShelfList> = emptyList(),
    ): List<ShelfItem> = filter(index, filter, query, lists).sortedWith(comparator(sort))

    /** Genres and tags on at least two titles (or selected), most common first. */
    fun genreOptions(items: List<ShelfItem>, selected: Set<String>): List<GenreOption> {
        val counts = HashMap<String, Int>()
        val labels = HashMap<String, String>()
        for (item in items) {
            for (genre in item.genres) {
                val key = ShelfItem.genreKey(genre)
                if (key.isEmpty()) continue
                counts[key] = (counts[key] ?: 0) + 1
                labels.putIfAbsent(key, genre)
            }
        }
        return counts.entries
            .filter { (key, count) -> count >= 2 || key in selected }
            .map { (key, count) -> GenreOption(key, labels.getValue(key), count) }
            .sortedWith(compareByDescending<GenreOption> { it.count }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    /** Titles without a value for the sort key always go last, whatever the direction. */
    fun comparator(sort: ShelfSort): Comparator<ShelfItem> {
        val byName = Comparator<ShelfItem> { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.title, b.title) }
        val d = sort.descending
        val primary: Comparator<ShelfItem> = when (sort.field) {
            ShelfSortField.NAME -> if (d) byName.reversed() else byName
            ShelfSortField.LAST_ACTIVITY -> keyed(d) { it.lastActivity.takeIf { t -> t > 0 } }
            ShelfSortField.TIME_TO_FINISH -> keyed(d) { it.minutesToFinish }
            ShelfSortField.TIME_LEFT -> keyed(d) { it.minutesLeft }
            ShelfSortField.USER_RATING -> keyed(d) { it.rating }
            ShelfSortField.COMMUNITY -> keyed(d) { it.communityPercent }
            ShelfSortField.RELEASE -> keyed(d) { it.release }
            ShelfSortField.PLAYTIME -> keyed(d) { item -> item.game?.takeIf { it.game.playtimeKnown }?.game?.playtimeForever }
            ShelfSortField.PROTONDB -> keyed(d) { item -> item.game?.let(LibraryQuery::protonScore) }
            ShelfSortField.STEAM_REVIEWS -> keyed(d) { it.game?.store?.reviewPercent }
        }
        return primary.then(byName)
    }

    private fun <T : Comparable<T>> keyed(descending: Boolean, selector: (ShelfItem) -> T?): Comparator<ShelfItem> =
        Comparator { a, b ->
            val ka = selector(a)
            val kb = selector(b)
            when {
                ka == null && kb == null -> 0
                ka == null -> 1
                kb == null -> -1
                descending -> kb.compareTo(ka)
                else -> ka.compareTo(kb)
            }
        }
}
