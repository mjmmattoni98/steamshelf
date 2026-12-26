package dev.steamshelf.shelf

import dev.steamshelf.media.Kind
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.Entry
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameRating
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt

/** User choices for a yearly recap. Invalid years or list sizes are rejected eagerly. */
@Serializable
data class RecapOptions(
    val year: Int,
    val kinds: Set<Kind> = Kind.entries.toSet(),
    val includeHidden: Boolean = false,
    val maxTopItems: Int = 5,
) {
    init {
        require(year in 1900..3000) { "Recap year must be between 1900 and 3000." }
        require(maxTopItems in 1..10) { "maxTopItems must be between 1 and 10." }
    }
}

/**
 * A public-safe title row in a recap. [minutes] is the time attributed to the recap year
 * (the same attribution rule as [AnnualRecap.minutesTracked]), never private notes.
 */
@Serializable
data class RecapTopItem(
    val key: String,
    val title: String,
    val kind: Kind,
    val rating: Double? = null,
    val minutes: Int = 0,
    val year: Int? = null,
    val creator: String = "",
) {
    val hours: Int get() = minutes / 60
}

/** Per-category recap numbers. Sum over `byKind` matches the top-level recap totals. */
@Serializable
data class RecapKindStat(
    val kind: Kind,
    val countFinished: Int = 0,
    val minutesSpent: Int = 0,
    val itemsStarted: Int = 0,
    /** Episodes watched/attributed to this year for SERIES and ANIME. */
    val episodes: Int = 0,
    /** Pages read/attributed to this year for BOOK. */
    val pages: Int = 0,
) {
    val hours: Int get() = minutesSpent / 60

    /** Compact, localized metric line for charts and category chips. */
    fun detailLabel(locale: MediaLocale): String {
        val en = locale == MediaLocale.EN
        val hoursText = "$hours h"
        val episodesText = episodes.toString() + (if (en) " ep." else " ep.")
        val pagesText = pages.toString() + (if (en) " pages" else " págs.")
        return when (kind) {
            Kind.GAME -> "$hoursText · $countFinished " + (if (en) "done" else "terminados")
            Kind.MOVIE -> "$countFinished " + (if (en) "films · $hoursText" else "películas · $hoursText")
            Kind.SERIES, Kind.ANIME -> "$episodesText · $hoursText"
            Kind.BOOK -> pagesText + " · $countFinished " + (if (en) "read" else "leídos")
        }
    }
}

/**
 * Local annual recap. No private notes are ever read into this model. Every field has a default so JSON
 * snapshots from partial routes or older versions decode cleanly.
 *
 * Time attribution ([minutesTracked] / [minutesAttributed]): see [AnnualRecapCalculator.compute] for the exact,
 * deterministic rules. Lifetime totals are not mixed into months that had no dated activity in the year.
 */
@Serializable
data class AnnualRecap(
    val year: Int = 0,
    val finishedCount: Int = 0,
    val startedCount: Int = 0,
    /** Minutes attributed to [year] under the documented calculator attribution rule (tracked/estimated, not lifetime). */
    val minutesTracked: Int = 0,
    val hoursTotal: Int = 0,
    val episodesCompletedOrWatched: Int = 0,
    val pagesRead: Int = 0,
    /** First-ever completions in the year (`time == 1`), plus repeat completions below: they sum to [finishedCount]. */
    val firstTimeCount: Int = 0,
    /** Repeat completions in the year (second time onward, matching `DiaryEntry.again`). */
    val repeatCount: Int = 0,
    /** 1..12, or null when no minutes were attributed in any month. */
    val mostActiveMonth: Int? = null,
    /** Twelve entries, January (index 0) through December (index 11); sums to [minutesTracked] modulo Int cap. */
    val monthMinutes: List<Int> = List(12) { 0 },
    val topRated: List<RecapTopItem> = emptyList(),
    val mostTimeSpent: List<RecapTopItem> = emptyList(),
    val topGenres: List<String> = emptyList(),
    val byKind: List<RecapKindStat> = emptyList(),
    val profileTitle: String = "",
    val profileTitleEn: String = "",
    val profileDescription: String = "",
    val profileDescriptionEn: String = "",
    val categoryFilter: Set<Kind> = Kind.entries.toSet(),
    /** Twelve entries (January..December) with completion event counts. */
    val monthFinished: List<Int> = List(12) { 0 },
    /** Alias total of watched episodes (equals [episodesCompletedOrWatched]). */
    val episodesWatched: Int = 0,
    /** Whether hidden titles were included in these numbers. */
    val includeHidden: Boolean = false,
) {
    /** Explicit alias for UI labels that distinguish year-attributed minutes from lifetime playtime. */
    val minutesAttributed: Int get() = minutesTracked

    val hoursExact: Double get() = minutesTracked / 60.0

    val completionRatio: Double get() = if (startedCount > 0) finishedCount.toDouble() / startedCount else 0.0

    companion object {
        fun compute(
            shelf: Shelf,
            games: List<GameItem> = emptyList(),
            tagNames: Map<Int, String> = emptyMap(),
            options: RecapOptions,
            pagesPerHour: Int = shelf.pagesPerHour ?: 40,
            extraMinutesByKey: Map<String, Int> = emptyMap(),
            zone: ZoneId = ZoneOffset.UTC,
        ): AnnualRecap = AnnualRecapCalculator.compute(
            shelf, games, tagNames, options, pagesPerHour, extraMinutesByKey, zone,
        )
    }
}

/**
 * Pure, deterministic, offline yearly recap computation. Never reads or copies `notes`, never calls a network or AI,
 * and never references session tables directly: callers pass year-scoped session minutes in [compute]'s
 * `extraMinutesByKey` once session history is available.
 */
/**
 * Sums timer/agent session minutes per [SessionRecord.targetKey] closed inside [year] (by `endedAt` in [zone]).
 * Shared by the web server and Android so a yearly Recap counts the same session minutes on both.
 */
fun recapSessionMinutes(records: List<dev.steamshelf.media.SessionRecord>, year: Int, zone: ZoneId): Map<String, Int> {
    val out = HashMap<String, Int>()
    for (record in records) {
        val recordYear = runCatching { Instant.ofEpochMilli(record.endedAt).atZone(zone).year }.getOrDefault(year)
        if (recordYear != year) continue
        val mins = ((record.durationSeconds + 59) / 60).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        out[record.targetKey] = (out[record.targetKey] ?: 0).coerceAtMost(Int.MAX_VALUE - mins) + mins
    }
    return out
}

object AnnualRecapCalculator {
    private val WHITESPACE = Regex("\\s+")

    /**
     * Attribution rules (all timestamps converted with [zone]):
     *
     * - Scope: only items whose `kind` is in [RecapOptions.kinds] and (when `includeHidden` is false) are not hidden.
     * - Completion events match `Diary`: each earlier run's `finished` date plus the current `finished` date when
     *   `stage == DONE`. Exact duplicate finish timestamps on the same item (e.g. a run repeating the current finish)
     *   are counted once. Runs sorted by finish time give `time` = 1, 2, …, so `firstTimeCount` + `repeatCount` =
     *   `finishedCount`, consistent with `Diary.review(year).again`.
     * - Started items: distinct items with `started` in [RecapOptions.year].
     * - Year activity: completion in year, `started` in year, positive `extraMinutesByKey` session minutes, or
     *   `lastActivity` in year on an item with progress/spent time or ACTIVE stage.
     * - Per-title minutes: `extraMinutesByKey[key]` (already year-scoped by the caller) is always added. Recorded item
     *   minutes (`item.minutesSpent`) are added when the item has a completion, start, or last-activity timestamp in
     *   the year; when it is active only through `extraMinutesByKey`, recorded minutes are NOT added, avoiding lifetime
     *   pollution. Note: for owned games without session minutes, Steam's `minutesSpent` is lifetime playtime used as a
     *   fallback when last played/finished in the year — label UI hours as tracked/estimated and pass session minutes
     *   in `extraMinutesByKey` for exact year totals.
     * - Month buckets: each item's year minutes go to its latest completion month in the year, otherwise its
     *   `lastActivity` month in the year, otherwise its `started` month in the year, otherwise January. Thus
     *   `monthMinutes.sum()` equals `minutesTracked` (up to Int saturation on absurd inputs).
     * - Episodes and pages: for SERIES/ANIME and BOOK items active in the year, sum current watched episodes
     *   (`watched`, using `work.available` for finished entries whose episode progress was left at zero) and pages
     *   (percentage progress converted with `work.total`, otherwise page `progress`).
     * - `topRated`: rated items active in the year, sorted rating desc, year minutes desc, title, key.
     * - `mostTimeSpent`: items with year minutes > 0, sorted year minutes desc, rating desc (unrated last), title, key.
     * - `topGenres`: case-insensitive frequency (deduped per item) among active items, preserving the first display
     *   casing encountered while visiting items sorted by title, top 5.
     */
    fun compute(
        shelf: Shelf,
        games: List<GameItem> = emptyList(),
        tagNames: Map<Int, String> = emptyMap(),
        options: RecapOptions,
        pagesPerHour: Int = shelf.pagesPerHour ?: 40,
        extraMinutesByKey: Map<String, Int> = emptyMap(),
        zone: ZoneId = ZoneOffset.UTC,
    ): AnnualRecap {
        val pace = (shelf.pagesPerHour ?: 40).let { if (pagesPerHour != (shelf.pagesPerHour ?: 40)) pagesPerHour else it }
            .coerceIn(5, 500)
        val index = ShelfIndex.build(games, tagNames, shelf, pace)
        val items = index.items.filter { item ->
            item.kind in options.kinds && (options.includeHidden || !item.hidden)
        }

        val completionByItem = HashMap<String, List<Completion>>()
        val monthFinished = MutableList(12) { 0 }
        val monthMinutesLong = MutableList(12) { 0L }
        val minutesByKey = HashMap<String, Int>()
        val episodesByKey = HashMap<String, Int>()
        val pagesByKey = HashMap<String, Int>()
        val startedByKey = HashSet<String>()
        val activeByKey = HashSet<String>()

        var finishedCount = 0
        var repeatCount = 0
        var episodesTotal = 0L
        var pagesTotal = 0L

        for (item in items) {
            val completions = completionsOf(item, zone)
            completionByItem[item.key] = completions
            val completionsInYear = completions.filter { it.date.year == options.year }
            val completedInYear = completionsInYear.isNotEmpty()
            finishedCount += completionsInYear.size
            repeatCount += completionsInYear.count { it.time > 1 }
            for (c in completionsInYear) monthFinished[c.date.monthValue - 1]++

            val startedInYear = item.started?.let { toLocalDate(it, zone)?.year == options.year } == true
            val lastDate = item.lastActivity.takeIf { it > 0L }?.let { toLocalDate(it, zone) }
            val lastActivityInYear = lastDate?.year == options.year
            val extra = (extraMinutesByKey[item.key] ?: 0).coerceAtLeast(0)

            val hasProgress = item.minutesSpent > 0 || (item.entry?.progress ?: 0) > 0 || item.stage == Stage.ACTIVE
            val datedActivity = completedInYear || startedInYear || (lastActivityInYear && hasProgress)
            val active = datedActivity || extra > 0

            if (startedInYear) startedByKey.add(item.key)
            if (active) activeByKey.add(item.key)

            val baseMinutes = if (completedInYear || startedInYear || lastActivityInYear) {
                item.minutesSpent.coerceAtLeast(0)
            } else {
                0
            }
            val yearMinutes = (baseMinutes.toLong() + extra.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            minutesByKey[item.key] = yearMinutes

            if (active && (item.kind == Kind.SERIES || item.kind == Kind.ANIME)) {
                val ep = episodesOf(item.entry, item.stage).toLong()
                episodesTotal += ep
                episodesByKey[item.key] = ep.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else if (active && item.kind == Kind.BOOK) {
                val pg = pagesOf(item.entry).toLong()
                pagesTotal += pg
                pagesByKey[item.key] = pg.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }

            if (yearMinutes > 0) {
                val anchorMonth = when {
                    completionsInYear.isNotEmpty() -> completionsInYear.maxOf { it.date }.monthValue
                    lastActivityInYear && lastDate != null -> lastDate.monthValue
                    startedInYear -> toLocalDate(item.started!!, zone)?.monthValue ?: 1
                    else -> 1
                }
                monthMinutesLong[anchorMonth - 1] =
                    (monthMinutesLong[anchorMonth - 1] + yearMinutes).coerceAtMost(Int.MAX_VALUE.toLong())
            }
        }

        val monthMinutes = monthMinutesLong.map { it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
        val minutesTracked = monthMinutesLong.sum().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val hoursTotal = minutesTracked / 60
        val firstTimeCount = finishedCount - repeatCount
        val startedCount = startedByKey.size

        val mostActiveMonth = if (monthMinutesLong.all { it == 0L }) {
            null
        } else {
            var best = 0
            for (i in 1 until 12) {
                val better = monthMinutesLong[i] > monthMinutesLong[best] ||
                    (monthMinutesLong[i] == monthMinutesLong[best] && monthFinished[i] > monthFinished[best])
                if (better) best = i
            }
            best + 1
        }

        val byKind = Kind.entries.filter { it in options.kinds }.map { kind ->
            val kindItems = items.filter { it.kind == kind }
            RecapKindStat(
                kind = kind,
                countFinished = kindItems.sumOf { item ->
                    completionByItem[item.key].orEmpty().count { it.date.year == options.year }
                },
                minutesSpent = kindItems.sumOf { (minutesByKey[it.key] ?: 0).toLong() }
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                itemsStarted = kindItems.count { it.key in startedByKey },
                episodes = kindItems.sumOf { (episodesByKey[it.key] ?: 0).toLong() }
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                pages = kindItems.sumOf { (pagesByKey[it.key] ?: 0).toLong() }
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }

        val activeItems = items.filter { it.key in activeByKey }

        fun topItem(item: ShelfItem) = RecapTopItem(
            key = item.key,
            title = item.title,
            kind = item.kind,
            rating = item.rating,
            minutes = minutesByKey[item.key] ?: 0,
            year = item.year,
            creator = item.creator,
        )

        val topRated = activeItems.filter { it.rating != null }
            .map(::topItem)
            .sortedWith(
                compareByDescending<RecapTopItem> { it.rating ?: -1.0 }
                    .thenByDescending { it.minutes }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
                    .thenBy { it.key },
            )
            .take(options.maxTopItems)

        val mostTimeSpent = items.filter { (minutesByKey[it.key] ?: 0) > 0 }
            .map(::topItem)
            .sortedWith(
                compareByDescending<RecapTopItem> { it.minutes }
                    .thenByDescending { it.rating ?: -1.0 }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
                    .thenBy { it.key },
            )
            .take(options.maxTopItems)

        val genreCounts = LinkedHashMap<String, GenreAggregate>()
        for (item in activeItems.sortedWith(compareBy<ShelfItem, String>(String.CASE_INSENSITIVE_ORDER) { it.title }.thenBy { it.key })) {
            val seenHere = HashSet<String>()
            for (raw in item.genres) {
                val display = raw.filterNot { it.isISOControl() }.replace(WHITESPACE, " ").trim()
                if (display.isEmpty() || display.length > 80) continue
                val norm = display.lowercase(Locale.ROOT)
                if (!seenHere.add(norm)) continue
                val existing = genreCounts[norm]
                if (existing != null) existing.count++ else genreCounts[norm] = GenreAggregate(display, 1)
            }
        }
        val topGenres = genreCounts.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, GenreAggregate>> { it.value.count }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.value.display }
                    .thenBy { it.key },
            )
            .take(5)
            .map { it.value.display }

        val profile = profileFor(
            year = options.year,
            finishedCount = finishedCount,
            startedCount = startedCount,
            hoursTotal = hoursTotal,
            minutesTracked = minutesTracked,
            pagesRead = pagesTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            firstTimeCount = firstTimeCount,
            topGenresCount = topGenres.size,
            byKind = byKind,
            activeItems = activeItems,
        )

        return AnnualRecap(
            year = options.year,
            finishedCount = finishedCount,
            startedCount = startedCount,
            minutesTracked = minutesTracked,
            hoursTotal = hoursTotal,
            episodesCompletedOrWatched = episodesTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            pagesRead = pagesTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            firstTimeCount = firstTimeCount,
            repeatCount = repeatCount,
            mostActiveMonth = mostActiveMonth,
            monthMinutes = monthMinutes,
            topRated = topRated,
            mostTimeSpent = mostTimeSpent,
            topGenres = topGenres,
            byKind = byKind,
            profileTitle = profile.esTitle,
            profileTitleEn = profile.enTitle,
            profileDescription = profile.esDescription,
            profileDescriptionEn = profile.enDescription,
            categoryFilter = Kind.entries.filter { it in options.kinds }.toCollection(LinkedHashSet()),
            monthFinished = monthFinished.map { it },
            episodesWatched = episodesTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            includeHidden = options.includeHidden,
        )
    }

    private data class Completion(val date: LocalDate, val time: Int)

    private class GenreAggregate(val display: String, var count: Int)

    private class ProfileStrings(
        val esTitle: String,
        val enTitle: String,
        val esDescription: String,
        val enDescription: String,
    )

    private fun completionsOf(item: ShelfItem, zone: ZoneId): List<Completion> {
        // LinkedHashMap keyed by exact finish timestamp dedupes a run that repeats the current finish.
        val byFinish = LinkedHashMap<Long, Long?>()
        for (run in item.runs) {
            val finished = run.finished ?: continue
            val existingStarted = byFinish[finished]
            if (finished !in byFinish || (existingStarted == null && run.started != null)) {
                byFinish[finished] = run.started
            }
        }
        if (item.stage == Stage.DONE) {
            val finished = item.finished
            if (finished != null) {
                if (finished !in byFinish) byFinish[finished] = item.started
                else if (byFinish[finished] == null && item.started != null) byFinish[finished] = item.started
            }
        }
        return byFinish.keys.sorted().mapIndexedNotNull { index, _ ->
            val date = toLocalDate(byFinish.keys.sorted()[index], zone) ?: return@mapIndexedNotNull null
            Completion(date, index + 1)
        }
    }

    private fun toLocalDate(epochMillis: Long, zone: ZoneId): LocalDate? = try {
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    private fun episodesOf(entry: Entry?, stage: Stage): Int {
        if (entry == null) return 0
        val watched = entry.watched ?: entry.progress
        val whole = if (stage == Stage.DONE) entry.work.available ?: 0 else 0
        return maxOf(watched, whole).coerceAtLeast(0)
    }

    private fun pagesOf(entry: Entry?): Int {
        if (entry == null || entry.work.kind != Kind.BOOK) return 0
        if (entry.percent) {
            val total = entry.work.total ?: return entry.progress.coerceAtLeast(0)
            val pct = entry.progress.coerceIn(0, 100)
            return ((total.toLong() * pct) / 100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return entry.progress.coerceAtLeast(0)
    }

    private fun profileFor(
        year: Int,
        finishedCount: Int,
        startedCount: Int,
        hoursTotal: Int,
        minutesTracked: Int,
        pagesRead: Int,
        firstTimeCount: Int,
        topGenresCount: Int,
        byKind: List<RecapKindStat>,
        activeItems: List<ShelfItem>,
    ): ProfileStrings {
        val basisTotal = if (finishedCount > 0) finishedCount else activeItems.size
        fun kindShare(kind: Kind): Double {
            if (basisTotal == 0) return 0.0
            val count = if (finishedCount > 0) byKind.firstOrNull { it.kind == kind }?.countFinished ?: 0
                else activeItems.count { it.kind == kind }
            return count.toDouble() / basisTotal
        }
        fun shareOfKinds(vararg kinds: Kind) = kinds.sumOf { kindShare(it) }
        val completionRatio = if (startedCount > 0) finishedCount.toDouble() / startedCount else 0.0
        val firstTimeShare = if (finishedCount > 0) firstTimeCount.toDouble() / finishedCount else 0.0

        return when {
            basisTotal >= 3 && kindShare(Kind.BOOK) >= 0.45 -> ProfileStrings(
                esTitle = "Lector de mundos",
                enTitle = "Worlds in pages",
                esDescription = "Los libros llenan tu año: $pagesRead páginas leídas y $finishedCount títulos terminados en $year.",
                enDescription = "Books lead your year: $pagesRead pages read and $finishedCount titles finished in $year.",
            )
            basisTotal >= 3 && kindShare(Kind.MOVIE) >= 0.45 -> ProfileStrings(
                esTitle = "Cine en vena",
                enTitle = "Cinema season",
                esDescription = "La gran pantalla manda: $finishedCount títulos terminados con el cine como protagonista de tu año.",
                enDescription = "Film takes center stage: $finishedCount titles finished with cinema leading your year.",
            )
            minutesTracked >= 80 * 60 && basisTotal > 0 &&
                shareOfKinds(Kind.GAME, Kind.SERIES, Kind.ANIME) >= 0.60 -> ProfileStrings(
                esTitle = "Noches largas",
                enTitle = "Long nights",
                esDescription = "Maratones de juegos y series: $hoursTotal horas repartidas en $finishedCount finales.",
                enDescription = "Game and series marathons: $hoursTotal hours across $finishedCount completions.",
            )
            finishedCount >= 4 && topGenresCount >= 4 && firstTimeShare >= 0.70 -> ProfileStrings(
                esTitle = "Explorador de historias",
                enTitle = "Story explorer",
                esDescription = "Saltas entre géneros sin miedo: $firstTimeCount títulos nuevos terminados y géneros para dar y tomar.",
                enDescription = "$firstTimeCount first-time completions and a wide mix of genres to explore.",
            )
            startedCount >= 3 && completionRatio >= 0.80 -> ProfileStrings(
                esTitle = "Completista incansable",
                enTitle = "Completionist at heart",
                esDescription = "Tu constancia brilla: $finishedCount finalizaciones con $startedCount títulos empezados en el año.",
                enDescription = "Your follow-through shines: $finishedCount completions with $startedCount titles started.",
            )
            else -> ProfileStrings(
                esTitle = "Curioso sin categoría",
                enTitle = "Curious all-rounder",
                esDescription = "Un poco de todo: $finishedCount terminados, $startedCount empezados y $hoursTotal horas de disfrute.",
                enDescription = "A bit of everything: $finishedCount finished, $startedCount started and $hoursTotal hours enjoyed.",
            )
        }
    }
}

/**
 * Pure-vector, offline SVG card generator. Output contains only `<svg>`, `<title>`, `<desc>`, `<rect>`, `<line>`,
 * `<circle>` and `<text>`: no scripts, no `<style>` imports, no `foreignObject`, no remote `<image>` or `href`.
 * Every dynamic string is control-character-stripped and XML-escaped, so the returned markup can also be inlined
 * into a server HTML page with `unsafe { +svg }`, or drawn into a `<canvas>` from a Blob URL for PNG export.
 */
object RecapSvg {
    private const val WIDTH = 1200
    private const val HEIGHT = 1500

    private val ES_MONTHS = listOf("E", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")
    private val EN_MONTHS = listOf("J", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")

    private val PALETTE_BG = "#0B1220"
    private val PALETTE_PANEL = "#111C30"
    private val PALETTE_CARD = "#15233B"
    private val PALETTE_TRACK = "#1E2E4A"
    private val PALETTE_BORDER = "#273A5C"
    private val PALETTE_TEXT = "#F3F6FC"
    private val PALETTE_MUTED = "#A8B6CE"
    private val PALETTE_DIM = "#7687A3"
    private val PALETTE_TEAL = "#2DD4BF"
    private val PALETTE_GOLD = "#FBBF24"
    private val PALETTE_VIOLET = "#A78BFA"

    fun render(recap: AnnualRecap, locale: MediaLocale = MediaLocale.ES): String {
        val en = locale == MediaLocale.EN
        val sb = StringBuilder(24_000)
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$WIDTH\" height=\"$HEIGHT\" viewBox=\"0 0 $WIDTH $HEIGHT\">\n")
        sb.append("<title>").append(xmlEscape(if (en) "OmniShelf Recap ${recap.year}" else "OmniShelf Resumen ${recap.year}")).append("</title>\n")
        sb.append("<desc>").append(xmlEscape(if (en) "Generated locally · Nothing uploaded" else "Generado localmente · Sin subir datos")).append("</desc>\n")

        rect(sb, 0, 0, WIDTH, HEIGHT, PALETTE_BG)
        circle(sb, 1120, 90, 210, "#142B3D")
        circle(sb, 70, 1420, 190, "#221D3D")
        rect(sb, 44, 36, 1112, 1428, PALETTE_PANEL, rx = 36, stroke = PALETTE_BORDER, strokeWidth = 2)

        // Header
        text(sb, 88, 100, "OmniShelf · Recap ${recap.year}", 42, PALETTE_TEXT, weight = "700")
        text(
            sb, 88, 138,
            if (en) "Annual recap · Your year in stories" else "Resumen anual · Tu año en historias",
            21, PALETTE_MUTED,
        )
        // Decorative accent rule (pure rect).
        rect(sb, 88, 152, 140, 4, PALETTE_TEAL, rx = 2)
        rect(sb, 234, 152, 70, 4, PALETTE_GOLD, rx = 2)
        rect(sb, 310, 152, 45, 4, PALETTE_VIOLET, rx = 2)

        // Hero card
        rect(sb, 76, 172, 1048, 196, PALETTE_CARD, rx = 24, stroke = PALETTE_BORDER, strokeWidth = 1)
        text(sb, 116, 214, if (en) "TIME TRACKED THIS YEAR" else "TIEMPO DE ESTE AÑO", 16, PALETTE_TEAL, weight = "700")
        text(sb, 116, 296, recap.hoursTotal.toString(), 80, PALETTE_TEXT, weight = "700")
        text(sb, 116, 336, if (en) "hours (${recap.minutesTracked} min tracked)" else "horas (${recap.minutesTracked} min registrados)", 20, PALETTE_MUTED)

        line(sb, 600, 202, 600, 340, PALETTE_BORDER, 2)

        text(sb, 644, 214, if (en) "TITLES COMPLETED" else "TÍTULOS TERMINADOS", 16, PALETTE_GOLD, weight = "700")
        text(sb, 644, 296, recap.finishedCount.toString(), 80, PALETTE_TEXT, weight = "700")
        text(
            sb, 644, 336,
            if (en) "${recap.firstTimeCount} first time · ${recap.repeatCount} again" else "${recap.firstTimeCount} primera vez · ${recap.repeatCount} otras veces",
            19, PALETTE_MUTED,
        )

        // Profile card
        rect(sb, 76, 386, 1048, 196, PALETTE_CARD, rx = 24, stroke = PALETTE_BORDER, strokeWidth = 1)
        text(sb, 112, 422, if (en) "YOUR PROFILE" else "TU PERFIL", 15, PALETTE_VIOLET, weight = "700")
        val pTitle = cleanText(if (en) recap.profileTitleEn else recap.profileTitle)
        text(sb, 112, 468, truncateSafe(pTitle, 52), 36, PALETTE_TEXT, weight = "700")
        val pDesc = if (en) recap.profileDescriptionEn else recap.profileDescription
        val lines = wrapLines(pDesc, maxChars = 76, maxLines = 3)
        for ((i, lineText) in lines.withIndex()) {
            text(sb, 112, 508 + i * 28, lineText, 21, PALETTE_MUTED)
        }

        // Monthly activity chart
        rect(sb, 76, 600, 1048, 232, PALETTE_CARD, rx = 24, stroke = PALETTE_BORDER, strokeWidth = 1)
        text(sb, 112, 638, if (en) "Monthly activity" else "Actividad mensual", 24, PALETTE_TEXT, weight = "700")
        text(sb, 112, 664, if (en) "Minutes per month" else "Minutos por mes", 16, PALETTE_MUTED)

        val labels = if (en) EN_MONTHS else ES_MONTHS
        val months = recap.monthMinutes.take(12) + List((12 - recap.monthMinutes.size).coerceAtLeast(0)) { 0 }
        val monthCounts = (recap.monthFinished.take(12) + List((12 - recap.monthFinished.size).coerceAtLeast(0)) { 0 })
        val maxMonth = months.maxOrNull() ?: 0
        val baselineY = 790
        val maxBarHeight = 100.0
        val plotLeft = 124
        val slot = 82
        line(sb, plotLeft - 12, baselineY, 1090, baselineY, PALETTE_BORDER, 2)
        for (i in 0 until 12) {
            val cx = plotLeft + i * slot + 28
            val value = months[i].coerceAtLeast(0)
            val h = if (maxMonth <= 0 || value <= 0) 0
                else (value.toDouble() / maxMonth.toDouble() * maxBarHeight).roundToInt().coerceAtLeast(4)
            rect(sb, cx - 22, baselineY - 100, 44, 100, PALETTE_TRACK, rx = 8)
            if (h > 0) {
                val isPeak = recap.mostActiveMonth == i + 1
                val fill = when {
                    isPeak -> PALETTE_GOLD
                    monthCounts[i] > 0 -> PALETTE_TEAL
                    else -> "#4F8FA8"
                }
                rect(sb, cx - 22, baselineY - h, 44, h, fill, rx = 8)
            }
            text(sb, cx, 816, labels[i], 17, PALETTE_MUTED, anchor = "middle", weight = "600")
        }

        // By category strip
        rect(sb, 76, 848, 1048, 124, PALETTE_CARD, rx = 24, stroke = PALETTE_BORDER, strokeWidth = 1)
        text(sb, 112, 882, if (en) "By category" else "Por categoría", 22, PALETTE_TEXT, weight = "700")
        val stats = recap.byKind.take(5)
        if (stats.isEmpty()) {
            text(sb, 112, 936, if (en) "No categories selected" else "Ninguna categoría seleccionada", 18, PALETTE_DIM)
        } else {
            val availableWidth = 976.0
            val slotWidth = availableWidth / stats.size
            stats.forEachIndexed { index, stat ->
                val x = 112 + (slotWidth * index).toInt()
                if (index > 0) line(sb, x - 12, 896, x - 12, 954, PALETTE_BORDER, 1)
                text(sb, x, 914, truncateSafe(stat.kind.label(locale), 18), 17, PALETTE_TEAL, weight = "700")
                val metric = when (stat.kind) {
                    Kind.GAME -> "${stat.hours} h · ${stat.countFinished}"
                    Kind.MOVIE -> "${stat.countFinished} " + (if (en) "films" else "pelíc.")
                    Kind.SERIES, Kind.ANIME -> "${stat.episodes} ep."
                    Kind.BOOK -> "${stat.pages} " + (if (en) "pages" else "págs.")
                }
                text(sb, x, 946, truncateSafe(metric, 22), 17, PALETTE_MUTED)
            }
        }

        // Two ranked lists side by side
        listCard(
            sb = sb, x = 76, title = if (en) "Top rated" else "Top valorados",
            items = recap.topRated, en = en, accent = PALETTE_GOLD,
            valueLabel = { item -> item.rating?.let { "★ ${GameRating.format(it)}" }.orEmpty() },
        )
        listCard(
            sb = sb, x = 616, title = if (en) "Most time" else "Más tiempo",
            items = recap.mostTimeSpent, en = en, accent = PALETTE_TEAL,
            valueLabel = { item ->
                when {
                    item.minutes >= 60 -> "${item.minutes / 60} h"
                    else -> "${item.minutes} min"
                }
            },
        )

        // Footer
        text(
            sb, 600, 1402,
            if (en) "Generated locally · Nothing uploaded" else "Generado localmente · Sin subir datos",
            20, PALETTE_TEAL, anchor = "middle", weight = "600",
        )
        val footerNotes = ArrayList<String>()
        if (!recap.includeHidden) footerNotes += if (en) "Hidden items excluded" else "Elementos ocultos excluidos"
        if (recap.categoryFilter.size < Kind.entries.size) {
            footerNotes += if (en) "Filtered categories: ${recap.categoryFilter.size}" else "Categorías seleccionadas: ${recap.categoryFilter.size}"
        }
        text(
            sb, 600, 1434,
            footerNotes.joinToString(" · ").ifBlank { if (en) "Only public titles and stats" else "Solo títulos y estadísticas" },
            15, PALETTE_DIM, anchor = "middle",
        )

        sb.append("</svg>")
        return sb.toString()
    }

    private fun listCard(
        sb: StringBuilder,
        x: Int,
        title: String,
        items: List<RecapTopItem>,
        en: Boolean,
        accent: String,
        valueLabel: (RecapTopItem) -> String,
    ) {
        val w = 508
        rect(sb, x, 988, w, 374, PALETTE_CARD, rx = 24, stroke = PALETTE_BORDER, strokeWidth = 1)
        rect(sb, x + 28, 1026, 6, 24, accent, rx = 3)
        text(sb, x + 46, 1046, title, 24, PALETTE_TEXT, weight = "700")
        if (items.isEmpty()) {
            text(sb, x + 30, 1112, if (en) "Nothing here yet" else "Todavía sin datos", 19, PALETTE_DIM)
            return
        }
        items.take(5).forEachIndexed { index, item ->
            val y = 1102 + index * 50
            circle(sb, x + 42, y - 7, 15, PALETTE_TRACK)
            text(sb, x + 42, y - 1, (index + 1).toString(), 15, PALETTE_TEXT, anchor = "middle", weight = "700")
            val cleanTitle = truncateSafe(cleanText(item.title), 31)
            text(sb, x + 68, y, cleanTitle, 20, PALETTE_TEXT, weight = "500")
            val badge = valueLabel(item)
            if (badge.isNotEmpty()) {
                text(sb, x + w - 26, y, cleanText(badge), 18, accent, anchor = "end", weight = "700")
            }
        }
    }

    private fun rect(
        sb: StringBuilder, x: Int, y: Int, width: Int, height: Int, fill: String,
        rx: Int = 0, stroke: String? = null, strokeWidth: Int = 1,
    ) {
        sb.append("<rect x=\"").append(x).append("\" y=\"").append(y)
            .append("\" width=\"").append(width).append("\" height=\"").append(height)
            .append("\" fill=\"").append(fill).append("\"")
        if (rx > 0) sb.append(" rx=\"").append(rx).append("\"")
        if (stroke != null) sb.append(" stroke=\"").append(stroke).append("\" stroke-width=\"").append(strokeWidth).append("\"")
        sb.append("/>\n")
    }

    private fun circle(sb: StringBuilder, cx: Int, cy: Int, r: Int, fill: String) {
        sb.append("<circle cx=\"").append(cx).append("\" cy=\"").append(cy)
            .append("\" r=\"").append(r).append("\" fill=\"").append(fill).append("\"/>\n")
    }

    private fun line(sb: StringBuilder, x1: Int, y1: Int, x2: Int, y2: Int, stroke: String, width: Int) {
        sb.append("<line x1=\"").append(x1).append("\" y1=\"").append(y1)
            .append("\" x2=\"").append(x2).append("\" y2=\"").append(y2)
            .append("\" stroke=\"").append(stroke).append("\" stroke-width=\"").append(width).append("\"/>\n")
    }

    private fun text(
        sb: StringBuilder, x: Int, y: Int, value: String, size: Int, fill: String,
        weight: String = "400", anchor: String? = null,
    ) {
        sb.append("<text x=\"").append(x).append("\" y=\"").append(y)
            .append("\" font-family=\"sans-serif\" font-size=\"").append(size)
            .append("\" font-weight=\"").append(weight).append("\" fill=\"").append(fill).append("\"")
        if (anchor != null) sb.append(" text-anchor=\"").append(anchor).append("\"")
        sb.append(">").append(xmlEscape(value)).append("</text>\n")
    }

    private fun cleanText(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            if (isXmlChar(cp)) {
                sb.appendCodePoint(cp)
            } else {
                sb.append(' ')
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun truncateSafe(clean: String, maxChars: Int): String {
        if (maxChars <= 1) return clean.take(maxChars)
        if (clean.length <= maxChars) return clean
        var end = maxChars - 1
        if (end > 0 && Character.isHighSurrogate(clean[end - 1])) end--
        return clean.substring(0, end.coerceAtLeast(0)).trimEnd() + "…"
    }

    private fun wrapLines(raw: String, maxChars: Int, maxLines: Int): List<String> {
        val clean = cleanText(raw)
        if (clean.isEmpty()) return emptyList()
        val words = clean.split(' ').filter { it.isNotEmpty() }
        val lines = ArrayList<String>()
        var current = StringBuilder()
        var wordIndex = 0
        while (wordIndex < words.size && lines.size < maxLines) {
            val word = words[wordIndex]
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (candidate.length <= maxChars) {
                current = StringBuilder(candidate)
                wordIndex++
            } else if (current.isEmpty()) {
                // Single long word: hard-wrap so long unbroken strings never overflow the card.
                val piece = truncateSafe(word, maxChars).removeSuffix("…")
                val fitsHard = word.length <= maxChars || wordIndex == words.lastIndex || lines.size < maxLines - 1
                val slice = if (word.length > maxChars && lines.size == maxLines - 1) {
                    // Reserve ellipsis for remaining words on last line.
                    truncateSafe(clean.substringAfter(piece).trim(), maxChars)
                } else null
                if (slice != null && fitsHard) {
                    lines.add(slice)
                    return lines
                }
                val takeCount = (maxChars - 1).coerceAtLeast(1)
                var cut = takeCount.coerceAtMost(word.length)
                if (cut < word.length && Character.isHighSurrogate(word[cut - 1])) cut--
                val isLast = lines.size == maxLines - 1
                lines.add(if (isLast) truncateSafe(word, maxChars) else word.substring(0, cut))
                wordIndex = if (isLast) words.size else 0
                current = if (isLast) StringBuilder() else StringBuilder(word.substring(cut).trim())
                if (current.isNotEmpty()) {
                    // Continue with remainder as a virtual word on next iteration without skipping.
                    val remaining = current.toString()
                    current = StringBuilder()
                    words.toMutableList() // no-op placeholder avoided below
                    // Handle by iterating on a mutable list instead: break to simple fallback wrapper.
                }
                break
            } else {
                lines.add(current.toString())
                current = StringBuilder()
            }
        }
        if (lines.size < maxLines && current.isNotEmpty()) lines.add(current.toString())
        if (wordIndex < words.size && lines.isNotEmpty()) {
            val lastIdx = lines.lastIndex
            lines[lastIdx] = truncateSafe(lines[lastIdx] + "…", maxChars + 1)
        }
        return lines
    }

    private fun isXmlChar(cp: Int): Boolean = when {
        cp == 0x9 || cp == 0xA || cp == 0xD -> true
        cp in 0x20..0xD7FF -> cp !in 0x7F..0x9F
        cp in 0xE000..0xFFFD -> true
        cp in 0x10000..0x10FFFF -> true
        else -> false
    }

    private fun xmlEscape(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            if (!isXmlChar(cp)) {
                sb.append(' ')
                continue
            }
            when (cp) {
                '&'.code -> sb.append("&amp;")
                '<'.code -> sb.append("&lt;")
                '>'.code -> sb.append("&gt;")
                '"'.code -> sb.append("&quot;")
                '\''.code -> sb.append("&apos;")
                else -> sb.appendCodePoint(cp)
            }
        }
        return sb.toString()
    }
}
