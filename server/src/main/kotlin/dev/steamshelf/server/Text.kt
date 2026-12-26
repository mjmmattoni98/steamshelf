package dev.steamshelf.server

import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.net.HttpStatusException
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamApiException.Reason
import dev.steamshelf.data.steam.SteamLanguage
import dev.steamshelf.model.DeckCompat
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.PlayStateFilter
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.PlayerModeFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.ProtonTier
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.RecommendationReason
import dev.steamshelf.model.SortField
import dev.steamshelf.model.SyncPhase
import dev.steamshelf.model.SyncProblem
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.model.UserRatingFilter
import java.io.IOException
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// The web app's text, in English like the app's res/values/strings.xml (the model stays free of UI text).

// Shared label strings come from i18n/shared_strings.json, which also generates Android strings.xml.

val SyncPhase.label: String
    get() = when (this) {
        SyncPhase.LIBRARY -> dev.steamshelf.i18n.SharedStrings.en("sync_phase_library")
        SyncPhase.STORE -> dev.steamshelf.i18n.SharedStrings.en("sync_phase_store")
        SyncPhase.PROTONDB -> dev.steamshelf.i18n.SharedStrings.en("sync_phase_protondb")
        SyncPhase.HLTB -> dev.steamshelf.i18n.SharedStrings.en("sync_phase_hltb")
    }

val PlayStatus.label: String
    get() = when (this) {
        PlayStatus.PLAYING -> dev.steamshelf.i18n.SharedStrings.en("status_playing")
        PlayStatus.FINISHED -> dev.steamshelf.i18n.SharedStrings.en("status_finished")
        PlayStatus.DROPPED -> dev.steamshelf.i18n.SharedStrings.en("status_dropped")
        PlayStatus.HIDDEN -> dev.steamshelf.i18n.SharedStrings.en("status_hidden")
    }

val DeckCompat.label: String
    get() = when (this) {
        DeckCompat.UNKNOWN -> dev.steamshelf.i18n.SharedStrings.en("deck_unknown")
        DeckCompat.UNSUPPORTED -> dev.steamshelf.i18n.SharedStrings.en("deck_unsupported")
        DeckCompat.PLAYABLE -> dev.steamshelf.i18n.SharedStrings.en("deck_playable")
        DeckCompat.VERIFIED -> dev.steamshelf.i18n.SharedStrings.en("deck_verified")
    }

val ProtonTier.label: String
    get() = when (this) {
        ProtonTier.PLATINUM -> dev.steamshelf.i18n.SharedStrings.en("tier_platinum")
        ProtonTier.GOLD -> dev.steamshelf.i18n.SharedStrings.en("tier_gold")
        ProtonTier.SILVER -> dev.steamshelf.i18n.SharedStrings.en("tier_silver")
        ProtonTier.BRONZE -> dev.steamshelf.i18n.SharedStrings.en("tier_bronze")
        ProtonTier.BORKED -> dev.steamshelf.i18n.SharedStrings.en("tier_borked")
        ProtonTier.PENDING -> dev.steamshelf.i18n.SharedStrings.en("tier_pending")
    }

val PlayStateFilter.label: String
    get() = when (this) {
        PlayStateFilter.UNPLAYED -> dev.steamshelf.i18n.SharedStrings.en("play_state_unplayed")
        PlayStateFilter.TRIED -> dev.steamshelf.i18n.SharedStrings.en("play_state_tried")
        PlayStateFilter.IN_PROGRESS -> dev.steamshelf.i18n.SharedStrings.en("play_state_in_progress")
        PlayStateFilter.PLAYING -> dev.steamshelf.i18n.SharedStrings.en("status_playing")
        PlayStateFilter.BEATEN -> dev.steamshelf.i18n.SharedStrings.en("play_state_beaten")
        PlayStateFilter.FINISHED -> dev.steamshelf.i18n.SharedStrings.en("status_finished")
        PlayStateFilter.RECENT -> dev.steamshelf.i18n.SharedStrings.en("play_state_recent")
        PlayStateFilter.DROPPED -> dev.steamshelf.i18n.SharedStrings.en("status_dropped")
    }

val ProtonFilter.label: String
    get() = when (this) {
        ProtonFilter.NATIVE -> dev.steamshelf.i18n.SharedStrings.en("proton_filter_native")
        ProtonFilter.PLATINUM -> dev.steamshelf.i18n.SharedStrings.en("tier_platinum")
        ProtonFilter.GOLD -> dev.steamshelf.i18n.SharedStrings.en("tier_gold")
        ProtonFilter.SILVER -> dev.steamshelf.i18n.SharedStrings.en("tier_silver")
        ProtonFilter.BRONZE -> dev.steamshelf.i18n.SharedStrings.en("tier_bronze")
        ProtonFilter.BORKED -> dev.steamshelf.i18n.SharedStrings.en("tier_borked")
        ProtonFilter.NO_REPORTS -> dev.steamshelf.i18n.SharedStrings.en("proton_filter_no_reports")
    }

val DeckFilter.label: String get() = compat.label

val LengthFilter.label: String
    get() = when (this) {
        LengthFilter.SHORT -> dev.steamshelf.i18n.SharedStrings.en("length_short")
        LengthFilter.MEDIUM -> dev.steamshelf.i18n.SharedStrings.en("length_medium")
        LengthFilter.LONG -> dev.steamshelf.i18n.SharedStrings.en("length_long")
        LengthFilter.VERY_LONG -> dev.steamshelf.i18n.SharedStrings.en("length_very_long")
        LengthFilter.UNKNOWN -> dev.steamshelf.i18n.SharedStrings.en("length_unknown")
    }

val PlayerModeFilter.label: String
    get() = when (this) {
        PlayerModeFilter.SINGLE -> dev.steamshelf.i18n.SharedStrings.en("players_single")
        PlayerModeFilter.COOP -> dev.steamshelf.i18n.SharedStrings.en("players_coop")
        PlayerModeFilter.MULTIPLAYER -> dev.steamshelf.i18n.SharedStrings.en("players_multiplayer")
        PlayerModeFilter.SPLIT_SCREEN -> dev.steamshelf.i18n.SharedStrings.en("players_split_screen")
    }

val SortField.label: String
    get() = when (this) {
        SortField.NAME -> dev.steamshelf.i18n.SharedStrings.en("sort_name")
        SortField.PLAYTIME -> dev.steamshelf.i18n.SharedStrings.en("sort_playtime")
        SortField.LAST_PLAYED -> dev.steamshelf.i18n.SharedStrings.en("sort_last_played")
        SortField.TIME_TO_BEAT -> dev.steamshelf.i18n.SharedStrings.en("sort_time_to_beat")
        SortField.TIME_LEFT -> dev.steamshelf.i18n.SharedStrings.en("sort_time_left")
        SortField.PROTONDB -> dev.steamshelf.i18n.SharedStrings.en("sort_protondb")
        SortField.REVIEWS -> dev.steamshelf.i18n.SharedStrings.en("sort_reviews")
        SortField.USER_RATING -> dev.steamshelf.i18n.SharedStrings.en("sort_user_rating")
        SortField.RELEASE -> dev.steamshelf.i18n.SharedStrings.en("sort_release")
    }

val UserRatingFilter.label: String
    get() = when (this) {
        UserRatingFilter.RATED -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_rated")
        UserRatingFilter.UNRATED -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_unrated")
        UserRatingFilter.AT_LEAST_6 -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_6")
        UserRatingFilter.AT_LEAST_7 -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_7")
        UserRatingFilter.AT_LEAST_8 -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_8")
        UserRatingFilter.AT_LEAST_9 -> dev.steamshelf.i18n.SharedStrings.en("filter_rating_9")
    }

val RecommendationMode.label: String
    get() = when (this) {
        RecommendationMode.BACKLOG -> dev.steamshelf.i18n.SharedStrings.en("rec_mode_backlog")
        RecommendationMode.UNPLAYED -> dev.steamshelf.i18n.SharedStrings.en("rec_mode_unplayed")
        RecommendationMode.IN_PROGRESS -> dev.steamshelf.i18n.SharedStrings.en("rec_mode_in_progress")
    }

fun RecommendationReason.format(): String = when (this) {
    is RecommendationReason.SimilarGames -> {
        val names = games.joinToString(" & ") { g ->
            g.rating?.let { "${g.name} (${GameRating.format(it)}/10)" } ?: g.name
        }
        "Similar to $names"
    }
    is RecommendationReason.FavoriteTags -> "Matches your favorite tags: ${tagNames.joinToString(", ")}"
    is RecommendationReason.FavoriteDeveloper ->
        averageRating?.let { "By $developer (avg ${String.format(Locale.US, "%.1f", it).removeSuffix(".0")}/10)" }
            ?: "By $developer"
    is RecommendationReason.FavoritePublisher ->
        averageRating?.let { "Published by $publisher (avg ${String.format(Locale.US, "%.1f", it).removeSuffix(".0")}/10)" }
            ?: "Published by $publisher"
    is RecommendationReason.SameSeries ->
        referenceRating?.let { "Same series as $referenceName (${GameRating.format(it)}/10)" }
            ?: "Same series as $referenceName"
    is RecommendationReason.AcclaimedReviews ->
        if (fromSteam) "$percent% positive on Steam" else "$percent% score on HLTB"
    is RecommendationReason.InCustomList -> "In your \"$listName\" list (#$rank)"
    is RecommendationReason.PreferredLength -> "Fits your usual length (~${Format.hours(hours)})"
    is RecommendationReason.GreatCompatibility -> {
        val tier = protonTier
        val parts = buildList {
            if (deckVerified) add("Deck Verified")
            if (linuxNative) add("Native Linux")
            else if (tier == ProtonTier.PLATINUM || tier == ProtonTier.GOLD) add("ProtonDB ${tier.label}")
        }
        parts.joinToString(" & ").ifEmpty { "Runs great on Linux / Deck" }
    }
    is RecommendationReason.CloseToFinishing ->
        remainingHours?.takeIf { it > 0.0 }?.let { "$progressPercent% complete · ~${Format.hours(it)} left" }
            ?: "$progressPercent% complete"
}

/** Steam's player-mode category ids, as named on the game page. */
val PLAYER_CATEGORY_NAMES = mapOf(
    2 to "Single-player",
    1 to "Multiplayer",
    9 to "Co-op",
    38 to "Online co-op",
    48 to "LAN co-op",
    39 to "Split-screen co-op",
    24 to "Shared/split screen",
    49 to "PvP",
    36 to "Online PvP",
    47 to "LAN PvP",
    37 to "Split-screen PvP",
    20 to "MMO",
    27 to "Cross-platform multiplayer",
)

/** Steam's store languages with their own names, for the settings page. */
val STORE_LANGUAGES: List<Pair<String, String>> = listOf(
    "english" to "English",
    "arabic" to "العربية",
    "bulgarian" to "Български",
    "schinese" to "简体中文",
    "tchinese" to "繁體中文",
    "czech" to "Čeština",
    "danish" to "Dansk",
    "dutch" to "Nederlands",
    "finnish" to "Suomi",
    "french" to "Français",
    "german" to "Deutsch",
    "greek" to "Ελληνικά",
    "hungarian" to "Magyar",
    "indonesian" to "Bahasa Indonesia",
    "italian" to "Italiano",
    "japanese" to "日本語",
    "koreana" to "한국어",
    "malay" to "Bahasa Melayu",
    "norwegian" to "Norsk",
    "polish" to "Polski",
    "portuguese" to "Português",
    "brazilian" to "Português (Brasil)",
    "romanian" to "Română",
    "russian" to "Русский",
    "spanish" to "Español (España)",
    "latam" to "Español (Latinoamérica)",
    "swedish" to "Svenska",
    "thai" to "ไทย",
    "turkish" to "Türkçe",
    "ukrainian" to "Українська",
    "vietnamese" to "Tiếng Việt",
)

/** Store language and country for a browser's Accept-Language header, used as the defaults at setup. */
fun storeDefaultsFor(acceptLanguage: String?): Pair<String, String> {
    val tag = acceptLanguage?.split(',')?.firstOrNull()?.substringBefore(';')?.trim().orEmpty()
    val locale = if (tag.isEmpty() || tag == "*") Locale.US else Locale.forLanguageTag(tag)
    val language = SteamLanguage.forLocale(locale)
    val country = locale.country.uppercase(Locale.ROOT).takeIf { it.length == 2 && it.all(Char::isLetter) } ?: "US"
    return language to country
}

object Format {
    private val integerFormat = ThreadLocal.withInitial { NumberFormat.getIntegerInstance(Locale.US) }
    private val integer: NumberFormat get() = integerFormat.get()
    private val date = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    fun number(value: Int): String = integer.format(value)

    fun hours(hours: Double): String = when {
        hours <= 0.0 -> "0 h"
        hours < 1.0 -> "${(hours * 60).roundToInt().coerceAtLeast(1)} min"
        hours < 10.0 -> String.format(Locale.US, "%.1f h", hours)
        else -> "${integer.format(hours.roundToInt())} h"
    }

    fun minutes(minutes: Int): String = if (minutes == 0) "Never played" else hours(minutes / 60.0)

    fun seconds(seconds: Long): String? = seconds.takeIf { it > 0 }?.let { hours(it / 3600.0) }

    /** "1.2K" style counts. */
    fun count(count: Int): String = when {
        count < 1_000 -> count.toString()
        count < 1_000_000 -> compact(count / 1_000.0, "K")
        else -> compact(count / 1_000_000.0, "M")
    }

    private fun compact(value: Double, suffix: String): String =
        (if (value < 10) String.format(Locale.US, "%.1f", value).removeSuffix(".0") else value.toInt().toString()) + suffix

    /** Short relative date that fits a stat tile: "Today", "3 d ago", "5 wk ago", "4 mo ago", "2 y ago". */
    fun shortRelativeDate(epochSeconds: Long, nowMillis: Long): String {
        if (epochSeconds <= 0) return "Never"
        val days = ((nowMillis / 1000 - epochSeconds) / 86_400).coerceAtLeast(0)
        return when {
            days == 0L -> "Today"
            days == 1L -> "Yesterday"
            days < 14 -> "$days d ago"
            days < 60 -> "${days / 7} wk ago"
            days < 365 -> "${days / 30} mo ago"
            else -> "${days / 365} y ago"
        }
    }

    /** "just now", "12 min ago", "3 h ago", then the short relative date. */
    fun relativeTime(epochMillis: Long, nowMillis: Long): String {
        val minutes = (nowMillis - epochMillis) / 60_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 24 * 60 -> "${minutes / 60} h ago"
            else -> shortRelativeDate(epochMillis / 1000, nowMillis)
        }
    }

    fun date(epochSeconds: Long): String = date.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneOffset.UTC))

    fun plural(count: Int, one: String, other: String): String = if (count == 1) one else other
}

/** The sync bar's text: "Fetching HowLongToBeat times · 120/800". */
fun SyncStatus.label(): String {
    val phase = phase?.label ?: "Syncing"
    return if (total > 0) "$phase · $done/$total" else phase
}

fun SyncProblem.message(): String = when (this) {
    is SyncProblem.LibraryNotRefreshed -> "Couldn't refresh your library from Steam, so the saved one is shown. ${cause.userMessage()}"
    SyncProblem.StoreIncomplete -> "Couldn't load Steam store details for some games."
    is SyncProblem.ProtonIncomplete ->
        if (failedGames == 1) "Couldn't load the ProtonDB rating for 1 game."
        else "Couldn't load ProtonDB ratings for $failedGames games."
    SyncProblem.HltbUnavailable -> "HowLongToBeat isn't responding right now; times will be fetched on the next sync."
    is SyncProblem.Failed -> "Sync failed. ${cause.userMessage()}"
}

/** A failure explained to the user, like the app's userMessage(). */
fun Throwable.userMessage(): String = when (this) {
    is SteamApiException -> when (reason) {
        Reason.NO_GAMES ->
            "Steam returned no games. Make sure the API key belongs to this account, or set \"Game details\" to Public in your Steam privacy settings."
        Reason.KEY_REJECTED -> "Steam rejected the API key (HTTP ${detail.orEmpty()}). Check that it's correct."
        Reason.RATE_LIMITED -> "Steam is rate limiting requests. Try again in a few minutes."
        Reason.HTTP_ERROR -> "Steam API error (HTTP ${detail.orEmpty()})."
        Reason.PROFILE_NOT_FOUND -> "No Steam profile found for ${detail.orEmpty()}."
        Reason.VANITY_NOT_FOUND -> "Couldn't find a Steam profile called \"${detail.orEmpty()}\"."
        Reason.SIGN_IN_INVALID -> "Invalid sign-in response."
        Reason.SIGN_IN_CANCELLED -> "Sign-in was cancelled."
        Reason.SIGN_IN_UNEXPECTED -> "Unexpected sign-in response."
        Reason.SIGN_IN_NO_STEAM_ID -> "Steam didn't return a SteamID."
        Reason.SIGN_IN_NOT_VERIFIED -> "Steam couldn't verify the sign-in. Please try again."
        Reason.FAMILY_TOKEN_INVALID ->
            "Steam didn't accept that sign-in token. Tokens expire after about a day; get a fresh one and try again."
        Reason.FAMILY_WRONG_ACCOUNT -> "That token belongs to another Steam account (${detail.orEmpty()}). Sign in to Steam with this account."
        Reason.FAMILY_NOT_MEMBER -> "This Steam account isn't in a Steam Family."
    }
    is HltbRateLimitedException -> "HowLongToBeat says too many searches. Wait a minute and try again."
    is HttpStatusException -> "The server answered with an error (HTTP $code)."
    is IOException -> "Couldn't connect. Check the Raspberry Pi's internet connection."
    else -> "Something went wrong."
}
