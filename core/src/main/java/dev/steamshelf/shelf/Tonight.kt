package dev.steamshelf.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.ProtonFilter
import kotlinx.serialization.Serializable
import kotlin.math.min

/** “Tonight I have … to …”: which categories the answer covers. */
@Serializable
enum class TonightWhat(val kinds: Set<Kind>) {
    ANYTHING(emptySet()),
    PLAY(setOf(Kind.GAME)),
    WATCH(setOf(Kind.MOVIE, Kind.SERIES, Kind.ANIME)),
    READ(setOf(Kind.BOOK)),
}

/** “… on …”: only narrows games, like the rest of the Games pack. */
@Serializable
enum class TonightWhere(val pack: GamePack) {
    ANYWHERE(GamePack()),
    STEAM_DECK(GamePack(deck = setOf(DeckFilter.VERIFIED))),
    LINUX(GamePack(proton = setOf(ProtonFilter.NATIVE, ProtonFilter.PLATINUM, ProtonFilter.GOLD))),
}

/** The time answer, in minutes; [ANY] has no limit. */
@Serializable
enum class TonightTime(val minutes: Int) {
    HALF_HOUR(30),
    HOUR(60),
    TWO_HOURS(120),
    EVENING(240),
    ANY(Int.MAX_VALUE);

    val limited: Boolean get() = this != ANY
}

enum class PlanAction {
    /** Finish it in the time given. */
    FINISH,
    /** Watch the next [TonightPlan.count] episodes. */
    EPISODES,
    /** Read the next [TonightPlan.count] pages. */
    PAGES,
    /** Play for the time given; the game takes longer than that to finish. */
    SESSION,
}

data class TonightPlan(
    val item: ShelfItem,
    val action: PlanAction,
    /** Minutes the plan takes. */
    val minutes: Int,
    /** Episodes or pages for [PlanAction.EPISODES] and [PlanAction.PAGES]. */
    val count: Int? = null,
)

object TonightPlanner {
    const val MAX_PLANS = 24

    /**
     * The titles the plans are picked from, as a library filter. Time isn't part of it: the library's time
     * filter is the whole length of a title, while a plan can be a sitting (80 pages of a 15-hour book), so
     * filtering by it would leave out most of what was just suggested.
     */
    fun filterFor(what: TonightWhat, where: TonightWhere): ShelfFilter = ShelfFilter(
        kinds = what.kinds,
        stages = setOf(Stage.PENDING, Stage.ACTIVE),
        games = where.pack,
    )

    fun plan(
        index: ShelfIndex,
        time: TonightTime,
        what: TonightWhat,
        where: TonightWhere,
        now: Long,
        pagesPerHour: Int = index.pagesPerHour,
    ): List<TonightPlan> {
        val scope = filterFor(what, where)
        val budget = time.minutes
        val ranked = index.items.asSequence()
            .filter { scope.matches(it) }
            .mapNotNull { planFor(it, budget, now, pagesPerHour) }
            .sortedWith(
                compareByDescending<TonightPlan> { usedShare(it, budget) }
                    .thenByDescending { it.item.stage == Stage.ACTIVE }
                    .thenByDescending { it.item.lastActivity }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.item.title },
            )
            .toList()
        return interleaveKinds(ranked).take(MAX_PLANS)
    }

    /** Keeps each kind's order but alternates kinds, so one big category can't fill every slot. */
    private fun interleaveKinds(plans: List<TonightPlan>): List<TonightPlan> {
        val queues = LinkedHashMap<Kind, ArrayDeque<TonightPlan>>()
        for (plan in plans) queues.getOrPut(plan.item.kind) { ArrayDeque() }.addLast(plan)
        val out = ArrayList<TonightPlan>(plans.size)
        while (queues.isNotEmpty()) {
            val iterator = queues.entries.iterator()
            while (iterator.hasNext()) {
                val queue = iterator.next().value
                out += queue.removeFirst()
                if (queue.isEmpty()) iterator.remove()
            }
        }
        return out
    }

    /** How a title fits in [budget] minutes, or null when it doesn't fit at all. */
    fun planFor(item: ShelfItem, budget: Int, now: Long, pagesPerHour: Int = DEFAULT_PAGES_PER_HOUR): TonightPlan? {
        val left = item.minutesLeft
        return when (item.kind) {
            Kind.MOVIE -> left?.takeIf { it in 1..budget }?.let { TonightPlan(item, PlanAction.FINISH, it) }
            Kind.SERIES, Kind.ANIME -> {
                val perEpisode = item.entry?.work?.minutes?.takeIf { it > 0 } ?: return null
                if (left == null || left <= 0) return null
                val episodesLeft = (left + perEpisode - 1) / perEpisode
                val episodes = min(budget / perEpisode, episodesLeft)
                when {
                    episodes <= 0 -> null
                    // Reaching the last episode that is out doesn't finish a show still on air.
                    episodes == episodesLeft && item.entry?.work?.ongoing != true -> TonightPlan(item, PlanAction.FINISH, left, episodes)
                    else -> TonightPlan(item, PlanAction.EPISODES, episodes * perEpisode, episodes)
                }
            }
            Kind.BOOK -> {
                if (left == null || left <= 0) return null
                if (left <= budget) return TonightPlan(item, PlanAction.FINISH, left)
                val pages = (budget.toLong() * pagesPerHour / 60).toInt()
                if (pages < 10) null else TonightPlan(item, PlanAction.PAGES, budget, pages)
            }
            Kind.GAME -> when {
                left != null && left in 1..budget -> TonightPlan(item, PlanAction.FINISH, left)
                left == 0 -> null
                budget == Int.MAX_VALUE || budget < 30 -> null
                // A session only for games being played now; anything else would flood the list.
                isBeingPlayed(item, now) -> TonightPlan(item, PlanAction.SESSION, budget)
                else -> null
            }
        }
    }

    private const val RECENT_MS = 30L * 24 * 60 * 60 * 1000

    private fun isBeingPlayed(item: ShelfItem, now: Long): Boolean {
        val game = item.game ?: return false
        return game.playing || game.game.playtime2Weeks > 0 ||
            (item.lastActivity > 0 && now - item.lastActivity in 0..RECENT_MS)
    }

    private fun usedShare(plan: TonightPlan, budget: Int): Double =
        if (budget == Int.MAX_VALUE) plan.minutes.toDouble() else plan.minutes.toDouble() / budget
}
