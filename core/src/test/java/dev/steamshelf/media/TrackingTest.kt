package dev.steamshelf.media

import dev.steamshelf.shelf.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.Year
import java.time.ZoneOffset

class TrackingTest {
    private val show = Work("maze-1", Kind.SERIES, "Severance", 2022, minutes = 50, total = 19, seasons = listOf(9, 10))
    private val book = Work("ol-OL1W", Kind.BOOK, "Piranesi", 2020, total = 272)
    private val film = Work("wiki-1", Kind.MOVIE, "Dune", 2021, minutes = 155)
    private fun Shelf.save(entry: Entry, now: Long = 100) = apply(Change(Operation.SAVE, entry.work.key, entry, revision = revision), emptySet(), now)
    private fun at(date: String) = LocalDate.parse(date).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test fun episodesCountAcrossSeasonsAndTheFinaleFinishesTheSeries() {
        val entry = Entry(show, Stage.ACTIVE, progress = 9, season = 1)
        val next = entry.advance()
        assertEquals(2 to 1, next.season to next.progress)
        assertEquals(10, next.watched)
        assertEquals("seven and a half hours left", 9 * 50, ShelfItem.of(next).minutesLeft)
        assertEquals(500, ShelfItem.of(next).minutesSpent)
        val last = next.advance(8)
        assertEquals(Stage.ACTIVE, last.stage)
        assertEquals(Stage.DONE, last.advance().stage)
        assertFalse(last.advance().canAdvance)
        assertEquals(Stage.DONE, next.advance(50).stage)
    }

    @Test fun aShowStillOnAirWaitsForItsNextEpisodeInsteadOfFinishing() {
        val airing = show.copy(ongoing = true, next = NextEpisode(3, 1, 500))
        val caughtUp = Entry(airing, Stage.ACTIVE, progress = 9, season = 2).advance()
        assertEquals(Stage.ACTIVE, caughtUp.stage)
        assertTrue(caughtUp.caughtUp)
        assertEquals("nothing to suggest tonight", 0, ShelfItem.of(caughtUp).minutesLeft)
        assertEquals("the new season starts at its first episode", 3 to 1, caughtUp.advance().let { it.season to it.progress })
    }

    @Test fun withoutSeasonLengthsALaterSeasonHasNoGuessedTimeLeft() {
        val unknown = show.copy(seasons = emptyList())
        assertNull(ShelfItem.of(Entry(unknown, Stage.ACTIVE, progress = 4, season = 3)).minutesLeft)
        assertEquals(15 * 50, ShelfItem.of(Entry(unknown, Stage.ACTIVE, progress = 4)).minutesLeft)
        assertEquals(3 to 5, Entry(unknown, Stage.ACTIVE, progress = 4, season = 3).advance().let { it.season to it.progress })
    }

    @Test fun readingAndCompletingFillTheProgressIn() {
        assertEquals(40, Entry(book).read(40).progress)
        assertEquals(Stage.DONE, Entry(book, Stage.ACTIVE, 250).read(40).stage)
        assertEquals(272, Entry(book, Stage.ACTIVE, 250).read(40).progress)
        assertEquals(60, Entry(book, Stage.ACTIVE, 50, percent = true).read(27).progress)
        assertEquals(2 to 10, Entry(show).complete().let { it.season to it.progress })
        assertThrows(IllegalArgumentException::class.java) { Entry(film).read(3) }
    }

    @Test fun datesFollowTheStatusAndStayAsCorrected() {
        var shelf = Shelf().save(Entry(book, Stage.ACTIVE, 10), 1_000)
        assertEquals(1_000L, shelf.entries.getValue(book.key).started)
        shelf = shelf.save(shelf.entries.getValue(book.key).copy(stage = Stage.DONE), 5_000)
        assertEquals(1_000L to 5_000L, shelf.entries.getValue(book.key).let { it.started to it.finished })
        shelf = shelf.save(shelf.entries.getValue(book.key).copy(finished = 3_000, notes = "Great"), 9_000)
        assertEquals(3_000L, shelf.entries.getValue(book.key).finished)
        assertEquals("notes and dates aren't progress", 2, shelf.history.size)
        shelf = shelf.save(shelf.entries.getValue(book.key).copy(finished = null), 9_500)
        assertNull("a cleared date stays cleared", shelf.entries.getValue(book.key).finished)
        val again = shelf.save(shelf.entries.getValue(book.key).copy(finished = 3_000).again(20_000), 20_000).entries.getValue(book.key)
        assertEquals(listOf(Run(1_000, 3_000)), again.runs)
        assertEquals(Triple(Stage.ACTIVE, 0, 20_000L), Triple(again.stage, again.progress, again.started))
        val rewatched = Entry(film, Stage.DONE, finished = 1_000).again(2_000)
        assertEquals(Stage.DONE to 2_000L, rewatched.stage to rewatched.finished)
    }

    @Test fun anOlderAppDoesNotEraseWhatItDoesNotKnow() {
        val saved = Entry(book.copy(total = 300, ownLength = true), Stage.DONE, 300, finished = 5_000, runs = listOf(Run(1, 2)))
        val shelf = Shelf(mapOf(book.key to saved), entryRevisions = mapOf(book.key to 0))
        val old = """{"op":"SAVE","key":"${book.key}","revision":0,"entry":{"work":{"key":"${book.key}","kind":"BOOK","title":"Piranesi","total":272},"stage":"DONE","progress":272,"rating":9.0}}"""
        val change = Json.decodeFromString(Change.serializer(), old)
        val next = shelf.apply(change.upgraded(shelf), emptySet(), 9_000).entries.getValue(book.key)
        assertEquals(9.0, next.rating!!, .0)
        assertEquals(5_000L, next.finished)
        assertEquals(listOf(Run(1, 2)), next.runs)
        assertEquals(300, next.work.total)
        assertSame("a current app may clear them", change.copy(schema = CHANGE_SCHEMA).let { it }.entry, change.copy(schema = CHANGE_SCHEMA).upgraded(shelf).entry)
    }

    @Test fun catalogUpdatesReachSavedTitlesWithoutConflictingWithAnEdit() {
        val shelf = Shelf().save(Entry(show.copy(total = null, seasons = emptyList()), Stage.ACTIVE, 3))
        val edit = Change(Operation.SAVE, show.key, shelf.entries.getValue(show.key).advance(), revision = shelf.revision)
        val refreshed = shelf.withCatalog(mapOf(show.key to show.copy(checked = 50)))
        assertTrue(refreshed.revision > shelf.revision)
        val saved = refreshed.apply(edit, emptySet(), 200).entries.getValue(show.key)
        assertEquals("the edit keeps the newer length", listOf(9, 10), saved.work.seasons)
        assertEquals(4, saved.progress)
        val own = Shelf().save(Entry(book.copy(total = 111, ownLength = true)))
        assertSame(own, own.withCatalog(mapOf(book.key to book.copy(checked = 9))))
    }

    @Test fun oldHistoryGivesFinishDatesOnce() {
        val shelf = Shelf(mapOf(book.key to Entry(book, Stage.DONE), film.key to Entry(film, Stage.DONE)), history = listOf(
            Activity("Piranesi", Kind.BOOK, "Terminado · ★ 9", 900), Activity("Piranesi", Kind.BOOK, "Terminado", 500), Activity("Piranesi", Kind.BOOK, "En curso", 100)))
        val dated = shelf.withDatesFromHistory()
        assertEquals("the first time it was marked", 500L, dated.entries.getValue(book.key).finished)
        assertNull(dated.entries.getValue(film.key).finished)
        assertSame(dated, dated.withDatesFromHistory())
    }

    @Test fun historySpeaksThePagesLanguageAndRatingsCountOnceAMonth() {
        var shelf = Shelf()
        var entry = Entry(show, Stage.ACTIVE, 1, rating = 8.0)
        repeat(4) { shelf = shelf.save(entry, at("2026-05-0${it + 1}")); entry = entry.advance() }
        shelf = shelf.save(Entry(film, Stage.DONE, rating = 6.0), at("2026-05-20"))
        assertEquals("In progress · S1 · E4 · ★ 8", shelf.history[1].describe(MediaLocale.EN))
        assertEquals("En curso · T1 · E4 · ★ 8", shelf.history[1].describe(MediaLocale.ES))
        assertEquals("Terminado", Activity("x", Kind.BOOK, "Terminado", 1).describe(MediaLocale.EN))
        val month = Discovery(shelf, emptyList(), emptyMap()).summary().monthly.single()
        assertEquals(7.0, month.average, .001)
        assertEquals(2, month.count)
    }

    @Test fun viewsPaceAndGameNotesAreKept() {
        val filter = ShelfFilter(kinds = setOf(Kind.BOOK), time = setOf(TimeBucket.SHORT))
        var shelf = Shelf().save(Entry(book))
        fun change(change: Change) { shelf = shelf.apply(change.copy(revision = shelf.revision), setOf("owned-5"), 10) }
        change(Change(Operation.VIEW, view = savedView(" Short books ", ViewState(filter, query = "pir")), revision = 0))
        assertEquals("Short books", shelf.views.single().name)
        assertEquals(filter, shelf.views.single().open()!!.filter)
        assertEquals("272 pages take almost 7 hours", 0, shelf.views.single().open()!!.count(ShelfIndex.build(emptyList(), emptyMap(), shelf), emptyList()))
        change(Change(Operation.PACE, value = 80, revision = 0))
        assertEquals("at twice the pace it fits", 1, shelf.views.single().open()!!.count(ShelfIndex.build(emptyList(), emptyMap(), shelf), emptyList()))
        assertThrows(IllegalArgumentException::class.java) { change(Change(Operation.PACE, value = 2, revision = 0)) }
        change(Change(Operation.VIEW, view = savedView("short BOOKS", ViewState()), revision = 0))
        assertEquals("the same name replaces it", 1, shelf.views.size)
        change(Change(Operation.VIEW_DELETE, list = shelf.views.single().id, revision = 0))
        assertTrue(shelf.views.isEmpty())
        change(Change(Operation.GAME, "owned-5", game = GameLog("PROTON_LOG=1"), revision = 0))
        assertThrows(IllegalArgumentException::class.java) { change(Change(Operation.GAME, "owned-6", game = GameLog("x"), revision = 0)) }
        assertEquals("PROTON_LOG=1", shelf.gameLogs.getValue("owned-5").notes)
        assertNull("a filter from a newer version", SavedView("a", "b", """{"filter":{"kinds":["COMIC"]}}""").open())
        val restored = Json.decodeFromString(Shelf.serializer(), Json.encodeToString(Shelf.serializer(), shelf))
        assertEquals(shelf, restored)
        assertEquals(shelf.etag, restored.etag)
    }

    @Test fun searchFindsNotesAndShowsWhy() {
        val item = ShelfItem.of(Entry(book, notes = "Me lo prestó Marta.\nEl final con el océano y las estatuas es una maravilla que no olvidaré."))
        val index = ShelfIndex(listOf(item))
        assertEquals(1, ShelfQuery.filter(index, ShelfFilter(), "Océano").size)
        assertTrue(item.noteExcerpt("océano")!!, item.noteExcerpt("océano")!!.contains("océano"))
        assertNull("the title explains itself", item.noteExcerpt("piranesi"))
        assertEquals(0, ShelfQuery.filter(index, ShelfFilter(), "dragón").size)
    }

    @Test fun theDiaryCountsEveryTimeAndTheYearAddsUp() {
        val index = ShelfIndex(listOf(
            ShelfItem.of(Entry(film, Stage.DONE, rating = 9.0, finished = at("2026-03-02"), runs = listOf(Run(finished = at("2025-01-10"))))),
            ShelfItem.of(Entry(book, Stage.DONE, 272, rating = 7.0, started = at("2026-03-20"), finished = at("2026-04-01"))),
            ShelfItem.of(Entry(show, Stage.DONE)),
            ShelfItem.of(Entry(show.copy(key = "maze-2"), Stage.ACTIVE, 2, runs = listOf(Run(finished = at("2026-01-01"))))),
        ))
        val diary = Diary.of(index, ZoneOffset.UTC)
        assertEquals(listOf(2026, 2025), diary.years.map { it.value })
        assertEquals(1, diary.undated)
        assertEquals(listOf("Piranesi", "Dune", "Severance"), diary.of(Year.of(2026)).map { it.item.title })
        assertEquals(13, diary.entries.first().days)
        val review = diary.review(Year.of(2026))
        assertEquals(3, review.finished)
        assertEquals(1, review.again)
        assertEquals(272, review.pages)
        assertEquals(12, review.months.size)
        assertEquals("Dune", review.best.first().item.title)
        assertEquals(8.0, review.averageRating!!, .001)
        assertEquals("Severance", review.longest!!.item.title)
    }

    @Test fun aGameBoughtLaterKeepsItsPlaceInListsAndItsNotes() {
        val wish = Entry(Work("steam-620", Kind.GAME, "Portal 2", steamId = 620), notes = "Con Ana")
        val shelf = Shelf().save(wish).copy(lists = listOf(CollectionList("l", "Pronto", listOf(book.key, "steam-620"))))
        val owned = shelf.adopting(mapOf("steam-620" to "owned-620"))
        assertTrue(owned.entries.isEmpty())
        assertEquals(listOf(book.key, "owned-620"), owned.lists.single().keys)
        assertEquals("Con Ana", owned.gameLogs.getValue("owned-620").notes)
        assertEquals("owned-620", owned.history.single().key)
    }

    @Test fun anImportFillsGapsWithoutTouchingWhatIsThere() {
        val shelf = Shelf().save(Entry(book, Stage.ACTIVE, 50, rating = 8.0))
        val next = shelf.importing(listOf(Entry(book, Stage.DONE, 272, rating = 6.0, notes = "Goodreads", finished = 50), Entry(film, Stage.DONE, finished = 70)), 1_000)
        val kept = next.entries.getValue(book.key)
        assertEquals(Triple(Stage.ACTIVE, 50, 8.0), Triple(kept.stage, kept.progress, kept.rating))
        assertEquals("Goodreads", kept.notes)
        assertNull("still reading it", kept.finished)
        assertEquals(70L, next.entries.getValue(film.key).changed)
        assertEquals("the import isn't activity", shelf.history, next.history)
        assertSame(next, next.importing(listOf(Entry(film, Stage.DONE, finished = 70)), 2_000))
    }

    @Test fun theNextOfASagaSkipsNovellasAndWhatIsNotOut() {
        fun volume(id: Int, year: Int?) = Work("ol-OL${id}W", Kind.BOOK, "Volume $id", year)
        val saga = Related(Relation.SAGA, "Saga", listOf(volume(1, 2001), volume(9, 2002), volume(2, 2003), volume(3, 2030)),
            mapOf("ol-OL1W" to "1", "ol-OL9W" to "1.5", "ol-OL2W" to "2", "ol-OL3W" to "3"))
        fun next(vararg stages: Pair<Int, Stage>) = CatalogKeeper.nextOf(saga, 2026) { work -> stages.toMap()[work.key.filter(Char::isDigit).toInt()] }
        val up = next(1 to Stage.DONE)!!
        assertEquals("Volume 2", up.work.title)
        assertEquals(listOf(1, 3, "2", "Volume 1"), listOf(up.done, up.total, up.position, up.after))
        assertNull("nothing finished yet", next())
        assertNull("already reading it", next(1 to Stage.DONE, 2 to Stage.ACTIVE))
        assertNull("not published yet", next(1 to Stage.DONE, 2 to Stage.DONE))
    }
}
