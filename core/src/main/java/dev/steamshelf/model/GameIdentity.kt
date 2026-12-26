package dev.steamshelf.model

import java.util.Locale
import java.util.UUID

/**
 * Canonical game identity shared by imported libraries, retro exports and optional catalog overlays.
 * Synthetic negative [OwnedGame.appId] values remain only as migration handles for existing game records.
 */
object GameIdentity {
    private val EXTENSION = Regex("\\.(zip|7z|rar|iso|cue|chd|rvz|gcm|wbfs|nsp|xci|rom)$", RegexOption.IGNORE_CASE)
    private val DISC = Regex("(?i)[\\s._-]*(?:\\(|\\[)?\\bdisc\\s*\\d+\\b(?:\\)|\\])?")
    private val REGION = setOf(
        "usa", "us", "europe", "eu", "japan", "jp", "world", "spain", "españa", "france", "germany",
        "italy", "uk", "united kingdom", "australia", "brazil", "korea", "asia", "scandinavia", "russia",
    )
    private val LANG_CODES = setOf(
        "en", "es", "fr", "de", "it", "pt", "ja", "ko", "zh", "nl", "ru", "pl", "sv", "no", "da", "fi", "cs",
    )
    private val PAREN = Regex("\\(([^()]*)\\)")
    private val SPACES = Regex("\\s+")

    /** Removes file extensions, disc markers and region/language tags without dropping subtitles such as "(Director's Cut)". */
    fun cleanTitle(raw: String): String {
        var value = raw.substringAfterLast('/').substringAfterLast('\\')
        value = EXTENSION.replace(value.trim(), "")
        value = DISC.replace(value, " ").replace(Regex("\\s{2,}"), " ").trim()
        value = PAREN.replace(value) { match ->
            val parts = match.groupValues[1].lowercase(Locale.ROOT).split(',', '/', '+').map { it.trim() }
            val regionOnly = parts.isNotEmpty() && parts.all { it in REGION }
            val langOnly = parts.isNotEmpty() && parts.all { it in LANG_CODES }
            if (regionOnly || langOnly) " " else " ${match.value} "
        }
        return value.replace(Regex("\\s+([,;:])"), "$1").replace(SPACES, " ").trim(' ', '-', '_', '.')
    }

    fun normalizePart(value: String): String = cleanTitle(value).lowercase(Locale.ROOT).trim()

    /**
     * A deterministic UUID for a new game. Strong catalog identifiers win when present at creation; otherwise
     * source, normalized title and platform form the identity and stay fixed across re-imports.
     */
    fun canonicalUuid(
        source: String,
        title: String,
        platform: String = "",
        externalIds: Map<String, String> = emptyMap(),
    ): String {
        val normalizedIds = externalIds.entries
            .filter { (k, v) -> k.matches(Regex("[a-z0-9_]{1,24}")) && v.isNotBlank() }
            .associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }
        val seed = when {
            normalizedIds["igdb"] != null -> "igdb:${normalizedIds["igdb"]}"
            !source.equals("steam", ignoreCase = true) && !source.equals("playnite", ignoreCase = true) &&
                normalizedIds["external"] != null -> "external:${normalizedIds["external"]}"
            else -> "title:${source.lowercase(Locale.ROOT)}:${normalizePart(title)}:${platform.trim().lowercase(Locale.ROOT)}"
        }
        return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
    }

    fun OwnedGame.stableGameUuid(): String = gameUuid.takeIf { it.isNotBlank() } ?: canonicalUuid(
        source.name, name, platforms.firstOrNull().orEmpty(), externalIds,
    )

    fun OwnedGame.withCanonicalIdentity(): OwnedGame {
        val uuid = stableGameUuid()
        val platformsList = platforms.ifEmpty { listOfNotNull(externalIds["platform"]?.takeIf { it.isNotBlank() }) }
        return if (gameUuid == uuid && platforms == platformsList) this else copy(gameUuid = uuid, platforms = platformsList)
    }
}
