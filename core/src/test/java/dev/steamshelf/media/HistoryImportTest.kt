package dev.steamshelf.media

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HistoryImportTest {
    private fun Long?.day() = this?.let { Instant.ofEpochMilli(it).toString().take(10) }
    private fun zip(vararg files: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> files.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() } }
    }.toByteArray()

    private val goodreads = dev.steamshelf.data.fixture("history/goodreads.csv")

    @Test fun goodreadsKeepsShelvesRatingsDatesAndNotes() {
        val (source, rows) = HistoryFiles.parse(("\uFEFF" + goodreads).toByteArray())
        assertEquals(HistorySource.GOODREADS, source)
        assertEquals(listOf(Stage.DONE, Stage.PENDING, Stage.DROPPED, Stage.ACTIVE), rows.map { it.stage })
        val wind = rows[0]
        assertEquals("The Name of the Wind", wind.title)
        assertEquals("Patrick Rothfuss", wind.author)
        assertEquals("9780756404741", wind.isbn)
        assertEquals(10.0, wind.rating!!, .0)
        assertEquals("2024-03-09", wind.finished.day())
        assertEquals("read twice", 1, wind.runs.size)
        assertEquals("Loved \"it\", really. Twice.", wind.notes)
        assertNull("0 means unrated", rows[1].rating)
        assertEquals("Too long", rows[2].notes)
        assertEquals("an ISBN-10 as ISBN-13", "9780441005901", rows[3].isbn)
        rows.forEach { it.entry(it.manualWork()).validate() }
        assertEquals("the same row is the same title", rows[0].manualWork().key, HistoryFiles.parse(goodreads.toByteArray()).second[0].manualWork().key)
    }

    @Test fun letterboxdJoinsItsFilesIntoOneRowPerFilm() {
        val export = zip(
            "watched.csv" to "Date,Name,Year,Letterboxd URI\n2024-01-01,Dune,2021,https://boxd.it/a\n2024-01-01,Heat,1995,https://boxd.it/b\n",
            "ratings.csv" to "Date,Name,Year,Letterboxd URI,Rating\n2024-01-01,Dune,2021,https://boxd.it/a,4.5\n",
            "diary.csv" to "Date,Name,Year,Letterboxd URI,Rating,Rewatch,Tags,Watched Date\n2024-02-03,Dune,2021,https://boxd.it/c,4.5,,,2024-02-02\n2024-03-03,Dune,2021,https://boxd.it/d,5,Yes,,2024-03-01\n",
            "reviews.csv" to "Date,Name,Year,Letterboxd URI,Rating,Rewatch,Review,Tags,Watched Date\n2024-03-03,Dune,2021,https://boxd.it/d,5,Yes,\"Sand, and\nmore sand\",,2024-03-01\n",
            "watchlist.csv" to "Date,Name,Year,Letterboxd URI\n2024-01-01,Stalker,1979,https://boxd.it/e\n",
            "lists/best.csv" to "nonsense", "deleted/diary.csv" to "Date,Name,Year\n2020-01-01,Removed,2000\n",
        )
        val (source, rows) = HistoryFiles.parse(export)
        assertEquals(HistorySource.LETTERBOXD, source)
        assertEquals(setOf("Dune", "Heat", "Stalker"), rows.map { it.title }.toSet())
        val dune = rows.first { it.title == "Dune" }
        assertEquals(10.0, dune.rating!!, .0)
        assertEquals("2024-03-01", dune.finished.day())
        assertEquals(listOf("2024-02-02"), dune.runs.map { it.finished.day() })
        assertEquals("Sand, and more sand", dune.notes)
        assertNull("the day it was logged isn't the day it was watched", rows.first { it.title == "Heat" }.finished)
        assertEquals(Stage.PENDING, rows.first { it.title == "Stalker" }.stage)
        val alone = HistoryFiles.parse("Date,Name,Year,Letterboxd URI,Rating\n2024-01-01,Dune,2021,https://boxd.it/a,0.5\n".toByteArray()).second.single()
        assertEquals(1.0, alone.rating!!, .0)
    }

    private val mal = """<?xml version="1.0" encoding="UTF-8" ?><!DOCTYPE x [<!ENTITY a SYSTEM "file:///etc/passwd">]>
        <myanimelist><myinfo><user_name>me</user_name></myinfo>
        <anime><series_animedb_id>1</series_animedb_id><series_title><![CDATA[Cowboy Bebop]]></series_title><series_type>TV</series_type>
          <series_episodes>26</series_episodes><my_watched_episodes>26</my_watched_episodes><my_start_date>2020-01-02</my_start_date>
          <my_finish_date>2020-02-01</my_finish_date><my_score>9</my_score><my_status>Completed</my_status><my_comments><![CDATA[Space & jazz]]></my_comments>
          <my_times_watched>1</my_times_watched></anime>
        <anime><series_animedb_id>21</series_animedb_id><series_title>One Piece &amp; friends &a;</series_title><series_episodes>0</series_episodes>
          <my_watched_episodes>300</my_watched_episodes><my_start_date>0000-00-00</my_start_date><my_finish_date>0000-00-00</my_finish_date>
          <my_score>0</my_score><my_status>On-Hold</my_status><my_comments></my_comments><my_times_watched>0</my_times_watched></anime>
        </myanimelist>"""

    @Test fun myAnimeListIsReadPlainOrCompressedAndFollowsNoReferences() {
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(mal.toByteArray()) } }.toByteArray()
        for (bytes in listOf(mal.toByteArray(), packed)) {
            val (source, rows) = HistoryFiles.parse(bytes)
            assertEquals(HistorySource.MYANIMELIST, source)
            val bebop = rows[0]
            assertEquals(listOf("Cowboy Bebop", 1, 26, 9.0, "Space & jazz", 1), listOf(bebop.title, bebop.malId, bebop.progress, bebop.rating, bebop.notes, bebop.runs.size))
            assertEquals("2020-01-02" to "2020-02-01", bebop.started.day() to bebop.finished.day())
            assertEquals("One Piece & friends &a;", rows[1].title)
            assertEquals(Triple(Stage.ACTIVE, 300, null), Triple(rows[1].stage, rows[1].progress, rows[1].rating))
        }
    }

    @Test fun retroArchPlaylistKeepsTitlesAndPlatformsWithoutRomPaths() {
        val playlist = """
            {"version":"1.5","items":[
              {"path":"/roms/snes/EarthBound.sfc","label":"EarthBound","db_name":"Nintendo - Super Nintendo Entertainment System.lpl"},
              {"path":"/roms/snes/EarthBound (Disc 2).sfc","label":"EarthBound (Disc 2)","db_name":"Nintendo - Super Nintendo Entertainment System.lpl"}
            ]}
        """.trimIndent()
        val (source, rows) = HistoryFiles.parse(playlist.toByteArray())
        assertEquals(HistorySource.RETROARCH, source)
        assertEquals(1, rows.size)
        assertEquals("EarthBound", rows.single().title)
        assertEquals("Super Nintendo", rows.single().platform)
        assertTrue(rows.single().externalIds.values.none { it.contains("/roms") })
        assertFalse(rows.single().notes.contains("/roms"))
    }

    @Test fun otherFilesAreRefusedWithAReason() {
        for (bad in listOf("", "hello", "a,b\n1,2", "<html></html>", "<myanimelist><manga></manga></myanimelist>", "Date,Name,Year,Letterboxd URI\n")) {
            assertThrows(bad, IllegalArgumentException::class.java) { HistoryFiles.parse(bad.toByteArray()) }
        }
        assertThrows(IllegalArgumentException::class.java) { HistoryFiles.parse(zip("notes.txt" to "x")) }
        assertThrows(IllegalArgumentException::class.java) { HistoryFiles.parse(zip("watched.csv" to "x".repeat(50 * 1024 * 1024))) }
    }

    @Test fun twoViewingsOnOneDayAreTwo() {
        val export = zip("diary.csv" to "Date,Name,Year,Letterboxd URI,Rating,Rewatch,Tags,Watched Date\n1,Dune,2021,u,4,,,2024-02-02\n1,Dune,2021,u,4,Yes,,2024-02-02\n",
            "reviews.csv" to "Date,Name,Year,Letterboxd URI,Rating,Rewatch,Review,Tags,Watched Date\n1,Dune,2021,u,4,,Good,,2024-02-02\n")
        assertEquals(1, HistoryFiles.parse(export).second.single().runs.size)
    }

    @Test(timeout = 20_000) fun hostileFilesEndQuickly() {
        assertThrows("what is skipped counts too", IllegalArgumentException::class.java) {
            HistoryFiles.parse(zip("lists/ignored.csv" to "x".repeat(60 * 1024 * 1024), "watched.csv" to "Name,Letterboxd URI\nDune,u\n"))
        }
        assertThrows(IllegalArgumentException::class.java) { HistoryFiles.parse(("<myanimelist>" + "<anime>".repeat(1_000_000)).toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { HistoryFiles.parse(("<myanimelist><anime>" + "<a>".repeat(1_000_000) + "</anime>").toByteArray()) }
    }
}
