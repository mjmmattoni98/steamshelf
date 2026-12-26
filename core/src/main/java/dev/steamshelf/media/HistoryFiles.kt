package dev.steamshelf.media

import dev.steamshelf.model.GameIdentity
import dev.steamshelf.model.ManualPlaytime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

@Serializable
enum class HistorySource(val label: String) {
    GOODREADS("Goodreads"), LETTERBOXD("Letterboxd"), MYANIMELIST("MyAnimeList"),
    RETROARCH("RetroArch"), LAUNCHBOX("LaunchBox"), PLAYNITE("Playnite"),
}

/** One title of an exported history, in OmniShelf's terms. */
@Serializable
data class HistoryRow(
    val id: Int, val kind: Kind, val title: String, val year: Int? = null, val author: String = "",
    val isbn: String? = null, val malId: Int? = null, val total: Int? = null,
    val stage: Stage = Stage.PENDING, val progress: Int = 0, val rating: Double? = null,
    val started: Long? = null, val finished: Long? = null, val runs: List<Run> = emptyList(), val notes: String = "",
    val platform: String = "", val platforms: List<String> = emptyList(),
    val externalIds: Map<String, String> = emptyMap(), val gameUuid: String = "",
    val addedAt: Long? = null, val minutesPlayed: Int = 0,
)

/** The catalog title for a row. When not [sure], the owner decides. */
@Serializable
data class HistoryMatch(val work: Work? = null, val sure: Boolean = false)

/** Reads the files Goodreads, Letterboxd, MyAnimeList, RetroArch, LaunchBox and Playnite give their users. Nothing is sent anywhere. */
object HistoryFiles {
    const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_UNPACKED = 48L * 1024 * 1024
    const val MAX_ROWS = 5000
    private const val MAX_ZIP_LPL = 64
    private const val MAX_ZIP_XML = 256
    private const val ZIP_TEXT_BUDGET = 24 * 1024 * 1024
    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun parse(bytes: ByteArray): Pair<HistorySource, List<HistoryRow>> {
        require(bytes.isNotEmpty()) { "The file is empty." }
        require(bytes.size <= MAX_BYTES) { "The file is too large." }
        val (source, rows) = when {
            bytes.startsWith(0x50, 0x4B) -> parseZip(bytes)
            bytes.startsWith(0x1F, 0x8B) -> read(GZIPInputStream(ByteArrayInputStream(bytes)).use { it.limited() })
            else -> read(bytes)
        }
        require(rows.isNotEmpty()) { "There are no titles in that file." }
        require(rows.size <= MAX_ROWS) { "The file has more than $MAX_ROWS titles." }
        return source to rows.mapIndexed { i, row -> row.copy(id = i) }
    }

    private fun read(bytes: ByteArray): Pair<HistorySource, List<HistoryRow>> {
        val text = bytes.decodeToString().removePrefix("\uFEFF")
        val trimmed = text.trimStart()
        if (trimmed.startsWith("<")) {
            return if (isLaunchBoxXml(text)) HistorySource.LAUNCHBOX to launchBox(text)
            else HistorySource.MYANIMELIST to myAnimeList(text)
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return parseJsonHistory(text)
        val table = Table(text)
        return when {
            "Exclusive Shelf" in table.columns -> HistorySource.GOODREADS to goodreads(table)
            "Letterboxd URI" in table.columns || "Watched Date" in table.columns -> HistorySource.LETTERBOXD to letterboxd(mapOf(table.letterboxdName() to table))
            isLegacyLpl(text) -> HistorySource.RETROARCH to legacyLpl(text)
            else -> throw IllegalArgumentException("That isn't an export from Goodreads, Letterboxd, MyAnimeList, RetroArch, LaunchBox or Playnite.")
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

    private fun isSafeEntryName(name: String): Boolean =
        name.isNotBlank() && !name.startsWith("/") && '\\' !in name && '/' != name.last() &&
            name.split('/').none { it == ".." || it.isBlank() } && name.none { it.isISOControl() }

    private fun parseZip(bytes: ByteArray): Pair<HistorySource, List<HistoryRow>> {
        val lbxTables = linkedMapOf<String, Table>()
        val lplFiles = mutableListOf<Pair<String, String>>()
        val xmlFiles = mutableListOf<String>()
        var textBudget = ZIP_TEXT_BUDGET
        var left = MAX_UNPACKED
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val rawName = entry.name
                    val safe = !entry.isDirectory && isSafeEntryName(rawName)
                    val lowerName = rawName.lowercase(Locale.ROOT)
                    when {
                        safe && rawName in LETTERBOXD_FILES -> {
                            val content = zip.limited(left)
                            left -= content.size
                            lbxTables[rawName] = Table(content.decodeToString().removePrefix("\uFEFF"))
                        }
                        safe && lowerName.endsWith(".lpl") && lplFiles.size < MAX_ZIP_LPL && textBudget > 0 -> {
                            val content = zip.limited(left.coerceAtMost(textBudget.toLong()))
                            left -= content.size
                            val text = content.decodeToString().removePrefix("\uFEFF")
                            textBudget -= text.length
                            lplFiles += rawName to text
                        }
                        safe && lowerName.endsWith(".xml") && xmlFiles.size < MAX_ZIP_XML && textBudget > 0 -> {
                            val content = zip.limited(left.coerceAtMost(textBudget.toLong()))
                            left -= content.size
                            val text = content.decodeToString().removePrefix("\uFEFF")
                            textBudget -= text.length
                            xmlFiles += text
                        }
                        else -> left -= zip.unpack(left)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("The ZIP file can't be read.", e)
        }
        if (lbxTables.isNotEmpty()) return HistorySource.LETTERBOXD to letterboxd(lbxTables)
        if (lplFiles.isNotEmpty()) {
            val combined = mergeGameRows(lplFiles.flatMap { (name, text) ->
                val stem = name.substringAfterLast('/').replace(Regex("\\.lpl$", RegexOption.IGNORE_CASE), "")
                retroArchJsonRows(parseJsonOrThrow(text), stem)
            })
            return HistorySource.RETROARCH to combined
        }
        if (xmlFiles.any { isLaunchBoxXml(it) }) {
            val combinedXml = xmlFiles.filter { isLaunchBoxXml(it) }.joinToString("\n")
            return HistorySource.LAUNCHBOX to launchBox(combinedXml)
        }
        throw IllegalArgumentException("That ZIP isn't a Letterboxd, RetroArch or LaunchBox export.")
    }

    private fun parseJsonOrThrow(text: String): JsonElement = try {
        lenientJson.parseToJsonElement(text)
    } catch (e: Exception) {
        throw IllegalArgumentException("That JSON playlist can't be read.", e)
    }

    // ---- RetroArch (.lpl) ----

    private val RETRO_DB_PLATFORMS = listOf(
        "Nintendo - Super Nintendo Entertainment System" to "Super Nintendo",
        "Nintendo - Nintendo Entertainment System" to "NES",
        "Nintendo - Family Computer Disk System" to "Famicom Disk System",
        "Nintendo - Game Boy Advance" to "Game Boy Advance",
        "Nintendo - Game Boy Color" to "Game Boy Color",
        "Nintendo - Game Boy" to "Game Boy",
        "Nintendo - Nintendo GameCube" to "GameCube",
        "Nintendo - GameCube" to "GameCube",
        "Nintendo - Wii U" to "Wii U",
        "Nintendo - Wii" to "Wii",
        "Nintendo - Nintendo 64" to "Nintendo 64",
        "Nintendo - Nintendo DS" to "Nintendo DS",
        "Nintendo - Nintendo 3DS" to "Nintendo 3DS",
        "Nintendo - Nintendo Switch" to "Switch",
        "Nintendo - Switch" to "Switch",
        "Sony - PlayStation Portable" to "PSP",
        "Sony - PlayStation Vita" to "PlayStation Vita",
        "Sony - PlayStation 5" to "PlayStation 5",
        "Sony - PlayStation 4" to "PlayStation 4",
        "Sony - PlayStation 3" to "PlayStation 3",
        "Sony - PlayStation 2" to "PlayStation 2",
        "Sony - PlayStation" to "PlayStation",
        "Sega - Mega Drive - Genesis" to "Genesis",
        "Sega - Mega Drive" to "Mega Drive",
        "Sega - Genesis" to "Genesis",
        "Sega - Dreamcast" to "Dreamcast",
        "Sega - Saturn" to "Saturn",
        "Sega - Master System" to "Master System",
        "Sega - Game Gear" to "Game Gear",
        "Sega - Sega CD" to "Sega CD",
        "Sega - 32X" to "32X",
        "Microsoft - Xbox 360" to "Xbox 360",
        "Microsoft - Xbox One" to "Xbox One",
        "Microsoft - Xbox" to "Xbox",
        "NEC - TurboGrafx-16" to "TurboGrafx-16",
        "NEC - PC Engine" to "PC Engine",
        "SNK - Neo Geo Pocket Color" to "Neo Geo Pocket Color",
        "SNK - Neo Geo Pocket" to "Neo Geo Pocket",
        "SNK - Neo Geo" to "Neo Geo",
        "Atari - 2600" to "Atari 2600",
        "Atari - Jaguar" to "Atari Jaguar",
        "Atari - Lynx" to "Atari Lynx",
        "Panasonic - 3DO" to "3DO",
        "The 3DO Company - 3DO" to "3DO",
    ).sortedByDescending { it.first.length }

    private val SHORT_PLATFORM_NAMES = mapOf(
        "snes" to "Super Nintendo", "super nintendo" to "Super Nintendo", "nes" to "NES",
        "gba" to "Game Boy Advance", "gbc" to "Game Boy Color", "gb" to "Game Boy",
        "n64" to "Nintendo 64", "nds" to "Nintendo DS", "3ds" to "Nintendo 3DS", "psx" to "PlayStation", "ps1" to "PlayStation",
        "ps2" to "PlayStation 2", "ps3" to "PlayStation 3", "ps4" to "PlayStation 4", "ps5" to "PlayStation 5", "psp" to "PSP",
        "gc" to "GameCube", "ngc" to "GameCube", "genesis" to "Genesis", "megadrive" to "Mega Drive",
    )

    private fun retroDbPlatform(stem: String): String {
        val clean = stem.trim().replace(Regex("\\.lpl$", RegexOption.IGNORE_CASE), "")
        for ((prefix, name) in RETRO_DB_PLATFORMS) {
            if (clean.equals(prefix, ignoreCase = true) || clean.startsWith("$prefix ", ignoreCase = true) ||
                clean.startsWith("$prefix (", ignoreCase = true) || clean.startsWith("$prefix -", ignoreCase = true)
            ) return name
        }
        SHORT_PLATFORM_NAMES[clean.lowercase(Locale.ROOT)]?.let { return it }
        val withoutPublisher = clean.substringAfter(" - ", clean).trim()
        return withoutPublisher.take(60)
    }

    private val EXT_PLATFORM_HINT = mapOf(
        "sfc" to "Super Nintendo", "smc" to "Super Nintendo", "nes" to "NES", "gba" to "Game Boy Advance",
        "gb" to "Game Boy", "gbc" to "Game Boy Color", "n64" to "Nintendo 64", "z64" to "Nintendo 64", "v64" to "Nintendo 64",
        "nds" to "Nintendo DS", "3ds" to "Nintendo 3DS", "nsp" to "Switch", "xci" to "Switch", "wbfs" to "Wii",
    )

    private fun platformHintFromPath(path: String?): String {
        val p = path?.trim()?.take(300) ?: return ""
        val ext = p.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return EXT_PLATFORM_HINT[ext].orEmpty()
    }

    private fun JsonObject.lstr(key: String): String? {
        val v = this[key] as? JsonPrimitive
        return v?.contentOrNull?.takeIf { it.isNotBlank() } ?: (this[key] as? JsonArray)
            ?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    }

    private fun looksLikeRetroArchJson(root: JsonObject): Boolean {
        val items = root["items"] as? JsonArray ?: return false
        if (items.isEmpty()) return true
        val objects = items.map { it as? JsonObject ?: return false }
        return objects.all { "label" in it || "db_name" in it } && objects.any { "db_name" in it || "path" in it || "core_name" in it }
    }

    private fun retroArchJsonRows(root: JsonElement, defaultPlatformHint: String = ""): List<HistoryRow> {
        val obj = root as? JsonObject ?: throw IllegalArgumentException("That isn't a RetroArch playlist.")
        require(looksLikeRetroArchJson(obj)) { "That JSON isn't a RetroArch playlist." }
        val items = obj["items"] as? JsonArray ?: return emptyList()
        val rows = items.take(MAX_ROWS * 4).mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val rawLabel = item.lstr("label") ?: item.lstr("title") ?: return@mapNotNull null
            val title = cleanGameTitle(rawLabel)
            if (title.isBlank()) return@mapNotNull null
            val dbName = item.lstr("db_name")?.trim().orEmpty()
            val fromDb = if (dbName.isNotBlank()) retroDbPlatform(dbName) else ""
            val fromHint = if (defaultPlatformHint.isNotBlank()) retroDbPlatform(defaultPlatformHint) else ""
            val platform = sanitizePlatformLabel(fromDb.ifBlank { fromHint }.ifBlank { platformHintFromPath(item.lstr("path")) }) ?: ""
            val ids = emptyMap<String, String>()
            HistoryRow(
                0, Kind.GAME, title,
                stage = Stage.PENDING, progress = 0, notes = "",
                platform = platform, platforms = listOf(platform).filter { it.isNotBlank() },
                externalIds = ids, gameUuid = GameIdentity.canonicalUuid("retro", title, platform, ids), minutesPlayed = 0,
            )
        }
        return mergeGameRows(rows)
    }

    private fun looksLikeRomPath(line: String): Boolean {
        val s = line.trim()
        if ('/' !in s && '\\' !in s) return false
        val base = s.substringAfterLast('/').substringAfterLast('\\')
        return base.contains('.') && s.length <= 1024 && s.none { it.isISOControl() }
    }

    private fun isLegacyLpl(text: String): Boolean {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 6 || lines.size % 6 != 0) return false
        return lines.chunked(6).all { group ->
            looksLikeRomPath(group[0]) &&
                group[1].isNotBlank() && group[1].length <= 300 && group[1].none { it.isISOControl() } &&
                group[5].endsWith(".lpl", ignoreCase = true)
        }
    }

    private fun legacyLpl(text: String): List<HistoryRow> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_ROWS * 4 * 6).toList()
        val rows = lines.chunked(6).mapNotNull { group ->
            if (group.size < 6 || !looksLikeRomPath(group[0]) || !group[5].endsWith(".lpl", ignoreCase = true)) return@mapNotNull null
            val title = cleanGameTitle(group[1])
            if (title.isBlank()) return@mapNotNull null
            val platform = sanitizePlatformLabel(retroDbPlatform(group[5])).orEmpty()
            val ids = emptyMap<String, String>()
            HistoryRow(
                0, Kind.GAME, title,
                stage = Stage.PENDING, progress = 0, notes = "",
                platform = platform, platforms = listOf(platform).filter { it.isNotBlank() },
                externalIds = ids, gameUuid = GameIdentity.canonicalUuid("retro", title, platform, ids), minutesPlayed = 0,
            )
        }
        return mergeGameRows(rows)
    }

    // ---- LaunchBox XML ----

    private fun isLaunchBoxXml(text: String): Boolean {
        if ("<myanimelist>" in text) return false
        if ("<LaunchBox" in text) return true
        val hasGame = text.contains("<Game>") || text.contains("<Game ") || text.contains("<Game\n") || text.contains("<Game\t")
        return hasGame && ("<Title>" in text || "<Title " in text)
    }

    private fun launchBoxRecords(text: String): Sequence<String> = sequence {
        var at = text.indexOf("<Game")
        var count = 0
        while (at >= 0 && count < MAX_ROWS * 4) {
            val after = text.getOrNull(at + 5)
            if (after != null && (after == '>' || after.isWhitespace())) {
                val openEnd = text.indexOf('>', at + 5)
                if (openEnd < 0) break
                val end = text.indexOf("</Game>", openEnd + 1)
                if (end < 0) break
                yield(text.substring(openEnd + 1, end))
                count++
                at = text.indexOf("<Game", end + 7)
            } else {
                at = text.indexOf("<Game", at + 5)
            }
        }
    }

    /** Flat tag/value map read as plain text (CDATA and standard entities only; external DTDs/entities are never resolved). */
    private fun flatFields(record: String): Map<String, String> {
        val fields = LinkedHashMap<String, String>()
        var at = record.indexOf('<')
        while (at >= 0) {
            val close = record.indexOf('>', at)
            if (close < 0) break
            val rawName = record.substring(at + 1, close).trim()
            if (rawName.isEmpty() || rawName[0] in charArrayOf('/', '!', '?') || rawName.length > 40 ||
                !rawName.trimEnd('/').all { it.isLetterOrDigit() || it == '_' }
            ) {
                at = record.indexOf('<', close + 1)
                continue
            }
            if (rawName.endsWith('/')) {
                at = record.indexOf('<', close + 1)
                continue
            }
            val endTag = "</$rawName>"
            val end = record.indexOf(endTag, close + 1, ignoreCase = true)
            if (end < 0) {
                at = record.indexOf('<', close + 1)
                continue
            }
            val value = record.substring(close + 1, end).trim()
            val decoded = if (value.startsWith(CDATA)) value.removePrefix(CDATA).removeSuffix("]]>").trim() else value.unescaped().trim()
            fields.putIfAbsent(rawName.lowercase(Locale.ROOT), decoded)
            at = record.indexOf('<', end + endTag.length)
        }
        return fields
    }

    private val LAUNCHBOX_PLATFORM_NAMES = mapOf(
        "super nintendo entertainment system" to "Super Nintendo", "super nintendo" to "Super Nintendo", "snes" to "Super Nintendo",
        "nintendo entertainment system" to "NES", "nes" to "NES", "famicom" to "NES",
        "sony playstation" to "PlayStation", "playstation" to "PlayStation", "ps1" to "PlayStation", "psx" to "PlayStation",
        "sony playstation 2" to "PlayStation 2", "playstation 2" to "PlayStation 2", "ps2" to "PlayStation 2",
        "sony playstation 3" to "PlayStation 3", "playstation 3" to "PlayStation 3", "ps3" to "PlayStation 3",
        "sony playstation 4" to "PlayStation 4", "playstation 4" to "PlayStation 4", "ps4" to "PlayStation 4",
        "sony playstation 5" to "PlayStation 5", "playstation 5" to "PlayStation 5", "ps5" to "PlayStation 5",
        "sony playstation portable" to "PSP", "sony psp" to "PSP", "psp" to "PSP",
        "sony playstation vita" to "PlayStation Vita", "playstation vita" to "PlayStation Vita",
        "nintendo game boy advance" to "Game Boy Advance", "game boy advance" to "Game Boy Advance", "gba" to "Game Boy Advance",
        "nintendo game boy color" to "Game Boy Color", "game boy color" to "Game Boy Color",
        "nintendo game boy" to "Game Boy", "game boy" to "Game Boy",
        "nintendo gamecube" to "GameCube", "gamecube" to "GameCube",
        "nintendo wii" to "Wii", "wii" to "Wii", "nintendo wii u" to "Wii U", "wii u" to "Wii U",
        "nintendo switch" to "Switch", "nintendo 64" to "Nintendo 64", "nintendo ds" to "Nintendo DS", "nintendo 3ds" to "Nintendo 3DS",
        "microsoft windows" to "Windows", "windows" to "Windows", "pc" to "Windows",
    )

    private fun launchBoxPlatform(raw: String): String {
        val clean = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()
        val mapped = LAUNCHBOX_PLATFORM_NAMES[clean.lowercase(Locale.ROOT)] ?: clean
        return sanitizePlatformLabel(mapped, 80) ?: ""
    }

    private fun launchBoxPlaytimeMinutes(raw: String?): Int? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (':' in s) {
            val dot = s.indexOf('.')
            val days: Long
            val clockPart: String
            if (dot > 0 && s.substring(0, dot).all { it.isDigit() } && ':' in s.substring(dot + 1)) {
                days = s.substring(0, dot).toLongOrNull() ?: 0L
                clockPart = s.substring(dot + 1)
            } else {
                days = 0L
                clockPart = s
            }
            val parts = clockPart.split(':').map { it.trim().toDoubleOrNull() ?: return null }
            val totalMinutes = when (parts.size) {
                3 -> days * 1440.0 + parts[0] * 60.0 + parts[1] + parts[2] / 60.0
                2 -> days * 1440.0 + parts[0] + parts[1] / 60.0
                else -> return null
            }
            return if (totalMinutes.isFinite() && totalMinutes >= 0) totalMinutes.roundToInt() else null
        }
        val seconds = s.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return null
        return (seconds / 60.0).roundToInt()
    }

    private fun launchBox(text: String): List<HistoryRow> {
        require(isLaunchBoxXml(text)) { "That isn't a LaunchBox export." }
        val rows = launchBoxRecords(text).mapNotNull { record -> launchBoxRow(flatFields(record)) }.toList()
        return mergeGameRows(rows).take(MAX_ROWS + 1)
    }

    private fun launchBoxRow(fields: Map<String, String>): HistoryRow? {
        val title = cleanGameTitle(fields["title"].orEmpty())
        if (title.isBlank()) return null
        val platform = launchBoxPlatform(fields["platform"].orEmpty())
        val year = fields["releasedate"]?.let { Regex("\\b(18|19|20)[0-9]{2}\\b").find(it)?.value?.toIntOrNull() }
        val notes = fields["notes"].orEmpty().clean(MAX_NOTES)
        val completed = fields["completed"]?.trim()?.lowercase(Locale.ROOT) in setOf("true", "1")
        val minutes = (fields["playtimeminutes"]?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
            ?: launchBoxPlaytimeMinutes(fields["playtime"]) ?: 0).coerceIn(0, ManualPlaytime.MAX_MINUTES)
        val ids = LinkedHashMap<String, String>()
        fields["steamid"]?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { ids["steam"] = it.toString() }
        (fields["igdbid"] ?: fields["igdb"])?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { ids["igdb"] = it.toString() }
        fields["id"]?.trim()?.takeIf { it.isNotBlank() }?.let { ids["launchbox"] = it }
        val externalIds = sanitizeExternalIds(ids, 16)
        val addedAt = parseGameDateEpoch(fields["dateadded"])
        val author = fields["developer"].orEmpty().clean(200)
        return HistoryRow(
            0, Kind.GAME, title, year = year, author = author,
            stage = if (completed) Stage.DONE else Stage.PENDING,
            progress = minutes, notes = notes,
            platform = platform, platforms = listOf(platform).filter { it.isNotBlank() },
            externalIds = externalIds,
            gameUuid = GameIdentity.canonicalUuid("launchbox", title, platform, externalIds),
            addedAt = addedAt, minutesPlayed = minutes,
        )
    }

    // ---- Playnite JSON ----

    private fun parseJsonHistory(text: String): Pair<HistorySource, List<HistoryRow>> {
        val root = try {
            lenientJson.parseToJsonElement(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("That JSON file can't be read as a RetroArch or Playnite export.", e)
        }
        if (root is JsonObject && looksLikeRetroArchJson(root)) {
            return HistorySource.RETROARCH to retroArchJsonRows(root)
        }
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                val key = root.keys.firstOrNull { it.equals("games", ignoreCase = true) } ?: throw IllegalArgumentException(
                    "That JSON isn't a RetroArch or Playnite export.",
                )
                root[key] as? JsonArray ?: throw IllegalArgumentException("That Playnite JSON has no games array.")
            }
            else -> throw IllegalArgumentException("That JSON isn't a RetroArch or Playnite export.")
        }
        if (array.isEmpty()) throw IllegalArgumentException("That Playnite export has no games.")
        val allGames = array.all { element ->
            val obj = element as? JsonObject ?: return@all false
            obj.keys.any { it.equals("name", true) || it.equals("title", true) }
        }
        require(allGames) { "That JSON isn't a Playnite game export." }
        return HistorySource.PLAYNITE to playniteRows(array)
    }

    private fun playnitePlatformNames(element: JsonElement?): List<String> = when (element) {
        is JsonPrimitive -> element.contentOrNull?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        is JsonObject -> {
            val key = element.keys.firstOrNull { it.equals("name", true) }
            (element[key] as? JsonPrimitive)?.contentOrNull?.let { listOf(it.trim()) }.orEmpty()
        }
        is JsonArray -> element.flatMap { playnitePlatformNames(it) }
        else -> emptyList()
    }

    private fun playniteRows(array: JsonArray): List<HistoryRow> {
        val rows = array.take(MAX_ROWS + 1).mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val lower = obj.entries.associate { it.key.lowercase(Locale.ROOT) to it.value }
            fun str(key: String) = (lower[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val rawName = str("name") ?: str("title") ?: return@mapNotNull null
            val title = cleanGameTitle(rawName)
            if (title.isBlank()) return@mapNotNull null
            val platformList = (playnitePlatformNames(lower["platform"]) + playnitePlatformNames(lower["platforms"]))
                .mapNotNull { sanitizePlatformLabel(it) }.distinct().take(16)
            val platform = platformList.firstOrNull().orEmpty()
            val rawMinutes = when {
                lower.containsKey("minutesplayed") || lower.containsKey("minutes") || lower.containsKey("playtimeminutes") ->
                    str("minutesplayed") ?: str("minutes") ?: str("playtimeminutes")
                else -> null
            }
            val minutes = when {
                rawMinutes != null -> rawMinutes.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
                lower.containsKey("playtimeseconds") -> str("playtimeseconds")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
                    ?.let { (it / 60.0).roundToInt() }
                lower.containsKey("playtime") -> {
                    val rawP = str("playtime")
                    if (rawP != null && ':' in rawP) launchBoxPlaytimeMinutes(rawP)
                    else rawP?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { (it / 60.0).roundToInt() }
                }
                else -> null
            }?.coerceIn(0, ManualPlaytime.MAX_MINUTES) ?: 0
            val statusText = sequenceOf("completionstatus", "status", "state").mapNotNull { key ->
                when (val v = lower[key]) {
                    is JsonPrimitive -> v.contentOrNull
                    is JsonObject -> (v.entries.firstOrNull { it.key.equals("name", true) }?.value as? JsonPrimitive)?.contentOrNull
                    else -> null
                }
            }.firstOrNull().orEmpty().lowercase(Locale.ROOT)
            val stage = when {
                str("completed").equals("true", true) || str("completed") == "1" || "complet" in statusText || "finished" in statusText || "beaten" in statusText -> Stage.DONE
                "playing" in statusText || "progress" in statusText -> Stage.ACTIVE
                "abandon" in statusText || "drop" in statusText || "retired" in statusText -> Stage.DROPPED
                else -> Stage.PENDING
            }
            val year = sequenceOf("year", "releasedate").mapNotNull { key ->
                when (val v = lower[key]) {
                    is JsonPrimitive -> v.contentOrNull
                    is JsonObject -> v.entries.firstOrNull { it.key.equals("year", true) }?.value?.let { (it as? JsonPrimitive)?.contentOrNull }
                    else -> null
                }
            }.mapNotNull { raw -> Regex("\\b(18|19|20)[0-9]{2}\\b").find(raw ?: "")?.value?.toIntOrNull() }.firstOrNull()
            val ids = LinkedHashMap<String, String>()
            (str("playniteid") ?: str("id"))?.let { ids["playnite"] = it }
            (str("steamappid") ?: str("steamid"))?.toIntOrNull()?.takeIf { it > 0 }?.let { ids["steam"] = it.toString() }
            (str("igdbid") ?: str("igdb"))?.toLongOrNull()?.takeIf { it > 0 }?.let { ids["igdb"] = it.toString() }
            val externalIds = sanitizeExternalIds(ids)
            val addedAt = parseGameDateEpoch(str("added") ?: str("dateadded"))
            HistoryRow(
                0, Kind.GAME, title, year = year,
                stage = stage, progress = minutes, minutesPlayed = minutes,
                platform = platform, platforms = platformList, externalIds = externalIds,
                gameUuid = GameIdentity.canonicalUuid("playnite", title, platform, externalIds),
                addedAt = addedAt,
            )
        }
        return mergeGameRows(rows)
    }

    /** One row per (platform, clean game title), merging discs/regions deterministically. */
    private fun mergeGameRows(rows: List<HistoryRow>): List<HistoryRow> {
        class Acc(val first: HistoryRow) {
            var year: Int? = first.year
            var stage: Stage = first.stage
            var minutes: Int = first.minutesPlayed.coerceIn(0, ManualPlaytime.MAX_MINUTES)
            var rating: Double? = first.rating
            var notes: String = first.notes
            var addedAt: Long? = first.addedAt
            val ids = LinkedHashMap<String, String>(first.externalIds)
            val platforms = LinkedHashSet<String>(first.platforms)
            val runs = first.runs.toMutableList()
        }
        val grouped = LinkedHashMap<Pair<String, String>, Acc>()
        for (row in rows) {
            val platform = sanitizePlatformLabel(row.platform) ?: row.platforms.firstOrNull().orEmpty()
            val key = platform.lowercase(Locale.ROOT) to GameIdentity.normalizePart(row.title)
            if (key.second.isBlank()) continue
            val acc = grouped.getOrPut(key) { Acc(row.copy(platform = platform)) }
            if (acc.year == null) acc.year = row.year
            if (acc.rating == null) acc.rating = row.rating
            if (acc.notes.isBlank() && row.notes.isNotBlank()) acc.notes = row.notes
            if (row.stage == Stage.DONE || (row.stage == Stage.ACTIVE && acc.stage == Stage.PENDING)) acc.stage = row.stage
            acc.minutes = maxOf(acc.minutes, row.minutesPlayed.coerceIn(0, ManualPlaytime.MAX_MINUTES))
            acc.addedAt = listOfNotNull(acc.addedAt, row.addedAt).minOrNull()
            for ((k, v) in row.externalIds) acc.ids.putIfAbsent(k, v)
            acc.platforms += row.platforms
            if (platform.isNotBlank()) acc.platforms += platform
            if (acc.runs.isEmpty() && row.runs.isNotEmpty()) acc.runs += row.runs.take(MAX_RUNS)
        }
        return grouped.values.map { acc ->
            val base = acc.first
            val cleanPlatforms = sanitizePlatforms(acc.platforms.toList())
            val cleanIds = sanitizeExternalIds(acc.ids)
            base.copy(
                year = acc.year, stage = acc.stage, progress = acc.minutes, minutesPlayed = acc.minutes,
                rating = acc.rating, notes = acc.notes.take(MAX_NOTES), addedAt = acc.addedAt,
                externalIds = cleanIds, platforms = cleanPlatforms,
                platform = base.platform.ifBlank { cleanPlatforms.firstOrNull().orEmpty() },
                gameUuid = base.gameUuid.ifBlank { GameIdentity.canonicalUuid("game", base.title, base.platform, cleanIds) },
                runs = acc.runs.take(MAX_RUNS),
            )
        }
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
