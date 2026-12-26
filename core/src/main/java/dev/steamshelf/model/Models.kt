package dev.steamshelf.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.round

/** A library entry. Steam uses its AppID, and imported libraries use negative local IDs. Times are minutes. */
@Serializable
data class OwnedGame(
    val appId: Int,
    val name: String,
    val playtimeForever: Int = 0,
    val playtime2Weeks: Int = 0,
    /** Epoch seconds, 0 when never played. */
    val lastPlayed: Long = 0,
    val playtimeLinux: Int = 0,
    val playtimeDeck: Int = 0,
    val source: LibrarySource = LibrarySource.STEAM,
    val playtimeKnown: Boolean = true,
    /** A Steam game lent by another member of the user's Steam Family rather than owned. */
    val familyShared: Boolean = false,
    /** Offline minutes Steam hasn't synced yet, in minutes; already included in [playtimeForever] when returned together. */
    val playtimeDisconnected: Int = 0,
    /** Stable canonical identity independent of Steam or a legacy synthetic negative appId. */
    val gameUuid: String = "",
    /** Provider IDs other than the local migration handle, for example `igdb` or `gog`. */
    val externalIds: Map<String, String> = emptyMap(),
    val platforms: List<String> = emptyList(),
    val addedAt: Long? = null,
)

/** Hours and minutes the user can enter for an imported (non-Steam) game. */
object ManualPlaytime {
    const val MAX_HOURS = 100_000
    const val MAX_MINUTES = MAX_HOURS * 60

    fun hoursPart(totalMinutes: Int): Int = totalMinutes.coerceAtLeast(0) / 60

    fun minutesPart(totalMinutes: Int): Int = totalMinutes.coerceAtLeast(0) % 60

    /**
     * Parses hours and minutes from the game page. Empty fields count as zero when the other is filled.
     * Minutes must be 0–59; hours must be a whole number.
     */
    fun parse(hoursText: String?, minutesText: String?): Int {
        val hoursRaw = hoursText?.trim().orEmpty()
        val minutesRaw = minutesText?.trim().orEmpty()
        require(hoursRaw.isNotEmpty() || minutesRaw.isNotEmpty()) { "Enter hours or minutes." }
        val hours = if (hoursRaw.isEmpty()) 0 else hoursRaw.toIntOrNull()
            ?: throw IllegalArgumentException("Hours must be a whole number.")
        val minutes = if (minutesRaw.isEmpty()) 0 else minutesRaw.toIntOrNull()
            ?: throw IllegalArgumentException("Minutes must be a whole number.")
        require(hours >= 0) { "Hours can't be negative." }
        require(minutes in 0..59) { "Minutes must be between 0 and 59." }
        require(hours <= MAX_HOURS) { "Playtime is too large." }
        val total = hours.toLong() * 60L + minutes
        require(total <= MAX_MINUTES) { "Playtime is too large." }
        return total.toInt()
    }

    fun validateMinutes(minutes: Int?): Int? {
        if (minutes == null) return null
        require(minutes in 0..MAX_MINUTES) { "Playtime must be between 0 and $MAX_MINUTES minutes." }
        return minutes
    }
}

/** Store metadata from IStoreBrowseService/GetItems. */
@Serializable
data class StoreInfo(
    val appId: Int,
    val fetchedAt: Long,
    val found: Boolean = true,
    val shortDescription: String? = null,
    val developers: List<String> = emptyList(),
    val publishers: List<String> = emptyList(),
    /** Epoch seconds. */
    val releaseDate: Long? = null,
    val windows: Boolean = false,
    val mac: Boolean = false,
    val linux: Boolean = false,
    /** 0 unknown, 1 unsupported, 2 playable, 3 verified. */
    val deckCompat: Int = 0,
    val tagIds: List<Int> = emptyList(),
    val playerCategoryIds: List<Int> = emptyList(),
    val controllerCategoryIds: List<Int> = emptyList(),
    val reviewPercent: Int? = null,
    val reviewCount: Int? = null,
    val reviewLabel: String? = null,
    val headerImage: String? = null,
    val capsuleImage: String? = null,
    val heroImage: String? = null,
    /** Steam language code the text fields were fetched in; null for caches written before this field existed (English). */
    val language: String? = null,
    /** Matched Steam AppID when [appId] is a negative local ID for an imported game; null for Steam games or misses. */
    val steamAppId: Int? = null,
    /** True when the user picked or rejected this Steam match by hand; never overwritten automatically. */
    val manual: Boolean = false,
    /** True when metadata came from IGDB/Wikidata for a non-Steam title rather than the Steam store. */
    val fromNonSteamCatalog: Boolean = false,
    /** Catalog identifiers such as IGDB or Wikidata QID for non-Steam metadata. */
    val externalIds: Map<String, String> = emptyMap(),
)

enum class DeckCompat(val code: Int) {
    UNKNOWN(0),
    UNSUPPORTED(1),
    PLAYABLE(2),
    VERIFIED(3);

    companion object {
        fun of(code: Int?): DeckCompat = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

@Serializable
enum class ProtonTier(val score: Int) {
    PLATINUM(5),
    GOLD(4),
    SILVER(3),
    BRONZE(2),
    BORKED(1),
    PENDING(0);

    companion object {
        fun parse(raw: String?): ProtonTier? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

/** ProtonDB summary. [tier] is null when ProtonDB has no reports for the game. */
@Serializable
data class ProtonInfo(
    val appId: Int,
    val fetchedAt: Long,
    val tier: ProtonTier? = null,
    val trendingTier: ProtonTier? = null,
    val bestReportedTier: ProtonTier? = null,
    val confidence: String? = null,
    val score: Double? = null,
    val total: Int = 0,
)

/** HowLongToBeat match for a Steam game. [hltbId] is null when no match was found. Times are seconds. */
@Serializable
data class HltbInfo(
    val appId: Int,
    val fetchedAt: Long,
    val hltbId: Int? = null,
    val name: String? = null,
    val mainSeconds: Long = 0,
    val plusSeconds: Long = 0,
    val completionistSeconds: Long = 0,
    val allStylesSeconds: Long = 0,
    val mainCount: Int = 0,
    val plusCount: Int = 0,
    val completionistCount: Int = 0,
    val reviewScore: Int = 0,
    val releaseYear: Int = 0,
    /** 0..1 name similarity of the automatic match; 1 for picks from the search dialog. */
    val similarity: Double = 0.0,
    /** True when the user picked, confirmed or rejected the match by hand; never overwritten automatically. */
    val manual: Boolean = false,
    /** Cover artwork URL from HowLongToBeat; empty when checked with no image, null for pre-upgrade caches. */
    val imageUrl: String? = null,
) {
    val found: Boolean get() = hltbId != null

    val resolvedImageUrl: String? get() = imageUrl?.takeIf { it.isNotBlank() }

    /** An automatic match whose name is only a fuzzy fit, so the user should check it. */
    val needsReview: Boolean get() = found && !manual && similarity < CONFIDENT_SIMILARITY

    companion object {
        /** Automatic matches below this similarity are shown as "possible match". */
        const val CONFIDENT_SIMILARITY = 0.85
    }
}

/**
 * The user's own verdict on a game, overriding the status derived from playtime. No entry means automatic.
 * Kept through "Clear cache" and "Refresh everything", like hand-picked HLTB matches.
 */
@Serializable
enum class PlayStatus {
    /** Currently playing: stays on the backlog and is not counted as beaten. */
    PLAYING,

    /** Counts as beaten whatever the playtime. */
    FINISHED,

    /** Given up on: not in progress and not part of the backlog. */
    DROPPED,

    /** Not a game the user wants to see (soundtracks, tools, …). */
    HIDDEN,
}

data class Account(
    val steamId: String,
    val apiKey: String,
    val personaName: String,
    val avatarUrl: String?,
    val profileUrl: String?,
)

/** Connection to a self-hosted SteamShelf server acting as the shared source of truth. */
data class ServerConnection(
    /** Normalized base URL without a trailing slash, e.g. https://raspberrypi.tailnet.ts.net */
    val url: String,
    /** Bearer token created in the server's web settings. */
    val token: String,
)

/** A user-curated ordered list of games (for example "Play next"). */
@Serializable
data class GameList(
    val id: String,
    val name: String,
    /** Ordered game appIds (Steam positive IDs or imported negative IDs). */
    val appIds: List<Int> = emptyList(),
) {
    companion object {
        const val MAX_NAME_LENGTH = 60
        const val MAX_LISTS = 50
        private val SPACES = Regex("\\s+")

        fun normalizeName(raw: String): String {
            require(raw.none { it.isISOControl() && it != '\t' }) {
                "List name must be 1–$MAX_NAME_LENGTH characters."
            }
            val cleaned = raw.trim().replace(SPACES, " ")
            require(cleaned.isNotEmpty() && cleaned.length <= MAX_NAME_LENGTH) {
                "List name must be 1–$MAX_NAME_LENGTH characters."
            }
            return cleaned
        }
    }
}

/** Validation for user-supplied alternative titles on imported non-Steam games. */
object CustomTitle {
    const val MAX_LENGTH = 200
    private val SPACES = Regex("\\s+")

    /** Normalizes an optional alternative title; blank input returns null (meaning clear override). */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        require(raw.none { it.isISOControl() && it != '\t' }) {
            "Alternative title must be a single line of at most $MAX_LENGTH characters."
        }
        val cleaned = raw.trim().replace(SPACES, " ")
        if (cleaned.isEmpty()) return null
        require(cleaned.length <= MAX_LENGTH) {
            "Alternative title must be at most $MAX_LENGTH characters."
        }
        return cleaned
    }
}

/** Validation and formatting for personal game ratings on a 1.0–10.0 scale in 0.5 increments. */
object GameRating {
    const val MIN = 1.0
    const val MAX = 10.0
    const val STEP = 0.5
    val VALUES: List<Double> = (2..20).map { it / 2.0 }

    /** Validates a rating in [MIN]..[MAX] with [STEP] increments; throws [IllegalArgumentException] otherwise. */
    fun validate(raw: Double): Double {
        require(raw.isFinite() && raw in MIN..MAX) {
            "Rating must be between 1 and 10 in 0.5 steps."
        }
        val doubled = raw * 2.0
        val rounded = round(doubled)
        require(abs(doubled - rounded) < 1e-9) {
            "Rating must be between 1 and 10 in 0.5 steps."
        }
        return rounded / 2.0
    }

    /** Parses a decimal rating string (blank returns null); throws [IllegalArgumentException] if invalid. */
    fun parse(raw: String?): Double? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val parsed = trimmed.replace(',', '.').toDoubleOrNull()
            ?: throw IllegalArgumentException("Rating must be between 1 and 10 in 0.5 steps.")
        return validate(parsed)
    }

    /** Formats 8.0 as "8" and 8.5 as "8.5". */
    fun format(rating: Double): String {
        val doubled = round(rating * 2.0).toInt()
        return if (doubled % 2 == 0) (doubled / 2).toString() else "${doubled / 2}.5"
    }
}

@Serializable
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK;

    companion object {
        /** OmniShelf is dark until the user picks Light or System. */
        val DEFAULT = DARK

        fun parse(raw: String?): ThemeMode = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEFAULT
    }
}

enum class SyncPhase { LIBRARY, STORE, PROTONDB, HLTB }

/** What went wrong in a sync; the UI turns it into a message. */
sealed interface SyncProblem {
    /** Steam couldn't be reached or refused the request, so the cached library was used. */
    data class LibraryNotRefreshed(val cause: Throwable) : SyncProblem

    data object StoreIncomplete : SyncProblem

    data class ProtonIncomplete(val failedGames: Int) : SyncProblem

    /** HLTB failed too many times in a row; the phase stopped early. */
    data object HltbUnavailable : SyncProblem

    data class Failed(val cause: Throwable) : SyncProblem
}

data class SyncStatus(
    val running: Boolean = false,
    /** Null while a requested sync hasn't started yet. */
    val phase: SyncPhase? = null,
    val done: Int = 0,
    val total: Int = 0,
    val error: SyncProblem? = null,
    /** Bumped on every new error so the UI can show it once. */
    val errorId: Long = 0,
)
