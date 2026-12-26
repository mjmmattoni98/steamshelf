package dev.steamshelf.data.achievements

import dev.steamshelf.data.CacheStore
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.server.AchievementDetailsResponse
import dev.steamshelf.data.server.AchievementsOverview
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.ServerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.IOException

/** Uniform read surface for achievement cards in Android whether standalone (Steam API) or server-linked. */
interface AchievementSource {
    val summaries: StateFlow<Map<Int, GameAchievementSummary>>
    val stats: StateFlow<AchievementStats>
    val milestones: StateFlow<List<AchievementMilestone>>
    val syncing: StateFlow<Boolean>

    suspend fun refresh(force: Boolean = false)
    suspend fun details(appId: Int, force: Boolean = false): GameAchievementDetails?
}

class LocalAchievementSource(
    private val tracker: AchievementTracker,
    private val games: suspend () -> List<OwnedGame>,
    private val autoEnabled: () -> Boolean = { true },
) : AchievementSource {
    override val summaries: StateFlow<Map<Int, GameAchievementSummary>> get() = tracker.summaries
    override val stats: StateFlow<AchievementStats> get() = tracker.stats
    override val milestones: StateFlow<List<AchievementMilestone>> get() = tracker.milestones
    override val syncing: StateFlow<Boolean> get() = tracker.syncing

    override suspend fun refresh(force: Boolean) {
        tracker.load()
        if (force || (autoEnabled() && tracker.summaries.value.isEmpty())) {
            tracker.sync(games(), force = force)
        }
    }

    override suspend fun details(appId: Int, force: Boolean): GameAchievementDetails? {
        tracker.load()
        return tracker.ensureDetails(appId, games(), force = force)
    }
}

class RemoteAchievementSource(
    private val connection: suspend () -> ServerConnection?,
    private val api: ServerApi,
    private val cache: CacheStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : AchievementSource {
    @Serializable
    private data class CachedState(
        val overview: AchievementsOverview = AchievementsOverview(),
        val details: Map<Int, GameAchievementDetails> = emptyMap(),
    )

    private val _summaries = MutableStateFlow<Map<Int, GameAchievementSummary>>(emptyMap())
    override val summaries: StateFlow<Map<Int, GameAchievementSummary>> = _summaries.asStateFlow()
    private val _stats = MutableStateFlow(AchievementStats())
    override val stats: StateFlow<AchievementStats> = _stats.asStateFlow()
    private val _milestones = MutableStateFlow<List<AchievementMilestone>>(emptyList())
    override val milestones: StateFlow<List<AchievementMilestone>> = _milestones.asStateFlow()
    private val _syncing = MutableStateFlow(false)
    override val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val lock = Mutex()
    private var loaded = false
    private val detailsMap = LinkedHashMap<Int, GameAchievementDetails>()
    @Volatile private var lastPullAt: Long = 0L

    private suspend fun ensureLoaded() = lock.withLock {
        if (loaded) return@withLock
        val saved = cache.read(FILE, CachedState.serializer())
        if (saved != null) applyOverview(saved.overview)
        saved?.details?.let { detailsMap.putAll(it) }
        loaded = true
    }

    override suspend fun refresh(force: Boolean) {
        ensureLoaded()
        val conn = connection() ?: return
        val now = clock()
        if (!force && now - lastPullAt < 30_000L && _summaries.value.isNotEmpty()) return
        _syncing.value = true
        try {
            val overview = try {
                api.achievements(conn, forceSync = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // Offline: keep cached summaries on screen. Still trigger a best-effort server sync later.
                return
            }
            lock.withLock {
                applyOverview(overview)
                lastPullAt = now
                persistLocked()
            }
        } finally {
            _syncing.value = false
        }
    }

    override suspend fun details(appId: Int, force: Boolean): GameAchievementDetails? {
        ensureLoaded()
        val conn = connection() ?: return detailsMap[appId]
        if (!force && detailsMap.containsKey(appId)) {
            val cachedAt = detailsMap[appId]?.loadedAt ?: 0L
            if (clock() - cachedAt < 10 * 60_000L) return detailsMap[appId]
        }
        return try {
            val details = api.achievementDetails(conn, appId, force)
            lock.withLock {
                detailsMap[appId] = details
                while (detailsMap.size > MAX_CACHED_DETAILS) detailsMap.remove(detailsMap.keys.first())
                persistLocked()
            }
            details
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            detailsMap[appId]
        }
    }

    private fun applyOverview(overview: AchievementsOverview) {
        _summaries.value = overview.summaries.associateBy { it.appId }
        _stats.value = overview.stats
        _milestones.value = overview.milestones
    }

    private suspend fun persistLocked() {
        runCatching {
            cache.write(
                FILE,
                CachedState.serializer(),
                CachedState(AchievementsOverview(_summaries.value.values.toList(), _stats.value, _milestones.value), detailsMap.toMap()),
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    private companion object {
        const val FILE = "remote-achievements.json"
        const val MAX_CACHED_DETAILS = 256
    }
}
