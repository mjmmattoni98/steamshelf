package dev.steamshelf.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeWayMergeTest {
    private val book = Work("ol-OL893414W", Kind.BOOK, "Dune", isbn = "9781234567890")

    @Test
    fun `independent groups merge without a conflict`() {
        val base = Entry(book, Stage.ACTIVE, 10, rating = 7.0, notes = "base")
        val server = base.copy(rating = 8.0)
        val client = base.copy(notes = "from the phone")
        val outcome = mergeEntryThreeWay(base, server, client, book.key, now = 1_000)
        assertEquals(8.0, outcome.entry.rating)
        assertEquals("from the phone", outcome.entry.notes)
        assertTrue(outcome.conflicts.isEmpty())
    }

    @Test
    fun `the same group changed on both sides keeps the server and reports the diff`() {
        val base = Entry(book, notes = "base")
        val server = base.copy(notes = "web")
        val client = base.copy(notes = "phone")
        val outcome = mergeEntryThreeWay(base, server, client, book.key, now = 1_000)
        assertEquals("web", outcome.entry.notes)
        assertEquals(1, outcome.conflicts.size)
        assertEquals(ConflictGroups.NOTES, outcome.conflicts.single().group)
        assertEquals("web", outcome.conflicts.single().diffs.single().serverText)
        assertEquals("phone", outcome.conflicts.single().diffs.single().clientText)
    }

    @Test
    fun `progress stays atomic so pieces of two states are not mixed`() {
        val base = Entry(book, Stage.ACTIVE, 10, percent = true)
        val server = base.copy(progress = 40)
        val client = base.copy(stage = Stage.DONE, progress = 100)
        val outcome = mergeEntryThreeWay(base, server, client, book.key, now = 1_000)
        assertEquals(40, outcome.entry.progress)
        assertEquals(Stage.ACTIVE, outcome.entry.stage)
        assertEquals(ConflictGroups.PROGRESS, outcome.conflicts.single().group)
    }

    @Test
    fun `resolving a stored conflict can take the phone value for that group only`() {
        var shelf = Shelf().apply(
            Change(Operation.SAVE, book.key, Entry(book, Stage.ACTIVE, 10, notes = "base", rating = 7.0), revision = 0),
            emptySet(),
            100,
        )
        val original = shelf.entries.getValue(book.key)
        shelf = shelf.apply(
            Change(Operation.SAVE, book.key, original.copy(notes = "web"), revision = shelf.revision),
            emptySet(),
            200,
        )
        shelf = shelf.apply(
            Change(
                Operation.SAVE, book.key, original.copy(notes = "phone", rating = 9.0),
                revision = 1, baseEntry = original,
            ),
            emptySet(),
            300,
        )
        // The phone edited from revision 1; the web had already moved the title to revision 2.
        assertEquals("web", shelf.entries.getValue(book.key).notes)
        assertEquals(9.0, shelf.entries.getValue(book.key).rating)
        val conflict = shelf.conflicts.single()
        shelf = shelf.apply(
            Change(
                Operation.RESOLVE_CONFLICT, book.key, revision = shelf.revision,
                conflictId = conflict.id, resolutions = mapOf(ConflictGroups.NOTES to ConflictChoice.MINE),
            ),
            emptySet(),
            400,
        )
        assertEquals("phone", shelf.entries.getValue(book.key).notes)
        assertEquals(9.0, shelf.entries.getValue(book.key).rating)
        assertTrue(shelf.conflicts.isEmpty())
    }
}
