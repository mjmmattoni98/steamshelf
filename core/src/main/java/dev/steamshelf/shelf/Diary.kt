package dev.steamshelf.shelf

import dev.steamshelf.media.Kind
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId

/** One time a title was finished. [time] counts them, from 1, so 2 is the first rewatch, reread or replay. */
data class DiaryEntry(val item: ShelfItem, val date: LocalDate, val started: LocalDate?, val time: Int) {
    val again: Boolean get() = time > 1

    /** Days it took, counting both ends; null without a start date. */
    val days: Int? get() = started?.takeIf { it <= date }?.let { (date.toEpochDay() - it.toEpochDay()).toInt() + 1 }
}

data class YearReview(
    val year: Year, val finished: Int, val again: Int, val byKind: Map<Kind, Int>,
    /** All twelve months, each with what was finished per category. */
    val months: List<Pair<YearMonth, Map<Kind, Int>>>,
    /** Length of everything finished in the year, for the titles whose length is known. */
    val minutes: Long, val pages: Int,
    val best: List<DiaryEntry>, val longest: DiaryEntry?, val averageRating: Double?,
)

/** Everything finished with a known date, most recent first. */
class Diary private constructor(val entries: List<DiaryEntry>, /** Finished titles without a date. */ val undated: Int) {
    /** Years with something in them, most recent first. */
    val years: List<Year> = entries.map { Year.of(it.date.year) }.distinct()

    fun of(year: Year?): List<DiaryEntry> = if (year == null) entries else entries.filter { it.date.year == year.value }

    fun review(year: Year): YearReview {
        val finished = of(year)
        val byMonth = finished.groupBy { YearMonth.from(it.date) }
        val titles = finished.distinctBy { it.item.key }
        val rated = titles.filter { it.item.rating != null }
        return YearReview(
            year = year, finished = finished.size, again = finished.count { it.again },
            byKind = finished.groupingBy { it.item.kind }.eachCount().toSortedMap(),
            months = (1..12).map { year.atMonth(it) }.map { month ->
                month to byMonth[month].orEmpty().groupingBy { it.item.kind }.eachCount().toSortedMap()
            },
            minutes = finished.sumOf { (it.item.minutesToFinish ?: 0).toLong() },
            pages = finished.sumOf { if (it.item.kind == Kind.BOOK) it.item.entry?.work?.total ?: 0 else 0 },
            best = rated.sortedByDescending { it.item.rating }.take(5),
            longest = titles.filter { it.item.minutesToFinish != null }.maxByOrNull { it.item.minutesToFinish!! },
            averageRating = rated.map { it.item.rating!! }.takeIf { it.isNotEmpty() }?.average(),
        )
    }

    companion object {
        fun of(index: ShelfIndex, zone: ZoneId = ZoneId.systemDefault()): Diary {
            fun date(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            var undated = 0
            val entries = index.items.filterNot { it.hidden }.flatMap { item ->
                val done = item.stage == dev.steamshelf.media.Stage.DONE
                if (done && item.finished == null) undated++
                val times = item.runs.map { it.started to it.finished } + listOf(item.started to item.finished.takeIf { done })
                times.mapIndexedNotNull { i, (from, to) -> to?.let { DiaryEntry(item, date(it), from?.let(::date), i + 1) } }
            }
            return Diary(entries.sortedWith(compareByDescending<DiaryEntry> { it.date }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.item.title }), undated)
        }
    }
}
