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

    val headerUrls: List<String> = listOfNotNull(
        store?.headerImage,
        steamAsset("header.jpg"),
        hltbImageUrl,
    ).distinct()

    val capsuleUrls: List<String> = (listOfNotNull(
        store?.capsuleImage,
        steamAsset("library_600x900.jpg"),
    ) + headerUrls).distinct()

    val heroUrls: List<String> = (listOfNotNull(
        store?.heroImage,
        steamAsset("library_hero.jpg"),
    ) + headerUrls).distinct()

    private fun steamAsset(file: String): String? =
        steamAppId?.let { "$STEAM_ASSETS/$it/$file" }
}

object TextNormalizer {
    private val trademarks = Regex("[™®©]")
    private val nonAlphaNum = Regex("[^\\p{L}\\p{N}]+")
    private val spaces = Regex("\\s+")

    /** Lowercase, drop trademark symbols and punctuation, collapse whitespace. */
    fun normalize(text: String): String = text
        .lowercase(Locale.ROOT)
        .replace(trademarks, "")
        .replace("&", " and ")
        .replace(nonAlphaNum, " ")
        .replace(spaces, " ")
        .trim()
}
