package dev.steamshelf.server.library

import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.LibraryStats
import dev.steamshelf.model.TagOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lightweight stats snapshot for a library view (used after quick actions like hiding a game). */
data class LibrarySummary(
    val view: LibraryView,
    val shownTotal: Int,
    val itemCount: Int,
    val stats: LibraryStats,
    val reviewCount: Int,
    val targetVisible: Boolean,
)

/** Everything the library page shows for one [LibraryView]; the same numbers as the app's LibraryViewModel. */
data class LibraryPage(
    val view: LibraryView,
    /** Every owned game, hidden ones included. */
    val totalCount: Int,
    /** Games the view can show at most: hidden ones only count when "show hidden" is on. */
    val shownTotal: Int,
    /** Visible games whose HLTB match should be checked. */
    val reviewCount: Int,
    val items: List<GameItem>,
    val stats: LibraryStats,
    val tags: List<TagOption>,
    val lists: List<GameList> = emptyList(),
) {
    companion object {
        const val PAGE_SIZE = 60

        private class SortedCacheEntry(
            val all: List<GameItem>,
            val lists: List<GameList>,
            val view: LibraryView,
            val items: List<GameItem>,
        )

        private val cacheLock = Any()
        private val sortedCache = ArrayDeque<SortedCacheEntry>(16)

        private suspend fun sortedItems(
            all: List<GameItem>,
            lists: List<GameList>,
            effectiveView: LibraryView,
        ): List<GameItem> {
            synchronized(cacheLock) {
                sortedCache.firstOrNull {
                    it.all === all && it.lists === lists && it.view == effectiveView
                }?.let { return it.items }
            }
            val computed = withContext(Dispatchers.Default) {
                LibraryQuery.apply(all, effectiveView.filter, effectiveView.query, effectiveView.prefs.sort, lists)
            }
            synchronized(cacheLock) {
                if (sortedCache.size >= 16) sortedCache.removeFirst()
                sortedCache.addLast(SortedCacheEntry(all, lists, effectiveView, computed))
            }
            return computed
        }

        suspend fun build(
            repository: LibraryRepository,
            view: LibraryView,
            includeTags: Boolean = true,
        ): LibraryPage {
            val all = repository.currentItems()
            val tagNames = if (includeTags) repository.tagNames.value else emptyMap()
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            val visible = sortedItems(all, lists, effectiveView)
            return withContext(Dispatchers.Default) {
                val (shownTotal, reviewCount) = countShownAndReview(all, effectiveView.filter.showHidden)
                LibraryPage(
                    view = effectiveView,
                    totalCount = all.size,
                    shownTotal = shownTotal,
                    reviewCount = reviewCount,
                    items = visible,
                    stats = LibraryStats.of(visible),
                    tags = if (includeTags) LibraryQuery.tagOptions(all, effectiveView.filter.tags, tagNames) else emptyList(),
                    lists = lists,
                )
            }
        }

        /** Sorted items only, reusing the cached query result across infinite-scroll pages for the same snapshot. */
        suspend fun itemsPage(repository: LibraryRepository, view: LibraryView): Pair<LibraryView, List<GameItem>> {
            val all = repository.currentItems()
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            val items = sortedItems(all, lists, effectiveView)
            return effectiveView to items
        }

        /** Picks one random matching game without sorting or computing page stats. */
        suspend fun randomPick(repository: LibraryRepository, view: LibraryView): GameItem? {
            val all = repository.currentItems()
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            return withContext(Dispatchers.Default) {
                LibraryQuery.filter(all, effectiveView.filter, effectiveView.query, lists).randomOrNull()
            }
        }

        /** Computes summary counts and whether [targetAppId] matches [view], without sorting or tag counts. */
        suspend fun summary(repository: LibraryRepository, view: LibraryView, targetAppId: Int): LibrarySummary {
            val all = repository.currentItems()
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            return withContext(Dispatchers.Default) {
                val visible = LibraryQuery.filter(all, effectiveView.filter, effectiveView.query, lists)
                val (shownTotal, reviewCount) = countShownAndReview(all, effectiveView.filter.showHidden)
                LibrarySummary(
                    view = effectiveView,
                    shownTotal = shownTotal,
                    itemCount = visible.size,
                    stats = LibraryStats.of(visible),
                    reviewCount = reviewCount,
                    targetVisible = visible.any { it.appId == targetAppId },
                )
            }
        }

        private fun countShownAndReview(all: List<GameItem>, showHidden: Boolean): Pair<Int, Int> {
            var shownTotal = 0
            var reviewCount = 0
            for (item in all) {
                if (showHidden || !item.hidden) {
                    shownTotal++
                    if (item.hltbNeedsReview) reviewCount++
                }
            }
            return shownTotal to reviewCount
        }

        private fun normalizeView(view: LibraryView, lists: List<GameList>): LibraryView {
            val validListId = view.filter.listId?.takeIf { id -> lists.any { it.id == id } }
            return if (validListId == view.filter.listId) view
            else view.copy(prefs = view.prefs.copy(filter = view.filter.copy(listId = validListId)))
        }
    }
}
