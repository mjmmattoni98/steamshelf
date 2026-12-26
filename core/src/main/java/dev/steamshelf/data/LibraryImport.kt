package dev.steamshelf.data

import dev.steamshelf.media.MAX_GAME_EPOCH_MS
import dev.steamshelf.media.isValidPlatformInput
import dev.steamshelf.media.parseGameDateEpoch
import dev.steamshelf.media.sanitizeExternalIds
import dev.steamshelf.media.sanitizePlatforms
import dev.steamshelf.media.splitPlatforms
import dev.steamshelf.model.GameIdentity
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.OwnedGame
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale
import kotlin.math.roundToInt

data class ImportedTitle(
    val name: String,
    val minutesPlayed: Int?,
    val platform: String = "",
    val externalIds: Map<String, String> = emptyMap(),
    val addedAt: Long? = null,
)

/**
 * Reads non-Steam libraries pasted or uploaded by the owner.
 *
 * Accepted formats:
 * - Legacy TSV/plain list: one title per line, optionally `title<TAB>minutes`. Exact legacy error messages apply.
 * - Extended TSV: `title<TAB>minutes<TAB>platform` (platform up to 60 characters, not a minute count) and/or extra
 *   `key=value` columns (`platform`, `platforms`, `igdb`, `gog`, `steam`, `playnite`, `added`). Optional header row.
 * - CSV (RFC 4180) with a header containing `name` or `title`. Optional `platform`/`platforms`, `minutes`/
 *   `playtimeMinutes` (minutes) and `added`/`dateAdded` (ISO date/datetime or epoch). Unit rule: bare `playtime`
 *   in CSV is treated as MINUTES; seconds are only read from headers explicitly saying `playtimeSeconds`/`seconds`
 *   so units are never guessed from magnitudes.
 * - JSON array, or object with a `games`/`items` array, of game export objects (`name`/`title` keys, case-insensitive).
 *   Playnite JSON heuristic: `playtime` is SECONDS only when the object has Playnite-like company keys (`platforms`,
 *   `id`/`playniteId`, `added`/`dateAdded` or `completionStatus`); otherwise bare `playtime` is minutes. `minutesPlayed`
 *   and `playtimeSeconds` are always unambiguous. `added` accepts ISO strings or epoch seconds/milliseconds.
 *   `id`/`playniteId` -> `externalIds["playnite"]`, positive `steamAppId`/`steamId` -> `externalIds["steam"]`,
 *   positive `igdbId`/`igdb` -> `externalIds["igdb"]`. Paths and formula-like values are never stored in externalIds.
 */
object LibraryImport {
    const val MAX_CHARS = 200_000
    private const val MAX_GAMES = 5_000
    private const val MAX_NAME = 300
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<ImportedTitle> {
        require(text.length <= MAX_CHARS) { "The list is too long. Use up to $MAX_CHARS characters." }
        val clean = text.removePrefix("\uFEFF")
        val firstLine = clean.lineSequence().firstOrNull { it.isNotBlank() }?.trimStart().orEmpty()
        return when {
            firstLine.startsWith("[") || firstLine.startsWith("{") -> parseJson(clean)
            firstLine.contains('\t') -> parseTsv(clean)
            isCsvHeader(clean) -> parseCsv(clean)
            else -> parseTsv(clean)
        }
    }

    fun format(games: List<OwnedGame>): String = games.joinToString("\n") {
        if (it.playtimeKnown) "${it.name}\t${it.playtimeForever}" else it.name
    }

    private fun titleKey(name: String): String = name.lowercase(Locale.ROOT)

    private fun normHeader(value: String): String = value.trim().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun isCsvHeader(text: String): Boolean {
        val first = csvRecords(text).firstOrNull { row -> row.any { it.isNotBlank() } } ?: return false
        val headers = first.map { normHeader(it) }
        return "name" in headers || "title" in headers
    }

    private fun validName(raw: String?): String? {
        val name = raw?.trim() ?: return null
        return name.takeIf { it.isNotEmpty() && it.length <= MAX_NAME && it.none { c -> c.isISOControl() } }
    }

    private fun mergeInto(titles: LinkedHashMap<String, ImportedTitle>, item: ImportedTitle) {
        val key = titleKey(item.name)
        val prev = titles[key]
        titles[key] = if (prev == null) item else {
            val prevMinutes = prev.minutesPlayed
            val itemMinutes = item.minutesPlayed
            val bestMinutes = maxOf(prevMinutes ?: -1, itemMinutes ?: -1).takeIf { it >= 0 }
            val bestName = if ((itemMinutes ?: -1) > (prevMinutes ?: -1)) item.name else prev.name
            val platforms = (splitPlatforms(prev.platform) + splitPlatforms(item.platform)).distinct().take(16)
            ImportedTitle(
                name = bestName,
                minutesPlayed = bestMinutes,
                platform = platforms.joinToString(", "),
                externalIds = sanitizeExternalIds(prev.externalIds + item.externalIds),
                addedAt = prev.addedAt ?: item.addedAt,
            )
        }
        require(titles.size <= MAX_GAMES) { "Use up to $MAX_GAMES games per platform." }
    }

    private fun checkedPlatforms(raw: String, maxPieceLength: Int = 60): List<String> {
        val pieces = raw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        require(pieces.isNotEmpty() && pieces.all { isValidPlatformInput(it, maxPieceLength) }) {
            "Platform values must be up to $maxPieceLength characters without paths, control characters or formulas."
        }
        return pieces.distinct().take(16)
    }

    private fun parseTsv(text: String): List<ImportedTitle> {
        val titles = linkedMapOf<String, ImportedTitle>()
        var firstContentSeen = false
        text.lineSequence().forEachIndexed { index, raw ->
            if (raw.isBlank()) return@forEachIndexed
            val cells = raw.split('\t')
            if (!firstContentSeen) {
                firstContentSeen = true
                val c0 = cells[0].trim().lowercase(Locale.ROOT)
                val c1 = cells.getOrElse(1) { "" }.trim().lowercase(Locale.ROOT)
                if (cells.size >= 2 && c0 in setOf("title", "name") && c1 in setOf("minutes", "playtime", "minutesplayed", "platform", "minutos")) {
                    return@forEachIndexed
                }
            }
            val name = validName(cells[0])
            require(name != null) { "Line ${index + 1} must have a title of 1–$MAX_NAME characters." }
            val playtime = cells.getOrElse(1) { "" }.trim()
            val minutes = playtime.toIntOrNull()?.takeIf { it >= 0 }
            require(playtime.isEmpty() || minutes != null) {
                "Line ${index + 1} must have a whole number of minutes after the tab."
            }
            val platforms = LinkedHashSet<String>()
            val ids = LinkedHashMap<String, String>()
            var addedAt: Long? = null
            for (rawExtra in cells.drop(2)) {
                if (rawExtra.isBlank()) continue
                val extra = rawExtra.trim()
                if ('=' in extra) {
                    val key = extra.substringBefore('=').trim().lowercase(Locale.ROOT)
                    val value = extra.substringAfter('=').trim()
                    when (key) {
                        "platform", "platforms" -> platforms += checkedPlatforms(value)
                        "igdb" -> value.toLongOrNull()?.takeIf { it > 0 }?.let { ids["igdb"] = it.toString() }
                        "gog" -> value.toLongOrNull()?.takeIf { it > 0 }?.let { ids["gog"] = it.toString() }
                        "steam", "steamid" -> value.toIntOrNull()?.takeIf { it > 0 }?.let { ids["steam"] = it.toString() }
                        "playnite" -> if (value.isNotBlank()) ids["playnite"] = value
                        "added", "dateadded" -> parseGameDateEpoch(value)?.let { addedAt = it }
                        else -> Unit
                    }
                } else {
                    platforms += checkedPlatforms(extra)
                }
            }
            val cleanIds = sanitizeExternalIds(ids)
            mergeInto(titles, ImportedTitle(name, minutes, platforms.joinToString(", "), cleanIds, addedAt))
        }
        require(titles.isNotEmpty()) { "Enter at least one game title." }
        return titles.values.toList()
    }

    private fun parseCsv(text: String): List<ImportedTitle> {
        val records = csvRecords(text)
        val headerIdx = records.indexOfFirst { row -> row.any { it.isNotBlank() } }
        require(headerIdx >= 0) { "Enter at least one game title." }
        val headers = records[headerIdx].map { normHeader(it) }
        fun col(vararg names: String): Int? = names.firstNotNullOfOrNull { n -> headers.indexOf(n).takeIf { it >= 0 } }
        val nameCol = col("name", "title")
        require(nameCol != null) { "The CSV needs a name or title column." }
        val platformCol = col("platform", "platforms")
        val minutesCol = col("minutes", "playtimeminutes")
        val playtimeCol = col("playtime")
        val secondsCol = col("playtimeseconds", "seconds")
        val addedCol = col("added", "dateadded")
        val igdbCol = col("igdb", "igdbid")
        val gogCol = col("gog", "gogid")
        val steamCol = col("steam", "steamid", "steamappid")

        fun cell(row: List<String>, index: Int?): String = index?.let { row.getOrNull(it) }?.trim().orEmpty()
        fun minutesOf(raw: String, rowLabel: String): Int? {
            if (raw.isEmpty()) return null
            val n = raw.toIntOrNull()?.takeIf { it >= 0 }
            require(n != null) { "$rowLabel must have a whole number of minutes." }
            return n.coerceAtMost(ManualPlaytime.MAX_MINUTES)
        }

        val titles = linkedMapOf<String, ImportedTitle>()
        records.drop(headerIdx + 1).forEachIndexed { offset, row ->
            if (row.all { it.isBlank() }) return@forEachIndexed
            val rowNumber = headerIdx + offset + 2
            val name = validName(row.getOrNull(nameCol))
            require(name != null) { "Row $rowNumber must have a title of 1–$MAX_NAME characters." }
            val platforms = platformCol?.let { pc ->
                val rawP = row.getOrNull(pc)?.trim().orEmpty()
                if (rawP.isEmpty()) emptyList() else checkedPlatforms(rawP)
            }.orEmpty()
            val minutes = when {
                minutesCol != null -> minutesOf(cell(row, minutesCol), "Row $rowNumber")
                secondsCol != null -> {
                    val rawS = cell(row, secondsCol)
                    if (rawS.isEmpty()) null else {
                        val sec = rawS.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
                        require(sec != null) { "Row $rowNumber must have non-negative seconds." }
                        (sec / 60.0).roundToInt().coerceIn(0, ManualPlaytime.MAX_MINUTES)
                    }
                }
                playtimeCol != null -> minutesOf(cell(row, playtimeCol), "Row $rowNumber")
                else -> null
            }
            val ids = LinkedHashMap<String, String>()
            cell(row, igdbCol).toLongOrNull()?.takeIf { it > 0 }?.let { ids["igdb"] = it.toString() }
            cell(row, gogCol).toLongOrNull()?.takeIf { it > 0 }?.let { ids["gog"] = it.toString() }
            cell(row, steamCol).toIntOrNull()?.takeIf { it > 0 }?.let { ids["steam"] = it.toString() }
            val addedAt = parseGameDateEpoch(cell(row, addedCol))
            mergeInto(titles, ImportedTitle(name, minutes, platforms.joinToString(", "), sanitizeExternalIds(ids), addedAt))
        }
        require(titles.isNotEmpty()) { "Enter at least one game title." }
        return titles.values.toList()
    }

    private fun JsonObject.lowerMap(): Map<String, JsonElement> = entries.associate { it.key.lowercase(Locale.ROOT) to it.value }

    private fun platformNamesFrom(element: JsonElement?): List<String> = when (element) {
        is JsonPrimitive -> element.contentOrNull?.let { p -> p.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() } }.orEmpty()
        is JsonObject -> {
            val lower = element.lowerMap()
            (lowerStrOr(lower, "name"))?.let { listOf(it.trim()) }.orEmpty()
        }
        is JsonArray -> element.flatMap { platformNamesFrom(it) }
        else -> emptyList()
    }

    private fun lowerStrOr(map: Map<String, JsonElement>, key: String): String? = (map[key] as? JsonPrimitive)?.contentOrNull

    private fun scalarString(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun scalarDouble(element: JsonElement?): Double? = scalarString(element)?.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun spanishOrEnglishPlaytimeMinutes(raw: String): Int? {
        if (':' in raw) {
            val parts = raw.split(':').map { it.trim().toDoubleOrNull() ?: return null }
            val minutes = when (parts.size) {
                3 -> parts[0] * 60 + parts[1] + parts[2] / 60.0
                2 -> parts[0] + parts[1] / 60.0
                else -> return null
            }
            return minutes.takeIf { it >= 0 && it.isFinite() }?.roundToInt()
        }
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
    }

    private fun parseJson(text: String): List<ImportedTitle> {
        val root = try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("The JSON list can't be read.", e)
        }
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                val lower = root.lowerMap()
                (lower["games"] ?: lower["items"]) as? JsonArray
                    ?: throw IllegalArgumentException("The JSON object needs a games or items array.")
            }
            else -> throw IllegalArgumentException("The JSON must be an array of games.")
        }
        val titles = linkedMapOf<String, ImportedTitle>()
        array.forEachIndexed { index, element ->
            if (element is JsonPrimitive) {
                val name = validName(element.contentOrNull)
                require(name != null) { "Item ${index + 1} must have a title of 1–$MAX_NAME characters." }
                mergeInto(titles, ImportedTitle(name, null))
                return@forEachIndexed
            }
            require(element is JsonObject) { "Item ${index + 1} must be a game object." }
            val lower = element.lowerMap()
            val name = validName(scalarString(lower["name"]) ?: scalarString(lower["title"]))
            require(name != null) { "Item ${index + 1} must have a title of 1–$MAX_NAME characters." }
            val platformPieces = (platformNamesFrom(lower["platform"]) + platformNamesFrom(lower["platforms"])).distinct()
            for (piece in platformPieces) {
                require(isValidPlatformInput(piece, 60)) {
                    "Item ${index + 1} has an invalid platform (up to 60 characters, no paths or formulas)."
                }
            }
            val minutes: Int? = when {
                lower.containsKey("minutesplayed") || lower.containsKey("playtimeminutes") || lower.containsKey("minutes") -> {
                    val rawM = scalarDouble(lower["minutesplayed"] ?: lower["playtimeminutes"] ?: lower["minutes"])
                    rawM?.takeIf { it >= 0 }?.roundToInt()?.coerceIn(0, ManualPlaytime.MAX_MINUTES)
                }
                lower.containsKey("playtimeseconds") -> {
                    scalarDouble(lower["playtimeseconds"])?.takeIf { it >= 0 }?.let { (it / 60.0).roundToInt() }
                        ?.coerceIn(0, ManualPlaytime.MAX_MINUTES)
                }
                lower.containsKey("playtime") -> {
                    val rawP = scalarString(lower["playtime"])
                    val playniteShape = lower.keys.any { it in setOf("platforms", "id", "playniteid", "added", "dateadded", "completionstatus") }
                    if (rawP != null && ':' in rawP) spanishOrEnglishPlaytimeMinutes(rawP)
                    else scalarDouble(lower["playtime"])?.takeIf { it >= 0 }?.let { value ->
                        if (playniteShape) (value / 60.0).roundToInt() else value.roundToInt()
                    }?.coerceIn(0, ManualPlaytime.MAX_MINUTES)
                }
                else -> null
            }
            val ids = LinkedHashMap<String, String>()
            scalarString(lower["playniteid"] ?: lower["id"])?.let { ids["playnite"] = it }
            scalarString(lower["steamappid"] ?: lower["steamid"])?.toIntOrNull()?.takeIf { it > 0 }?.let { ids["steam"] = it.toString() }
            scalarString(lower["igdbid"] ?: lower["igdb"])?.toLongOrNull()?.takeIf { it > 0 }?.let { ids["igdb"] = it.toString() }
            scalarString(lower["gogid"] ?: lower["gog"])?.toLongOrNull()?.takeIf { it > 0 }?.let { ids["gog"] = it.toString() }
            val externalObj = lower["externalids"] as? JsonObject
            if (externalObj != null) for ((k, v) in externalObj) scalarString(v)?.let { ids[k.lowercase(Locale.ROOT)] = it }
            val addedAt = parseGameDateEpoch(scalarString(lower["added"] ?: lower["dateadded"]))
            mergeInto(titles, ImportedTitle(name, minutes, platformPieces.joinToString(", "), sanitizeExternalIds(ids), addedAt))
        }
        require(titles.isNotEmpty()) { "Enter at least one game title." }
        return titles.values.toList()
    }

    /** RFC 4180 CSV records: quoted cells may hold commas, quotes (`""`) and line breaks. */
    private fun csvRecords(text: String): List<List<String>> {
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

/** Kept with account settings so replacing a list and allocating its IDs are one transaction. */
@Serializable
internal data class ImportedLibraries(val lastId: Int = 0, val games: List<OwnedGame> = emptyList()) {
    fun replace(source: LibrarySource, titles: List<ImportedTitle>, keepKnownPlaytime: Boolean): ImportedLibraries {
        val existing = games.filter { it.source == source }
        val byUuid = LinkedHashMap<String, OwnedGame>()
        val byName = LinkedHashMap<String, OwnedGame>()
        for (game in existing) {
            if (game.gameUuid.isNotBlank()) byUuid.putIfAbsent(game.gameUuid, game)
            byName.putIfAbsent(GameIdentity.normalizePart(game.name), game)
            byName.putIfAbsent(game.name.trim().lowercase(Locale.ROOT), game)
        }
        val usedOldAppIds = HashSet<Int>()
        var nextId = lastId
        val replacement = titles.map { title ->
            val candidateUuid = GameIdentity.canonicalUuid(source.name, title.name, title.platform, title.externalIds)
            val old = sequenceOf(byUuid[candidateUuid], byName[GameIdentity.normalizePart(title.name)], byName[title.name.trim().lowercase(Locale.ROOT)])
                .filterNotNull().firstOrNull { it.appId !in usedOldAppIds }
            if (old != null) usedOldAppIds += old.appId
            val minutes = title.minutesPlayed?.takeIf { it >= 0 }
                ?: old?.playtimeForever?.takeIf { keepKnownPlaytime && old.playtimeKnown }
            val platforms = (splitPlatforms(title.platform) + sanitizePlatforms(old?.platforms.orEmpty())).distinct().take(16)
            val externalIds = sanitizeExternalIds(old?.externalIds.orEmpty() + title.externalIds)
            val gameUuid = old?.gameUuid?.takeIf { it.isNotBlank() }
                ?: GameIdentity.canonicalUuid(source.name, title.name, title.platform, externalIds)
            OwnedGame(
                appId = old?.appId ?: --nextId,
                name = title.name,
                playtimeForever = minutes ?: 0,
                source = source,
                playtimeKnown = minutes != null,
                gameUuid = gameUuid,
                externalIds = externalIds,
                platforms = platforms,
                addedAt = title.addedAt?.takeIf { it in 0..MAX_GAME_EPOCH_MS } ?: old?.addedAt,
            )
        }
        return ImportedLibraries(nextId, games.filterNot { it.source == source } + replacement)
    }

    /** Adds non-Steam games not already present (preserving existing server entries and IDs). */
    fun merge(incoming: List<OwnedGame>): ImportedLibraries {
        if (incoming.isEmpty()) return this
        val existingUuids = games.mapNotNullTo(HashSet()) { it.gameUuid.takeIf(String::isNotBlank) }
        val existingTitleKeys = games.mapTo(HashSet()) { it.source to it.name.trim().lowercase(Locale.ROOT) }
        val existingNormKeys = games.mapTo(HashSet()) { it.source to GameIdentity.normalizePart(it.name) }
        var nextId = lastId
        val added = mutableListOf<OwnedGame>()
        for (game in incoming) {
            if (game.source == LibrarySource.STEAM) continue
            val cleanName = game.name.trim()
            if (cleanName.isEmpty() || cleanName.length > 300 || cleanName.any { it.isISOControl() }) continue
            val uuid = game.gameUuid.trim()
            val titleKey = game.source to cleanName.lowercase(Locale.ROOT)
            val normKey = game.source to GameIdentity.normalizePart(cleanName)
            if ((uuid.isNotEmpty() && uuid in existingUuids) || titleKey in existingTitleKeys || normKey in existingNormKeys) continue
            if (uuid.isNotEmpty()) existingUuids += uuid
            existingTitleKeys += titleKey
            existingNormKeys += normKey
            val platforms = sanitizePlatforms(game.platforms)
            val externalIds = sanitizeExternalIds(game.externalIds)
            val outUuid = uuid.takeIf { it.length <= 64 && it.none(Char::isISOControl) }
                ?: GameIdentity.canonicalUuid(game.source.name, cleanName, platforms.firstOrNull().orEmpty(), externalIds)
            added += OwnedGame(
                appId = --nextId,
                name = cleanName,
                playtimeForever = if (game.playtimeKnown && game.playtimeForever >= 0) game.playtimeForever else 0,
                source = game.source,
                playtimeKnown = game.playtimeKnown && game.playtimeForever >= 0,
                gameUuid = outUuid,
                externalIds = externalIds,
                platforms = platforms,
                addedAt = game.addedAt?.takeIf { it in 0..MAX_GAME_EPOCH_MS },
            )
        }
        return if (added.isEmpty()) this else ImportedLibraries(nextId, games + added)
    }
}
