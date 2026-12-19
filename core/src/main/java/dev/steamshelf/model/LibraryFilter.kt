package dev.steamshelf.model

import kotlinx.serialization.Serializable

@Serializable
enum class PlayStateFilter {
    UNPLAYED,
    TRIED,
    IN_PROGRESS,
    PLAYING,
    BEATEN,
    FINISHED,
    RECENT,
    DROPPED;

    fun matches(item: GameItem): Boolean {
        val minutes = item.game.playtimeForever
        return when (this) {
            // A game the user has finished, given up on, or marked as playing isn't "never played".
            UNPLAYED -> item.game.playtimeKnown && minutes == 0 && !item.finished && !item.dropped && !item.playing
            TRIED -> minutes in 1 until 120
            IN_PROGRESS -> (item.playing || minutes > 0) && !item.beaten && !item.dropped
            PLAYING -> item.playing
            BEATEN -> item.beaten
            FINISHED -> item.finished
            RECENT -> item.game.playtime2Weeks > 0
            DROPPED -> item.dropped
        }
    }
}

@Serializable
enum class ProtonFilter {
    NATIVE,
    PLATINUM,
    GOLD,
    SILVER,
    BRONZE,
    BORKED,
    NO_REPORTS;

    fun matches(item: GameItem): Boolean = item.steamAppId != null && when (this) {
        NATIVE -> item.linuxNative
        PLATINUM -> item.protonTier == ProtonTier.PLATINUM
        GOLD -> item.protonTier == ProtonTier.GOLD
        SILVER -> item.protonTier == ProtonTier.SILVER
        BRONZE -> item.protonTier == ProtonTier.BRONZE
        BORKED -> item.protonTier == ProtonTier.BORKED
        NO_REPORTS -> item.protonTier == null || item.protonTier == ProtonTier.PENDING
    }
}

@Serializable
enum class DeckFilter(val compat: DeckCompat) {
    VERIFIED(DeckCompat.VERIFIED),
    PLAYABLE(DeckCompat.PLAYABLE),
    UNSUPPORTED(DeckCompat.UNSUPPORTED),
    UNKNOWN(DeckCompat.UNKNOWN);

    fun matches(item: GameItem): Boolean = item.steamAppId != null && item.deck == compat
}

@Serializable
enum class LengthFilter(val minHours: Double, val maxHours: Double) {
    SHORT(0.0, 5.0),
    MEDIUM(5.0, 15.0),
    LONG(15.0, 40.0),
    VERY_LONG(40.0, Double.MAX_VALUE),
    UNKNOWN(-1.0, -1.0);

    fun matches(item: GameItem): Boolean {
        val hours = item.beatHours
        return if (this == UNKNOWN) hours == null else hours != null && hours >= minHours && hours < maxHours
    }
}

/** Steam "supported player" category ids. */
@Serializable
enum class PlayerModeFilter(val categoryIds: Set<Int>) {
    SINGLE(setOf(2)),
    COOP(setOf(9, 38, 39, 48)),
    MULTIPLAYER(setOf(1, 20, 27, 36, 47, 49)),
    SPLIT_SCREEN(setOf(24, 37, 39));

    fun matches(item: GameItem): Boolean =
        item.store?.playerCategoryIds?.any { it in categoryIds } == true
}

const val FULL_CONTROLLER_CATEGORY = 28
const val PARTIAL_CONTROLLER_CATEGORY = 18

@Serializable
enum class UserRatingFilter {
    RATED,
    UNRATED,
    AT_LEAST_6,
    AT_LEAST_7,
    AT_LEAST_8,
    AT_LEAST_9;

    fun matches(item: GameItem): Boolean = when (this) {
        RATED -> item.rating != null
        UNRATED -> item.rating == null
        AT_LEAST_6 -> (item.rating ?: 0.0) >= 6.0
        AT_LEAST_7 -> (item.rating ?: 0.0) >= 7.0
        AT_LEAST_8 -> (item.rating ?: 0.0) >= 8.0
        AT_LEAST_9 -> (item.rating ?: 0.0) >= 9.0
    }
}

/** Within a group, options are OR-ed; groups are AND-ed. Tags must all match. */
@Serializable
data class LibraryFilter(
    val playStates: Set<PlayStateFilter> = emptySet(),
    val proton: Set<ProtonFilter> = emptySet(),
    val deck: Set<DeckFilter> = emptySet(),
    val length: Set<LengthFilter> = emptySet(),
    val playerModes: Set<PlayerModeFilter> = emptySet(),
    val minReviewPercent: Int = 0,
    val tags: Set<Int> = emptySet(),
    val fullControllerSupport: Boolean = false,
    /** Only automatic HLTB matches that are a fuzzy fit, so the user can check them. */
    val hltbNeedsReview: Boolean = false,
    /** Include games the user marked as hidden. */
    val showHidden: Boolean = false,
    val sources: Set<LibrarySource> = emptySet(),
    /** Restrict to games in the given custom list; null shows the whole library. */
    val listId: String? = null,
    /** Filter by the user's own 1–10 rating. */
    val userRating: UserRatingFilter? = null,
) {
    val activeCount: Int
        get() = listOf(playStates, proton, deck, length, playerModes, tags, sources).count { it.isNotEmpty() } +
            listOf(minReviewPercent > 0, fullControllerSupport, hltbNeedsReview, showHidden, listId != null, userRating != null).count { it }

    fun matches(item: GameItem): Boolean {
        if (item.hidden && !showHidden) return false
        if (sources.isNotEmpty() && item.source !in sources) return false
        if (hltbNeedsReview && !item.hltbNeedsReview) return false
        if (playStates.isNotEmpty() && playStates.none { it.matches(item) }) return false
        if (proton.isNotEmpty() && proton.none { it.matches(item) }) return false
        if (deck.isNotEmpty() && deck.none { it.matches(item) }) return false
        if (length.isNotEmpty() && length.none { it.matches(item) }) return false
        if (playerModes.isNotEmpty() && playerModes.none { it.matches(item) }) return false
        if (minReviewPercent > 0 && (item.store?.reviewPercent ?: -1) < minReviewPercent) return false
        if (tags.isNotEmpty() && !item.tagIdSet.containsAll(tags)) return false
        if (fullControllerSupport && item.store?.controllerCategoryIds?.contains(FULL_CONTROLLER_CATEGORY) != true) {
            return false
        }
        if (userRating != null && !userRating.matches(item)) return false
        return true
    }
}

@Serializable
enum class SortField(val defaultDescending: Boolean) {
    NAME(false),
    PLAYTIME(true),
    LAST_PLAYED(true),
    TIME_TO_BEAT(false),
    TIME_LEFT(false),
    PROTONDB(true),
    REVIEWS(true),
    USER_RATING(true),
    RELEASE(true),
}

@Serializable
data class SortOption(val field: SortField = SortField.NAME, val descending: Boolean = false)

@Serializable
enum class ViewMode { LIST, GRID }

@Serializable
data class LibraryPrefs(
    val filter: LibraryFilter = LibraryFilter(),
    val sort: SortOption = SortOption(),
    val viewMode: ViewMode = ViewMode.LIST,
)

data class TagOption(val id: Int, val name: String, val count: Int)

object LibraryQuery {

    fun filter(
        items: List<GameItem>,
        filter: LibraryFilter,
        query: String,
        lists: List<GameList> = emptyList(),
    ): List<GameItem> {
        val listMembers = filter.listId?.let { id -> lists.firstOrNull { it.id == id }?.appIds?.toSet() }
        val needle = TextNormalizer.normalize(query)
        return items.filter {
            (listMembers == null || it.appId in listMembers) &&
                (needle.isEmpty() || it.searchKey.contains(needle)) &&
                filter.matches(it)
        }
    }

    fun apply(
        items: List<GameItem>,
        filter: LibraryFilter,
        query: String,
        sort: SortOption,
        lists: List<GameList> = emptyList(),
    ): List<GameItem> = filter(items, filter, query, lists).sortedWith(comparator(sort))

    /** Tags that appear on at least two games (or are currently selected), ordered by frequency then name. */
    fun tagOptions(items: List<GameItem>, selected: Set<Int>, names: Map<Int, String>): List<TagOption> {
        val counts = HashMap<Int, Int>()
        items.forEach { item -> item.store?.tagIds?.forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        return counts.entries
            .mapNotNull { (id, count) ->
                val name = names[id] ?: return@mapNotNull null
                if (count >= 2 || id in selected) TagOption(id, name, count) else null
            }
            .sortedWith(
                compareByDescending<TagOption> { it.count }
                    .thenComparator { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name) },
            )
    }

    /** Games without a value for the sort key always go last, whatever the direction. */
    fun comparator(sort: SortOption): Comparator<GameItem> {
        val byName = Comparator<GameItem> { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name) }
        val primary: Comparator<GameItem> = when (sort.field) {
            SortField.NAME -> if (sort.descending) byName.reversed() else byName
            SortField.PLAYTIME -> keyed(sort.descending) { item -> item.game.playtimeForever.takeIf { item.game.playtimeKnown } }
            SortField.LAST_PLAYED -> keyed(sort.descending) { it.game.lastPlayed.takeIf { t -> t > 0 } }
            SortField.TIME_TO_BEAT -> keyed(sort.descending) { it.beatHours }
            SortField.TIME_LEFT -> keyed(sort.descending) { it.remainingHours }
            SortField.PROTONDB -> keyed(sort.descending) { protonScore(it) }
            SortField.REVIEWS -> keyed(sort.descending) { it.store?.reviewPercent }
            SortField.USER_RATING -> keyed(sort.descending) { it.rating }
            SortField.RELEASE -> keyed(sort.descending) { it.store?.releaseDate?.takeIf { d -> d > 0 } }
        }
        return primary.then(byName)
    }

    /** Native Linux ranks above Platinum; no rating sorts last. */
    fun protonScore(item: GameItem): Int? = when {
        item.linuxNative -> 6
        else -> item.protonTier?.score?.takeIf { it > 0 }
    }

    private fun <T : Comparable<T>> keyed(descending: Boolean, selector: (GameItem) -> T?): Comparator<GameItem> =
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

data class LibraryStats(
    val count: Int = 0,
    val playedHours: Double = 0.0,
    val remainingHours: Double = 0.0,
    val withHltb: Int = 0,
    val unplayed: Int = 0,
) {
    companion object {
        fun of(items: List<GameItem>): LibraryStats {
            var playedHours = 0.0
            var remainingHours = 0.0
            var withHltb = 0
            var unplayed = 0
            for (item in items) {
                playedHours += item.playtimeHours
                item.remainingHours?.let { remainingHours += it }
                if (item.beatHours != null) withHltb++
                if (item.game.playtimeKnown && item.game.playtimeForever == 0) unplayed++
            }
            return LibraryStats(
                count = items.size,
                playedHours = playedHours,
                remainingHours = remainingHours,
                withHltb = withHltb,
                unplayed = unplayed,
            )
        }
    }
}
