package dev.steamshelf.media

import dev.steamshelf.model.GameRating
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneOffset

/** Atomic field groups that merge and resolve independently. */
object ConflictGroups {
    const val PROGRESS = "PROGRESS"
    const val RATING = "RATING"
    const val NOTES = "NOTES"
    const val DATES = "DATES"
    const val HIDDEN = "HIDDEN"
    const val LENGTH = "LENGTH"
}

val ENTRY_CONFLICT_GROUPS: List<String> = listOf(
    ConflictGroups.PROGRESS, ConflictGroups.RATING, ConflictGroups.NOTES,
    ConflictGroups.DATES, ConflictGroups.HIDDEN, ConflictGroups.LENGTH,
)
val GAME_LOG_CONFLICT_GROUPS: List<String> = listOf(ConflictGroups.NOTES, ConflictGroups.DATES)
val KNOWN_CONFLICT_GROUPS: Set<String> = (ENTRY_CONFLICT_GROUPS + GAME_LOG_CONFLICT_GROUPS).toSet()

@Serializable
enum class ConflictChoice { MINE, SERVER }

@Serializable
enum class ConflictTargetKind { ENTRY, GAME_LOG }

@Serializable
data class ConflictFieldDiff(val field: String, val serverText: String, val clientText: String)

/**
 * One conflicting atomic [group] on one target. [serverEntry]/[serverGame] and [clientEntry]/[clientGame]
 * hold the snapshots at detection time; resolution extracts only [group] from them onto current state.
 */
@Serializable
data class FieldConflict(
    val id: String,
    val targetKey: String,
    val targetKind: ConflictTargetKind,
    val group: String,
    val diffs: List<ConflictFieldDiff>,
    val serverEntry: Entry? = null,
    val clientEntry: Entry? = null,
    val serverGame: GameLog? = null,
    val clientGame: GameLog? = null,
    val detectedAt: Long = 0,
) {
    fun validate() {
        require(id.isNotBlank() && id.length <= 160 && id.none(Char::isISOControl)) { "Invalid conflict identifier." }
        require(targetKey.isNotBlank() && targetKey.length <= 64) { "Invalid conflict target." }
        val known = if (targetKind == ConflictTargetKind.ENTRY) group in ENTRY_CONFLICT_GROUPS else group in GAME_LOG_CONFLICT_GROUPS
        require(known) { "Unknown conflict group." }
        require(diffs.size <= 16 && diffs.all {
            it.field.isNotBlank() && it.field.length <= 64 && it.serverText.length <= 2000 && it.clientText.length <= 2000
        }) { "Invalid conflict fields." }
        require(detectedAt >= 0) { "Invalid conflict timestamp." }
    }
}

fun conflictIdFor(targetKey: String, group: String): String =
    "$targetKey:$group".replace(Regex("[^A-Za-z0-9._:-]"), "_").take(160)

data class EntryMergeOutcome(val entry: Entry, val conflicts: List<FieldConflict>)
data class GameLogMergeOutcome(val game: GameLog, val conflicts: List<FieldConflict>)

internal fun entryGroupValue(entry: Entry, group: String): Any? = when (group) {
    ConflictGroups.PROGRESS -> listOf(entry.stage, entry.progress, entry.season, entry.percent, entry.runs)
    ConflictGroups.RATING -> entry.rating
    ConflictGroups.NOTES -> entry.notes
    ConflictGroups.DATES -> listOf(entry.started, entry.finished)
    ConflictGroups.HIDDEN -> entry.hidden
    ConflictGroups.LENGTH -> listOf(entry.work.minutes, entry.work.total, entry.work.ownLength, entry.work.ownMinutes)
    else -> throw IllegalArgumentException("Unknown entry conflict group.")
}

internal fun applyEntryGroupValue(target: Entry, group: String, source: Entry): Entry = when (group) {
    ConflictGroups.PROGRESS -> target.copy(
        stage = source.stage, progress = source.progress, season = source.season,
        percent = source.percent, runs = source.runs,
    )
    ConflictGroups.RATING -> target.copy(rating = source.rating)
    ConflictGroups.NOTES -> target.copy(notes = source.notes)
    ConflictGroups.DATES -> target.copy(started = source.started, finished = source.finished)
    ConflictGroups.HIDDEN -> target.copy(hidden = source.hidden)
    ConflictGroups.LENGTH -> target.copy(work = target.work.copy(
        minutes = source.work.minutes, total = source.work.total,
        ownLength = source.work.ownLength, ownMinutes = source.work.ownMinutes,
    ))
    else -> throw IllegalArgumentException("Unknown entry conflict group.")
}

internal fun gameGroupValue(game: GameLog, group: String): Any? = when (group) {
    ConflictGroups.NOTES -> game.notes
    ConflictGroups.DATES -> listOf(game.started, game.finished, game.runs)
    else -> throw IllegalArgumentException("Unknown game log conflict group.")
}

internal fun applyGameGroupValue(target: GameLog, group: String, source: GameLog): GameLog = when (group) {
    ConflictGroups.NOTES -> target.copy(notes = source.notes)
    ConflictGroups.DATES -> target.copy(started = source.started, finished = source.finished, runs = source.runs)
    else -> throw IllegalArgumentException("Unknown game log conflict group.")
}

private fun dateText(value: Long?): String = value?.let {
    runCatching { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }.getOrDefault(it.toString())
} ?: ""

private fun runsText(runs: List<Run>): String =
    runs.joinToString("; ") { "${dateText(it.started)}..${dateText(it.finished)}" }.take(MAX_NOTES)

private fun numberText(value: Int?): String = value?.toString() ?: ""

private fun entryGroupDiffs(group: String, s: Entry, c: Entry): List<ConflictFieldDiff> = when (group) {
    ConflictGroups.PROGRESS -> buildList {
        if (s.stage != c.stage) add(ConflictFieldDiff("stage", s.stage.label, c.stage.label))
        if (s.progress != c.progress) add(ConflictFieldDiff("progress", s.progress.toString(), c.progress.toString()))
        if (s.season != c.season) add(ConflictFieldDiff("season", s.season.toString(), c.season.toString()))
        if (s.percent != c.percent) add(ConflictFieldDiff("percent", s.percent.toString(), c.percent.toString()))
        if (s.runs != c.runs) add(ConflictFieldDiff("runs", runsText(s.runs), runsText(c.runs)))
    }
    ConflictGroups.RATING -> listOf(ConflictFieldDiff("rating", s.rating?.toString() ?: "", c.rating?.toString() ?: ""))
    ConflictGroups.NOTES -> listOf(ConflictFieldDiff("notes", s.notes.take(MAX_NOTES), c.notes.take(MAX_NOTES)))
    ConflictGroups.DATES -> buildList {
        if (s.started != c.started) add(ConflictFieldDiff("started", dateText(s.started), dateText(c.started)))
        if (s.finished != c.finished) add(ConflictFieldDiff("finished", dateText(s.finished), dateText(c.finished)))
    }
    ConflictGroups.HIDDEN -> listOf(ConflictFieldDiff("hidden", s.hidden.toString(), c.hidden.toString()))
    ConflictGroups.LENGTH -> buildList {
        if (s.work.minutes != c.work.minutes) {
            add(ConflictFieldDiff("minutes", numberText(s.work.minutes), numberText(c.work.minutes)))
        }
        if (s.work.total != c.work.total) add(ConflictFieldDiff("total", numberText(s.work.total), numberText(c.work.total)))
        if (s.work.ownLength != c.work.ownLength) {
            add(ConflictFieldDiff("ownLength", s.work.ownLength.toString(), c.work.ownLength.toString()))
        }
        if (s.work.ownMinutes != c.work.ownMinutes) {
            add(ConflictFieldDiff("ownMinutes", s.work.ownMinutes.toString(), c.work.ownMinutes.toString()))
        }
    }
    else -> emptyList()
}

private fun gameGroupDiffs(group: String, s: GameLog, c: GameLog): List<ConflictFieldDiff> = when (group) {
    ConflictGroups.NOTES -> listOf(ConflictFieldDiff("notes", s.notes.take(MAX_NOTES), c.notes.take(MAX_NOTES)))
    ConflictGroups.DATES -> buildList {
        if (s.started != c.started) add(ConflictFieldDiff("started", dateText(s.started), dateText(c.started)))
        if (s.finished != c.finished) add(ConflictFieldDiff("finished", dateText(s.finished), dateText(c.finished)))
        if (s.runs != c.runs) add(ConflictFieldDiff("runs", runsText(s.runs), runsText(c.runs)))
    }
    else -> emptyList()
}

/**
 * Keeps cross-group invariants after combining groups that were each valid on their own. Implied dates are only
 * filled when absent so explicit DATES values survive; catalog length stays protected by [Entry.keepingLength].
 */
internal fun finalizeMergedEntry(merged: Entry, server: Entry, now: Long): Entry {
    var e = merged.keepingLength(server)
    val started = e.started ?: now.takeIf { e.stage == Stage.ACTIVE && server.stage != Stage.ACTIVE }
    val finished = if (e.stage == Stage.DONE && e.finished == null && server.finished == null && server.stage != Stage.DONE) {
        now
    } else {
        e.finished
    }
    e = e.copy(started = started, finished = finished)

    fun progressOk(x: Entry): Boolean =
        x.season in 1..10000 && (x.work.kind == Kind.SERIES || x.season == 1) &&
            (!x.percent || (x.work.kind == Kind.BOOK && x.progress in 0..100)) &&
            x.progress in 0..10_000_000 && (x.work.kind != Kind.MOVIE || x.progress == 0) &&
            (x.work.kind != Kind.ANIME || x.work.total == null || x.progress <= x.work.total)

    fun lengthOk(x: Entry): Boolean = runCatching {
        val w = x.work
        require(w.minutes == null || w.minutes > 0)
        require(w.total == null || w.total > 0)
        require(w.seasons.size <= 200 && w.seasons.all { it in 0..5000 })
    }.isSuccess

    if (!lengthOk(e)) e = applyEntryGroupValue(e, ConflictGroups.LENGTH, server).keepingLength(server)
    if (!progressOk(e)) {
        e = applyEntryGroupValue(e, ConflictGroups.PROGRESS, server).keepingLength(server)
        if (!progressOk(e)) e = applyEntryGroupValue(e, ConflictGroups.LENGTH, server).keepingLength(server)
    }
    if (runCatching { validateDates(e.started, e.finished, e.runs) }.isFailure) {
        e = applyEntryGroupValue(e, ConflictGroups.DATES, server)
        if (runCatching { validateDates(e.started, e.finished, e.runs) }.isFailure) e = e.copy(runs = server.runs)
    }
    if (runCatching { e.validate() }.isFailure) {
        for (group in listOf(
            ConflictGroups.PROGRESS, ConflictGroups.LENGTH, ConflictGroups.DATES,
            ConflictGroups.RATING, ConflictGroups.NOTES, ConflictGroups.HIDDEN,
        )) {
            if (runCatching { e.validate() }.isSuccess) break
            e = applyEntryGroupValue(e, group, server).keepingLength(server)
        }
    }
    return if (runCatching { e.validate() }.isSuccess) e else server
}

/** Three-way merge per atomic Entry group; conflicting groups stay on [server] and are reported in [EntryMergeOutcome.conflicts]. */
fun mergeEntryThreeWay(
    base: Entry, server: Entry, client: Entry, targetKey: String = server.work.key, now: Long = 0L, detectedAt: Long = now,
): EntryMergeOutcome {
    require(server.work.key == targetKey && base.work.key == targetKey && client.work.key == targetKey) {
        "Entry key does not match merge target."
    }
    var merged = server
    val conflicts = ArrayList<FieldConflict>()
    for (group in ENTRY_CONFLICT_GROUPS) {
        val b = entryGroupValue(base, group)
        val s = entryGroupValue(server, group)
        val c = entryGroupValue(client, group)
        when {
            c == b -> merged = applyEntryGroupValue(merged, group, server)
            s == b || s == c -> merged = applyEntryGroupValue(merged, group, client)
            else -> {
                merged = applyEntryGroupValue(merged, group, server)
                conflicts += FieldConflict(
                    id = conflictIdFor(targetKey, group),
                    targetKey = targetKey,
                    targetKind = ConflictTargetKind.ENTRY,
                    group = group,
                    diffs = entryGroupDiffs(group, server, client),
                    serverEntry = server,
                    clientEntry = client,
                    detectedAt = detectedAt,
                )
            }
        }
    }
    return EntryMergeOutcome(finalizeMergedEntry(merged, server, now), conflicts)
}

/** Three-way merge for owned game notes and atomic dates+runs. */
fun mergeGameLogThreeWay(
    base: GameLog, server: GameLog, client: GameLog, targetKey: String, now: Long = 0L, detectedAt: Long = now,
): GameLogMergeOutcome {
    require(targetKey.isNotBlank() && targetKey.length <= 64)
    var merged = server
    val conflicts = ArrayList<FieldConflict>()
    for (group in GAME_LOG_CONFLICT_GROUPS) {
        val b = gameGroupValue(base, group)
        val s = gameGroupValue(server, group)
        val c = gameGroupValue(client, group)
        when {
            c == b -> merged = applyGameGroupValue(merged, group, server)
            s == b || s == c -> merged = applyGameGroupValue(merged, group, client)
            else -> {
                merged = applyGameGroupValue(merged, group, server)
                conflicts += FieldConflict(
                    id = conflictIdFor(targetKey, group),
                    targetKey = targetKey,
                    targetKind = ConflictTargetKind.GAME_LOG,
                    group = group,
                    diffs = gameGroupDiffs(group, server, client),
                    serverGame = server,
                    clientGame = client,
                    detectedAt = detectedAt,
                )
            }
        }
    }
    if (runCatching { merged.validate() }.isFailure) merged = server
    return GameLogMergeOutcome(merged, conflicts)
}

/** True when an Entry edit is progress-like for the Diary/activity feed (same rule as SAVE). */
internal fun isProgressChange(before: Entry?, after: Entry): Boolean =
    before == null || before.stage != after.stage || before.progress != after.progress ||
        before.season != after.season || before.percent != after.percent || before.rating != after.rating ||
        before.runs != after.runs

internal fun mergeConflicts(existing: List<FieldConflict>, incoming: List<FieldConflict>): List<FieldConflict> {
    if (incoming.isEmpty()) return existing.take(100)
    val incomingIds = incoming.mapTo(HashSet()) { it.id }
    return (incoming + existing.filterNot { it.id in incomingIds }).take(100)
}
