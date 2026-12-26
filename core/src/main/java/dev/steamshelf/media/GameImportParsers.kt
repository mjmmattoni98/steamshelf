package dev.steamshelf.media

import dev.steamshelf.model.GameIdentity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Largest epoch millisecond [Work.validate] accepts (start of the year 3000). */
internal const val MAX_GAME_EPOCH_MS = 32_503_680_000_000L

private val ROM_EXTENSION = Regex(
    "\\.(zip|7z|rar|iso|cue|chd|rvz|gcm|wbfs|nsp|xci|rom|nes|fds|sfc|smc|fig|gba|gb|gbc|nds|3ds|n64|z64|v64|bin|img|md|gen|smd|pbp|cso|elf|dol|wad|gcz|ciso|gdi|cdi|nsz|xsz|m3u|wux|wud)$",
    RegexOption.IGNORE_CASE,
)
private val EXTRA_DISC = Regex("(?i)[\\s._-]*(?:\\(|\\[)?\\b(?:disc|disk|cd)\\s*\\d+\\b(?:\\)|\\])?")
private val WHITESPACE = Regex("\\s+")
private val EXTERNAL_KEY = Regex("[a-z0-9_]{1,24}")
private val NETSCAPE_DATE = Regex("^/Date\\((-?\\d+)\\)/?$")

/**
 * A human game title cleaned of ROM file names/extensions, disc numbers and region/language tags.
 * Never returns a file path: any directory prefix is discarded before anything else happens.
 */
internal fun cleanGameTitle(raw: String, maxLength: Int = 300): String {
    var value = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        .substringAfterLast('/').substringAfterLast('\\').trim()
    repeat(2) { value = ROM_EXTENSION.replace(value.trim(), "").trim() }
    value = EXTRA_DISC.replace(value, " ")
    value = GameIdentity.cleanTitle(value)
    return value.replace(WHITESPACE, " ").trim().trimEnd(':', ',', ';').trim().take(maxLength).trim()
}

/** Strict check for a platform string coming from user-edited TSV/CSV text: no paths, formulas or control characters. */
internal fun isValidPlatformInput(raw: String, maxLength: Int = 60): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value.length > maxLength) return false
    if (value.any { it.isISOControl() }) return false
    if (value[0] in charArrayOf('=', '+', '-', '@')) return false
    if ('/' in value || '\\' in value) return false
    return true
}

/** A platform label safe for [Work.platforms] (or empty result dropped). Keeps names like "PC (Windows)". */
internal fun sanitizePlatformLabel(raw: String?, maxLength: Int = 80): String? {
    val value = raw?.map { if (it.isISOControl()) ' ' else it }?.joinToString("")
        ?.replace(WHITESPACE, " ")?.trim()?.take(maxLength)?.trim() ?: return null
    if (value.isEmpty() || value[0] in charArrayOf('=', '+', '@')) return null
    return value
}

internal fun sanitizePlatforms(values: Iterable<String>, maxItems: Int = 16): List<String> =
    values.mapNotNull { sanitizePlatformLabel(it) }.distinct().take(maxItems)

/** Splits a comma-separated platform cell into clean distinct platform names. */
internal fun splitPlatforms(raw: String?, maxItems: Int = 16): List<String> =
    raw?.split(',')?.mapNotNull { sanitizePlatformLabel(it) }?.distinct()?.take(maxItems).orEmpty()

/**
 * Keeps only well-formed external IDs ([Work.validate] shape) and never paths or spreadsheet formulas.
 */
internal fun sanitizeExternalIds(ids: Map<String, String>, maxItems: Int = 16): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for ((rawKey, rawValue) in ids) {
        val key = rawKey.trim().lowercase(Locale.ROOT)
        val value = rawValue.trim()
        if (!key.matches(EXTERNAL_KEY)) continue
        if (value.isEmpty() || value.length > 100 || value.any { it.isISOControl() }) continue
        if ('/' in value || '\\' in value) continue
        if (value[0] == '=' || value[0] == '+') continue
        out.putIfAbsent(key, value)
        if (out.size >= maxItems) break
    }
    return out
}

/**
 * Parses an ISO date (`yyyy-MM-dd`, midday UTC), ISO local date-time (UTC) or ISO offset/instant string, or numeric
 * epoch seconds/milliseconds (and JSON.NET `/Date(ms)/`). Returns null when unparseable or outside valid Work dates.
 */
internal fun parseGameDateEpoch(raw: String?): Long? {
    val s = raw?.trim()?.replace("\\/", "/") ?: return null
    if (s.isEmpty()) return null
    NETSCAPE_DATE.matchEntire(s)?.let { m ->
        return m.groupValues[1].toLongOrNull()?.takeIf { it in 0..MAX_GAME_EPOCH_MS }
    }
    if (s.all { it.isDigit() }) {
        val n = s.toLongOrNull() ?: return null
        val ms = if (n > 100_000_000_000L) n else n * 1000L
        return ms.takeIf { it in 0..MAX_GAME_EPOCH_MS }
    }
    val candidates = listOfNotNull(
        runCatching { Instant.parse(s).toEpochMilli() }.getOrNull(),
        runCatching { java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull(),
        runCatching {
            val local = if ('T' !in s && s.matches(Regex("\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}.*"))) s.replace(' ', 'T') else s
            LocalDateTime.parse(local, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull(),
        runCatching {
            LocalDate.parse(s.take(10), DateTimeFormatter.ISO_LOCAL_DATE).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()?.takeIf { s.length <= 10 || s[10] == 'T' || s[10] == ' ' || s[10] == 'Z' },
    )
    return candidates.firstOrNull { it in 0..MAX_GAME_EPOCH_MS }
}
