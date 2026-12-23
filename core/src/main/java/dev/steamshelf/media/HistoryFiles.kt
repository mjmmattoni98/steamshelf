package dev.steamshelf.media

import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

@Serializable
enum class HistorySource(val label: String) { GOODREADS("Goodreads"), LETTERBOXD("Letterboxd"), MYANIMELIST("MyAnimeList") }

/** One title of an exported history, in OmniShelf's terms. */
@Serializable
data class HistoryRow(
    val id: Int, val kind: Kind, val title: String, val year: Int? = null, val author: String = "",
    val isbn: String? = null, val malId: Int? = null, val total: Int? = null,
    val stage: Stage = Stage.PENDING, val progress: Int = 0, val rating: Double? = null,
    val started: Long? = null, val finished: Long? = null, val runs: List<Run> = emptyList(), val notes: String = "",
)

/** The catalog title for a row. When not [sure], the owner decides. */
@Serializable
data class HistoryMatch(val work: Work? = null, val sure: Boolean = false)

/** Reads the files Goodreads, Letterboxd and MyAnimeList give their users. Nothing is sent anywhere. */
object HistoryFiles {
    const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_UNPACKED = 48L * 1024 * 1024
    const val MAX_ROWS = 5000

    fun parse(bytes: ByteArray): Pair<HistorySource, List<HistoryRow>> {
        require(bytes.isNotEmpty()) { "The file is empty." }
        require(bytes.size <= MAX_BYTES) { "The file is too large." }
        val (source, rows) = when {
            bytes.startsWith(0x50, 0x4B) -> HistorySource.LETTERBOXD to letterboxd(unzip(bytes))
            bytes.startsWith(0x1F, 0x8B) -> read(GZIPInputStream(ByteArrayInputStream(bytes)).use { it.limited() })
            else -> read(bytes)
        }
        require(rows.isNotEmpty()) { "There are no titles in that file." }
        require(rows.size <= MAX_ROWS) { "The file has more than $MAX_ROWS titles." }
        return source to rows.mapIndexed { i, row -> row.copy(id = i) }
    }

    private fun read(bytes: ByteArray): Pair<HistorySource, List<HistoryRow>> {
        val text = bytes.decodeToString().removePrefix("\uFEFF")
        if (text.trimStart().startsWith("<")) return HistorySource.MYANIMELIST to myAnimeList(text)
        val table = Table(text)
        return when {
            "Exclusive Shelf" in table.columns -> HistorySource.GOODREADS to goodreads(table)
            "Letterboxd URI" in table.columns || "Watched Date" in table.columns -> HistorySource.LETTERBOXD to letterboxd(mapOf(table.letterboxdName() to table))
            else -> throw IllegalArgumentException("That isn't an export from Goodreads, Letterboxd or MyAnimeList.")
        }
    }

    private fun ByteArray.startsWith(vararg magic: Int) = size > magic.size && magic.indices.all { this[it] == magic[it].toByte() }

    /** Compressed files can hide enormous ones. Gives [take] each piece, and returns how many bytes there were. */
    private fun InputStream.unpack(limit: Long, take: (ByteArray, Int) -> Unit = { _, _ -> }): Long {
        val buffer = ByteArray(16 * 1024)
        var size = 0L
        while (true) {
            val read = read(buffer)
            if (read < 0) return size
            size += read
            require(size <= limit) { "The file is too large." }
            take(buffer, read)
        }
    }

    private fun InputStream.limited(limit: Long = MAX_UNPACKED): ByteArray =
        ByteArrayOutputStream().also { out -> unpack(limit) { bytes, count -> out.write(bytes, 0, count) } }.toByteArray()

    private fun unzip(bytes: ByteArray): Map<String, Table> {
        val tables = mutableMapOf<String, Table>()
        var left = MAX_UNPACKED
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    // Folders hold lists, likes and what was deleted.
                    val name = entry.name.takeIf { !entry.isDirectory && it in LETTERBOXD_FILES }
                    if (name == null) {
                        // Moving on unpacks what is skipped, so that counts too.
                        left -= zip.unpack(left)
                        continue
                    }
                    val content = zip.limited(left)
                    left -= content.size
                    tables[name] = Table(content.decodeToString().removePrefix("\uFEFF"))
                }
            }
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("The ZIP file can't be read.", e)
        }
        require(tables.isNotEmpty()) { "That ZIP isn't a Letterboxd export." }
        return tables
    }

    // ---- Goodreads ----

    private val DROPPED_SHELVES = Regex("dnf|did-?not-?finish|abandon.*|dropped|unfinished|sin-terminar|dejad[oa]s?")
    private val SERIES_SUFFIX = Regex("\\s*\\([^()]*#[^()]*\\)\\s*$")

    private fun goodreads(table: Table) = table.rows.mapNotNull { row ->
        val title = row["Title"].orEmpty().replace(SERIES_SUFFIX, "").trim().take(300).ifEmpty { return@mapNotNull null }
        val shelf = row["Exclusive Shelf"].orEmpty().lowercase()
        val stage = when {
            shelf == "read" -> Stage.DONE
            shelf == "currently-reading" -> Stage.ACTIVE
            shelf.matches(DROPPED_SHELVES) -> Stage.DROPPED
            else -> Stage.PENDING
        }
        val pages = row["Number of Pages"]?.toIntOrNull()?.takeIf { it in 1..50_000 }
        val finished = row["Date Read"]?.date().takeIf { stage == Stage.DONE }
        val times = row["Read Count"]?.toIntOrNull()?.coerceIn(1, MAX_RUNS) ?: 1
        val notes = listOfNotNull(row["Private Notes"], row["My Review"]).map { it.clean(MAX_NOTES) }.filter { it.isNotBlank() }
        HistoryRow(0, Kind.BOOK, title, (row["Original Publication Year"] ?: row["Year Published"])?.toIntOrNull()?.takeIf { it in -5000..3000 },
            row["Author"].orEmpty().replace(Regex("\\s+"), " ").trim().take(200),
            // Spreadsheet-proofed: ="9780756404741".
            isbn = listOfNotNull(row["ISBN13"], row["ISBN"]).firstNotNullOfOrNull { it.filter { c -> c.isDigit() || c == 'X' }.isbn13() },
            total = pages, stage = stage, progress = if (stage == Stage.DONE) pages ?: 0 else 0,
            rating = row["My Rating"]?.toDoubleOrNull()?.takeIf { it in 1.0..5.0 }?.times(2),
            finished = finished, runs = if (stage == Stage.DONE) List(times - 1) { Run() } else emptyList(),
            notes = notes.joinToString("\n\n").take(MAX_NOTES))
    }

    private fun String.isbn13(): String? = when {
        length == 13 && all(Char::isDigit) -> this
        length == 10 && dropLast(1).all(Char::isDigit) -> ("978" + dropLast(1)).let { start ->
            start + (10 - start.mapIndexed { i, c -> c.digitToInt() * if (i % 2 == 0) 1 else 3 }.sum() % 10) % 10
        }
        else -> null
    }

    // ---- Letterboxd ----

    private val LETTERBOXD_FILES = setOf("watched.csv", "ratings.csv", "diary.csv", "reviews.csv", "watchlist.csv")

    /** A single file says which one it is by its columns; only the watchlist and "watched" look the same. */
    private fun Table.letterboxdName() = when {
        "Review" in columns -> "reviews.csv"
        "Watched Date" in columns -> "diary.csv"
        "Rating" in columns -> "ratings.csv"
        else -> "watched.csv"
    }

    private fun letterboxd(files: Map<String, Table>): List<HistoryRow> {
        class Film(val title: String, val year: Int?) {
            var seen = false
            var rating: Double? = null
            val dates = mutableListOf<Long>()
            val reviews = linkedSetOf<String>()
        }
        val films = LinkedHashMap<Pair<String, Int?>, Film>()
        for (name in LETTERBOXD_FILES) for (row in files[name]?.rows.orEmpty()) {
            val title = row["Name"].orEmpty().trim().take(300).ifEmpty { continue }
            val year = row["Year"]?.toIntOrNull()
            val film = films.getOrPut(title.lowercase() to year) { Film(title, year) }
            if (name == "watchlist.csv") continue
            film.seen = true
            // The day it was logged isn't the day it was watched, so only the diary gives dates.
            // Two viewings on one day are two diary rows; a review repeats the row it belongs to.
            row["Watched Date"]?.date()?.let { if (name == "diary.csv" || it !in film.dates) film.dates += it }
            row["Rating"]?.toDoubleOrNull()?.takeIf { it in 0.5..5.0 }?.let { film.rating = it * 2 }
            row["Review"]?.clean(MAX_NOTES)?.takeIf { it.isNotBlank() }?.let { film.reviews += it }
        }
        return films.values.map { film ->
            HistoryRow(0, Kind.MOVIE, film.title, film.year, stage = if (film.seen) Stage.DONE else Stage.PENDING, rating = film.rating,
                finished = film.dates.maxOrNull(), runs = film.dates.sorted().dropLast(1).takeLast(MAX_RUNS).map { Run(finished = it) },
                notes = film.reviews.joinToString("\n\n").take(MAX_NOTES))
        }
    }

    // ---- MyAnimeList ----

    private const val CDATA = "<![CDATA["

    /** Each `<anime>` record. One that never ends is the last: looking for its end again and again would take forever. */
    private fun animeRecords(text: String): Sequence<String> = sequence {
        var at = text.indexOf("<anime>")
        while (at >= 0) {
            val end = text.indexOf("</anime>", at)
            if (end < 0) break
            yield(text.substring(at + "<anime>".length, end))
            at = text.indexOf("<anime>", end)
        }
    }

    private fun fields(record: String): Map<String, String> {
        val fields = HashMap<String, String>()
        var at = record.indexOf('<')
        while (at >= 0) {
            val close = record.indexOf('>', at)
            if (close < 0) break
            val name = record.substring(at + 1, close)
            val end = record.indexOf("</$name>", close)
            if (name.length > 40 || end < 0) break
            val value = record.substring(close + 1, end).trim()
            fields[name] = if (value.startsWith(CDATA)) value.removePrefix(CDATA).removeSuffix("]]>").trim() else value.unescaped()
            at = record.indexOf('<', end + name.length + 3)
        }
        return fields
    }

    private val ENTITY = Regex("&(?:#(\\d{1,7})|#x([0-9a-fA-F]{1,6})|(\\w+));")

    /** The file is flat, so its few tags are read as text rather than with an XML parser, which could follow references. */
    private fun myAnimeList(text: String): List<HistoryRow> {
        require("<myanimelist>" in text) { "That isn't an export from Goodreads, Letterboxd or MyAnimeList." }
        require("<anime>" in text || "<manga>" !in text) { "That is a manga list. Export your anime list instead." }
        return animeRecords(text).take(MAX_ROWS + 1).mapNotNull { record ->
            val row = fields(record)
            val title = row["series_title"].orEmpty().take(300).ifEmpty { return@mapNotNull null }
            val stage = when (row["my_status"].orEmpty().lowercase()) {
                "completed", "2" -> Stage.DONE
                "watching", "1", "on-hold", "3" -> Stage.ACTIVE
                "dropped", "4" -> Stage.DROPPED
                else -> Stage.PENDING
            }
            val total = row["series_episodes"]?.toIntOrNull()?.takeIf { it > 0 }
            val watched = row["my_watched_episodes"]?.toIntOrNull()?.coerceIn(0, total ?: 100_000) ?: 0
            val finished = row["my_finish_date"]?.date().takeIf { stage == Stage.DONE }
            HistoryRow(0, Kind.ANIME, title, malId = row["series_animedb_id"]?.toIntOrNull()?.takeIf { it > 0 }, total = total, stage = stage,
                progress = if (stage == Stage.DONE) total ?: watched else watched,
                rating = row["my_score"]?.toDoubleOrNull()?.takeIf { it in 1.0..10.0 },
                started = row["my_start_date"]?.date()?.takeIf { finished == null || it <= finished }, finished = finished,
                runs = if (stage == Stage.DONE) List(row["my_times_watched"]?.toIntOrNull()?.coerceIn(0, MAX_RUNS) ?: 0) { Run() } else emptyList(),
                notes = row["my_comments"].orEmpty().clean(MAX_NOTES))
        }.toList()
    }

    private fun String.unescaped() = replace(ENTITY) { match ->
        val (decimal, hex, name) = match.destructured
        val code = decimal.toIntOrNull() ?: hex.toIntOrNull(16)
        if (code != null) runCatching { String(Character.toChars(code)) }.getOrDefault("") else when (name) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; else -> match.value
        }
    }

    /** "2026/05/31", "2026-05-31" or "0000-00-00", as midday UTC. */
    private fun String.date(): Long? = runCatching {
        LocalDate.parse(trim().replace('/', '-'), DateTimeFormatter.ISO_LOCAL_DATE).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()?.takeIf { it > 0 }
}

/** A CSV file with a header, read as RFC 4180 has it: quoted cells may hold commas, quotes and line breaks. */
internal class Table(text: String) {
    private val records = records(text)
    val columns: List<String> = records.firstOrNull().orEmpty().map { it.trim() }
    /** Empty cells are left out. */
    val rows: List<Map<String, String>> = records.drop(1).map { cells ->
        columns.indices.mapNotNull { i -> cells.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { columns[i] to it } }.toMap()
    }.filter { it.isNotEmpty() }

    private fun records(text: String): List<List<String>> {
        val out = mutableListOf<List<String>>()
        var record = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        fun endCell() { record += cell.toString(); cell.setLength(0) }
        fun endRecord() { endCell(); out += record; record = mutableListOf() }
        while (i < text.length) {
            val c = text[i++]
            when {
                quoted && c == '"' && text.getOrNull(i) == '"' -> { cell.append('"'); i++ }
                quoted && c == '"' -> quoted = false
                quoted -> cell.append(c)
                c == '"' && cell.isEmpty() -> quoted = true
                c == ',' -> endCell()
                c == '\n' -> endRecord()
                c != '\r' -> cell.append(c)
            }
        }
        if (cell.isNotEmpty() || record.isNotEmpty()) endRecord()
        return out
    }
}
