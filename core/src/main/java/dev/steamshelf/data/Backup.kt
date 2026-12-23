package dev.steamshelf.data

import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.media.Kind
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfList
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

/** Room for a full library: 5,000 titles with their descriptions and notes. */
const val MAX_BACKUP_BYTES = 48 * 1024 * 1024L

/** A copy of what the owner has made. It holds private notes, but no account, token or key. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Backup(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val app: String = "OmniShelf",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val format: Int = FORMAT,
    val exported: Long,
    val data: UserOverridesImport,
) {
    companion object {
        const val FORMAT = 1
    }
}

object LibraryCsv {
    private val HEADER = listOf("Category", "Title", "Creator", "Year", "Status", "Season", "Progress", "Rating",
        "Started", "Finished", "Times finished", "Hours spent", "Lists", "Notes", "Id")

    /** Every title as a spreadsheet, for reading: only the JSON backup can be restored. */
    fun export(index: ShelfIndex, lists: List<ShelfList>, zone: ZoneId = ZoneId.systemDefault()): String {
        fun date(time: Long?) = time?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() }.orEmpty()
        return (listOf(HEADER) + index.items.sortedWith(compareBy({ it.kind }, { it.title.lowercase() })).map { item ->
            listOf(item.kind.label(MediaLocale.EN), item.title, item.creator, item.year?.toString().orEmpty(), item.stage.label(MediaLocale.EN),
                if (item.kind == Kind.SERIES) item.entry?.season?.toString().orEmpty() else "",
                item.entry?.let { if (it.percent) "${it.progress}%" else it.progress.toString() }.orEmpty(),
                item.rating?.toString().orEmpty(), date(item.started), date(item.finished),
                (item.runs.size + if (item.stage == dev.steamshelf.media.Stage.DONE) 1 else 0).toString(),
                "%.1f".format(java.util.Locale.ROOT, item.minutesSpent / 60.0),
                lists.filter { item.key in it.keySet }.joinToString("; ") { it.name }, item.notes, item.key)
        }).joinToString("\r\n", postfix = "\r\n") { row -> row.joinToString(",", transform = ::cell) }
    }

    /** Quoted when it has to be. A spreadsheet would run a text that starts like a formula, so those get an apostrophe. */
    private fun cell(value: String): String {
        val safe = if (value.firstOrNull() in setOf('=', '+', '-', '@', '\t')) "'$value" else value
        return if (safe.any { it in ",\"\r\n" }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }
}
