package dev.steamshelf.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Work
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.StoreInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TonightPlannerTest {

    private val now = 1_700_000_000_000L

    private val movie = ShelfItem.of(Entry(Work("tmdbmovie-1", Kind.MOVIE, "Perfect Days", minutes = 124), Stage.PENDING))
    private val series = ShelfItem.of(Entry(Work("maze-1", Kind.SERIES, "Severance", minutes = 50, total = 10), Stage.ACTIVE, progress = 5))
    private val book = ShelfItem.of(Entry(Work("ol-OL1W", Kind.BOOK, "Piranesi", total = 272), Stage.PENDING))
    private val shortGame = ShelfItem.of(game(1, "Inside", mainHours = 3.5, playedMinutes = 0), emptyMap())
    private val longGameNow = ShelfItem.of(game(2, "Hades", mainHours = 22.0, playedMinutes = 840, status = PlayStatus.PLAYING), emptyMap())
    private val longGameIdle = ShelfItem.of(game(3, "Elden Ring", mainHours = 58.0, playedMinutes = 0), emptyMap())

    @Test
    fun `movies fit only when the whole film fits`() {
        assertNull(TonightPlanner.planFor(movie, 120, now))
        assertEquals(PlanAction.FINISH, TonightPlanner.planFor(movie, 240, now)!!.action)
    }

    @Test
    fun `series fit as whole episodes`() {
        val plan = TonightPlanner.planFor(series, 120, now)!!
        assertEquals(PlanAction.EPISODES, plan.action)
        assertEquals(2, plan.count)
        assertEquals(100, plan.minutes)
        val finish = TonightPlanner.planFor(series, 400, now)!!
        assertEquals(PlanAction.FINISH, finish.action)
        assertEquals(5, finish.count)
    }

    @Test
    fun `books are read a number of pages at the reading pace`() {
        val plan = TonightPlanner.planFor(book, 60, now)!!
        assertEquals(PlanAction.PAGES, plan.action)
        assertEquals(DEFAULT_PAGES_PER_HOUR, plan.count)
        assertNull(TonightPlanner.planFor(book, 10, now))
    }

    @Test
    fun `games are finished when they fit and played in sessions only when being played`() {
        assertEquals(PlanAction.FINISH, TonightPlanner.planFor(shortGame, 240, now)!!.action)
        assertEquals(PlanAction.SESSION, TonightPlanner.planFor(longGameNow, 120, now)!!.action)
        assertNull(TonightPlanner.planFor(longGameIdle, 120, now))
        assertEquals(PlanAction.FINISH, TonightPlanner.planFor(longGameNow, Int.MAX_VALUE, now)!!.action)
    }

    @Test
    fun `plans alternate kinds and respect what and where`() {
        val index = ShelfIndex(listOf(movie, series, book, shortGame, longGameNow, longGameIdle))
        val all = TonightPlanner.plan(index, TonightTime.EVENING, TonightWhat.ANYTHING, TonightWhere.ANYWHERE, now)
        assertEquals(all.size, all.map { it.item.key }.toSet().size)
        assertTrue(all.zipWithNext().take(2).all { (a, b) -> a.item.kind != b.item.kind })
        val watch = TonightPlanner.plan(index, TonightTime.EVENING, TonightWhat.WATCH, TonightWhere.ANYWHERE, now)
        assertTrue(watch.all { it.item.kind in setOf(Kind.MOVIE, Kind.SERIES) })
        val deck = TonightPlanner.plan(index, TonightTime.EVENING, TonightWhat.PLAY, TonightWhere.STEAM_DECK, now)
        assertEquals(listOf("Inside"), deck.map { it.item.title }) // only Inside is Deck Verified
    }

    @Test
    fun `answers translate to an ordinary library filter`() {
        val filter = TonightPlanner.filterFor(TonightWhat.PLAY, TonightWhere.LINUX)
        assertEquals(setOf(Kind.GAME), filter.kinds)
        assertTrue(filter.games.proton.isNotEmpty())
    }

    @Test
    fun `the library filter holds every title that was suggested`() {
        val index = ShelfIndex(listOf(movie, series, book, shortGame, longGameNow, longGameIdle))
        for (time in TonightTime.entries) for (what in TonightWhat.entries) for (where in TonightWhere.entries) {
            val filter = TonightPlanner.filterFor(what, where)
            val plans = TonightPlanner.plan(index, time, what, where, now)
            assertTrue("$time $what $where", plans.all { filter.matches(it.item) })
        }
    }

    @Test
    fun `an empty shelf plans nothing`() {
        val empty = ShelfIndex.build(emptyList(), emptyMap(), Shelf())
        assertTrue(TonightPlanner.plan(empty, TonightTime.ANY, TonightWhat.ANYTHING, TonightWhere.ANYWHERE, now).isEmpty())
    }

    private fun game(appId: Int, name: String, mainHours: Double, playedMinutes: Int, status: PlayStatus? = null) = GameItem(
        game = OwnedGame(appId, name, playtimeForever = playedMinutes),
        store = StoreInfo(appId, now, deckCompat = if (appId == 1) 3 else 2),
        proton = ProtonInfo(appId, now, tier = ProtonTier.GOLD),
        hltb = HltbInfo(appId, now, hltbId = appId, mainSeconds = (mainHours * 3600).toLong()),
        status = status,
    )
}
