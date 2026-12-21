package dev.steamshelf.ui.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfList
import dev.steamshelf.shelf.ShelfSort
import dev.steamshelf.shelf.ShelfSortField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfViewModelTest {

    private fun item(key: String, kind: Kind, stage: Stage, activity: Long, hidden: Boolean = false, left: Int? = null) =
        ShelfItem(key = key, kind = kind, title = key, stage = stage, hidden = hidden, lastActivity = activity, minutesLeft = left)

    private val index = ShelfIndex(
        listOf(
            item("owned-1", Kind.GAME, Stage.PENDING, 10),
            item("owned-2", Kind.GAME, Stage.ACTIVE, 50, left = 120),
            item("owned-3", Kind.GAME, Stage.DONE, 70, hidden = true),
            item("movie", Kind.MOVIE, Stage.PENDING, 40, left = 100),
            item("series", Kind.SERIES, Stage.ACTIVE, 90, left = 300),
            item("book", Kind.BOOK, Stage.DROPPED, 20),
        ),
    )

    private fun build(prefs: ShelfPrefs, lists: List<ShelfList> = emptyList(), query: String = "") =
        ShelfViewModel.build(index, lists, prefs, query, loaded = true)

    @Test
    fun `groups by status in Library order, most recent first, without hidden titles`() {
        val content = build(ShelfPrefs())
        assertEquals(listOf(Stage.ACTIVE, Stage.PENDING, Stage.DROPPED), content.sections.map { it.stage })
        assertEquals(listOf("series", "owned-2"), content.sections[0].items.map { it.key })
        assertEquals(listOf("movie", "owned-1"), content.sections[1].items.map { it.key })
        assertEquals(5, content.shownTotal)
        assertEquals(6, content.totalCount)
        assertEquals(520L, content.stats.minutesLeft)
    }

    @Test
    fun `a sort or a single status shows one flat list`() {
        assertTrue(build(ShelfPrefs(sort = ShelfSort(ShelfSortField.NAME))).sections.isEmpty())
        val pending = build(ShelfPrefs(filter = ShelfFilter(stages = setOf(Stage.PENDING))))
        assertTrue(pending.sections.isEmpty())
        assertEquals(listOf("movie", "owned-1"), pending.items.map { it.key })
    }

    @Test
    fun `category chips count across categories while the list keeps to the chosen one`() {
        val content = build(ShelfPrefs(filter = ShelfFilter(kinds = setOf(Kind.GAME))))
        assertEquals(listOf("owned-2", "owned-1"), content.items.map { it.key })
        assertEquals(mapOf(Kind.GAME to 2, Kind.MOVIE to 1, Kind.SERIES to 1, Kind.BOOK to 1), content.kindCounts)
        assertEquals(2, content.shownTotal)
    }

    @Test
    fun `hidden titles come back with the Hidden filter`() {
        val content = build(ShelfPrefs(filter = ShelfFilter(showHidden = true)))
        assertTrue(content.items.any { it.key == "owned-3" })
        assertEquals(6, content.shownTotal)
    }

    @Test
    fun `a list that no longer exists stops filtering`() {
        val content = build(ShelfPrefs(filter = ShelfFilter(listId = "gone")))
        assertEquals(5, content.items.size)
        assertNull(content.applied?.filter?.listId)
        val list = ShelfList("l1", "Weekend", listOf("movie", "owned-1"))
        assertEquals(setOf("movie", "owned-1"), build(ShelfPrefs(filter = ShelfFilter(listId = "l1")), listOf(list)).items.map { it.key }.toSet())
    }

    @Test
    fun `pick up where you left off lists in-progress titles by last activity`() {
        val state = TonightViewModel.build(index, Tonight(), now = 0)
        assertEquals(listOf("series", "owned-2"), state.continuing.map { it.key })
    }
}
