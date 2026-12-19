package dev.steamshelf.model

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Serializable
enum class RecommendationMode {
    /** Backlog games: both never-played and in-progress (excludes beaten, finished, dropped, hidden). */
    BACKLOG,

    /** Strictly unplayed games. */
    UNPLAYED,

    /** Started games that haven't been beaten, finished, or dropped yet. */
    IN_PROGRESS,
}

data class RecommendationOptions(
    val mode: RecommendationMode = RecommendationMode.BACKLOG,
    val length: LengthFilter? = null,
    val source: LibrarySource? = null,
    val linuxOrDeckFriendly: Boolean = false,
    val includeFamily: Boolean = true,
    val limit: Int = 30,
)

/** Structured explanation for why a game was recommended; UI layers format these into user-facing text. */
sealed interface RecommendationReason {
    /** Similar to 1–2 games the user rated highly or enjoyed. */
    data class SimilarGames(val games: List<SimilarGameRef>) : RecommendationReason

    /** Matches top Steam tags from the user's learned taste profile. */
    data class FavoriteTags(val tagNames: List<String>) : RecommendationReason

    /** Made by a developer the user rated highly or enjoyed. */
    data class FavoriteDeveloper(val developer: String, val averageRating: Double?) : RecommendationReason

    /** Published by a publisher the user enjoyed. */
    data class FavoritePublisher(val publisher: String, val averageRating: Double?) : RecommendationReason

    /** Another entry in a franchise/series the user rated highly or finished. */
    data class SameSeries(val referenceName: String, val referenceRating: Double?) : RecommendationReason

    /** High community review score (Steam or HowLongToBeat). */
    data class AcclaimedReviews(val percent: Int, val reviewCount: Int?, val fromSteam: Boolean) : RecommendationReason

    /** Present in one of the user's custom lists (1-based rank). */
    data class InCustomList(val listName: String, val rank: Int) : RecommendationReason

    /** Matches the user's preferred completion length. */
    data class PreferredLength(val hours: Double) : RecommendationReason

    /** Runs well on Linux / Steam Deck. */
    data class GreatCompatibility(
        val deckVerified: Boolean,
        val linuxNative: Boolean,
        val protonTier: ProtonTier?,
    ) : RecommendationReason

    /** Already started with notable progress or a short amount of time left. */
    data class CloseToFinishing(val progressPercent: Int, val remainingHours: Double?) : RecommendationReason
}

data class SimilarGameRef(
    val appId: Int,
    val name: String,
    val rating: Double?,
)

data class FavoriteTag(
    val tagId: Int,
    val name: String,
    val score: Double,
)

data class FavoriteStudio(
    val name: String,
    val averageRating: Double?,
    val gameCount: Int,
)

/** Summary of what the recommender learned from the user's ratings, play history and lists. */
data class TasteProfile(
    val ratedCount: Int,
    val averageRating: Double?,
    val positiveSignalCount: Int,
    val negativeSignalCount: Int,
    val topTags: List<FavoriteTag>,
    val topDevelopers: List<FavoriteStudio>,
    val preferredLengthHours: Double?,
    val playsOnDeck: Boolean,
    val playsOnLinux: Boolean,
    val usesRatings: Boolean,
    val usesPlaytimeFallback: Boolean,
)

data class GameRecommendation(
    val item: GameItem,
    /** Calibrated recommendation fit score in 1..99. */
    val matchPercent: Int,
    /** Raw composite score used for ranking. */
    val score: Double,
    /** Top 1–4 structured explanations, ordered by contribution. */
    val reasons: List<RecommendationReason>,
)

data class RecommendationResult(
    val profile: TasteProfile,
    val recommendations: List<GameRecommendation>,
    /** Played/finished/dropped unrated games the user can rate quickly to sharpen recommendations. */
    val quickRateCandidates: List<GameItem>,
    val totalEligible: Int,
)

/**
 * Content-based + k-NN game recommendation engine over the user's own library.
 *
 * Combines explicit 1–10 ratings (highest weight), implicit play history (finished, dropped,
 * playtime, recency, Deck/Linux usage), custom list priority, IDF- and position-weighted Steam tags,
 * developer/publisher affinity, franchise/series detection, preferred HLTB length, player modes,
 * controller support, release era, community review quality, cross-platform duplicate suppression,
 * and diversity-aware re-ranking.
 */
object GameRecommender {

    private val EDITION_SUFFIX = Regex(
        """\b(game of the year|goty|definitive|complete|special|enhanced|remastered|ultimate|deluxe|gold|royal|anniversary|collector(?:\s+s)?|director(?:\s+s)?\s+cut|the final cut|final cut|hd|edition)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_SEQUEL = Regex(
        """(?:\s+(?:part|episode|chapter|act|vol(?:ume)?)\s+(?:[ivx]+|\d+)|\s+(?:ii|iii|iv|v|vi|vii|viii|ix|x|\d{1,2})|\s+(?:remake|reborn|returns|origins|zero|village|hd))+$""",
        RegexOption.IGNORE_CASE,
    )
    private val PAREN_NOTE = Regex("""\s*\([^)]*\)\s*""")
    private val MULTI_SPACE = Regex("""\s+""")
    private val GENERIC_SERIES_WORDS = setOf(
        "the", "game", "super", "dark", "star", "dead", "final", "world", "war", "last",
        "hero", "dragon", "shadow", "lost", "project", "total", "little", "big", "age", "rise",
        "fall", "black", "white", "red", "blue", "iron", "metal", "space", "cyber", "neo",
    )

    private class ResultCacheEntry(
        val items: List<GameItem>,
        val tagNames: Map<Int, String>,
        val lists: List<GameList>,
        val options: RecommendationOptions,
        val result: RecommendationResult,
    )

    private val cacheLock = Any()
    private val resultCache = ArrayDeque<ResultCacheEntry>(MAX_RESULT_CACHE)
    private const val MAX_RESULT_CACHE = 16
    private const val MAX_SIGNALED_NEIGHBORS = 160

    fun recommend(
        items: List<GameItem>,
        tagNames: Map<Int, String> = emptyMap(),
        lists: List<GameList> = emptyList(),
        options: RecommendationOptions = RecommendationOptions(),
    ): RecommendationResult {
        synchronized(cacheLock) {
            resultCache.firstOrNull {
                it.items === items && it.tagNames === tagNames && it.lists === lists && it.options == options
            }?.let { return it.result }
        }
        val computed = computeRecommendations(items, tagNames, lists, options)
        synchronized(cacheLock) {
            if (resultCache.size >= MAX_RESULT_CACHE) resultCache.removeFirst()
            resultCache.addLast(ResultCacheEntry(items, tagNames, lists, options, computed))
        }
        return computed
    }

    private fun computeRecommendations(
        items: List<GameItem>,
        tagNames: Map<Int, String>,
        lists: List<GameList>,
        options: RecommendationOptions,
    ): RecommendationResult {
        val visible = items.filterNot { it.hidden }
        if (visible.isEmpty()) {
            return RecommendationResult(
                profile = TasteProfile(
                    ratedCount = 0,
                    averageRating = null,
                    positiveSignalCount = 0,
                    negativeSignalCount = 0,
                    topTags = emptyList(),
                    topDevelopers = emptyList(),
                    preferredLengthHours = null,
                    playsOnDeck = false,
                    playsOnLinux = false,
                    usesRatings = false,
                    usesPlaytimeFallback = false,
                ),
                recommendations = emptyList(),
                quickRateCandidates = emptyList(),
                totalEligible = 0,
            )
        }

        val listMembership = buildListMembership(lists, visible.mapTo(HashSet()) { it.appId })
        val canonicalGroups = groupCanonicalGames(visible, listMembership)

        // Detect Deck/Linux usage from the user's actual play history.
        val playsOnDeck = visible.any { it.game.playtimeDeck >= 30 }
        val playsOnLinux = visible.any { it.game.playtimeLinux >= 30 }

        // User rating baseline (Bayesian shrunk toward 6.2 and clamped to [5.5, 7.0] so high-only raters keep positive signals).
        val explicitRatings = canonicalGroups.mapNotNull { it.bestRating }
        val ratedCount = explicitRatings.size
        val averageRating = if (ratedCount > 0) explicitRatings.average() else null
        val neutralRating = if (ratedCount > 0) {
            ((6.2 * 4.0 + explicitRatings.sum()) / (4.0 + ratedCount)).coerceIn(5.5, 7.0)
        } else {
            6.2
        }

        // Assign preference weight in [-1.0, +1.0] to each canonical game.
        val signals = canonicalGroups.associateWith { group -> computePreferenceSignal(group, neutralRating) }

        val positiveGames = canonicalGroups.filter { (signals[it]?.weight ?: 0.0) > 0.05 }
        val negativeGames = canonicalGroups.filter { (signals[it]?.weight ?: 0.0) < -0.05 }
        val implicitPositiveCount = positiveGames.count { signals.getValue(it).explicit.not() }

        // Compute IDF weights across all canonical games that have Steam tags.
        val idf = computeTagIdf(canonicalGroups)
        val tagVectors = canonicalGroups.associateWith { group -> buildTagVector(group.tagIds, idf) }

        // Build user tag centroid and signed per-tag affinity.
        val tagWeights = HashMap<Int, Double>()
        val tagEvidence = HashMap<Int, Double>()
        for (group in canonicalGroups) {
            val sig = signals.getValue(group)
            if (sig.weight == 0.0) continue
            val vec = tagVectors.getValue(group)
            if (vec.isEmpty()) continue
            val factor = sig.weight * sig.confidence
            for ((tagId, value) in vec) {
                tagWeights[tagId] = (tagWeights[tagId] ?: 0.0) + factor * value
                tagEvidence[tagId] = (tagEvidence[tagId] ?: 0.0) + abs(factor)
            }
        }
        val shrunkTagProfile = HashMap<Int, Double>(tagWeights.size)
        for ((tagId, sum) in tagWeights) {
            val ev = tagEvidence[tagId] ?: 0.0
            // Bayesian damping: requires multiple signals to reach full magnitude.
            val damped = sum * (ev / (ev + 0.65))
            if (abs(damped) > 1e-6) shrunkTagProfile[tagId] = damped
        }
        val normalizedTagProfile = normalizeVector(shrunkTagProfile)

        // Developer and publisher affinities.
        val devStats = aggregateStudioAffinity(canonicalGroups, signals) { it.developers }
        val pubStats = aggregateStudioAffinity(canonicalGroups, signals) { it.publishers }

        // Player mode and controller affinities.
        val modeAffinity = aggregateModeAffinity(canonicalGroups, signals)
        val controllerAffinity = aggregateControllerAffinity(canonicalGroups, signals)

        // Preferred completion length (log-hours distribution from positively signaled games).
        val lengthProfile = buildLengthProfile(positiveGames, signals)

        // Preferred release era (year distribution from positively signaled games).
        val eraProfile = buildEraProfile(positiveGames, signals)

        // Taste strength determines how much we lean on learned tastes vs community quality & lists.
        val tasteStrength = (
            ratedCount * 0.22 +
                implicitPositiveCount * 0.06 +
                negativeGames.size * 0.05
            ).coerceIn(0.0, 1.0)

        // Build top tags & studios for the TasteProfile summary.
        val topTags = shrunkTagProfile.entries
            .asSequence()
            .filter { it.value > 0.0 && tagNames.containsKey(it.key) }
            .sortedByDescending { it.value }
            .take(8)
            .map { (id, score) -> FavoriteTag(id, tagNames.getValue(id), score) }
            .toList()

        val topDevelopers = devStats.values
            .asSequence()
            .filter { it.shrunkScore > 0.12 }
            .sortedWith(compareByDescending<StudioAffinity> { it.shrunkScore }.thenByDescending { it.count })
            .take(5)
            .map { FavoriteStudio(it.displayName, it.avgRating, it.count) }
            .toList()

        val profile = TasteProfile(
            ratedCount = ratedCount,
            averageRating = averageRating,
            positiveSignalCount = positiveGames.size,
            negativeSignalCount = negativeGames.size,
            topTags = topTags,
            topDevelopers = topDevelopers,
            preferredLengthHours = lengthProfile?.preferredHours,
            playsOnDeck = playsOnDeck,
            playsOnLinux = playsOnLinux,
            usesRatings = ratedCount > 0,
            usesPlaytimeFallback = ratedCount == 0 && (positiveGames.isNotEmpty() || negativeGames.isNotEmpty()),
        )

        // Quick-rate candidates: played/finished/dropped canonical games that have not been rated yet.
        val quickRateCandidates = canonicalGroups
            .asSequence()
            .filter { it.bestRating == null && it.isQuickRateWorthy() }
            .sortedWith(
                compareByDescending<CanonicalGame> { it.anyFinished }
                    .thenByDescending { it.anyBeaten }
                    .thenByDescending { it.maxPlaytime2Weeks > 0 }
                    .thenByDescending { it.anyDropped }
                    .thenByDescending { it.maxPlaytimeMinutes }
                    .thenBy { it.representative.name.lowercase(Locale.ROOT) },
            )
            .take(8)
            .map { it.quickRateRepresentative() }
            .toList()

        // Filter eligible candidate canonical games and pick the best copy per game matching all options.
        val candidates = canonicalGroups.mapNotNull { group ->
            if (!isEligibleCandidate(group, options.mode)) return@mapNotNull null
            val chosen = chooseCopyForOptions(group, options) ?: return@mapNotNull null
            group to chosen
        }

        if (candidates.isEmpty()) {
            return RecommendationResult(
                profile = profile,
                recommendations = emptyList(),
                quickRateCandidates = quickRateCandidates,
                totalEligible = 0,
            )
        }

        val allSignaled = canonicalGroups.filter { abs(signals.getValue(it).weight) >= 0.05 }
        val signaledBySeries = HashMap<String, MutableList<CanonicalGame>>()
        for (group in allSignaled) {
            val key = group.seriesKey ?: continue
            if (abs(signals.getValue(group).weight) >= 0.10) {
                signaledBySeries.getOrPut(key) { mutableListOf() } += group
            }
        }
        // Bound k-NN neighbor scan to the strongest preference signals so large libraries avoid O(N^2) blowups.
        val signaledGames = if (allSignaled.size <= MAX_SIGNALED_NEIGHBORS) {
            allSignaled
        } else {
            allSignaled.sortedByDescending { group ->
                val s = signals.getValue(group)
                abs(s.weight) * s.confidence
            }.take(MAX_SIGNALED_NEIGHBORS)
        }

        val scored = candidates.map { (group, chosen) ->
            scoreCandidate(
                group = group,
                chosen = chosen,
                signaledGames = signaledGames,
                signaledBySeries = signaledBySeries,
                signals = signals,
                tagVectors = tagVectors,
                normalizedTagProfile = normalizedTagProfile,
                shrunkTagProfile = shrunkTagProfile,
                tagNames = tagNames,
                devStats = devStats,
                pubStats = pubStats,
                modeAffinity = modeAffinity,
                controllerAffinity = controllerAffinity,
                lengthProfile = lengthProfile,
                eraProfile = eraProfile,
                playsOnDeck = playsOnDeck,
                playsOnLinux = playsOnLinux,
                tasteStrength = tasteStrength,
                options = options,
            )
        }

        val reranked = selectDiverse(scored, tagVectors, options.limit.coerceAtLeast(1))

        return RecommendationResult(
            profile = profile,
            recommendations = reranked,
            quickRateCandidates = quickRateCandidates,
            totalEligible = candidates.size,
        )
    }

    // region Canonical grouping & deduplication

    private data class ListHit(val listName: String, val rank: Int)

    private fun buildListMembership(lists: List<GameList>, visibleIds: Set<Int>): Map<Int, List<ListHit>> {
        val map = HashMap<Int, MutableList<ListHit>>()
        for (list in lists) {
            val active = list.appIds.filter { it in visibleIds }
            active.forEachIndexed { idx, appId ->
                map.getOrPut(appId) { mutableListOf() } += ListHit(list.name, idx + 1)
            }
        }
        return map
    }

    private class CanonicalGame(
        val copies: List<GameItem>,
        val representative: GameItem,
        val bestRating: Double?,
        val anyFinished: Boolean,
        val anyBeaten: Boolean,
        val anyDropped: Boolean,
        val anyPlaying: Boolean,
        val maxPlaytimeMinutes: Int,
        val maxPlaytime2Weeks: Int,
        val anyPlaytimeKnown: Boolean,
        val beatHours: Double?,
        val tagIds: List<Int>,
        val developers: List<String>,
        val publishers: List<String>,
        val playerModes: Set<PlayerModeFilter>,
        val fullController: Boolean,
        val releaseYear: Int?,
        val reviewPercent: Int?,
        val reviewCount: Int?,
        val hltbReviewScore: Int?,
        val listHits: List<ListHit>,
        val seriesKey: String?,
    ) {
        val tagIdSet: Set<Int> = if (tagIds.isEmpty()) emptySet() else tagIds.toHashSet()
        val developerKeys: Set<String> = if (developers.isEmpty()) emptySet() else developers.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val primaryDeveloperKey: String? = developers.firstOrNull()?.lowercase(Locale.ROOT)
        val publisherKeys: Set<String> = if (publishers.isEmpty()) emptySet() else publishers.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        fun isQuickRateWorthy(): Boolean =
            anyFinished || anyBeaten || anyDropped || anyPlaying || maxPlaytimeMinutes >= 120 || maxPlaytime2Weeks > 0

        fun quickRateRepresentative(): GameItem = copies.maxWith(
            compareBy<GameItem> { it.status == PlayStatus.FINISHED }
                .thenBy { it.beaten }
                .thenBy { it.status == PlayStatus.DROPPED }
                .thenBy { it.game.playtimeForever }
                .thenBy { it.source.isSteam && !it.familyShared }
                .thenByDescending { it.appId },
        )
    }

    private fun groupCanonicalGames(
        visible: List<GameItem>,
        listMembership: Map<Int, List<ListHit>>,
    ): List<CanonicalGame> {
        val n = visible.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val bySteamId = HashMap<Int, Int>()
        val byNormName = HashMap<String, Int>()
        visible.forEachIndexed { idx, item ->
            item.steamAppId?.let { sid ->
                val prev = bySteamId.putIfAbsent(sid, idx)
                if (prev != null) union(prev, idx)
            }
            val norm = TextNormalizer.normalize(item.name)
            if (norm.isNotEmpty()) {
                val prev = byNormName.putIfAbsent(norm, idx)
                if (prev != null) union(prev, idx)
            }
        }

        val buckets = LinkedHashMap<Int, MutableList<GameItem>>()
        visible.forEachIndexed { idx, item ->
            buckets.getOrPut(find(idx)) { mutableListOf() } += item
        }

        return buckets.values.map { copies ->
            val rep = pickBestRepresentative(copies)
            val bestStore = copies.mapNotNull { it.store?.takeIf { s -> s.found } }
                .maxByOrNull { it.tagIds.size + it.developers.size }
            val bestHltb = copies.mapNotNull { it.hltb?.takeIf { h -> h.found } }
                .maxByOrNull { it.mainCount + it.plusCount + it.completionistCount }

            val anyFinished = copies.any { it.status == PlayStatus.FINISHED }
            val anyBeaten = copies.any { it.beaten }
            val anyDropped = !anyFinished && !anyBeaten && copies.any { it.dropped }
            val anyPlaying = copies.any { it.playing }
            val bestRating = copies.mapNotNull { it.rating }.maxOrNull()
            val maxPlaytime = copies.maxOf { it.game.playtimeForever }
            val maxRecent = copies.maxOf { it.game.playtime2Weeks }
            val anyKnown = copies.any { it.game.playtimeKnown }
            val beatHours = rep.beatHours ?: copies.mapNotNull { it.beatHours }.firstOrNull()
            val tagIds = bestStore?.tagIds.orEmpty()
            val devs = bestStore?.developers.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val pubs = bestStore?.publishers.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val modes = PlayerModeFilter.entries.filterTo(HashSet()) { mode ->
                copies.any { mode.matches(it) }
            }
            val fullController = copies.any { it.store?.controllerCategoryIds?.contains(FULL_CONTROLLER_CATEGORY) == true }
            val year = copies.mapNotNull { it.releaseYear }.firstOrNull()
                ?: bestHltb?.releaseYear?.takeIf { it > 0 }
            val reviewPercent = bestStore?.reviewPercent
            val reviewCount = bestStore?.reviewCount
            val hltbReview = bestHltb?.reviewScore?.takeIf { it > 0 }
            val hits = copies.flatMap { listMembership[it.appId].orEmpty() }
                .sortedWith(compareBy<ListHit> { it.rank }.thenBy { it.listName })

            CanonicalGame(
                copies = copies,
                representative = rep,
                bestRating = bestRating,
                anyFinished = anyFinished,
                anyBeaten = anyBeaten,
                anyDropped = anyDropped,
                anyPlaying = anyPlaying,
                maxPlaytimeMinutes = maxPlaytime,
                maxPlaytime2Weeks = maxRecent,
                anyPlaytimeKnown = anyKnown,
                beatHours = beatHours,
                tagIds = tagIds,
                developers = devs,
                publishers = pubs,
                playerModes = modes,
                fullController = fullController,
                releaseYear = year,
                reviewPercent = reviewPercent,
                reviewCount = reviewCount,
                hltbReviewScore = hltbReview,
                listHits = hits,
                seriesKey = extractSeriesKey(rep.name),
            )
        }
    }

    private fun pickBestRepresentative(copies: List<GameItem>): GameItem = copies.minWith(
        compareByDescending<GameItem> { it.source.isSteam && !it.familyShared }
            .thenByDescending { it.source.isSteam }
            .thenByDescending { it.game.playtimeForever }
            .thenByDescending { it.steamAppId != null }
            .thenByDescending { it.game.playtimeKnown }
            .thenBy { it.appId },
    )

    private fun isEligibleCandidate(group: CanonicalGame, mode: RecommendationMode): Boolean {
        if (group.anyFinished || group.anyBeaten || group.anyDropped) return false
        val rating = group.bestRating
        // Don't recommend something the user already rated poorly.
        if (rating != null && rating < 6.0) return false
        val started = group.maxPlaytimeMinutes > 0 || group.anyPlaying
        return when (mode) {
            RecommendationMode.BACKLOG -> {
                // If already rated with 0 tracked playtime, the user played & rated it elsewhere.
                if (rating != null && !started) false else true
            }
            RecommendationMode.UNPLAYED -> group.anyPlaytimeKnown && !started && rating == null
            RecommendationMode.IN_PROGRESS -> started
        }
    }

    private fun chooseCopyForOptions(group: CanonicalGame, options: RecommendationOptions): GameItem? {
        val matching = group.copies.filter { copy ->
            (options.source == null || copy.source == options.source) &&
                (options.includeFamily || !copy.familyShared) &&
                matchesOptionFilters(copy, options)
        }
        if (matching.isEmpty()) return null
        return matching.minWith(
            compareByDescending<GameItem> { it.game.playtimeForever }
                .thenByDescending { it.source.isSteam && !it.familyShared }
                .thenByDescending { it.source.isSteam }
                .thenByDescending { it.steamAppId != null }
                .thenByDescending { it.game.playtimeKnown }
                .thenBy { it.appId },
        )
    }

    private fun matchesOptionFilters(item: GameItem, options: RecommendationOptions): Boolean {
        if (options.mode == RecommendationMode.UNPLAYED &&
            (!item.game.playtimeKnown || item.game.playtimeForever > 0 || item.playing)
        ) {
            return false
        }
        if (options.mode == RecommendationMode.IN_PROGRESS && item.game.playtimeForever <= 0 && !item.playing) {
            return false
        }
        if (options.length != null && !options.length.matches(item)) return false
        if (options.linuxOrDeckFriendly) {
            if (!item.source.isPcPlatform()) return false
            val deckGood = item.deck == DeckCompat.VERIFIED || item.deck == DeckCompat.PLAYABLE
            val linuxGood = item.linuxNative ||
                item.protonTier == ProtonTier.PLATINUM ||
                item.protonTier == ProtonTier.GOLD
            if (!deckGood && !linuxGood) return false
        }
        return true
    }

    private fun LibrarySource.isPcPlatform(): Boolean =
        this != LibrarySource.PLAYSTATION && this != LibrarySource.NINTENDO_SWITCH

    // endregion

    // region User preference signals & feature profiles

    private data class PreferenceSignal(
        val weight: Double,
        val confidence: Double,
        val explicit: Boolean,
    )

    private fun computePreferenceSignal(group: CanonicalGame, neutralRating: Double): PreferenceSignal {
        val rating = group.bestRating
        if (rating != null) {
            val w = if (rating >= neutralRating) {
                (rating - neutralRating) / (GameRating.MAX - neutralRating)
            } else {
                -((neutralRating - rating) / (neutralRating - GameRating.MIN))
            }
            val recencyBoost = if (group.maxPlaytime2Weeks > 0 && w > 0) 1.12 else 1.0
            return PreferenceSignal(
                weight = w.coerceIn(-1.0, 1.0),
                confidence = (1.0 * recencyBoost).coerceAtMost(1.15),
                explicit = true,
            )
        }

        // Implicit signals when not explicitly rated.
        if (group.anyDropped) {
            val w = if (group.maxPlaytimeMinutes >= 120) -0.55 else -0.35
            return PreferenceSignal(weight = w, confidence = 0.65, explicit = false)
        }

        val hours = group.maxPlaytimeMinutes / 60.0
        val recencyMultiplier = if (group.maxPlaytime2Weeks > 0) 1.2 else 1.0
        if (group.anyFinished || group.anyBeaten) {
            val playtimeBonus = if (hours > 0) 0.15 * min(1.0, ln(1.0 + hours) / ln(61.0)) else 0.0
            return PreferenceSignal(
                weight = (0.52 + playtimeBonus).coerceAtMost(0.68),
                confidence = 0.65 * recencyMultiplier,
                explicit = false,
            )
        }

        if (hours >= 5.0) {
            val w = 0.18 + 0.34 * min(1.0, ln(1.0 + hours) / ln(101.0))
            return PreferenceSignal(
                weight = w.coerceAtMost(0.52),
                confidence = 0.55 * recencyMultiplier,
                explicit = false,
            )
        }

        if (group.maxPlaytime2Weeks > 0 && hours >= 1.0) {
            return PreferenceSignal(weight = 0.25, confidence = 0.45, explicit = false)
        }

        if (group.listHits.isNotEmpty()) {
            return PreferenceSignal(weight = 0.22, confidence = 0.30, explicit = false)
        }

        return PreferenceSignal(weight = 0.0, confidence = 0.0, explicit = false)
    }

    private fun computeTagIdf(groups: List<CanonicalGame>): Map<Int, Double> {
        val df = HashMap<Int, Int>()
        var withTags = 0
        for (g in groups) {
            if (g.tagIds.isEmpty()) continue
            withTags++
            for (tagId in g.tagIds.distinct()) {
                df[tagId] = (df[tagId] ?: 0) + 1
            }
        }
        val denomBase = max(1, withTags).toDouble()
        return df.mapValues { (_, count) ->
            ln((denomBase + 1.0) / (count + 1.0)) + 0.5
        }
    }

    /** L2-normalized IDF + position-decayed tag vector (Steam lists more relevant tags earlier). */
    private fun buildTagVector(tagIds: List<Int>, idf: Map<Int, Double>): Map<Int, Double> {
        if (tagIds.isEmpty()) return emptyMap()
        val raw = HashMap<Int, Double>(tagIds.size * 2)
        tagIds.forEachIndexed { index, tagId ->
            if (tagId in raw) return@forEachIndexed
            val posDecay = 1.0 / (1.0 + 0.08 * index)
            raw[tagId] = (idf[tagId] ?: 1.0) * posDecay
        }
        return normalizeVector(raw)
    }

    private fun normalizeVector(vec: Map<Int, Double>): Map<Int, Double> {
        var normSq = 0.0
        for (v in vec.values) normSq += v * v
        if (normSq <= 1e-12) return emptyMap()
        val inv = 1.0 / sqrt(normSq)
        return vec.mapValues { (_, v) -> v * inv }
    }

    private fun dot(a: Map<Int, Double>, b: Map<Int, Double>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val (small, large) = if (a.size <= b.size) a to b else b to a
        var sum = 0.0
        for ((k, v) in small) {
            val other = large[k]
            if (other != null) sum += v * other
        }
        return sum
    }

    private data class StudioAffinity(
        val displayName: String,
        val shrunkScore: Double,
        val avgRating: Double?,
        val count: Int,
    )

    private fun aggregateStudioAffinity(
        groups: List<CanonicalGame>,
        signals: Map<CanonicalGame, PreferenceSignal>,
        extractor: (CanonicalGame) -> List<String>,
    ): Map<String, StudioAffinity> {
        class Acc(var display: String, var sum: Double = 0.0, var absSum: Double = 0.0, var count: Int = 0, val ratings: MutableList<Double> = mutableListOf())
        val map = HashMap<String, Acc>()
        for (group in groups) {
            val sig = signals.getValue(group)
            if (sig.weight == 0.0) continue
            val contribution = sig.weight * sig.confidence
            for (studio in extractor(group)) {
                val key = studio.lowercase(Locale.ROOT)
                val acc = map.getOrPut(key) { Acc(studio) }
                acc.sum += contribution
                acc.absSum += abs(contribution)
                acc.count += 1
                group.bestRating?.let { acc.ratings += it }
            }
        }
        return map.mapValues { (_, acc) ->
            // Shrink toward 0 so 2 loved games outrank 1 loved game, while 1 loved game still contributes meaningfully.
            val shrunk = (acc.sum / (acc.absSum + 0.85)).coerceIn(-1.0, 1.0)
            StudioAffinity(
                displayName = acc.display,
                shrunkScore = shrunk,
                avgRating = acc.ratings.takeIf { it.isNotEmpty() }?.average(),
                count = acc.count,
            )
        }
    }

    private fun aggregateModeAffinity(
        groups: List<CanonicalGame>,
        signals: Map<CanonicalGame, PreferenceSignal>,
    ): Map<PlayerModeFilter, Double> {
        val sums = HashMap<PlayerModeFilter, Double>()
        val weights = HashMap<PlayerModeFilter, Double>()
        for (group in groups) {
            val sig = signals.getValue(group)
            if (sig.weight == 0.0 || group.playerModes.isEmpty()) continue
            val contrib = sig.weight * sig.confidence
            for (mode in group.playerModes) {
                sums[mode] = (sums[mode] ?: 0.0) + contrib
                weights[mode] = (weights[mode] ?: 0.0) + abs(contrib)
            }
        }
        return sums.mapValues { (mode, sum) ->
            (sum / ((weights[mode] ?: 0.0) + 1.5)).coerceIn(-0.5, 0.5)
        }
    }

    private fun aggregateControllerAffinity(
        groups: List<CanonicalGame>,
        signals: Map<CanonicalGame, PreferenceSignal>,
    ): Double {
        var sum = 0.0
        var total = 0.0
        for (group in groups) {
            val sig = signals.getValue(group)
            if (sig.weight == 0.0 || !group.fullController) continue
            val contrib = sig.weight * sig.confidence
            sum += contrib
            total += abs(contrib)
        }
        return if (total > 0.0) (sum / (total + 2.0)).coerceIn(-0.3, 0.3) else 0.0
    }

    private data class LengthProfile(val meanLog: Double, val stdLog: Double, val preferredHours: Double)

    private fun buildLengthProfile(
        positives: List<CanonicalGame>,
        signals: Map<CanonicalGame, PreferenceSignal>,
    ): LengthProfile? {
        val samples = positives.mapNotNull { g ->
            val h = g.beatHours?.takeIf { it > 0.25 } ?: return@mapNotNull null
            val sig = signals.getValue(g)
            ln(h) to (sig.weight * sig.confidence)
        }
        if (samples.size < 2) return null
        val totalW = samples.sumOf { it.second }
        if (totalW <= 0.0) return null
        val mean = samples.sumOf { it.first * it.second } / totalW
        val variance = samples.sumOf { (it.first - mean) * (it.first - mean) * it.second } / totalW
        val std = sqrt(variance).coerceIn(0.65, 1.5)
        return LengthProfile(mean, std, exp(mean))
    }

    private data class EraProfile(val meanYear: Double, val stdYear: Double)

    private fun buildEraProfile(
        positives: List<CanonicalGame>,
        signals: Map<CanonicalGame, PreferenceSignal>,
    ): EraProfile? {
        val samples = positives.mapNotNull { g ->
            val y = g.releaseYear?.takeIf { it in 1980..2100 } ?: return@mapNotNull null
            val sig = signals.getValue(g)
            y.toDouble() to (sig.weight * sig.confidence)
        }
        if (samples.size < 3) return null
        val totalW = samples.sumOf { it.second }
        if (totalW <= 0.0) return null
        val mean = samples.sumOf { it.first * it.second } / totalW
        val variance = samples.sumOf { (it.first - mean) * (it.first - mean) * it.second } / totalW
        val std = sqrt(variance).coerceIn(4.0, 14.0)
        return EraProfile(mean, std)
    }

    // endregion

    // region Candidate scoring & explainability

    private data class ScoredCandidate(
        val group: CanonicalGame,
        val recommendation: GameRecommendation,
    )

    private fun scoreCandidate(
        group: CanonicalGame,
        chosen: GameItem,
        signaledGames: List<CanonicalGame>,
        signaledBySeries: Map<String, List<CanonicalGame>>,
        signals: Map<CanonicalGame, PreferenceSignal>,
        tagVectors: Map<CanonicalGame, Map<Int, Double>>,
        normalizedTagProfile: Map<Int, Double>,
        shrunkTagProfile: Map<Int, Double>,
        tagNames: Map<Int, String>,
        devStats: Map<String, StudioAffinity>,
        pubStats: Map<String, StudioAffinity>,
        modeAffinity: Map<PlayerModeFilter, Double>,
        controllerAffinity: Double,
        lengthProfile: LengthProfile?,
        eraProfile: EraProfile?,
        playsOnDeck: Boolean,
        playsOnLinux: Boolean,
        tasteStrength: Double,
        options: RecommendationOptions,
    ): ScoredCandidate {
        val candidateVec = tagVectors.getValue(group)
        val reasonsWithScore = mutableListOf<Pair<Double, RecommendationReason>>()

        // 1. Item-to-Item k-NN similarity against signaled games (captures multi-genre tastes!).
        val posNeighbors = mutableListOf<Triple<Double, Double, CanonicalGame>>() // weightedImpact, sim, neighbor
        val negNeighbors = mutableListOf<Pair<Double, Double>>() // weightedImpact, sim
        for (other in signaledGames) {
            if (other === group) continue
            val sig = signals.getValue(other)
            val sim = itemSimilarity(group, other, candidateVec, tagVectors.getValue(other))
            if (sim < 0.16) continue
            val impact = sim * sig.weight * sig.confidence
            if (impact > 0.0) {
                posNeighbors += Triple(impact, sim, other)
            } else {
                negNeighbors += (-impact) to sim
            }
        }
        posNeighbors.sortByDescending { it.first }
        negNeighbors.sortByDescending { it.first }

        val topPos = posNeighbors.take(3)
        val knnPos = if (topPos.isEmpty()) 0.0 else {
            val weights = listOf(1.0, 0.55, 0.30)
            var num = 0.0
            var den = 0.0
            topPos.forEachIndexed { idx, (impact, _, _) ->
                val w = weights[idx]
                num += impact * w
                den += w
            }
            // Scale so a strong ~0.55–0.75 cosine neighbor reaches ~0.8–1.0.
            (num / den * 1.45).coerceIn(0.0, 1.0)
        }
        val knnNeg = if (negNeighbors.isEmpty()) 0.0 else {
            (negNeighbors.take(2).sumOf { it.first } / 1.5 * 1.2).coerceIn(0.0, 0.75)
        }
        val knnScore = (knnPos - knnNeg * 0.7).coerceIn(-1.0, 1.0)

        val explainNeighbors = topPos
            .filter { (_, sim, other) -> sim >= 0.24 && (other.bestRating == null || other.bestRating >= 7.0) }
            .sortedWith(compareByDescending<Triple<Double, Double, CanonicalGame>> { it.third.bestRating != null }.thenByDescending { it.first })
            .take(2)
            .map { (_, _, other) ->
                SimilarGameRef(other.representative.appId, other.representative.name, other.bestRating)
            }
        if (explainNeighbors.isNotEmpty() && knnScore > 0.18) {
            reasonsWithScore += (knnScore * 1.15) to RecommendationReason.SimilarGames(explainNeighbors)
        }

        // 2. Tag profile similarity (signed cosine against overall user taste vector).
        val tagProfileScore = if (candidateVec.isNotEmpty() && normalizedTagProfile.isNotEmpty()) {
            (dot(candidateVec, normalizedTagProfile) * 1.6).coerceIn(-1.0, 1.0)
        } else {
            0.0
        }
        val matchedTags = candidateVec.entries
            .asSequence()
            .mapNotNull { (tagId, candWeight) ->
                val prof = shrunkTagProfile[tagId] ?: return@mapNotNull null
                val name = tagNames[tagId] ?: return@mapNotNull null
                if (prof <= 0.08) return@mapNotNull null
                name to (prof * candWeight)
            }
            .sortedByDescending { it.second }
            .take(3)
            .map { it.first }
            .toList()
        if (matchedTags.isNotEmpty() && tagProfileScore > 0.14) {
            reasonsWithScore += (tagProfileScore * 0.85) to RecommendationReason.FavoriteTags(matchedTags)
        }

        // 3. Developer & publisher affinity.
        val matchedDev = group.developerKeys.mapNotNull { devStats[it] }.maxByOrNull { it.shrunkScore }
        val matchedPub = group.publisherKeys.mapNotNull { pubStats[it] }.maxByOrNull { it.shrunkScore }
        val devScore = matchedDev?.shrunkScore ?: 0.0
        val pubScore = matchedPub?.shrunkScore ?: 0.0
        val studioScore = when {
            matchedDev != null && matchedPub != null -> (devScore * 0.75 + pubScore * 0.25).coerceIn(-1.0, 1.0)
            matchedDev != null -> devScore
            matchedPub != null -> pubScore * 0.55
            else -> 0.0
        }
        if (matchedDev != null && matchedDev.shrunkScore > 0.20) {
            reasonsWithScore += (matchedDev.shrunkScore * 0.95) to RecommendationReason.FavoriteDeveloper(
                matchedDev.displayName,
                matchedDev.avgRating,
            )
        } else if (matchedPub != null && matchedPub.shrunkScore > 0.26) {
            reasonsWithScore += (matchedPub.shrunkScore * 0.65) to RecommendationReason.FavoritePublisher(
                matchedPub.displayName,
                matchedPub.avgRating,
            )
        }

        // 4. Series / franchise affinity.
        val seriesMatch = findSeriesAffinity(group, signaledBySeries, signals)
        val seriesScore = seriesMatch?.first ?: 0.0
        if (seriesMatch != null && seriesMatch.first > 0.20) {
            val ref = seriesMatch.second
            reasonsWithScore += (seriesScore * 1.1) to RecommendationReason.SameSeries(
                ref.representative.name,
                ref.bestRating,
            )
        }

        // 5. Community review quality (Bayesian-smoothed Steam or HLTB score).
        val reviewQuality = computeReviewQuality(group)
        if (group.reviewPercent != null && group.reviewPercent >= 82 && (group.reviewCount ?: 0) >= 50) {
            val weight = if (tasteStrength < 0.3) 0.85 else 0.50
            reasonsWithScore += (reviewQuality * weight) to RecommendationReason.AcclaimedReviews(
                percent = group.reviewPercent,
                reviewCount = group.reviewCount,
                fromSteam = true,
            )
        } else if (group.reviewPercent == null && group.hltbReviewScore != null && group.hltbReviewScore >= 80) {
            val weight = if (tasteStrength < 0.3) 0.75 else 0.42
            reasonsWithScore += (reviewQuality * weight) to RecommendationReason.AcclaimedReviews(
                percent = group.hltbReviewScore,
                reviewCount = null,
                fromSteam = false,
            )
        }

        // 6. Preferred completion length fit (evaluated on the selected copy).
        val chosenBeatHours = chosen.beatHours
        val lengthScore = if (lengthProfile != null && chosenBeatHours != null && chosenBeatHours > 0.25) {
            val diff = (ln(chosenBeatHours) - lengthProfile.meanLog) / lengthProfile.stdLog
            val gauss = exp(-0.5 * diff * diff)
            // Center slightly so very mismatched length nudges slightly down and sweet-spot boosts.
            (gauss * 1.25 - 0.25).coerceIn(-0.35, 1.0)
        } else {
            0.0
        }
        if (lengthScore > 0.55 && chosenBeatHours != null) {
            reasonsWithScore += (lengthScore * 0.48) to RecommendationReason.PreferredLength(chosenBeatHours)
        }

        // 7. Player modes & controller fit.
        val modeScore = if (group.playerModes.isNotEmpty()) {
            val avg = group.playerModes.mapNotNull { modeAffinity[it] }.takeIf { it.isNotEmpty() }?.average() ?: 0.0
            (avg + if (group.fullController) controllerAffinity * 0.5 else 0.0).coerceIn(-0.5, 0.5)
        } else {
            if (group.fullController) controllerAffinity * 0.5 else 0.0
        }

        // 8. Release era fit.
        val eraScore = if (eraProfile != null && group.releaseYear != null) {
            val diff = (group.releaseYear - eraProfile.meanYear) / eraProfile.stdYear
            (exp(-0.5 * diff * diff) * 0.4 - 0.1).coerceIn(-0.2, 0.3)
        } else {
            0.0
        }

        // 9. Platform / Deck / Linux compatibility.
        val compatScore = computeCompatibilityScore(chosen, playsOnDeck, playsOnLinux, options.linuxOrDeckFriendly)
        if ((playsOnDeck || playsOnLinux || options.linuxOrDeckFriendly) && compatScore >= 0.70) {
            reasonsWithScore += (compatScore * 0.52) to RecommendationReason.GreatCompatibility(
                deckVerified = chosen.deck == DeckCompat.VERIFIED,
                linuxNative = chosen.linuxNative,
                protonTier = chosen.protonTier,
            )
        }

        // 10. Custom list membership & priority rank.
        val topListHit = group.listHits.firstOrNull()
        val listScore = if (topListHit != null) {
            val rankFactor = 1.0 / (1.0 + 0.18 * (topListHit.rank - 1))
            (0.45 + 0.55 * rankFactor).coerceIn(0.45, 1.0)
        } else {
            0.0
        }
        if (topListHit != null) {
            reasonsWithScore += (listScore * 0.90) to RecommendationReason.InCustomList(topListHit.listName, topListHit.rank)
        }

        // 11. In-progress momentum (close to finishing or recently played, evaluated on the selected copy).
        val progressScore = computeProgressMomentum(chosen)
        val pct = chosen.progress?.takeIf { it > 0f }?.let { (it * 100f).roundToInt() }
        if (progressScore > 0.35 && chosen.game.playtimeForever > 0 && pct != null && pct in 1..99) {
            reasonsWithScore += (progressScore * 0.80) to RecommendationReason.CloseToFinishing(pct, chosen.remainingHours)
        }

        // Adaptive blending based on how rich the user's taste profile is.
        val wTaste = tasteStrength
        val wCompat = if (playsOnDeck || playsOnLinux || options.linuxOrDeckFriendly) 0.08 else 0.02
        val wProgress = if (options.mode == RecommendationMode.IN_PROGRESS) 0.16 else 0.06
        val wList = 0.09 + 0.15 * (1.0 - wTaste)
        val wReview = 0.14 + 0.38 * (1.0 - wTaste)

        val tasteComposite =
            knnScore * 0.38 +
                tagProfileScore * 0.24 +
                studioScore * 0.14 +
                seriesScore * 0.12 +
                lengthScore * 0.06 +
                modeScore * 0.04 +
                eraScore * 0.02

        // For games without Steam tags (e.g., unmatched Switch/PS exclusives), don't unfairly zero out their taste weight:
        // lean more on available signals (reviews, series, lists, length).
        val hasMetadata = group.tagIds.isNotEmpty() || group.developers.isNotEmpty()
        val effectiveTasteWeight = if (hasMetadata) 0.68 * wTaste else 0.25 * wTaste
        val rawScore =
            tasteComposite * effectiveTasteWeight +
                reviewQuality * (if (hasMetadata) wReview else wReview + 0.25 * wTaste) +
                listScore * wList +
                compatScore * wCompat +
                progressScore * wProgress

        val maxPossible = effectiveTasteWeight * 0.65 + (if (hasMetadata) wReview else wReview + 0.25 * wTaste) * 0.90 +
            wList * 0.50 + wCompat + wProgress * 0.40
        val normalized = if (maxPossible > 0.0) rawScore / maxPossible else 0.0
        val matchPercent = calibrateMatchPercent(normalized)

        val topReasons = reasonsWithScore
            .sortedByDescending { it.first }
            .distinctBy { it.second::class }
            .take(3)
            .map { it.second }

        return ScoredCandidate(
            group = group,
            recommendation = GameRecommendation(
                item = chosen,
                matchPercent = matchPercent,
                score = rawScore,
                reasons = topReasons,
            ),
        )
    }

    private fun itemSimilarity(
        a: CanonicalGame,
        b: CanonicalGame,
        vecA: Map<Int, Double>,
        vecB: Map<Int, Double>,
    ): Double {
        val tagSim = dot(vecA, vecB)
        val devMatch = if (a.developerKeys.isNotEmpty() && b.developerKeys.isNotEmpty() &&
            a.developerKeys.any { it in b.developerKeys }
        ) 1.0 else 0.0
        val pubMatch = if (a.publisherKeys.isNotEmpty() && b.publisherKeys.isNotEmpty() &&
            a.publisherKeys.any { it in b.publisherKeys }
        ) 1.0 else 0.0
        val modeSim = if (a.playerModes.isNotEmpty() && b.playerModes.isNotEmpty()) {
            var inter = 0
            for (m in a.playerModes) if (m in b.playerModes) inter++
            val union = a.playerModes.size + b.playerModes.size - inter
            if (union > 0) inter.toDouble() / union else 0.0
        } else {
            0.0
        }
        return if (vecA.isNotEmpty() && vecB.isNotEmpty()) {
            tagSim * 0.76 + devMatch * 0.14 + pubMatch * 0.04 + modeSim * 0.06
        } else {
            devMatch * 0.60 + pubMatch * 0.20 + modeSim * 0.20
        }
    }

    private fun findSeriesAffinity(
        candidate: CanonicalGame,
        signaledBySeries: Map<String, List<CanonicalGame>>,
        signals: Map<CanonicalGame, PreferenceSignal>,
    ): Pair<Double, CanonicalGame>? {
        val key = candidate.seriesKey ?: return null
        val matches = signaledBySeries[key] ?: return null
        val multiWord = ' ' in key
        var best: Pair<Double, CanonicalGame>? = null
        for (other in matches) {
            if (other === candidate) continue
            val sig = signals.getValue(other)

            // Guard single-word series stems with corroborating developer/publisher or shared tags.
            if (!multiWord) {
                val sharedStudio = candidate.developerKeys.any { it in other.developerKeys } ||
                    candidate.publisherKeys.any { it in other.publisherKeys }
                if (!sharedStudio) {
                    var sharedTags = 0
                    for (tag in candidate.tagIdSet) {
                        if (tag in other.tagIdSet && ++sharedTags >= 2) break
                    }
                    if (sharedTags < 2) continue
                }
            }

            val score = (sig.weight * sig.confidence).coerceIn(-0.85, 1.0)
            if (best == null || abs(score) > abs(best.first)) {
                best = score to other
            }
        }
        return best
    }

    private fun computeReviewQuality(group: CanonicalGame): Double {
        val steamPct = group.reviewPercent
        if (steamPct != null) {
            val count = (group.reviewCount ?: 0).coerceAtLeast(0).toDouble()
            // Bayesian shrink toward 74% with prior weight 50 reviews.
            val smoothed = (steamPct * count + 74.0 * 50.0) / (count + 50.0)
            return ((smoothed - 68.0) / 28.0).coerceIn(-0.6, 1.0)
        }
        val hltbScore = group.hltbReviewScore
        if (hltbScore != null) {
            return ((hltbScore - 68.0) / 28.0).coerceIn(-0.5, 0.85)
        }
        return 0.0
    }

    private fun computeCompatibilityScore(
        item: GameItem,
        playsOnDeck: Boolean,
        playsOnLinux: Boolean,
        requested: Boolean,
    ): Double {
        if (!item.source.isPcPlatform()) return 0.0
        val deckScore = when (item.deck) {
            DeckCompat.VERIFIED -> 1.0
            DeckCompat.PLAYABLE -> 0.45
            DeckCompat.UNKNOWN -> 0.0
            DeckCompat.UNSUPPORTED -> if (playsOnDeck || requested) -0.80 else -0.15
        }
        val linuxScore = when {
            item.linuxNative -> 1.0
            item.protonTier == ProtonTier.PLATINUM -> 0.90
            item.protonTier == ProtonTier.GOLD -> 0.65
            item.protonTier == ProtonTier.SILVER -> 0.15
            item.protonTier == ProtonTier.BRONZE -> -0.45
            item.protonTier == ProtonTier.BORKED -> if (playsOnLinux || requested) -1.0 else -0.35
            else -> 0.0
        }
        return when {
            playsOnDeck && playsOnLinux -> (deckScore * 0.55 + linuxScore * 0.45)
            playsOnDeck -> (deckScore * 0.75 + linuxScore * 0.25)
            playsOnLinux -> (linuxScore * 0.75 + deckScore * 0.25)
            else -> max(deckScore, linuxScore) * 0.5 + min(deckScore, linuxScore) * 0.5
        }.coerceIn(-1.0, 1.0)
    }

    private fun computeProgressMomentum(item: GameItem): Double {
        if (!item.game.playtimeKnown || item.game.playtimeForever <= 0) return 0.0
        val progress = item.progress?.toDouble()
        val remaining = item.remainingHours
        val recentBoost = if (item.game.playtime2Weeks > 0) 0.25 else 0.0
        val progScore = when {
            progress != null && progress in 0.35..0.98 -> 0.45 + 0.55 * progress
            remaining != null && remaining in 0.5..6.0 -> 0.70
            item.game.playtimeForever >= 60 -> 0.30
            else -> 0.10
        }
        return (progScore + recentBoost).coerceIn(0.0, 1.0)
    }

    private fun calibrateMatchPercent(normalized: Double): Int {
        // Logistic-like smooth curve mapping normalized ~[-0.4, +1.2] into intuitive [25, 99].
        val sigmoid = 1.0 / (1.0 + exp(-2.8 * (normalized - 0.22)))
        return (28.0 + sigmoid * 71.0).roundToInt().coerceIn(25, 99)
    }

    // endregion

    // region Diversity-aware re-ranking

    /** Soft MMR re-ranking so the top results aren't dominated by one franchise or studio. */
    private fun selectDiverse(
        candidates: List<ScoredCandidate>,
        tagVectors: Map<CanonicalGame, Map<Int, Double>>,
        limit: Int,
    ): List<GameRecommendation> {
        val window = 60
        val effectiveLimit = min(limit, candidates.size)
        // At most `effectiveLimit` removals happen within the top `window` items, so no candidate past `effectiveLimit + window` can enter the window.
        val cap = if (effectiveLimit >= candidates.size - window) candidates.size else effectiveLimit + window
        val remaining = candidates.sortedByDescending { it.recommendation.score }
            .take(cap)
            .toMutableList()
        val maxOverlaps = ArrayList<Double>(remaining.size).apply { repeat(remaining.size) { add(0.0) } }
        val selected = ArrayList<GameRecommendation>(effectiveLimit)
        val seriesCounts = HashMap<String, Int>()
        val devCounts = HashMap<String, Int>()

        while (selected.size < limit && remaining.isNotEmpty()) {
            var bestIdx = 0
            var bestAdjusted = Double.NEGATIVE_INFINITY
            val inspectCount = min(remaining.size, window)
            for (i in 0 until inspectCount) {
                val cand = remaining[i]
                var penalty = 0.0
                cand.group.seriesKey?.let { sk ->
                    val seen = seriesCounts[sk] ?: 0
                    if (seen > 0) penalty += 0.14 * seen
                }
                cand.group.primaryDeveloperKey?.let { primaryDev ->
                    val seen = devCounts[primaryDev] ?: 0
                    if (seen > 0) penalty += 0.06 * seen
                }
                val overlap = maxOverlaps[i]
                if (overlap > 0.82) penalty += (overlap - 0.82) * 0.35
                val adjusted = cand.recommendation.score - penalty
                if (adjusted > bestAdjusted) {
                    bestAdjusted = adjusted
                    bestIdx = i
                }
            }
            val picked = remaining.removeAt(bestIdx)
            maxOverlaps.removeAt(bestIdx)
            selected += picked.recommendation
            picked.group.seriesKey?.let { sk -> seriesCounts[sk] = (seriesCounts[sk] ?: 0) + 1 }
            picked.group.primaryDeveloperKey?.let { d -> devCounts[d] = (devCounts[d] ?: 0) + 1 }

            val pickedVec = tagVectors[picked.group].orEmpty()
            if (pickedVec.isNotEmpty()) {
                for (i in remaining.indices) {
                    val candVec = tagVectors[remaining[i].group].orEmpty()
                    if (candVec.isNotEmpty()) {
                        val sim = dot(candVec, pickedVec)
                        if (sim > maxOverlaps[i]) maxOverlaps[i] = sim
                    }
                }
            }
        }

        return selected
    }

    // endregion

    // region Series key helper

    internal fun extractSeriesKey(name: String): String? {
        val cleaned = name
            .replace(PAREN_NOTE, " ")
            .replace('’', '\'')
            .trim()
        val beforeSubtitle = when {
            ':' in cleaned -> cleaned.substringBefore(':').trim()
            " - " in cleaned -> cleaned.substringBefore(" - ").trim()
            " – " in cleaned -> cleaned.substringBefore(" – ").trim()
            else -> cleaned
        }
        val base = TextNormalizer.normalize(beforeSubtitle)
            .replace(EDITION_SUFFIX, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .replace(TRAILING_SEQUEL, "")
            .trim()
        if (base.replace(" ", "").length < 5) return null
        if (base in GENERIC_SERIES_WORDS) return null
        return base
    }

    // endregion
}
