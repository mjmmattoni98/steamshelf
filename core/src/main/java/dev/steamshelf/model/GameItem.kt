package dev.steamshelf.model

import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.max

private const val STEAM_ASSETS = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps"

/** A library game joined with everything we know about it. Derived values are computed once. */
data class GameItem(
    val game: OwnedGame,
    val store: StoreInfo?,
    val proton: ProtonInfo?,
    val hltb: HltbInfo?,
    /** The user's own status; null means automatic (derived from playtime). */
    val status: PlayStatus? = null,
    /** User-supplied alternative title for an imported game; null uses [OwnedGame.name]. */
    val customTitle: String? = null,
    /** User's personal rating between 1.0 and 10.0 in 0.5 increments; null when unrated. */
    val rating: Double? = null,
    /** User-chosen custom cover/hero/logo override, if any. */
    val artwork: dev.steamshelf.media.ArtworkOverride? = null,
) {
    val appId: Int get() = game.appId
    val originalName: String get() = game.name
    val name: String get() = customTitle?.takeIf { it.isNotBlank() } ?: game.name
    val source: LibrarySource get() = game.source
    val familyShared: Boolean get() = game.familyShared
    val searchKey: String = buildString {
        val primary = TextNormalizer.normalize(name)
        append(primary)
        if (!customTitle.isNullOrBlank()) {
            val orig = TextNormalizer.normalize(game.name)
            if (orig.isNotEmpty() && orig != primary) {
                append(' ')
                append(orig)
            }
        }
    }

    val playtimeHours: Double = game.playtimeForever / 60.0

    /** Hours to beat: HLTB main story, falling back to main+extras or all-styles when main has no data. */
    val beatHours: Double? = hltb?.takeIf { it.found }?.let { h ->
        listOf(h.mainSeconds, h.plusSeconds, h.allStylesSeconds).firstOrNull { it > 0 }?.div(3600.0)
    }

    val hidden: Boolean get() = status == PlayStatus.HIDDEN
    val dropped: Boolean get() = status == PlayStatus.DROPPED
    val finished: Boolean get() = status == PlayStatus.FINISHED
    val playing: Boolean get() = status == PlayStatus.PLAYING

    /** Marked finished by the user, or (with no verdict of theirs) played at least a typical main-story run. */
    val beaten: Boolean = when (status) {
        PlayStatus.FINISHED -> true
        PlayStatus.DROPPED, PlayStatus.PLAYING -> false
        else -> game.playtimeKnown && beatHours != null && playtimeHours >= beatHours
    }

    /** Hours left on the backlog: none once finished, and not counted at all for dropped games. */
    val remainingHours: Double? = when (status) {
        PlayStatus.FINISHED -> 0.0
        PlayStatus.DROPPED -> null
        else -> beatHours?.takeIf { game.playtimeKnown }?.let { max(0.0, it - playtimeHours) }
    }

    /** Share of a typical main-story run already played, capped at 1; full once marked finished. */
    val progress: Float? = if (status == PlayStatus.FINISHED) 1f
    else beatHours?.takeIf { game.playtimeKnown && it > 0 }?.let { (playtimeHours / it).coerceIn(0.0, 1.0).toFloat() }

    /** The HLTB match is automatic and only a fuzzy fit. */
    val hltbNeedsReview: Boolean get() = hltb?.needsReview == true

    val deck: DeckCompat = DeckCompat.of(store?.deckCompat)
    val linuxNative: Boolean = store?.linux == true
    val protonTier: ProtonTier? = proton?.tier
    val tagIdSet: Set<Int> = store?.tagIds?.takeIf { it.isNotEmpty() }?.toHashSet() ?: emptySet()

    /** Steam AppID for store/ProtonDB/SteamDB links and Steam artwork, or null for unmatched imported games. */
    val steamAppId: Int? = when {
        source.isSteam -> game.appId
        store?.found == true -> store.steamAppId?.takeIf { it > 0 }
        else -> null
    }

    val releaseYear: Int? = store?.releaseDate?.takeIf { it > 0 }?.let {
        Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year
    }

    private val hltbImageUrl: String? = hltb?.takeIf { it.found }?.resolvedImageUrl

    val logoUrl: String? get() = artwork?.logoUrl?.takeIf { it.startsWith("https://") }

    val headerUrls: List<String> = listOfNotNull(
        artwork?.heroUrl ?: artwork?.coverUrl,
        store?.headerImage,
        steamAsset("header.jpg"),
        hltbImageUrl,
    ).filter { it.isNotBlank() }.distinct()

    val capsuleUrls: List<String> = (listOfNotNull(
        artwork?.coverUrl,
        store?.capsuleImage,
        steamAsset("library_600x900.jpg"),
    ) + headerUrls).filter { it.isNotBlank() }.distinct()

    val heroUrls: List<String> = (listOfNotNull(
        artwork?.heroUrl,
        artwork?.coverUrl,
        store?.heroImage,
        steamAsset("library_hero.jpg"),
    ) + headerUrls).filter { it.isNotBlank() }.distinct()

    private fun steamAsset(file: String): String? =
        steamAppId?.let { "$STEAM_ASSETS/$it/$file" }
}

object TextNormalizer {
    /** Lowercase, drop trademark symbols and punctuation, collapse whitespace. */
    fun normalize(text: String): String {
        val len = text.length
        if (len == 0) return ""
        val out = StringBuilder(len)
        var needSpace = false
        for (i in 0 until len) {
            val c = text[i]
            val code = c.code
            if (code >= 128) return normalizeUnicode(text)
            when {
                code in 'a'.code..'z'.code || code in '0'.code..'9'.code -> {
                    if (needSpace && out.isNotEmpty()) out.append(' ')
                    needSpace = false
                    out.append(c)
                }
                code in 'A'.code..'Z'.code -> {
                    if (needSpace && out.isNotEmpty()) out.append(' ')
                    needSpace = false
                    out.append((code + 32).toChar())
                }
                c == '&' -> {
                    if (out.isNotEmpty()) out.append(' ')
                    out.append("and")
                    needSpace = true
                }
                else -> {
                    if (out.isNotEmpty()) needSpace = true
                }
            }
        }
        return out.toString()
    }

    private fun normalizeUnicode(text: String): String {
        val lowered = text.lowercase(Locale.ROOT)
        val len = lowered.length
        val out = StringBuilder(len)
        var needSpace = false
        var i = 0
        while (i < len) {
            val cp = lowered.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == 0x2122 || cp == 0x00AE || cp == 0x00A9 -> {
                    // Drop ™ ® © without inserting a space or breaking adjacent alphanumerics.
                }
                cp == '&'.code -> {
                    if (out.isNotEmpty()) out.append(' ')
                    out.append("and")
                    needSpace = true
                }
                isUnicodeAlphaNum(cp) -> {
                    if (needSpace && out.isNotEmpty()) out.append(' ')
                    needSpace = false
                    if (charCount == 1) out.append(cp.toChar()) else out.appendCodePoint(cp)
                }
                else -> {
                    if (out.isNotEmpty()) needSpace = true
                }
            }
            i += charCount
        }
        return out.toString()
    }

    private fun isUnicodeAlphaNum(cp: Int): Boolean {
        if (cp < 128) {
            return (cp in 'a'.code..'z'.code) || (cp in '0'.code..'9'.code) || (cp in 'A'.code..'Z'.code)
        }
        val type = Character.getType(cp)
        return type == Character.UPPERCASE_LETTER.toInt() ||
            type == Character.LOWERCASE_LETTER.toInt() ||
            type == Character.TITLECASE_LETTER.toInt() ||
            type == Character.MODIFIER_LETTER.toInt() ||
            type == Character.OTHER_LETTER.toInt() ||
            type == Character.DECIMAL_DIGIT_NUMBER.toInt() ||
            type == Character.LETTER_NUMBER.toInt() ||
            type == Character.OTHER_NUMBER.toInt()
    }
}
