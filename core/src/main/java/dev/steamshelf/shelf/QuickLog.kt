package dev.steamshelf.shelf

import dev.steamshelf.media.Entry
import dev.steamshelf.media.Kind
import dev.steamshelf.media.NextEpisode
import dev.steamshelf.media.Stage

/** What one tap can write down about a title, without opening it. */
enum class LogAction {
    /** Watched the next so many episodes. */
    EPISODES,
    /** Read so many pages more. */
    PAGES,
    /** Now on this page, or at this percentage for a book tracked that way. */
    PAGE,
    FINISH,
    /** Started over, or watched once more. */
    AGAIN,
}

data class LogStep(val action: LogAction, val count: Int = 1)

fun Entry.logged(step: LogStep, now: Long): Entry = when (step.action) {
    LogAction.EPISODES -> {
        require(canAdvance) { "No remaining episodes to advance." }
        advance(step.count)
    }
    LogAction.PAGES -> read(step.count)
    LogAction.PAGE -> {
        require(work.kind == Kind.BOOK && step.count >= 0) { "Enter the page you are on." }
        val end = if (percent) 100 else work.total
        if (end != null && step.count >= end) complete() else copy(progress = step.count, stage = Stage.ACTIVE)
    }
    LogAction.FINISH -> complete()
    LogAction.AGAIN -> again(now)
}

/** Where a title stands, for telling whether a button still means what it said when it was drawn. */
val ShelfItem.logState: String get() = entry?.let { "${it.stage}:${it.season}:${it.progress}:${it.runs.size}" } ?: "${game?.status}:${runs.size}"

/** The tap that moves a title on from where it is: its next episode, or finishing it. Books ask for the page instead. */
val ShelfItem.nextStep: LogStep? get() = when {
    stage == Stage.DONE || stage == Stage.DROPPED -> null
    entry?.canAdvance == true -> LogStep(LogAction.EPISODES).takeUnless { entry.caughtUp }
    kind == Kind.SERIES || kind == Kind.ANIME -> null
    kind == Kind.BOOK -> null
    else -> LogStep(LogAction.FINISH)
}

/** Writes down that a plan for tonight was carried out. A game session has no end to write down; Steam counts it. */
val TonightPlan.done: LogStep? get() = when (action) {
    PlanAction.EPISODES -> LogStep(LogAction.EPISODES, count ?: 1)
    // The last episodes, rather than "finished", so a show still on air isn't closed.
    PlanAction.FINISH -> if (item.kind == Kind.SERIES || item.kind == Kind.ANIME) LogStep(LogAction.EPISODES, count ?: 1) else LogStep(LogAction.FINISH)
    PlanAction.PAGES -> LogStep(LogAction.PAGES, count ?: 1)
    PlanAction.SESSION -> null
}

/** A followed show with an episode on its way, or with new ones out since it was finished. */
data class Upcoming(val item: ShelfItem, val next: NextEpisode?, val unseen: Int)

/** What comes out within [days], soonest first; shows marked as finished that have grown since come before those. */
fun ShelfIndex.upcoming(now: Long, days: Int = 21): List<Upcoming> = items.mapNotNull { item ->
    val entry = item.entry?.takeIf { !item.hidden && (item.kind == Kind.SERIES || item.kind == Kind.ANIME) } ?: return@mapNotNull null
    val next = entry.work.next?.takeIf { it.airs in now..now + days * 86_400_000L }
    val unseen = entry.work.available?.let { out -> entry.watched?.takeIf { it > 0 }?.let { out - it } }?.coerceAtLeast(0) ?: 0
    when (entry.stage) {
        Stage.ACTIVE -> next?.let { Upcoming(item, it, unseen) }
        Stage.DONE -> if (entry.work.ongoing && unseen > 0) Upcoming(item, next, unseen) else null
        else -> null
    }
}.sortedBy { it.next?.airs ?: 0L }.take(20)
