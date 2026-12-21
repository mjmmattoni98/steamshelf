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

    private class ModelCacheEntry(
        val items: List<GameItem>,
        val tagNames: Map<Int, String>,
        val lists: List<GameList>,
        val model: LibraryModel,
    )

    private val cacheLock = Any()
    private val resultCache = ArrayDeque<ResultCacheEntry>(MAX_RESULT_CACHE)
    private val modelCache = ArrayDeque<ModelCacheEntry>(MAX_MODEL_CACHE)
    private const val MAX_RESULT_CACHE = 16
    private const val MAX_MODEL_CACHE = 2
    private const val MAX_SIGNALED_NEIGHBORS = 160

    private const val MAX_SERIES_KEY_CACHE = 8_192
    private const val NO_SERIES_KEY = "\u0000"
    private val seriesKeyCache = object : LinkedHashMap<String, String>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_SERIES_KEY_CACHE
    }

    /** Sparse L2-normalized tag vector keyed by dense tag indices [0 until numTags], sorted ascending. */
    private class TagVec(val ids: IntArray, val weights: DoubleArray) {
        val size: Int get() = ids.size
        fun isEmpty(): Boolean = ids.isEmpty()
        fun isNotEmpty(): Boolean = ids.isNotEmpty()

        companion object {
            val EMPTY = TagVec(IntArray(0), DoubleArray(0))
        }
    }

    private class TagPosting(val sigIndices: IntArray, val sigWeights: DoubleArray)

    private class KnnScratch(size: Int) {
        val seenStamp = IntArray(size)
        val tagDot = DoubleArray(size)
        val devHit = BooleanArray(size)
        val pubHit = BooleanArray(size)
        val touched = IntArray(size)
        var stamp = 0
    }

    private class LibraryModel(
        val canonicalGroups: List<CanonicalGame>,
        val signals: Array<PreferenceSignal>,
        val tagVectors: Array<TagVec>,
        val numDevs: Int,
        val normalizedTagProfile: DoubleArray,
        val shrunkTagProfile: DoubleArray,
        val tagNamesByDense: Array<String?>,
        val devStats: Array<StudioAffinity?>,
        val pubStats: Array<StudioAffinity?>,
        val modeAffinity: DoubleArray,
        val modeHasAffinity: BooleanArray,
        val controllerAffinity: Double,
        val lengthProfile: LengthProfile?,
        val eraProfile: EraProfile?,
        val playsOnDeck: Boolean,
        val playsOnLinux: Boolean,
        val tasteStrength: Double,
        val profile: TasteProfile,
        val quickRateCandidates: List<GameItem>,
        val signaledGames: Array<CanonicalGame>,
        val signaledProducts: DoubleArray,
        val signaledModeMasks: IntArray,
        val signaledHasTags: BooleanArray,
        val signaledDevIds: Array<IntArray>,
        val signaledPubIds: Array<IntArray>,
        val untaggedSignaled: IntArray,
        val tagPostings: Array<TagPosting?>,
        val devPostings: Array<IntArray?>,
        val pubPostings: Array<IntArray?>,
        val signaledBySeries: Map<String, List<CanonicalGame>>,
    )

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
        val model = getOrBuildModel(items, tagNames, lists)
        val computed = if (model == null) {
            emptyRecommendationResult()
        } else {
            scoreForOptions(model, options)
        }
        synchronized(cacheLock) {
            if (resultCache.size >= MAX_RESULT_CACHE) resultCache.removeFirst()
            resultCache.addLast(ResultCacheEntry(items, tagNames, lists, options, computed))
        }
        return computed
    }

    private fun emptyRecommendationResult(): RecommendationResult = RecommendationResult(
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

    private fun getOrBuildModel(
        items: List<GameItem>,
        tagNames: Map<Int, String>,
        lists: List<GameList>,
    ): LibraryModel? {
        synchronized(cacheLock) {
            modelCache.firstOrNull {
                it.items === items && it.tagNames === tagNames && it.lists === lists
            }?.let { return it.model }
        }
        val built = buildLibraryModel(items, tagNames, lists) ?: return null
        synchronized(cacheLock) {
            if (modelCache.size >= MAX_MODEL_CACHE) modelCache.removeFirst()
            modelCache.addLast(ModelCacheEntry(items, tagNames, lists, built))
        }
        return built
    }

    private fun buildLibraryModel(
        items: List<GameItem>,
        tagNames: Map<Int, String>,
        lists: List<GameList>,
    ): LibraryModel? {
        val visible = items.filterNot { it.hidden }
        if (visible.isEmpty()) return null

        val listMembership = buildListMembership(lists, visible.mapTo(HashSet(visible.size * 2)) { it.appId })
        val devKeyToId = HashMap<String, Int>()
        val pubKeyToId = HashMap<String, Int>()
        val canonicalGroups = groupCanonicalGames(visible, listMembership, devKeyToId, pubKeyToId)
        val groupCount = canonicalGroups.size
        val numDevs = devKeyToId.size
        val numPubs = pubKeyToId.size

        // Detect Deck/Linux usage from the user's actual play history.
        val playsOnDeck = visible.any { it.game.playtimeDeck >= 30 }
        val playsOnLinux = visible.any { it.game.playtimeLinux >= 30 }

        // User rating baseline (Bayesian shrunk toward 6.2 and clamped to [5.5, 7.0] so high-only raters keep positive signals).
        var ratedCount = 0
        var ratingSum = 0.0
        for (g in canonicalGroups) {
            g.bestRating?.let {
                ratedCount++
                ratingSum += it
            }
        }
        val averageRating = if (ratedCount > 0) ratingSum / ratedCount else null
        val neutralRating = if (ratedCount > 0) {
            ((6.2 * 4.0 + ratingSum) / (4.0 + ratedCount)).coerceIn(5.5, 7.0)
        } else {
            6.2
        }

        // Assign preference weight in [-1.0, +1.0] to each canonical game.
        val signals = Array(groupCount) { idx -> computePreferenceSignal(canonicalGroups[idx], neutralRating) }

        val positiveGames = ArrayList<CanonicalGame>()
        var negativeCount = 0
        var implicitPositiveCount = 0
        for (idx in 0 until groupCount) {
            val sig = signals[idx]
            if (sig.weight > 0.05) {
                positiveGames.add(canonicalGroups[idx])
                if (!sig.explicit) implicitPositiveCount++
            } else if (sig.weight < -0.05) {
                negativeCount++
            }
        }

        // Assign dense indices [0 until numTags] to all Steam tag IDs present in the library and compute IDF.
        val tagIdToDense = HashMap<Int, Int>(512)
        val denseToTagIdList = ArrayList<Int>(512)
        val dfList = ArrayList<Int>(512)
        var withTags = 0
        val seenTagStamp = ArrayList<Int>(512)
        for (gIdx in 0 until groupCount) {
            val tagIds = canonicalGroups[gIdx].tagIds
            if (tagIds.isEmpty()) continue
            withTags++
            val stamp = gIdx + 1
            for (rawId in tagIds) {
                val dense = tagIdToDense.getOrPut(rawId) {
                    val next = denseToTagIdList.size
                    denseToTagIdList.add(rawId)
                    dfList.add(0)
                    seenTagStamp.add(0)
                    next
                }
                if (seenTagStamp[dense] != stamp) {
                    seenTagStamp[dense] = stamp
                    dfList[dense] = dfList[dense] + 1
                }
            }
        }
        val numTags = denseToTagIdList.size
        val denomBase = max(1, withTags).toDouble()
        val idf = DoubleArray(numTags) { d ->
            ln((denomBase + 1.0) / (dfList[d] + 1.0)) + 0.5
        }
        val tagNamesByDense = Array<String?>(numTags) { d -> tagNames[denseToTagIdList[d]] }

        // Build sorted primitive L2-normalized tag vectors for every canonical game.
        val tagVectors = Array(groupCount) { gIdx ->
            buildTagVector(canonicalGroups[gIdx].tagIds, tagIdToDense, idf)
        }

        // Build user tag centroid and signed per-tag affinity over dense tag indices.
        val tagWeights = DoubleArray(numTags)
        val tagEvidence = DoubleArray(numTags)
        for (gIdx in 0 until groupCount) {
            val sig = signals[gIdx]
            if (sig.weight == 0.0) continue
            val vec = tagVectors[gIdx]
            if (vec.isEmpty()) continue
            val factor = sig.weight * sig.confidence
            val absFactor = abs(factor)
            val ids = vec.ids
            val ws = vec.weights
            for (i in ids.indices) {
                val d = ids[i]
                tagWeights[d] += factor * ws[i]
                tagEvidence[d] += absFactor
            }
        }
        val shrunkTagProfile = DoubleArray(numTags)
        var profNormSq = 0.0
        for (d in 0 until numTags) {
            val ev = tagEvidence[d]
            if (ev == 0.0) continue
            val damped = tagWeights[d] * (ev / (ev + 0.65))
            if (abs(damped) > 1e-6) {
                shrunkTagProfile[d] = damped
                profNormSq += damped * damped
            }
        }
        val normalizedTagProfile = DoubleArray(numTags)
        if (profNormSq > 1e-12) {
            val inv = 1.0 / sqrt(profNormSq)
            for (d in 0 until numTags) {
                val v = shrunkTagProfile[d]
                if (v != 0.0) normalizedTagProfile[d] = v * inv
            }
        }

        // Developer and publisher affinities (dense arrays).
        val devStats = aggregateStudioAffinity(canonicalGroups, signals, numDevs, devKeyToId) { it.developers }
        val pubStats = aggregateStudioAffinity(canonicalGroups, signals, numPubs, pubKeyToId) { it.publishers }

        // Player mode and controller affinities.
        val modeCount = PlayerModeFilter.entries.size
        val modeAffinity = DoubleArray(modeCount)
        val modeHasAffinity = BooleanArray(modeCount)
        aggregateModeAffinity(canonicalGroups, signals, modeAffinity, modeHasAffinity)
        val controllerAffinity = aggregateControllerAffinity(canonicalGroups, signals)

        // Preferred completion length (log-hours distribution from positively signaled games).
        val lengthProfile = buildLengthProfile(positiveGames, signals)

        // Preferred release era (year distribution from positively signaled games).
        val eraProfile = buildEraProfile(positiveGames, signals)

        // Taste strength determines how much we lean on learned tastes vs community quality & lists.
        val tasteStrength = (
            ratedCount * 0.22 +
                implicitPositiveCount * 0.06 +
                negativeCount * 0.05
            ).coerceIn(0.0, 1.0)

        // Build top tags & studios for the TasteProfile summary.
        val topTagCandidates = ArrayList<FavoriteTag>()
        for (d in 0 until numTags) {
            val score = shrunkTagProfile[d]
            val name = tagNamesByDense[d]
            if (score > 0.0 && name != null) {
                topTagCandidates.add(FavoriteTag(denseToTagIdList[d], name, score))
            }
        }
        topTagCandidates.sortByDescending { it.score }
        val topTags = if (topTagCandidates.size <= 8) topTagCandidates else topTagCandidates.subList(0, 8).toList()

        val topDevCandidates = ArrayList<StudioAffinity>()
        for (st in devStats) {
            if (st != null && st.shrunkScore > 0.12) topDevCandidates.add(st)
        }
        topDevCandidates.sortWith(compareByDescending<StudioAffinity> { it.shrunkScore }.thenByDescending { it.count })
        val topDevelopers = topDevCandidates.take(5).map { FavoriteStudio(it.displayName, it.avgRating, it.count) }

        val profile = TasteProfile(
            ratedCount = ratedCount,
            averageRating = averageRating,
            positiveSignalCount = positiveGames.size,
            negativeSignalCount = negativeCount,
            topTags = topTags,
            topDevelopers = topDevelopers,
            preferredLengthHours = lengthProfile?.preferredHours,
            playsOnDeck = playsOnDeck,
            playsOnLinux = playsOnLinux,
            usesRatings = ratedCount > 0,
            usesPlaytimeFallback = ratedCount == 0 && (positiveGames.isNotEmpty() || negativeCount > 0),
        )

        // Quick-rate candidates: played/finished/dropped canonical games that have not been rated yet.
        val quickRateCandidates = canonicalGroups
            .asSequence()
            .filter { it.bestRating == null && it.isQuickRateWorthy() }
            .map { it to it.representative.name.lowercase(Locale.ROOT) }
            .sortedWith(
                compareByDescending<Pair<CanonicalGame, String>> { it.first.anyFinished }
                    .thenByDescending { it.first.anyBeaten }
                    .thenByDescending { it.first.maxPlaytime2Weeks > 0 }
                    .thenByDescending { it.first.anyDropped }
                    .thenByDescending { it.first.maxPlaytimeMinutes }
                    .thenBy { it.second },
            )
            .take(8)
            .map { it.first.quickRateRepresentative() }
            .toList()

        val allSignaled = canonicalGroups.filter { abs(signals[it.index].weight) >= 0.05 }
        val signaledBySeries = HashMap<String, MutableList<CanonicalGame>>()
        for (group in allSignaled) {
            val key = group.seriesKey ?: continue
            if (abs(signals[group.index].weight) >= 0.10) {
                signaledBySeries.getOrPut(key) { mutableListOf() } += group
            }
        }
        // Bound k-NN neighbor scan to the strongest preference signals so large libraries avoid O(N^2) blowups.
        val signaledList = if (allSignaled.size <= MAX_SIGNALED_NEIGHBORS) {
            allSignaled
        } else {
            allSignaled.sortedByDescending { group ->
                val s = signals[group.index]
                abs(s.weight) * s.confidence
            }.take(MAX_SIGNALED_NEIGHBORS)
        }

        val sigCount = signaledList.size
        val signaledGames = signaledList.toTypedArray()
        val signaledProducts = DoubleArray(sigCount) { s ->
            val sig = signals[signaledGames[s].index]
            sig.weight * sig.confidence
        }
        val signaledModeMasks = IntArray(sigCount) { s -> signaledGames[s].modeMask }
        val signaledHasTags = BooleanArray(sigCount) { s -> tagVectors[signaledGames[s].index].isNotEmpty() }
        val signaledDevIds = Array(sigCount) { s -> signaledGames[s].devIds }
        val signaledPubIds = Array(sigCount) { s -> signaledGames[s].pubIds }

        val untaggedList = ArrayList<Int>()
        val tagPostingCounts = IntArray(numTags)
        val devPostingCounts = IntArray(numDevs)
        val pubPostingCounts = IntArray(numPubs)
        for (s in 0 until sigCount) {
            val g = signaledGames[s]
            val vec = tagVectors[g.index]
            if (vec.isEmpty()) {
                untaggedList.add(s)
            } else {
                for (d in vec.ids) tagPostingCounts[d]++
            }
            for (devId in g.devIds) devPostingCounts[devId]++
            for (pubId in g.pubIds) pubPostingCounts[pubId]++
        }

        val tagPostings = Array<TagPosting?>(numTags) { d ->
            val cnt = tagPostingCounts[d]
            if (cnt == 0) null else TagPosting(IntArray(cnt), DoubleArray(cnt))
        }
        val tagWritePos = IntArray(numTags)
        val devPostings = Array<IntArray?>(numDevs) { d ->
            val cnt = devPostingCounts[d]
            if (cnt == 0) null else IntArray(cnt)
        }
        val devWritePos = IntArray(numDevs)
        val pubPostings = Array<IntArray?>(numPubs) { p ->
            val cnt = pubPostingCounts[p]
            if (cnt == 0) null else IntArray(cnt)
        }
        val pubWritePos = IntArray(numPubs)

        for (s in 0 until sigCount) {
            val g = signaledGames[s]
            val vec = tagVectors[g.index]
            val ids = vec.ids
            val ws = vec.weights
            for (i in ids.indices) {
                val d = ids[i]
                val posting = tagPostings[d]!!
                val pos = tagWritePos[d]++
                posting.sigIndices[pos] = s
                posting.sigWeights[pos] = ws[i]
            }
            for (devId in g.devIds) {
                devPostings[devId]!![devWritePos[devId]++] = s
            }
            for (pubId in g.pubIds) {
                pubPostings[pubId]!![pubWritePos[pubId]++] = s
            }
        }

        val untaggedSignaled = IntArray(untaggedList.size) { untaggedList[it] }

        return LibraryModel(
            canonicalGroups = canonicalGroups,
            signals = signals,
            tagVectors = tagVectors,
            numDevs = numDevs,
            normalizedTagProfile = normalizedTagProfile,
            shrunkTagProfile = shrunkTagProfile,
            tagNamesByDense = tagNamesByDense,
            devStats = devStats,
            pubStats = pubStats,
            modeAffinity = modeAffinity,
            modeHasAffinity = modeHasAffinity,
            controllerAffinity = controllerAffinity,
            lengthProfile = lengthProfile,
            eraProfile = eraProfile,
            playsOnDeck = playsOnDeck,
            playsOnLinux = playsOnLinux,
            tasteStrength = tasteStrength,
            profile = profile,
            quickRateCandidates = quickRateCandidates,
            signaledGames = signaledGames,
            signaledProducts = signaledProducts,
            signaledModeMasks = signaledModeMasks,
            signaledHasTags = signaledHasTags,
            signaledDevIds = signaledDevIds,
            signaledPubIds = signaledPubIds,
            untaggedSignaled = untaggedSignaled,
            tagPostings = tagPostings,
            devPostings = devPostings,
            pubPostings = pubPostings,
            signaledBySeries = signaledBySeries,
        )
    }

    private fun scoreForOptions(model: LibraryModel, options: RecommendationOptions): RecommendationResult {
        // Filter eligible candidate canonical games and pick the best copy per game matching all options.
        val candidates = ArrayList<Pair<CanonicalGame, GameItem>>()
        for (group in model.canonicalGroups) {
            if (!isEligibleCandidate(group, options.mode)) continue
            val chosen = chooseCopyForOptions(group, options) ?: continue
            candidates.add(group to chosen)
        }

        if (candidates.isEmpty()) {
            return RecommendationResult(
                profile = model.profile,
                recommendations = emptyList(),
                quickRateCandidates = model.quickRateCandidates,
                totalEligible = 0,
            )
        }

        val scratch = KnnScratch(model.signaledGames.size)
        val scored = ArrayList<ScoredCandidate>(candidates.size)
        for ((group, chosen) in candidates) {
            scored.add(scoreCandidate(model, group, chosen, options, scratch))
        }

        val reranked = selectDiverse(scored, model.tagVectors, model.numDevs, options.limit.coerceAtLeast(1))

        return RecommendationResult(
            profile = model.profile,
            recommendations = reranked,
            quickRateCandidates = model.quickRateCandidates,
            totalEligible = candidates.size,
        )
    }

    // region Canonical grouping & deduplication

    private data class ListHit(val listName: String, val rank: Int)

    private fun buildListMembership(lists: List<GameList>, visibleIds: Set<Int>): Map<Int, List<ListHit>> {
        if (lists.isEmpty()) return emptyMap()
        val map = HashMap<Int, MutableList<ListHit>>()
        for (list in lists) {
            var rank = 0
            for (appId in list.appIds) {
                if (appId in visibleIds) {
                    rank++
                    map.getOrPut(appId) { mutableListOf() } += ListHit(list.name, rank)
                }
            }
        }
        return map
    }

    private class CanonicalGame(
        val index: Int,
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
        val devIds: IntArray,
        val pubIds: IntArray,
        val primaryDevId: Int,
        val modeMask: Int,
        val fullController: Boolean,
        val releaseYear: Int?,
        val reviewPercent: Int?,
        val reviewCount: Int?,
        val hltbReviewScore: Int?,
        val listHits: List<ListHit>,
        val seriesKey: String?,
    ) {
        fun isQuickRateWorthy(): Boolean =
            anyFinished || anyBeaten || anyDropped || anyPlaying || maxPlaytimeMinutes >= 120 || maxPlaytime2Weeks > 0

        fun quickRateRepresentative(): GameItem = if (copies.size == 1) copies[0] else copies.maxWith(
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
        devKeyToId: HashMap<String, Int>,
        pubKeyToId: HashMap<String, Int>,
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

        val bySteamId = HashMap<Int, Int>(n * 2)
        val byNormName = HashMap<String, Int>(n * 2)
        visible.forEachIndexed { idx, item ->
            item.steamAppId?.let { sid ->
                val prev = bySteamId.putIfAbsent(sid, idx)
                if (prev != null) union(prev, idx)
            }
            val norm = if (item.customTitle.isNullOrBlank()) item.searchKey else TextNormalizer.normalize(item.name)
            if (norm.isNotEmpty()) {
                val prev = byNormName.putIfAbsent(norm, idx)
                if (prev != null) union(prev, idx)
            }
        }

        val buckets = LinkedHashMap<Int, MutableList<GameItem>>(n * 4 / 3 + 1)
        visible.forEachIndexed { idx, item ->
            buckets.getOrPut(find(idx)) { ArrayList(1) } += item
        }

        val result = ArrayList<CanonicalGame>(buckets.size)
        var groupIdx = 0
        for (copies in buckets.values) {
            val rep = if (copies.size == 1) copies[0] else pickBestRepresentative(copies)
            val bestStore = if (copies.size == 1) {
                rep.store?.takeIf { it.found }
            } else {
                copies.mapNotNull { it.store?.takeIf { s -> s.found } }
                    .maxByOrNull { it.tagIds.size + it.developers.size }
            }
            val bestHltb = if (copies.size == 1) {
                rep.hltb?.takeIf { it.found }
            } else {
                copies.mapNotNull { it.hltb?.takeIf { h -> h.found } }
                    .maxByOrNull { it.mainCount + it.plusCount + it.completionistCount }
            }

            var anyFinished = false
            var anyBeaten = false
            var anyRawDropped = false
            var anyPlaying = false
            var bestRating: Double? = null
            var maxPlaytime = Int.MIN_VALUE
            var maxRecent = Int.MIN_VALUE
            var anyKnown = false
            var fullController = false
            var year: Int? = null
            var beatHours: Double? = rep.beatHours
            for (c in copies) {
                if (c.status == PlayStatus.FINISHED) anyFinished = true
                if (c.beaten) anyBeaten = true
                if (c.dropped) anyRawDropped = true
                if (c.playing) anyPlaying = true
                c.rating?.let { r ->
                    val currentBest = bestRating
                    if (currentBest == null || r > currentBest) bestRating = r
                }
                if (c.game.playtimeForever > maxPlaytime) maxPlaytime = c.game.playtimeForever
                if (c.game.playtime2Weeks > maxRecent) maxRecent = c.game.playtime2Weeks
                if (c.game.playtimeKnown) anyKnown = true
                if (beatHours == null && c.beatHours != null) beatHours = c.beatHours
                if (!fullController && c.store?.controllerCategoryIds?.contains(FULL_CONTROLLER_CATEGORY) == true) {
                    fullController = true
                }
                if (year == null && c.releaseYear != null) year = c.releaseYear
            }
            val anyDropped = !anyFinished && !anyBeaten && anyRawDropped
            val tagIds = bestStore?.tagIds.orEmpty()
            val devs = normalizeStudios(bestStore?.developers)
            val pubs = normalizeStudios(bestStore?.publishers)
            val devIds = internStudios(devs, devKeyToId)
            val pubIds = internStudios(pubs, pubKeyToId)
            val primaryDevId = if (devIds.isNotEmpty()) devIds[0] else -1
            var modeMask = 0
            for (mode in PlayerModeFilter.entries) {
                if (copies.any { mode.matches(it) }) {
                    modeMask = modeMask or (1 shl mode.ordinal)
                }
            }
            val resolvedYear = year ?: bestHltb?.releaseYear?.takeIf { it > 0 }
            val reviewPercent = bestStore?.reviewPercent
            val reviewCount = bestStore?.reviewCount
            val hltbReview = bestHltb?.reviewScore?.takeIf { it > 0 }
            val hits = if (listMembership.isEmpty()) {
                emptyList()
            } else if (copies.size == 1) {
                listMembership[rep.appId]?.let { list ->
                    if (list.size <= 1) list else list.sortedWith(compareBy<ListHit> { it.rank }.thenBy { it.listName })
                }.orEmpty()
            } else {
                copies.flatMap { listMembership[it.appId].orEmpty() }
                    .sortedWith(compareBy<ListHit> { it.rank }.thenBy { it.listName })
            }

            result.add(
                CanonicalGame(
                    index = groupIdx++,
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
                    devIds = devIds,
                    pubIds = pubIds,
                    primaryDevId = primaryDevId,
                    modeMask = modeMask,
                    fullController = fullController,
                    releaseYear = resolvedYear,
                    reviewPercent = reviewPercent,
                    reviewCount = reviewCount,
                    hltbReviewScore = hltbReview,
                    listHits = hits,
                    seriesKey = extractSeriesKey(rep.name),
                ),
            )
        }
        return result
    }

    private fun normalizeStudios(raw: List<String>?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        if (raw.size == 1) {
            val trimmed = raw[0].trim()
            return if (trimmed.isEmpty()) emptyList() else listOf(trimmed)
        }
        val out = ArrayList<String>(raw.size)
        for (s in raw) {
            val trimmed = s.trim()
            if (trimmed.isNotEmpty() && trimmed !in out) out.add(trimmed)
        }
        return out
    }

    private fun internStudios(studios: List<String>, table: HashMap<String, Int>): IntArray {
        if (studios.isEmpty()) return EMPTY_INT_ARRAY
        if (studios.size == 1) {
            val key = studios[0].lowercase(Locale.ROOT)
            val id = table.getOrPut(key) { table.size }
            return intArrayOf(id)
        }
        val tmp = IntArray(studios.size)
        var count = 0
        for (s in studios) {
            val key = s.lowercase(Locale.ROOT)
            val id = table.getOrPut(key) { table.size }
            var dup = false
            for (j in 0 until count) {
                if (tmp[j] == id) {
                    dup = true
                    break
                }
            }
            if (!dup) tmp[count++] = id
        }
        return if (count == tmp.size) tmp else tmp.copyOf(count)
    }

    private val EMPTY_INT_ARRAY = IntArray(0)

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
        if (group.copies.size == 1) {
            val copy = group.copies[0]
            return if ((options.source == null || copy.source == options.source) &&
                (options.includeFamily || !copy.familyShared) &&
                matchesOptionFilters(copy, options)
            ) copy else null
        }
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

    /** L2-normalized IDF + position-decayed tag vector sorted by dense tag index. */
    private fun buildTagVector(
        tagIds: List<Int>,
        tagIdToDense: HashMap<Int, Int>,
        idf: DoubleArray,
    ): TagVec {
        val rawSize = tagIds.size
        if (rawSize == 0) return TagVec.EMPTY
        val ids = IntArray(rawSize)
        val weights = DoubleArray(rawSize)
        var count = 0
        var normSq = 0.0
        for (index in 0 until rawSize) {
            val dense = tagIdToDense[tagIds[index]] ?: continue
            // Preserve first-occurrence position decay on duplicate tags, maintaining ascending dense order via insertion.
            var dup = false
            var insertPos = count
            for (j in 0 until count) {
                val existing = ids[j]
                if (existing == dense) {
                    dup = true
                    break
                }
                if (existing > dense) {
                    insertPos = j
                    break
                }
            }
            if (dup) continue
            val posDecay = 1.0 / (1.0 + 0.08 * index)
            val w = idf[dense] * posDecay
            if (insertPos < count) {
                System.arraycopy(ids, insertPos, ids, insertPos + 1, count - insertPos)
                System.arraycopy(weights, insertPos, weights, insertPos + 1, count - insertPos)
            }
            ids[insertPos] = dense
            weights[insertPos] = w
            count++
            normSq += w * w
        }
        if (count == 0 || normSq <= 1e-12) return TagVec.EMPTY
        val inv = 1.0 / sqrt(normSq)
        val finalIds = if (count == rawSize) ids else ids.copyOf(count)
        val finalWeights = if (count == rawSize) weights else weights.copyOf(count)
        for (i in 0 until count) {
            finalWeights[i] *= inv
        }
        return TagVec(finalIds, finalWeights)
    }

    private fun dot(a: TagVec, b: TagVec): Double {
        val aIds = a.ids
        val bIds = b.ids
        val aLen = aIds.size
        val bLen = bIds.size
        if (aLen == 0 || bLen == 0) return 0.0
        val aW = a.weights
        val bW = b.weights
        var i = 0
        var j = 0
        var sum = 0.0
        while (i < aLen && j < bLen) {
            val ai = aIds[i]
            val bj = bIds[j]
            when {
                ai == bj -> {
                    sum += aW[i] * bW[j]
                    i++
                    j++
                }
                ai < bj -> i++
                else -> j++
            }
        }
        return sum
    }

    private fun hasIntOverlap(a: IntArray, b: IntArray): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        for (x in a) {
            for (y in b) {
                if (x == y) return true
            }
        }
        return false
    }

    private fun hasAtLeastTwoSharedTags(a: TagVec, b: TagVec): Boolean {
        val aIds = a.ids
        val bIds = b.ids
        val aLen = aIds.size
        val bLen = bIds.size
        if (aLen < 2 || bLen < 2) return false
        var i = 0
        var j = 0
        var shared = 0
        while (i < aLen && j < bLen) {
            val ai = aIds[i]
            val bj = bIds[j]
            when {
                ai == bj -> {
                    if (++shared >= 2) return true
                    i++
                    j++
                }
                ai < bj -> i++
                else -> j++
            }
        }
        return false
    }

    private data class StudioAffinity(
        val displayName: String,
        val shrunkScore: Double,
        val avgRating: Double?,
        val count: Int,
    )

    private fun aggregateStudioAffinity(
        groups: List<CanonicalGame>,
        signals: Array<PreferenceSignal>,
        studioCount: Int,
        studioKeyToId: HashMap<String, Int>,
        namesExtractor: (CanonicalGame) -> List<String>,
    ): Array<StudioAffinity?> {
        if (studioCount == 0) return emptyArray()
        val display = arrayOfNulls<String>(studioCount)
        val sum = DoubleArray(studioCount)
        val absSum = DoubleArray(studioCount)
        val count = IntArray(studioCount)
        val ratingSum = DoubleArray(studioCount)
        val ratingCount = IntArray(studioCount)

        for (group in groups) {
            val sig = signals[group.index]
            if (sig.weight == 0.0) continue
            val names = namesExtractor(group)
            if (names.isEmpty()) continue
            val contribution = sig.weight * sig.confidence
            val absContrib = abs(contribution)
            val rating = group.bestRating
            for (studio in names) {
                val id = studioKeyToId[studio.lowercase(Locale.ROOT)] ?: continue
                if (display[id] == null) display[id] = studio
                sum[id] += contribution
                absSum[id] += absContrib
                count[id]++
                if (rating != null) {
                    ratingSum[id] += rating
                    ratingCount[id]++
                }
            }
        }

        return Array(studioCount) { id ->
            val disp = display[id] ?: return@Array null
            val shrunk = (sum[id] / (absSum[id] + 0.85)).coerceIn(-1.0, 1.0)
            val rc = ratingCount[id]
            StudioAffinity(
                displayName = disp,
                shrunkScore = shrunk,
                avgRating = if (rc > 0) ratingSum[id] / rc else null,
                count = count[id],
            )
        }
    }

    private fun aggregateModeAffinity(
        groups: List<CanonicalGame>,
        signals: Array<PreferenceSignal>,
        outAffinity: DoubleArray,
        outHasAffinity: BooleanArray,
    ) {
        val sums = DoubleArray(outAffinity.size)
        val weights = DoubleArray(outAffinity.size)
        for (group in groups) {
            val sig = signals[group.index]
            var bits = group.modeMask
            if (sig.weight == 0.0 || bits == 0) continue
            val contrib = sig.weight * sig.confidence
            val absContrib = abs(contrib)
            while (bits != 0) {
                val ord = Integer.numberOfTrailingZeros(bits)
                sums[ord] += contrib
                weights[ord] += absContrib
                outHasAffinity[ord] = true
                bits = bits and (bits - 1)
            }
        }
        for (ord in outAffinity.indices) {
            if (outHasAffinity[ord]) {
                outAffinity[ord] = (sums[ord] / (weights[ord] + 1.5)).coerceIn(-0.5, 0.5)
            }
        }
    }

    private fun aggregateControllerAffinity(
        groups: List<CanonicalGame>,
        signals: Array<PreferenceSignal>,
    ): Double {
        var sum = 0.0
        var total = 0.0
        for (group in groups) {
            val sig = signals[group.index]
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
        signals: Array<PreferenceSignal>,
    ): LengthProfile? {
        val samples = positives.mapNotNull { g ->
            val h = g.beatHours?.takeIf { it > 0.25 } ?: return@mapNotNull null
            val sig = signals[g.index]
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
        signals: Array<PreferenceSignal>,
    ): EraProfile? {
        val samples = positives.mapNotNull { g ->
            val y = g.releaseYear?.takeIf { it in 1980..2100 } ?: return@mapNotNull null
            val sig = signals[g.index]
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
        model: LibraryModel,
        group: CanonicalGame,
        chosen: GameItem,
        options: RecommendationOptions,
        scratch: KnnScratch,
    ): ScoredCandidate {
        val candidateVec = model.tagVectors[group.index]
        val reasonsWithScore = ArrayList<Pair<Double, RecommendationReason>>(6)

        // 1. Item-to-Item k-NN similarity against signaled games using inverted postings & primitive scratch buffers.
        val signaledGames = model.signaledGames
        val sigProducts = model.signaledProducts
        val sigModeMasks = model.signaledModeMasks
        val sigHasTags = model.signaledHasTags
        val candModeMask = group.modeMask

        var posImp0 = -1.0; var posSim0 = 0.0; var posIdx0 = Int.MAX_VALUE
        var posImp1 = -1.0; var posSim1 = 0.0; var posIdx1 = Int.MAX_VALUE
        var posImp2 = -1.0; var posSim2 = 0.0; var posIdx2 = Int.MAX_VALUE
        var posCount = 0

        var negImp0 = -1.0; var negIdx0 = Int.MAX_VALUE
        var negImp1 = -1.0; var negIdx1 = Int.MAX_VALUE
        var negCount = 0

        fun recordNeighbor(s: Int, sim: Double) {
            val impact = sim * sigProducts[s]
            if (impact > 0.0) {
                if (impact > posImp0 || (impact == posImp0 && s < posIdx0)) {
                    posImp2 = posImp1; posSim2 = posSim1; posIdx2 = posIdx1
                    posImp1 = posImp0; posSim1 = posSim0; posIdx1 = posIdx0
                    posImp0 = impact; posSim0 = sim; posIdx0 = s
                    if (posCount < 3) posCount++
                } else if (impact > posImp1 || (impact == posImp1 && s < posIdx1)) {
                    posImp2 = posImp1; posSim2 = posSim1; posIdx2 = posIdx1
                    posImp1 = impact; posSim1 = sim; posIdx1 = s
                    if (posCount < 3) posCount++
                } else if (impact > posImp2 || (impact == posImp2 && s < posIdx2)) {
                    posImp2 = impact; posSim2 = sim; posIdx2 = s
                    if (posCount < 3) posCount++
                }
            } else {
                val neg = -impact
                if (neg > negImp0 || (neg == negImp0 && s < negIdx0)) {
                    negImp1 = negImp0; negIdx1 = negIdx0
                    negImp0 = neg; negIdx0 = s
                    if (negCount < 2) negCount++
                } else if (neg > negImp1 || (neg == negImp1 && s < negIdx1)) {
                    negImp1 = neg; negIdx1 = s
                    if (negCount < 2) negCount++
                }
            }
        }

        if (signaledGames.isNotEmpty()) {
            if (candidateVec.isNotEmpty()) {
                val stamp = ++scratch.stamp
                val seen = scratch.seenStamp
                val tagDot = scratch.tagDot
                val devHit = scratch.devHit
                val pubHit = scratch.pubHit
                val touched = scratch.touched
                var touchedCount = 0

                val cIds = candidateVec.ids
                val cWeights = candidateVec.weights
                val tagPostings = model.tagPostings
                for (i in cIds.indices) {
                    val posting = tagPostings[cIds[i]] ?: continue
                    val cw = cWeights[i]
                    val pIdx = posting.sigIndices
                    val pW = posting.sigWeights
                    for (k in pIdx.indices) {
                        val s = pIdx[k]
                        if (seen[s] != stamp) {
                            seen[s] = stamp
                            tagDot[s] = cw * pW[k]
                            devHit[s] = false
                            pubHit[s] = false
                            touched[touchedCount++] = s
                        } else {
                            tagDot[s] += cw * pW[k]
                        }
                    }
                }
                val devPostings = model.devPostings
                for (devId in group.devIds) {
                    val posting = devPostings[devId] ?: continue
                    for (s in posting) {
                        if (seen[s] != stamp) {
                            seen[s] = stamp
                            tagDot[s] = 0.0
                            devHit[s] = true
                            pubHit[s] = false
                            touched[touchedCount++] = s
                        } else {
                            devHit[s] = true
                        }
                    }
                }
                val pubPostings = model.pubPostings
                for (pubId in group.pubIds) {
                    val posting = pubPostings[pubId] ?: continue
                    for (s in posting) {
                        if (seen[s] != stamp) {
                            seen[s] = stamp
                            tagDot[s] = 0.0
                            devHit[s] = false
                            pubHit[s] = true
                            touched[touchedCount++] = s
                        } else {
                            pubHit[s] = true
                        }
                    }
                }
                if (candModeMask != 0) {
                    for (s in model.untaggedSignaled) {
                        if ((candModeMask and sigModeMasks[s]) != 0 && seen[s] != stamp) {
                            seen[s] = stamp
                            tagDot[s] = 0.0
                            devHit[s] = false
                            pubHit[s] = false
                            touched[touchedCount++] = s
                        }
                    }
                }

                for (t in 0 until touchedCount) {
                    val s = touched[t]
                    if (signaledGames[s] === group) continue
                    val otherMask = sigModeMasks[s]
                    val modeSim = if (candModeMask != 0 && otherMask != 0) {
                        val inter = Integer.bitCount(candModeMask and otherMask)
                        if (inter > 0) inter.toDouble() / Integer.bitCount(candModeMask or otherMask) else 0.0
                    } else {
                        0.0
                    }
                    val sim = if (sigHasTags[s]) {
                        tagDot[s] * 0.76 +
                            (if (devHit[s]) 0.14 else 0.0) +
                            (if (pubHit[s]) 0.04 else 0.0) +
                            modeSim * 0.06
                    } else {
                        (if (devHit[s]) 0.60 else 0.0) +
                            (if (pubHit[s]) 0.20 else 0.0) +
                            modeSim * 0.20
                    }
                    if (sim >= 0.16) recordNeighbor(s, sim)
                }
            } else {
                val sigDevIds = model.signaledDevIds
                val sigPubIds = model.signaledPubIds
                for (s in signaledGames.indices) {
                    if (signaledGames[s] === group) continue
                    val devMatch = if (hasIntOverlap(group.devIds, sigDevIds[s])) 0.60 else 0.0
                    val pubMatch = if (hasIntOverlap(group.pubIds, sigPubIds[s])) 0.20 else 0.0
                    val otherMask = sigModeMasks[s]
                    val modeSim = if (candModeMask != 0 && otherMask != 0) {
                        val inter = Integer.bitCount(candModeMask and otherMask)
                        if (inter > 0) inter.toDouble() / Integer.bitCount(candModeMask or otherMask) else 0.0
                    } else {
                        0.0
                    }
                    val sim = devMatch + pubMatch + modeSim * 0.20
                    if (sim >= 0.16) recordNeighbor(s, sim)
                }
            }
        }

        val knnPos = when (posCount) {
            0 -> 0.0
            1 -> (posImp0 * 1.45).coerceIn(0.0, 1.0)
            2 -> ((posImp0 + posImp1 * 0.55) / 1.55 * 1.45).coerceIn(0.0, 1.0)
            else -> ((posImp0 + posImp1 * 0.55 + posImp2 * 0.30) / 1.85 * 1.45).coerceIn(0.0, 1.0)
        }
        val knnNeg = when (negCount) {
            0 -> 0.0
            1 -> (negImp0 / 1.5 * 1.2).coerceIn(0.0, 0.75)
            else -> ((negImp0 + negImp1) / 1.5 * 1.2).coerceIn(0.0, 0.75)
        }
        val knnScore = (knnPos - knnNeg * 0.7).coerceIn(-1.0, 1.0)

        if (posCount > 0 && knnScore > 0.18) {
            var ratedA: CanonicalGame? = null
            var ratedB: CanonicalGame? = null
            var unratedA: CanonicalGame? = null
            var unratedB: CanonicalGame? = null
            fun acceptExplain(sim: Double, idx: Int) {
                if (sim < 0.24) return
                val other = signaledGames[idx]
                val r = other.bestRating
                if (r != null) {
                    if (r < 7.0) return
                    if (ratedA == null) ratedA = other else if (ratedB == null) ratedB = other
                } else {
                    if (unratedA == null) unratedA = other else if (unratedB == null) unratedB = other
                }
            }
            acceptExplain(posSim0, posIdx0)
            if (posCount >= 2) acceptExplain(posSim1, posIdx1)
            if (posCount >= 3) acceptExplain(posSim2, posIdx2)
            val first = ratedA ?: unratedA
            if (first != null) {
                val second = if (ratedA != null) (ratedB ?: unratedA) else unratedB
                val refs = if (second != null) {
                    listOf(
                        SimilarGameRef(first.representative.appId, first.representative.name, first.bestRating),
                        SimilarGameRef(second.representative.appId, second.representative.name, second.bestRating),
                    )
                } else {
                    listOf(SimilarGameRef(first.representative.appId, first.representative.name, first.bestRating))
                }
                reasonsWithScore += (knnScore * 1.15) to RecommendationReason.SimilarGames(refs)
            }
        }

        // 2. Tag profile similarity (signed cosine against overall user taste vector).
        val tagProfileScore = if (candidateVec.isNotEmpty() && model.normalizedTagProfile.isNotEmpty()) {
            val cIds = candidateVec.ids
            val cWeights = candidateVec.weights
            val normProf = model.normalizedTagProfile
            var dotSum = 0.0
            for (i in cIds.indices) {
                dotSum += cWeights[i] * normProf[cIds[i]]
            }
            (dotSum * 1.6).coerceIn(-1.0, 1.0)
        } else {
            0.0
        }
        if (candidateVec.isNotEmpty() && tagProfileScore > 0.14) {
            val cIds = candidateVec.ids
            val cWeights = candidateVec.weights
            val shrunk = model.shrunkTagProfile
            val names = model.tagNamesByDense
            var n0: String? = null; var s0 = Double.NEGATIVE_INFINITY
            var n1: String? = null; var s1 = Double.NEGATIVE_INFINITY
            var n2: String? = null; var s2 = Double.NEGATIVE_INFINITY
            for (i in cIds.indices) {
                val d = cIds[i]
                val prof = shrunk[d]
                if (prof <= 0.08) continue
                val name = names[d] ?: continue
                val prod = prof * cWeights[i]
                if (prod > s0) {
                    n2 = n1; s2 = s1
                    n1 = n0; s1 = s0
                    n0 = name; s0 = prod
                } else if (prod > s1) {
                    n2 = n1; s2 = s1
                    n1 = name; s1 = prod
                } else if (prod > s2) {
                    n2 = name; s2 = prod
                }
            }
            if (n0 != null) {
                val matchedTags = when {
                    n2 != null -> listOf(n0, n1!!, n2)
                    n1 != null -> listOf(n0, n1)
                    else -> listOf(n0)
                }
                reasonsWithScore += (tagProfileScore * 0.85) to RecommendationReason.FavoriteTags(matchedTags)
            }
        }

        // 3. Developer & publisher affinity.
        var matchedDev: StudioAffinity? = null
        for (devId in group.devIds) {
            val st = model.devStats[devId] ?: continue
            if (matchedDev == null || st.shrunkScore > matchedDev.shrunkScore) matchedDev = st
        }
        var matchedPub: StudioAffinity? = null
        for (pubId in group.pubIds) {
            val st = model.pubStats[pubId] ?: continue
            if (matchedPub == null || st.shrunkScore > matchedPub.shrunkScore) matchedPub = st
        }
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
        val seriesMatch = findSeriesAffinity(group, model)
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
        val tasteStrength = model.tasteStrength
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
        val lengthProfile = model.lengthProfile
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
        var modeSum = 0.0
        var modeCnt = 0
        var bits = group.modeMask
        while (bits != 0) {
            val ord = Integer.numberOfTrailingZeros(bits)
            if (model.modeHasAffinity[ord]) {
                modeSum += model.modeAffinity[ord]
                modeCnt++
            }
            bits = bits and (bits - 1)
        }
        val avgMode = if (modeCnt > 0) modeSum / modeCnt else 0.0
        val modeScore = (avgMode + if (group.fullController) model.controllerAffinity * 0.5 else 0.0).coerceIn(-0.5, 0.5)

        // 8. Release era fit.
        val eraProfile = model.eraProfile
        val eraScore = if (eraProfile != null && group.releaseYear != null) {
            val diff = (group.releaseYear - eraProfile.meanYear) / eraProfile.stdYear
            (exp(-0.5 * diff * diff) * 0.4 - 0.1).coerceIn(-0.2, 0.3)
        } else {
            0.0
        }

        // 9. Platform / Deck / Linux compatibility.
        val playsOnDeck = model.playsOnDeck
        val playsOnLinux = model.playsOnLinux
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

    private fun findSeriesAffinity(
        candidate: CanonicalGame,
        model: LibraryModel,
    ): Pair<Double, CanonicalGame>? {
        val key = candidate.seriesKey ?: return null
        val matches = model.signaledBySeries[key] ?: return null
        val multiWord = ' ' in key
        val candVec = model.tagVectors[candidate.index]
        var best: Pair<Double, CanonicalGame>? = null
        for (other in matches) {
            if (other === candidate) continue
            val sig = model.signals[other.index]

            // Guard single-word series stems with corroborating developer/publisher or shared tags.
            if (!multiWord) {
                val sharedStudio = hasIntOverlap(candidate.devIds, other.devIds) ||
                    hasIntOverlap(candidate.pubIds, other.pubIds)
                if (!sharedStudio && !hasAtLeastTwoSharedTags(candVec, model.tagVectors[other.index])) {
                    continue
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
        tagVectors: Array<TagVec>,
        numDevs: Int,
        limit: Int,
    ): List<GameRecommendation> {
        val window = 60
        val effectiveLimit = min(limit, candidates.size)
        // At most `effectiveLimit` removals happen within the top `window` items, so no candidate past `effectiveLimit + window` can enter the window.
        val cap = if (effectiveLimit >= candidates.size - window) candidates.size else effectiveLimit + window
        val remaining = candidates.sortedByDescending { it.recommendation.score }
            .take(cap)
            .toMutableList()
        val maxOverlaps = DoubleArray(remaining.size)
        val selected = ArrayList<GameRecommendation>(effectiveLimit)
        val seriesCounts = HashMap<String, Int>()
        val devCounts = IntArray(numDevs)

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
                val primaryDevId = cand.group.primaryDevId
                if (primaryDevId >= 0) {
                    val seen = devCounts[primaryDevId]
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
            val tailCount = remaining.size - bestIdx
            if (tailCount > 0) {
                System.arraycopy(maxOverlaps, bestIdx + 1, maxOverlaps, bestIdx, tailCount)
            }
            selected += picked.recommendation
            picked.group.seriesKey?.let { sk -> seriesCounts[sk] = (seriesCounts[sk] ?: 0) + 1 }
            val pickedDevId = picked.group.primaryDevId
            if (pickedDevId >= 0) devCounts[pickedDevId]++

            val pickedVec = tagVectors[picked.group.index]
            if (pickedVec.isNotEmpty()) {
                for (i in remaining.indices) {
                    val candVec = tagVectors[remaining[i].group.index]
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
        synchronized(seriesKeyCache) {
            seriesKeyCache[name]?.let { cached ->
                return if (cached === NO_SERIES_KEY) null else cached
            }
        }
        val computed = computeSeriesKey(name)
        synchronized(seriesKeyCache) {
            seriesKeyCache[name] = computed ?: NO_SERIES_KEY
        }
        return computed
    }

    private fun computeSeriesKey(name: String): String? {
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
