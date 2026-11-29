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

        suspend fun build(repository: LibraryRepository, view: LibraryView): LibraryPage {
            val all = repository.currentItems()
            val tagNames = repository.tagNames.value
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            return withContext(Dispatchers.Default) {
                val visible = LibraryQuery.apply(all, effectiveView.filter, effectiveView.query, effectiveView.prefs.sort, lists)
                val shown = if (effectiveView.filter.showHidden) all else all.filterNot { it.hidden }
                LibraryPage(
                    view = effectiveView,
                    totalCount = all.size,
                    shownTotal = shown.size,
                    reviewCount = shown.count { it.hltbNeedsReview },
                    items = visible,
                    stats = LibraryStats.of(visible),
                    tags = LibraryQuery.tagOptions(all, effectiveView.filter.tags, tagNames),
                    lists = lists,
                )
            }
        }

        /** Sorted items only, skipping stats and tag histograms (for infinite-scroll pages). */
        suspend fun itemsPage(repository: LibraryRepository, view: LibraryView): Pair<LibraryView, List<GameItem>> {
            val all = repository.currentItems()
            val lists = repository.lists.value
            val effectiveView = normalizeView(view, lists)
            val items = withContext(Dispatchers.Default) {
                LibraryQuery.apply(all, effectiveView.filter, effectiveView.query, effectiveView.prefs.sort, lists)
            }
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
                val shown = if (effectiveView.filter.showHidden) all else all.filterNot { it.hidden }
                LibrarySummary(
                    view = effectiveView,
                    shownTotal = shown.size,
                    itemCount = visible.size,
                    stats = LibraryStats.of(visible),
                    reviewCount = shown.count { it.hltbNeedsReview },
                    targetVisible = visible.any { it.appId == targetAppId },
                )
            }
        }

        private fun normalizeView(view: LibraryView, lists: List<GameList>): LibraryView {
            val validListId = view.filter.listId?.takeIf { id -> lists.any { it.id == id } }
            return if (validListId == view.filter.listId) view
            else view.copy(prefs = view.prefs.copy(filter = view.filter.copy(listId = validListId)))
        }
    }
}
