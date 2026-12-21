package dev.steamshelf.shelf

import dev.steamshelf.media.CollectionList
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Score
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.SortOption
import dev.steamshelf.model.StoreInfo
import dev.steamshelf.model.UserRatingFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfQueryTest {

    private val now = 1_700_000_000_000L

    private val portal = game(400, "Portal", minutes = 300, deck = 3, tier = ProtonTier.PLATINUM, mainHours = 3.0, tags = listOf(1))
    private val witcher = game(292030, "The Witcher® 3: Wild Hunt", minutes = 0, deck = 3, tier = ProtonTier.GOLD, mainHours = 51.0)
    private val borked = game(10, "Borked Game", minutes = 60, deck = 1, tier = ProtonTier.BORKED, mainHours = null)
    private val dropped = game(30, "Dropped Game", minutes = 600, deck = 3, tier = ProtonTier.GOLD, mainHours = 30.0, status = PlayStatus.DROPPED)
    private val hiddenGame = game(40, "Soundtrack", minutes = 0, deck = 0, tier = null, mainHours = null, status = PlayStatus.HIDDEN)
    private val games = listOf(portal, witcher, borked, dropped, hiddenGame)
    private val tagNames = mapOf(1 to "Puzzle")

    private val dune = entry(Work("ol-OL1W", Kind.BOOK, "Dune", 1965, "Frank Herbert", listOf("Science fiction"), total = 600), Stage.ACTIVE, progress = 200, rating = 9.0)
    private val perfectDays = entry(Work("tmdbmovie-1", Kind.MOVIE, "Perfect Days", 2023, minutes = 118, criticScore = Score("Wikidata", 8.0, 10, critic = true)), Stage.PENDING)
    private val severance = entry(Work("maze-1", Kind.SERIES, "Severance", 2022, minutes = 50, total = 19, genres = listOf("Science Fiction", "Drama")), Stage.ACTIVE, progress = 14)
    private val frieren = entry(Work("kitsu-1", Kind.ANIME, "Frieren", 2023, minutes = 24, total = 28, score = Score("Kitsu", 87.0, 100, percent = true)), Stage.ACTIVE, progress = 18)
    private val hiddenBook = entry(Work("ol-OL2W", Kind.BOOK, "Hidden Book", total = 100), Stage.PENDING, hidden = true)
    private val shelf = Shelf(entries = listOf(dune, perfectDays, severance, frieren, hiddenBook).associateBy { it.work.key })

    private val index = ShelfIndex.build(games, tagNames, shelf)

    @Test
    fun `games map to stages the way the media library already does`() {
        assertEquals(Stage.DONE, index["owned-400"]!!.stage) // 5 h played, 3 h main story
        assertEquals(Stage.PENDING, index["owned-292030"]!!.stage)
        assertEquals(Stage.ACTIVE, index["owned-10"]!!.stage) // played, no HLTB
        assertEquals(Stage.DROPPED, index["owned-30"]!!.stage)
        assertTrue(index["owned-40"]!!.hidden)
    }

    @Test
    fun `hidden titles of every kind stay out unless show hidden is on`() {
        val keys = keys(ShelfQuery.filter(index, ShelfFilter()))
        assertFalse("owned-40" in keys)
        assertFalse("ol-OL2W" in keys)
        val withHidden = keys(ShelfQuery.filter(index, ShelfFilter(showHidden = true)))
        assertTrue("owned-40" in withHidden && "ol-OL2W" in withHidden)
    }

    @Test
    fun `the games pack narrows games and lets every other kind through`() {
        val filter = ShelfFilter(games = GamePack(proton = setOf(ProtonFilter.PLATINUM)))
        val kinds = ShelfQuery.filter(index, filter).groupBy { it.kind }
        assertEquals(listOf("Portal"), kinds[Kind.GAME]!!.map { it.title })
        assertEquals(4, kinds.filterKeys { it != Kind.GAME }.values.sumOf { it.size })
    }

    @Test
    fun `games pack is paused when games are out of scope`() {
        val filter = ShelfFilter(kinds = setOf(Kind.BOOK), games = GamePack(deck = setOf(DeckFilter.VERIFIED)))
        assertTrue(filter.gamesPaused)
        assertEquals(listOf("Dune"), ShelfQuery.filter(index, filter).map { it.title })
        assertFalse(ShelfFilter(games = GamePack(deck = setOf(DeckFilter.VERIFIED))).gamesPaused)
    }

    @Test
    fun `games pack matches what the games library matches`() {
        val cases = listOf(
            LibraryFilter(proton = setOf(ProtonFilter.PLATINUM, ProtonFilter.GOLD)),
            LibraryFilter(deck = setOf(DeckFilter.VERIFIED), playStates = setOf(PlayStateFilter.UNPLAYED)),
            LibraryFilter(playStates = setOf(PlayStateFilter.BEATEN, PlayStateFilter.DROPPED)),
            LibraryFilter(length = setOf(LengthFilter.SHORT, LengthFilter.UNKNOWN)),
            LibraryFilter(tags = setOf(1)),
            LibraryFilter(userRating = UserRatingFilter.UNRATED),
            LibraryFilter(showHidden = true),
        )
        for (libraryFilter in cases) {
            val expected = LibraryQuery.filter(games, libraryFilter, "").map { ShelfItem.ownedKey(it.appId) }.toSet()
            val actual = keys(ShelfQuery.filter(index, ShelfFilter.ofGames(libraryFilter))).toSet()
            assertEquals(libraryFilter.toString(), expected, actual)
        }
    }

    @Test
    fun `time to finish covers every kind`() {
        assertEquals(118, index["tmdbmovie-1"]!!.minutesToFinish)
        assertEquals(50 * 19, index["maze-1"]!!.minutesToFinish)
        assertEquals(50 * 5, index["maze-1"]!!.minutesLeft)
        assertEquals(600 * 60 / DEFAULT_PAGES_PER_HOUR, index["ol-OL1W"]!!.minutesToFinish)
        assertEquals(400 * 60 / DEFAULT_PAGES_PER_HOUR, index["ol-OL1W"]!!.minutesLeft)
        assertNull(index["owned-30"]!!.minutesLeft) // dropped
        val under2h = ShelfQuery.filter(index, ShelfFilter(time = setOf(TimeBucket.UNDER_2H))).map { it.title }
        assertEquals(listOf("Perfect Days"), under2h)
    }

    @Test
    fun `book progress in percent counts as pages read`() {
        val book = entry(Work("ol-OL3W", Kind.BOOK, "Half read", total = 400), Stage.ACTIVE, progress = 50, percent = true)
        val item = ShelfItem.of(book)
        assertEquals(200 * 60 / DEFAULT_PAGES_PER_HOUR, item.minutesLeft)
        assertEquals(0.5f, item.progress!!, 0.01f)
    }

    @Test
    fun `scores filter on their own scale`() {
        val community = ShelfQuery.filter(index, ShelfFilter(minCommunity = 80)).map { it.title }
        assertEquals(listOf("Frieren"), community)
        val critics = ShelfQuery.filter(index, ShelfFilter(wellReviewed = true)).map { it.title }
        assertEquals(listOf("Perfect Days"), critics)
    }

    @Test
    fun `genres match across categories without case or accents`() {
        val filter = ShelfFilter(genres = setOf(ShelfItem.genreKey("science fiction")))
        assertEquals(setOf("Dune", "Severance"), ShelfQuery.filter(index, filter).map { it.title }.toSet())
        val options = ShelfQuery.genreOptions(index.items, emptySet())
        assertEquals("science fiction", options.first().key)
        assertEquals(2, options.first().count)
    }

    @Test
    fun `lists from both stores filter the library`() {
        val lists = ShelfList.all(
            listOf(CollectionList("c1", "Weekend", listOf("maze-1", "owned-400"))),
            listOf(GameList("g1", "Play next", listOf(292030))),
        )
        assertEquals(setOf("Severance", "Portal"), ShelfQuery.filter(index, ShelfFilter(listId = "c1"), lists = lists).map { it.title }.toSet())
        assertEquals(listOf("The Witcher® 3: Wild Hunt"), ShelfQuery.filter(index, ShelfFilter(listId = "g1"), lists = lists).map { it.title })
    }

    @Test
    fun `search ignores case, accents and trademark signs and matches creators`() {
        assertEquals(listOf("The Witcher® 3: Wild Hunt"), ShelfQuery.filter(index, ShelfFilter(), "witcher 3").map { it.title })
        assertEquals(listOf("Dune"), ShelfQuery.filter(index, ShelfFilter(), "HERBERT").map { it.title })
    }

    @Test
    fun `missing sort values go last in both directions`() {
        val asc = ShelfQuery.apply(index, ShelfFilter(), "", ShelfSort(ShelfSortField.TIME_LEFT, descending = false))
        val desc = ShelfQuery.apply(index, ShelfFilter(), "", ShelfSort(ShelfSortField.TIME_LEFT, descending = true))
        assertNull(asc.last().minutesLeft)
        assertNull(desc.last().minutesLeft)
        assertEquals(0, asc.first().minutesLeft) // Portal is beaten
        val games = ShelfQuery.apply(index, ShelfFilter(), "", ShelfSort(ShelfSortField.PROTONDB))
        assertEquals(Kind.GAME, games.first().kind)
        assertTrue(games.take(3).all { it.isGame })
    }

    @Test
    fun `stats split time by kind`() {
        val stats = ShelfStats.of(ShelfQuery.filter(index, ShelfFilter(stages = setOf(Stage.ACTIVE))))
        assertEquals(4, stats.count) // Borked Game, Dune, Severance, Frieren
        assertEquals(250L, stats.byKind[Kind.SERIES]!!.minutesLeft)
    }

    @Test
    fun `sort option defaults follow the field`() {
        assertTrue(ShelfSort(ShelfSortField.USER_RATING).descending)
        assertFalse(ShelfSort(ShelfSortField.NAME).descending)
        assertEquals(SortOption().field.name, ShelfSortField.NAME.name)
    }

    private fun keys(items: List<ShelfItem>) = items.map { it.key }

    private fun entry(
        work: Work, stage: Stage, progress: Int = 0, rating: Double? = null, hidden: Boolean = false, percent: Boolean = false,
    ) = Entry(work, stage, progress, rating = rating, changed = now, hidden = hidden, percent = percent)

    private fun game(
        appId: Int, name: String, minutes: Int, deck: Int, tier: ProtonTier?, mainHours: Double?,
        tags: List<Int> = emptyList(), status: PlayStatus? = null,
    ) = GameItem(
        game = OwnedGame(appId, name, playtimeForever = minutes),
        store = StoreInfo(appId, now, deckCompat = deck, tagIds = tags),
        proton = ProtonInfo(appId, now, tier = tier),
        hltb = mainHours?.let { HltbInfo(appId, now, hltbId = appId, mainSeconds = (it * 3600).toLong()) },
        status = status,
    )
}
