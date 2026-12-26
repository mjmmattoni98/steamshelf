package dev.steamshelf.data.achievements

import kotlinx.serialization.Serializable

/** Public, display-ready achievement metadata. [globalPercent] is 0..100 or null when unknown. */
@Serializable
data class AchievementInfo(
    val internalName: String,
    val displayName: String,
    val description: String = "",
    val iconUrl: String? = null,
    val grayIconUrl: String? = null,
    val hidden: Boolean = false,
    val globalPercent: Double? = null,
)

/**
 * Per-library-entry rollup. [appId] is the library's local ID (Steam AppID, or a negative local ID for an
 * imported game linked to Steam); [steamAppId] is the positive Steam AppID actually queried.
 * Timestamps [lastUnlockTime] are epoch SECONDS (Steam convention); [checkedAt] and [schemaCheckedAt]
 * are epoch MILLISECONDS (last player-unlock check and last schema fetch respectively).
 */
@Serializable
data class GameAchievementSummary(
    val appId: Int,
    val steamAppId: Int = appId,
    val gameName: String = "",
    val total: Int = 0,
    val unlocked: Int = 0,
    val lastUnlockTime: Long = 0,
    val checkedAt: Long = 0,
    val schemaCheckedAt: Long = 0,
    val detailsLoaded: Boolean = false,
    val available: Boolean = true,
    val privateOrUnavailable: Boolean = false,
) {
    val completionPercent: Double
        get() = if (total > 0) unlocked.coerceIn(0, total) * 100.0 / total else 0.0
}

/** One achievement row in a game's detail view. [unlockTime] is epoch seconds (0 when locked). */
@Serializable
data class AchievementItem(
    val info: AchievementInfo,
    val achieved: Boolean = false,
    val unlockTime: Long = 0,
)

/** Full itemized achievements for one local [appId]; [loadedAt] is epoch milliseconds. */
@Serializable
data class GameAchievementDetails(
    val appId: Int,
    val steamAppId: Int = appId,
    val loadedAt: Long = 0,
    val total: Int = 0,
    val unlocked: Int = 0,
    val items: List<AchievementItem> = emptyList(),
)

/** One of the rarest achievements the user has unlocked; [unlockTime] is epoch seconds. */
@Serializable
data class RarestAchievement(
    val appId: Int,
    val gameName: String = "",
    val internalName: String = "",
    val displayName: String = "",
    val iconUrl: String? = null,
    val globalPercent: Double? = null,
    val unlockTime: Long = 0,
)

/**
 * Derived aggregate statistics.
 * - [completed100Games] and [completedAppIds] cover games with `total > 0 && unlocked >= total`.
 * - [trackedPlayedGames] is tracked summaries for games with playtime > 0.
 * - [gamesWithAchievements] is those played summaries with `total > 0` (also the average's denominator).
 * - [rarestUnlocks] has at most 10 entries, known [RarestAchievement.globalPercent] ascending first, nulls last.
 */
@Serializable
data class AchievementStats(
    val completed100Games: Int = 0,
    val averageCompletionPercent: Double = 0.0,
    val trackedPlayedGames: Int = 0,
    val gamesWithAchievements: Int = 0,
    val rarestUnlocks: List<RarestAchievement> = emptyList(),
    val completedAppIds: List<Int> = emptyList(),
)

/** Historical threshold crossing; [achievedAt] is epoch MILLISECONDS (`unlockTime * 1000` of the k-th unlock). */
@Serializable
data class AchievementMilestone(
    val id: String,
    val appId: Int,
    val gameName: String = "",
    val threshold: Int,
    val achievedAt: Long,
    val unlockedAtMoment: Int,
    val total: Int,
)

/**
 * Summary of one bulk [AchievementTracker.sync] pass.
 * - [attempted]: planned games a worker started processing.
 * - [updated]: summaries refreshed from player unlock data (excluding private games, counted in [privateCount]).
 * - [skippedRateLimit]: true when the 429 circuit breaker stopped the pass early.
 * - [remainingAfterCursor]: planned games left uncompleted by an early stop (resumed on the next pass).
 * - [errors]: non-private, non-rate-limit failures during this pass.
 * - [privateCount]: games whose player achievements were private or unavailable (not counted in [errors]).
 */
@Serializable
data class AchievementSyncReport(
    val attempted: Int = 0,
    val updated: Int = 0,
    val skippedRateLimit: Boolean = false,
    val remainingAfterCursor: Int = 0,
    val errors: Int = 0,
    val privateCount: Int = 0,
)

/** Disk-cached game schema (keyed by positive Steam AppID) with joined global percentages. */
@Serializable
internal data class CachedSchema(
    val steamAppId: Int = 0,
    val gameName: String = "",
    val fetchedAt: Long = 0,
    val language: String = "english",
    val items: List<AchievementInfo> = emptyList(),
    val percentCheckedAt: Long = 0,
)

/** Cursor, known playtimes and milestones persisted alongside summaries/details. */
@Serializable
internal data class PersistedTrackerState(
    val pendingAppIds: List<Int> = emptyList(),
    val playtimeMinutes: Map<Int, Int> = emptyMap(),
    val milestones: List<AchievementMilestone> = emptyList(),
)
