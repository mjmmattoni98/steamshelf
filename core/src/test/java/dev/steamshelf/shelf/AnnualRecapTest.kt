package dev.steamshelf.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.SessionRecord
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class AnnualRecapTest {
    private val book = Work("ol-OL893414W", Kind.BOOK, "Dune", isbn = "9781234567890")
    private val hidden = Work("ol-OL1W", Kind.BOOK, "Secret", isbn = "9780000000001")

    @Test
    fun `hidden titles stay out unless asked, and notes never appear`() {
        val finished = 1_704_067_200_000L // 2024-01-01 UTC
        val shelf = Shelf(
            entries = mapOf(
                book.key to Entry(book, Stage.DONE, finished = finished, notes = "private spoiler", rating = 9.0),
                hidden.key to Entry(hidden, Stage.DONE, finished = finished, hidden = true, notes = "also private"),
            ),
        )
        val recap = AnnualRecapCalculator.compute(shelf, options = RecapOptions(2024), zone = ZoneOffset.UTC)
        assertEquals(1, recap.finishedCount)
        assertTrue(recap.topRated.none { it.title == "Secret" })
        val encoded = recap.toString()
        assertFalse(encoded.contains("private spoiler"))
        assertFalse(encoded.contains("also private"))
    }

    @Test
    fun `session minutes in the year are added per title`() {
        val ended = 1_719_792_000_000L // 2024-07-01 UTC
        val minutes = recapSessionMinutes(
            listOf(
                SessionRecord("s1", book.key, "Dune", Kind.BOOK, ended - 3_600_000, ended, 3_600),
                SessionRecord("s2", book.key, "Dune", Kind.BOOK, ended - 90_000, ended, 90),
            ),
            2024,
            ZoneOffset.UTC,
        )
        assertEquals(62, minutes[book.key])
    }
}
