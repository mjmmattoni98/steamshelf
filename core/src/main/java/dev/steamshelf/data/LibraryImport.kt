package dev.steamshelf.data

import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.OwnedGame
import kotlinx.serialization.Serializable
import java.util.Locale

data class ImportedTitle(val name: String, val minutesPlayed: Int?)

/** One title per line, optionally followed by a tab and total minutes played. */
object LibraryImport {
    const val MAX_CHARS = 200_000
    private const val MAX_GAMES = 5_000
    private const val MAX_NAME = 300

    fun parse(text: String): List<ImportedTitle> {
        require(text.length <= MAX_CHARS) { "The list is too long. Use up to $MAX_CHARS characters." }
        val titles = linkedMapOf<String, ImportedTitle>()
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            if (raw.isBlank()) return@forEachIndexed
            val name = raw.substringBefore('\t').trim()
            require(name.isNotEmpty() && name.length <= MAX_NAME && name.none { it.isISOControl() }) {
                "Line ${index + 1} must have a title of 1–$MAX_NAME characters."
            }
            val playtime = raw.substringAfter('\t', "").trim()
            val minutes = playtime.toIntOrNull()?.takeIf { it >= 0 }
            require(playtime.isEmpty() || minutes != null) {
                "Line ${index + 1} must have a whole number of minutes after the tab."
            }
            val key = titleKey(name)
            val previous = titles[key]
            if (previous == null || (minutes ?: -1) > (previous.minutesPlayed ?: -1)) {
                titles[key] = ImportedTitle(name, minutes)
            }
            require(titles.size <= MAX_GAMES) { "Use up to $MAX_GAMES games per platform." }
        }
        require(titles.isNotEmpty()) { "Enter at least one game title." }
        return titles.values.toList()
    }

    fun format(games: List<OwnedGame>): String = games.joinToString("\n") {
        if (it.playtimeKnown) "${it.name}\t${it.playtimeForever}" else it.name
    }
}

/** Kept with account settings so replacing a list and allocating its IDs are one transaction. */
@Serializable
internal data class ImportedLibraries(val lastId: Int = 0, val games: List<OwnedGame> = emptyList()) {
    fun replace(source: LibrarySource, titles: List<ImportedTitle>, keepKnownPlaytime: Boolean): ImportedLibraries {
        val existing = games.filter { it.source == source }.associateBy { titleKey(it.name) }
        var nextId = lastId
        val replacement = titles.map { title ->
            val old = existing[titleKey(title.name)]
            val minutes = title.minutesPlayed ?: old?.playtimeForever?.takeIf { keepKnownPlaytime && old.playtimeKnown }
            OwnedGame(
                appId = old?.appId ?: --nextId,
                name = title.name,
                playtimeForever = minutes ?: 0,
                source = source,
                playtimeKnown = minutes != null,
            )
        }
        return ImportedLibraries(nextId, games.filterNot { it.source == source } + replacement)
    }

    /** Adds non-Steam games not already present (preserving existing server entries and IDs). */
    fun merge(incoming: List<OwnedGame>): ImportedLibraries {
        if (incoming.isEmpty()) return this
        val existingKeys = games.mapTo(HashSet()) { it.source to titleKey(it.name) }
        var nextId = lastId
        val added = mutableListOf<OwnedGame>()
        for (game in incoming) {
            if (game.source == LibrarySource.STEAM) continue
            val cleanName = game.name.trim()
            if (cleanName.isEmpty() || cleanName.length > 300 || cleanName.any { it.isISOControl() }) continue
            val key = game.source to titleKey(cleanName)
            if (key in existingKeys) continue
            existingKeys += key
            added += OwnedGame(
                appId = --nextId,
                name = cleanName,
                playtimeForever = if (game.playtimeKnown && game.playtimeForever >= 0) game.playtimeForever else 0,
                source = game.source,
                playtimeKnown = game.playtimeKnown && game.playtimeForever >= 0,
            )
        }
        return if (added.isEmpty()) this else ImportedLibraries(nextId, games + added)
    }
}

private fun titleKey(name: String): String = name.lowercase(Locale.ROOT)
