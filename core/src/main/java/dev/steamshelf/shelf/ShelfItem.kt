package dev.steamshelf.shelf

import dev.steamshelf.media.CollectionList
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Score
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.plainText
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.max
import kotlin.math.roundToInt

/** Reading pace used to turn page counts into time when the user hasn't set one. */
const val DEFAULT_PAGES_PER_HOUR = 40

/** Critic scores at or above this share of their scale count as "well reviewed". */
const val WELL_REVIEWED_PERCENT = 75

/**
 * One title in the unified library: an owned game from the games library or a saved entry from the media
 * shelf. Writes still go to the store that owns the data; this row is a read model for listing, filtering
 * and sorting everything together.
 */
data class ShelfItem(
    /** `owned-<appId>` for owned games, the shelf key otherwise. */
    val key: String,
    val kind: Kind,
    val title: String,
    val year: Int? = null,
    val creator: String = "",
    val images: List<String> = emptyList(),
    val stage: Stage = Stage.PENDING,
    val hidden: Boolean = false,
    val rating: Double? = null,
    /** Total time a typical person needs to finish it; null when unknown. */
    val minutesToFinish: Int? = null,
    /** Time still needed: 0 once completed, null when unknown or dropped. */
    val minutesLeft: Int? = null,
    /** Time already spent (playtime, episodes or pages read). */
    val minutesSpent: Int = 0,
    val community: Score? = null,
    val critics: Score? = null,
    val genres: List<String> = emptyList(),
    /** Epoch milliseconds of the last play, progress change or save; 0 when never. */
    val lastActivity: Long = 0,
    /** Epoch seconds of the release (start of the year when only the year is known). */
    val release: Long? = null,
    val game: GameItem? = null,
    val entry: Entry? = null,
    /** Extra normalised text the search also matches (an imported game's original name). */
    private val alsoKnownAs: String = "",
) {
    val isGame: Boolean get() = kind == Kind.GAME
    val image: String? get() = images.firstOrNull()

    val searchKey: String = buildString {
        append(plainText(title))
        if (creator.isNotBlank()) append(' ').append(plainText(creator))
        if (alsoKnownAs.isNotEmpty()) append(' ').append(alsoKnownAs)
    }

    val genreKeys: Set<String> = genres.mapTo(HashSet(genres.size)) { genreKey(it) }

    val communityPercent: Int? = community?.percentOfScale()
    val criticPercent: Int? = critics?.percentOfScale()

    /** Share already done, 0–1; null when the total isn't known. */
    val progress: Float? = when {
        stage == Stage.DONE -> 1f
        minutesToFinish != null && minutesToFinish > 0 && minutesLeft != null ->
            (1f - minutesLeft.toFloat() / minutesToFinish).coerceIn(0f, 1f)
        else -> null
    }

    companion object {
        fun ownedKey(appId: Int) = "owned-$appId"

        /** Genre and tag names compare without case, accents or punctuation. */
        fun genreKey(name: String): String = plainText(name)

        fun of(game: GameItem, tagNames: Map<Int, String>): ShelfItem {
            val stage = when {
                game.dropped -> Stage.DROPPED
                game.beaten -> Stage.DONE
                game.playing || game.game.playtimeForever > 0 -> Stage.ACTIVE
                else -> Stage.PENDING
            }
            val store = game.store
            return ShelfItem(
                key = ownedKey(game.appId),
                kind = Kind.GAME,
                title = game.name,
                year = game.releaseYear,
                creator = store?.developers?.joinToString().orEmpty(),
                images = game.capsuleUrls,
                stage = stage,
                hidden = game.hidden,
                rating = game.rating,
                minutesToFinish = game.beatHours?.let { (it * 60).roundToInt() },
                minutesLeft = game.remainingHours?.let { (it * 60).roundToInt() },
                minutesSpent = if (game.game.playtimeKnown) game.game.playtimeForever else 0,
                community = store?.reviewPercent?.let { Score("Steam", it.toDouble(), 100, store.reviewCount, percent = true) },
                genres = store?.tagIds.orEmpty().mapNotNull { tagNames[it] },
                lastActivity = game.game.lastPlayed * 1000,
                release = store?.releaseDate?.takeIf { it > 0 },
                game = game,
                alsoKnownAs = if (game.name != game.originalName) plainText(game.originalName) else "",
            )
        }

        fun of(entry: Entry, pagesPerHour: Int = DEFAULT_PAGES_PER_HOUR): ShelfItem {
            val work = entry.work
            val pace = pagesPerHour.coerceIn(5, 500)
            val total: Int? = when (work.kind) {
                Kind.GAME, Kind.MOVIE -> work.minutes
                Kind.SERIES, Kind.ANIME -> work.minutes?.let { per -> work.total?.let { per.toLong() * it } }
                    ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                Kind.BOOK -> work.total?.let { (it * 60L / pace).toInt().coerceAtLeast(1) }
            }
            val spent: Int = when (work.kind) {
                Kind.GAME -> entry.progress
                Kind.MOVIE -> if (entry.stage == Stage.DONE) work.minutes ?: 0 else 0
                Kind.SERIES, Kind.ANIME -> (work.minutes ?: 0) * entry.progress
                Kind.BOOK -> when {
                    entry.percent -> work.total?.let { (it * entry.progress / 100) * 60 / pace } ?: 0
                    else -> entry.progress * 60 / pace
                }
            }
            val left: Int? = when (entry.stage) {
                Stage.DONE -> 0
                Stage.DROPPED -> null
                else -> total?.let { max(0, it - spent) }
            }
            return ShelfItem(
                key = work.key,
                kind = work.kind,
                title = work.title,
                year = work.year,
                creator = work.by,
                images = listOfNotNull(work.image?.takeIf { it.startsWith("https://") }),
                stage = entry.stage,
                hidden = entry.hidden,
                rating = entry.rating,
                minutesToFinish = total,
                minutesLeft = left,
                minutesSpent = spent,
                community = work.score,
                critics = work.criticScore,
                genres = work.genres,
                lastActivity = entry.changed,
                release = work.year?.takeIf { it in 1..9999 }?.let {
                    LocalDate.of(it, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
                },
                entry = entry,
            )
        }
    }
}

private fun Score.percentOfScale(): Int? =
    if (scale <= 0) null else (value / scale * 100).roundToInt().coerceIn(0, 100)

/** A list from either store, as the unified library sees it: an ordered list of keys. */
data class ShelfList(val id: String, val name: String, val keys: List<String>) {
    val keySet: Set<String> by lazy { keys.toHashSet() }

    companion object {
        /** Collections first, then game lists whose name no collection already uses. */
        fun all(collections: List<CollectionList>, gameLists: List<GameList>): List<ShelfList> {
            val result = collections.map { ShelfList(it.id, it.name, it.keys) }.toMutableList()
            for (list in gameLists) {
                if (result.any { it.id == list.id }) continue
                result += ShelfList(list.id, list.name, list.appIds.map(ShelfItem::ownedKey))
            }
            return result
        }
    }
}

/** Every title in the library, built once per snapshot of the two stores. */
class ShelfIndex(val items: List<ShelfItem>) {
    val byKey: Map<String, ShelfItem> = items.associateBy { it.key }

    operator fun get(key: String): ShelfItem? = byKey[key]

    companion object {
        val EMPTY = ShelfIndex(emptyList())

        fun build(
            games: List<GameItem>,
            tagNames: Map<Int, String>,
            shelf: Shelf,
            pagesPerHour: Int = DEFAULT_PAGES_PER_HOUR,
        ): ShelfIndex {
            val rows = ArrayList<ShelfItem>(games.size + shelf.entries.size)
            games.mapTo(rows) { ShelfItem.of(it, tagNames) }
            for (entry in shelf.entries.values) {
                if (entry.work.gameId != null) continue
                rows += ShelfItem.of(entry, pagesPerHour)
            }
            return ShelfIndex(rows)
        }
    }
}

/** Rebuilds the [ShelfIndex] only when one of its inputs is a different object. */
class ShelfIndexCache {
    private class Snapshot(
        val games: List<GameItem>,
        val tagNames: Map<Int, String>,
        val shelf: Shelf,
        val pagesPerHour: Int,
        val index: ShelfIndex,
    )

    @Volatile private var last: Snapshot? = null

    fun get(games: List<GameItem>, tagNames: Map<Int, String>, shelf: Shelf, pagesPerHour: Int = DEFAULT_PAGES_PER_HOUR): ShelfIndex {
        val current = last
        if (current != null && current.games === games && current.tagNames === tagNames &&
            current.shelf === shelf && current.pagesPerHour == pagesPerHour
        ) {
            return current.index
        }
        val built = ShelfIndex.build(games, tagNames, shelf, pagesPerHour)
        last = Snapshot(games, tagNames, shelf, pagesPerHour, built)
        return built
    }
}
