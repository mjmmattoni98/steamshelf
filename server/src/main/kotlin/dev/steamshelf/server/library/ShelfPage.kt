package dev.steamshelf.server.library

import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.shelf.GenreOption
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfIndexCache
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfList
import dev.steamshelf.shelf.ShelfQuery
import dev.steamshelf.shelf.ShelfSort
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.ShelfStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The unified library's snapshot: both stores joined, rebuilt only when either changes. */
class ShelfService(private val repository: LibraryRepository) {
    private val cache = ShelfIndexCache()

    suspend fun index(): ShelfIndex {
        repository.awaitLoaded()
        val games = repository.currentItems()
        return withContext(Dispatchers.Default) {
            cache.get(games, repository.tagNames.value, repository.shelf.value)
        }
    }

    fun lists(): List<ShelfList> = ShelfList.all(repository.shelf.value.lists, repository.lists.value)

    suspend fun item(key: String): ShelfItem? = index()[key]
}

data class ShelfSection(val stage: Stage, val items: List<ShelfItem>, val total: Int)

/** Everything the Library page shows for one [ShelfView]. */
data class ShelfPage(
    val view: ShelfView,
    /** Titles the view can show at most (hidden ones only when "show hidden" is on). */
    val shownTotal: Int,
    /** Matching titles, sorted; in grouped mode, sorted by last activity. */
    val items: List<ShelfItem>,
    /** Status sections when the view is grouped; empty otherwise. */
    val sections: List<ShelfSection>,
    val stats: ShelfStats,
    /** Matching titles per category, ignoring the category filter (for the category chips). */
    val kindCounts: Map<Kind, Int>,
    /** Visible games whose HowLongToBeat match should be checked. */
    val reviewCount: Int,
    val lists: List<ShelfList>,
    val genres: List<GenreOption>,
) {
    /** Grouped into status sections: no sort chosen and not narrowed to one status. */
    val grouped: Boolean get() = view.sort == null && view.filter.stages.size != 1

    val sort: ShelfSort get() = view.sort ?: ShelfSort(ShelfSortField.LAST_ACTIVITY)

    companion object {
        const val PAGE_SIZE = 60
        const val SECTION_SIZE = 18
        private val SECTION_ORDER = listOf(Stage.ACTIVE, Stage.PENDING, Stage.DONE, Stage.DROPPED)

        suspend fun build(service: ShelfService, view: ShelfView, includeGenres: Boolean = true): ShelfPage {
            val index = service.index()
            val lists = service.lists()
            val normalized = normalize(view, lists)
            return withContext(Dispatchers.Default) {
                val sort = normalized.sort ?: ShelfSort(ShelfSortField.LAST_ACTIVITY)
                val items = ShelfQuery.apply(index, normalized.filter, normalized.query, sort, lists)
                val anyKind = if (normalized.filter.kinds.isEmpty()) items
                else ShelfQuery.filter(index, normalized.filter.copy(kinds = emptySet()), normalized.query, lists)
                val grouped = normalized.sort == null && normalized.filter.stages.size != 1
                val sections = if (!grouped) emptyList() else {
                    val byStage = items.groupBy { it.stage }
                    SECTION_ORDER.mapNotNull { stage ->
                        byStage[stage]?.let { ShelfSection(stage, it.take(SECTION_SIZE), it.size) }
                    }
                }
                var shownTotal = 0
                var reviewCount = 0
                for (item in index.items) {
                    if (normalized.filter.showHidden || !item.hidden) {
                        shownTotal++
                        if (item.game?.hltbNeedsReview == true) reviewCount++
                    }
                }
                ShelfPage(
                    view = normalized,
                    shownTotal = shownTotal,
                    items = items,
                    sections = sections,
                    stats = ShelfStats.of(items),
                    kindCounts = anyKind.groupingBy { it.kind }.eachCount(),
                    reviewCount = reviewCount,
                    lists = lists,
                    genres = if (includeGenres) ShelfQuery.genreOptions(index.items, normalized.filter.genres) else emptyList(),
                )
            }
        }

        /** Sorted matches only, for infinite scroll and random picks. */
        suspend fun items(service: ShelfService, view: ShelfView): Pair<ShelfView, List<ShelfItem>> {
            val index = service.index()
            val lists = service.lists()
            val normalized = normalize(view, lists)
            val sort = normalized.sort ?: ShelfSort(ShelfSortField.LAST_ACTIVITY)
            return normalized to withContext(Dispatchers.Default) {
                ShelfQuery.apply(index, normalized.filter, normalized.query, sort, lists)
            }
        }

        private fun normalize(view: ShelfView, lists: List<ShelfList>): ShelfView {
            val listId = view.filter.listId ?: return view
            return if (lists.any { it.id == listId }) view else view.copy(filter = view.filter.copy(listId = null))
        }
    }
}

/** Visible owned games, for hide/unhide answers that need to know the game behind a key. */
fun ShelfItem.ownedAppId(): Int? = key.takeIf { it.startsWith("owned-") }?.removePrefix("owned-")?.toIntOrNull()
