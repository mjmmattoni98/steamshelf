package dev.steamshelf.data.achievements

import dev.steamshelf.data.CacheStore
import dev.steamshelf.data.steam.SteamAchievementsApi
import dev.steamshelf.data.steam.SteamAchievementsException
import dev.steamshelf.data.steam.SteamAchievementsException.Kind
import dev.steamshelf.model.OwnedGame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Tracks Steam achievement schemas, unlock progress, derived stats and historical milestones for both
 * server and Android containers.
 *
 * Cost & rate-limit rules:
 * - Bulk [sync] only considers games with `playtimeForever > 0` (effective total incl. offline minutes).
 * - Unplayed games load schemas only on [ensureDetails], never call `GetPlayerAchievements`, and return
 *   all schema items unachieved.
 * - Schemas are cached [SCHEMA_TTL_MS] (30 days); global percentages refresh with schema fetches or every
 *   [GLOBAL_PERCENT_TTL_MS] (7 days) and are best-effort.
 * - Player unlocks refresh every 6h for games played in the last 14 days and every 24h otherwise; private
 *   games retry at most every 24h unless forced.
 * - At most 3 HTTP requests are in flight at once. A 429 trips a per-pass circuit breaker shared by all
 *   workers; remaining uncompleted games are persisted as a resume cursor for the next [sync].
 *
 * Units: [GameAchievementSummary.checkedAt], [GameAchievementSummary.schemaCheckedAt],
 * [GameAchievementDetails.loadedAt] and [AchievementMilestone.achievedAt] are epoch milliseconds.
 * [AchievementItem.unlockTime], [GameAchievementSummary.lastUnlockTime] and [RarestAchievement.unlockTime]
 * are epoch seconds as returned by Steam.
 */
class AchievementTracker(
    private val api: SteamAchievementsApi,
    private val cache: CacheStore,
    scope: CoroutineScope,
    private val apiKey: suspend () -> String,
    private val steamId: suspend () -> String,
    private val language: () -> String = { "english" },
    private val milestonesEnabled: () -> Set<Int> = { setOf(50, 100) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val steamAppIdResolver: (OwnedGame) -> Int? = { game -> defaultSteamAppId(game) },
) {
    private val _summaries = MutableStateFlow<Map<Int, GameAchievementSummary>>(emptyMap())
    val summaries: StateFlow<Map<Int, GameAchievementSummary>> = _summaries.asStateFlow()

    /** Cached itemized details by local appId (also available synchronously via [detailsOrNull]). */
    private val _details = MutableStateFlow<Map<Int, GameAchievementDetails>>(emptyMap())
    val details: StateFlow<Map<Int, GameAchievementDetails>> = _details.asStateFlow()

    private val _stats = MutableStateFlow(AchievementStats())
    val stats: StateFlow<AchievementStats> = _stats.asStateFlow()

    private val _milestones = MutableStateFlow<List<AchievementMilestone>>(emptyList())
    val milestones: StateFlow<List<AchievementMilestone>> = _milestones.asStateFlow()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val generation = AtomicLong(0L)
    private val stateMutex = Mutex()
    private val loadMutex = Mutex()
    private val syncMutex = Mutex()
    private val httpSemaphore = Semaphore(MAX_CONCURRENCY)

    private val schemas = ConcurrentHashMap<Int, CachedSchema>()
    /** Guarded by [stateMutex]. */
    private val playtimeMinutes = HashMap<Int, Int>()
    /** Guarded by [stateMutex]. */
    private var pendingCursorAppIds: List<Int> = emptyList()
    /** Guarded by [stateMutex]. */
    private var storedMilestones: List<AchievementMilestone> = emptyList()
    /** Guarded by [stateMutex]. */
    private val inFlightDetails = HashMap<String, CompletableDeferred<GameAchievementDetails?>>()

    @Volatile private var loaded = false
    @Volatile private var activeSyncJob: Job? = null

    private val summariesSerializer = MapSerializer(Int.serializer(), GameAchievementSummary.serializer())
    private val schemasSerializer = MapSerializer(Int.serializer(), CachedSchema.serializer())
    private val detailsSerializer = MapSerializer(Int.serializer(), GameAchievementDetails.serializer())

    /** Restores persisted summaries, schemas, details and cursor once; safe to call repeatedly. */
    suspend fun load() {
        loadMutex.withLock {
            if (loaded) return
            val summariesDisk = cache.read(SUMMARIES_FILE, summariesSerializer).orEmpty()
            val schemasDisk = cache.read(SCHEMAS_FILE, schemasSerializer).orEmpty()
            val detailsDisk = cache.read(DETAILS_FILE, detailsSerializer).orEmpty()
            val stateDisk = cache.read(STATE_FILE, PersistedTrackerState.serializer())
            stateMutex.withLock {
                if (!loaded) {
                    _summaries.value = summariesDisk
                    schemas.putAll(schemasDisk)
                    _details.value = detailsDisk
                    if (stateDisk != null) {
                        playtimeMinutes.putAll(stateDisk.playtimeMinutes)
                        pendingCursorAppIds = stateDisk.pendingAppIds
                        storedMilestones = stateDisk.milestones
                    }
                    loaded = true
                    recomputeDerivedLocked()
                }
            }
        }
    }

    private suspend fun ensureLoaded() {
        if (!loaded) load()
    }

    fun detailsOrNull(appId: Int): GameAchievementDetails? = _details.value[appId]

    /**
     * Bulk achievement sync for [games]. Only games with `playtimeForever > 0` and a resolvable positive
     * Steam AppID are included; pass [steamAppIds] (`localAppId -> steamAppId`) to link imported games.
     * [force] bypasses TTLs for planned games, but still respects a resume cursor from an interrupted pass.
     */
    suspend fun sync(
        games: List<OwnedGame>,
        force: Boolean = false,
        steamAppIds: Map<Int, Int> = emptyMap(),
    ): AchievementSyncReport = syncMutex.withLock {
        ensureLoaded()
        val myJob = currentCoroutineContext()[Job]
        activeSyncJob = myJob
        _syncing.value = true
        try {
            syncInternal(games, force, steamAppIds)
        } finally {
            activeSyncJob = null
            _syncing.value = false
        }
    }

    private class SyncTarget(
        val localAppId: Int,
        val steamAppId: Int,
        val gameName: String,
        val game: OwnedGame,
        val sortCheckedAt: Long,
    )

    private suspend fun syncInternal(
        games: List<OwnedGame>,
        force: Boolean,
        steamAppIds: Map<Int, Int>,
    ): AchievementSyncReport {
        val gen = generation.get()
        val now = clock()
        val lang = language()
        val key = apiKey()
        val steamIdValue = steamId()

        stateMutex.withLock {
            if (generation.get() == gen) {
                for (g in games) playtimeMinutes[g.appId] = g.playtimeForever
            }
        }

        val candidates = ArrayList<SyncTarget>()
        val seen = HashSet<Int>()
        for (g in games) {
            if (!seen.add(g.appId)) continue
            val steamIdToQuery = steamAppIds[g.appId]?.takeIf { it > 0 }
                ?: steamAppIdResolver(g)?.takeIf { it > 0 }
                ?: continue
            if (g.playtimeForever <= 0) continue
            val summary = _summaries.value[g.appId]
            candidates.add(
                SyncTarget(
                    localAppId = g.appId,
                    steamAppId = steamIdToQuery,
                    gameName = g.name,
                    game = g,
                    sortCheckedAt = summary?.checkedAt?.takeIf { it > 0L } ?: Long.MIN_VALUE,
                ),
            )
        }

        val priorityComparator = compareBy<SyncTarget> { it.sortCheckedAt }
            .thenByDescending { it.game.lastPlayed }
            .thenBy { it.localAppId }
        val due = candidates.filter { isDueForBulkSync(it, now, force) }.sortedWith(priorityComparator)

        val savedPending: List<Int> = stateMutex.withLock { pendingCursorAppIds.toList() }
        var plan: List<SyncTarget> = due
        var resumedPass = false
        if (savedPending.isNotEmpty()) {
            val rank = savedPending.withIndex().associate { it.value to it.index }
            val pendingTargets = candidates
                .filter { it.localAppId in rank }
                .sortedBy { rank[it.localAppId] ?: Int.MAX_VALUE }
            if (pendingTargets.isNotEmpty()) {
                plan = pendingTargets
                resumedPass = true
            }
        }

        if (plan.isEmpty()) {
            persistState(gen) { if (resumedPass) pendingCursorAppIds else emptyList() }
            return AchievementSyncReport()
        }

        val breaker = AtomicBoolean(false)
        val attempted = AtomicInteger(0)
        val updated = AtomicInteger(0)
        val errors = AtomicInteger(0)
        val privateCount = AtomicInteger(0)
        val finished = AtomicInteger(0)
        val completedIds = ConcurrentHashMap.newKeySet<Int>()
        val queue = ArrayDeque(plan)
        val queueLock = Any()

        try {
            coroutineScope {
                repeat(minOf(MAX_CONCURRENCY, plan.size)) {
                    launch {
                        while (currentCoroutineContext().isActive && generation.get() == gen && !breaker.get()) {
                            val target = synchronized(queue) {
                                if (breaker.get() || generation.get() != gen) null else queue.removeFirstOrNull()
                            } ?: break
                            attempted.incrementAndGet()
                            try {
                                val done = processBulkTarget(
                                    target = target,
                                    gen = gen,
                                    now = now,
                                    lang = lang,
                                    apiKeyValue = key,
                                    steamIdValue = steamIdValue,
                                    force = force,
                                    breaker = breaker,
                                    updated = updated,
                                    errors = errors,
                                    privateCount = privateCount,
                                )
                                if (done) completedIds.add(target.localAppId)
                            } catch (e: CircuitOpenException) {
                                breaker.set(true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                if (generation.get() == gen && !breaker.get()) errors.incrementAndGet()
                            }
                            if (finished.incrementAndGet() % CHECKPOINT_EVERY == 0) {
                                persistState(gen) {
                                    if (breaker.get()) planIdsRemaining(plan, completedIds) else null
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // Persist progress and remaining cursor on cancellation, unless clear() already advanced generation.
            val cancelledByClear = generation.get() != gen
            if (!cancelledByClear) {
                withContext(NonCancellable) {
                    persistState(gen) { planIdsRemaining(plan, completedIds) }
                }
            }
            throw e
        }

        val skippedRateLimit = breaker.get()
        val remaining = if (skippedRateLimit) {
            stateMutex.lock()
            try {
                val list = planIdsRemaining(plan, completedIds)
                list.size
            } finally {
                stateMutex.unlock()
            }
        } else {
            0
        }
        persistState(gen) { if (skippedRateLimit) planIdsRemaining(plan, completedIds) else emptyList() }

        return AchievementSyncReport(
            attempted = attempted.get(),
            updated = updated.get(),
            skippedRateLimit = skippedRateLimit,
            remainingAfterCursor = remaining,
            errors = errors.get(),
            privateCount = privateCount.get(),
        )
    }

    private fun planIdsRemaining(plan: List<SyncTarget>, completedIds: Set<Int>): List<Int> =
        plan.map { it.localAppId }.filter { it !in completedIds }

    private fun isDueForBulkSync(target: SyncTarget, now: Long, force: Boolean): Boolean {
        if (force) return true
        val summary = _summaries.value[target.localAppId] ?: return true
        if (summary.steamAppId != target.steamAppId) return true
        if (summary.privateOrUnavailable) {
            return summary.checkedAt <= 0L || now - summary.checkedAt >= PRIVATE_RETRY_TTL_MS
        }
        val schema = schemas[target.steamAppId]
        if (schema == null || !isSchemaFresh(schema, now, language()) || schema.items.size != summary.total) {
            return true
        }
        if (summary.checkedAt <= 0L) return true
        if (summary.total == 0) return false
        return now - summary.checkedAt >= unlockTtlMs(target.game, now)
    }

    private suspend fun processBulkTarget(
        target: SyncTarget,
        gen: Long,
        now: Long,
        lang: String,
        apiKeyValue: String,
        steamIdValue: String,
        force: Boolean,
        breaker: AtomicBoolean,
        updated: AtomicInteger,
        errors: AtomicInteger,
        privateCount: AtomicInteger,
    ): Boolean {
        if (!canWork(gen, breaker)) return false
        val previous = _summaries.value[target.localAppId]
        val previousDetails = _details.value[target.localAppId]

        val schema = try {
            obtainSchema(target.steamAppId, target.gameName, now, lang, apiKeyValue, force, breaker)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CircuitOpenException) {
            throw e
        } catch (e: SteamAchievementsException) {
            if (e.kind == Kind.RATE_LIMITED) {
                breaker.set(true)
                return false
            }
            if (!canWork(gen, breaker)) return false
            errors.incrementAndGet()
            return false
        }

        if (!canWork(gen, breaker)) return false

        if (schema.items.isEmpty()) {
            commitSummary(
                gen = gen,
                summary = GameAchievementSummary(
                    appId = target.localAppId,
                    steamAppId = target.steamAppId,
                    gameName = schema.gameName.ifBlank { target.gameName },
                    total = 0,
                    unlocked = 0,
                    lastUnlockTime = 0L,
                    checkedAt = now,
                    schemaCheckedAt = schema.fetchedAt,
                    detailsLoaded = false,
                    available = false,
                    privateOrUnavailable = false,
                ),
                details = null,
                removeDetails = true,
            ) ?: return false
            updated.incrementAndGet()
            return true
        }

        val canSkipUnlocks = !force && previous != null && previousDetails != null &&
            !previous.privateOrUnavailable && previous.steamAppId == target.steamAppId &&
            previous.checkedAt > 0L && now - previous.checkedAt < unlockTtlMs(target.game, now)
        if (canSkipUnlocks) {
            val rebuilt = rebuildDetailsFromCached(target.localAppId, target.steamAppId, schema, previousDetails, now)
            val rebuiltLastUnlock = rebuilt.items.asSequence()
                .filter { it.achieved && it.unlockTime > 0L }.maxOfOrNull { it.unlockTime } ?: 0L
            val summary = summaryFor(
                target = target,
                schema = schema,
                unlocked = rebuilt.unlocked,
                lastUnlockTime = rebuiltLastUnlock,
                checkedAt = previous!!.checkedAt,
                privateUnavailable = false,
                gameName = previous.gameName.ifBlank { schema.gameName },
            )
            if (commitSummary(gen, summary, rebuilt, removeDetails = false) == null) return false
            return true
        }

        val unlockResult = try {
            callApi(breaker) { api.playerAchievements(apiKeyValue, steamIdValue, target.steamAppId, lang) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CircuitOpenException) {
            throw e
        } catch (e: SteamAchievementsException) {
            when (e.kind) {
                Kind.RATE_LIMITED -> {
                    breaker.set(true)
                    return false
                }
                Kind.PRIVATE, Kind.NO_DATA -> {
                    val total = schema.items.size
                    val unlocked = if (previous != null && !previous.privateOrUnavailable) previous.unlocked else previous?.unlocked ?: 0
                    val lastUnlock = previous?.lastUnlockTime ?: 0L
                    val summary = GameAchievementSummary(
                        appId = target.localAppId,
                        steamAppId = target.steamAppId,
                        gameName = schema.gameName.ifBlank { previous?.gameName ?: target.gameName },
                        total = total,
                        unlocked = unlocked,
                        lastUnlockTime = lastUnlock,
                        checkedAt = now,
                        schemaCheckedAt = schema.fetchedAt,
                        detailsLoaded = previousDetails != null,
                        available = false,
                        privateOrUnavailable = true,
                    )
                    if (commitSummary(gen, summary, null, removeDetails = false) == null) return false
                    privateCount.incrementAndGet()
                    return true
                }
                else -> {
                    if (canWork(gen, breaker)) errors.incrementAndGet()
                    return false
                }
            }
        }

        val byName = unlockResult.achievements.associateBy { it.apiname }
        val items = schema.items.map { info ->
            val u = byName[info.internalName]
            val achieved = u?.achieved == true
            dev.steamshelf.data.achievements.AchievementItem(
                info = info,
                achieved = achieved,
                unlockTime = if (achieved) u?.unlocktime ?: 0L else 0L,
            )
        }
        val unlocked = items.count { it.achieved }
        val lastUnlock = items.filter { it.achieved }.maxOfOrNull { it.unlockTime } ?: 0L
        val details = GameAchievementDetails(
            appId = target.localAppId,
            steamAppId = target.steamAppId,
            loadedAt = now,
            total = items.size,
            unlocked = unlocked,
            items = items,
        )
        val summary = summaryFor(
            target = target,
            schema = schema,
            unlocked = unlocked,
            lastUnlockTime = lastUnlock,
            checkedAt = now,
            privateUnavailable = false,
            gameName = unlockResult.gameName.ifBlank { detailsName(schema, target.gameName) },
        )
        if (commitSummary(gen, summary, details, removeDetails = false) == null) return false
        updated.incrementAndGet()
        return true
    }

    private fun detailsName(schema: CachedSchema, fallback: String): String =
        schema.gameName.ifBlank { fallback }

    private fun summaryFor(
        target: SyncTarget,
        schema: CachedSchema,
        unlocked: Int,
        lastUnlockTime: Long,
        checkedAt: Long,
        privateUnavailable: Boolean,
        gameName: String,
    ): GameAchievementSummary = GameAchievementSummary(
        appId = target.localAppId,
        steamAppId = target.steamAppId,
        gameName = gameName,
        total = schema.items.size,
        unlocked = unlocked,
        lastUnlockTime = lastUnlockTime,
        checkedAt = checkedAt,
        schemaCheckedAt = schema.fetchedAt,
        detailsLoaded = true,
        available = schema.items.isNotEmpty() && !privateUnavailable,
        privateOrUnavailable = privateUnavailable,
    )

    private fun rebuildDetailsFromCached(
        localAppId: Int,
        steamAppId: Int,
        schema: CachedSchema,
        cached: GameAchievementDetails,
        loadedAt: Long,
        overrideUnachieved: Boolean = false,
    ): GameAchievementDetails {
        val byName = cached.items.associateBy { it.info.internalName }
        val items = schema.items.map { info ->
            val old = byName[info.internalName]
            val achieved = !overrideUnachieved && old?.achieved == true
            AchievementItem(info = info, achieved = achieved, unlockTime = if (achieved) old?.unlockTime ?: 0L else 0L)
        }
        val unlocked = items.count { it.achieved }
        return GameAchievementDetails(
            appId = localAppId,
            steamAppId = steamAppId,
            loadedAt = loadedAt,
            total = items.size,
            unlocked = unlocked,
            items = items,
        )
    }

    /**
     * Loads itemized achievements for one game (keyed by local [appId], querying [steamAppId] override or the
     * linked Steam AppID of the matching [OwnedGame]). Works without an [OwnedGame] when [appId] is a positive
     * Steam AppID. For unplayed games with an [OwnedGame] in [games], no player-unlocks HTTP request is made
     * and all schema items are returned unachieved. Returns null when there is no Steam AppID or no achievements.
     */
    suspend fun ensureDetails(
        appId: Int,
        games: List<OwnedGame>,
        force: Boolean = false,
        steamAppId: Int? = null,
    ): GameAchievementDetails? {
        ensureLoaded()
        val game = games.firstOrNull { it.appId == appId }
        val querySteamAppId = steamAppId?.takeIf { it > 0 }
            ?: game?.let { steamAppIdResolver(it) }?.takeIf { it > 0 }
            ?: (if (appId > 0) appId else null)
            ?: return null

        val key = "$appId:$querySteamAppId"
        val deferred = CompletableDeferred<GameAchievementDetails?>()
        val existing = stateMutex.withLock {
            val current = inFlightDetails[key]
            if (current != null) {
                current
            } else {
                inFlightDetails[key] = deferred
                null
            }
        }
        if (existing != null) return existing.await()

        val gen = generation.get()
        return try {
            val result = ensureDetailsOnce(appId, querySteamAppId, game, force, gen)
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock { inFlightDetails.remove(key, deferred) }
            }
        }
    }

    private suspend fun ensureDetailsOnce(
        appId: Int,
        steamAppId: Int,
        game: OwnedGame?,
        force: Boolean,
        gen: Long,
    ): GameAchievementDetails? {
        val now = clock()
        val lang = language()
        if (game != null) {
            stateMutex.withLock { if (generation.get() == gen) playtimeMinutes[appId] = game.playtimeForever }
        }
        val schema = try {
            obtainSchema(steamAppId, game?.name.orEmpty(), now, lang, apiKey(), force, breaker = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteamAchievementsException) {
            if (e.kind == Kind.PRIVATE || e.kind == Kind.NO_DATA) return null
            throw e
        }
        if (generation.get() != gen) return null

        val existingSummary = _summaries.value[appId]
        val cachedDetails = _details.value[appId]
        val baseGameName = schema.gameName.ifBlank { game?.name ?: existingSummary?.gameName.orEmpty() }

        if (schema.items.isEmpty()) {
            commitSummary(
                gen = gen,
                summary = GameAchievementSummary(
                    appId = appId,
                    steamAppId = steamAppId,
                    gameName = baseGameName,
                    total = 0,
                    unlocked = 0,
                    lastUnlockTime = 0L,
                    checkedAt = existingSummary?.checkedAt ?: 0L,
                    schemaCheckedAt = schema.fetchedAt,
                    detailsLoaded = false,
                    available = false,
                    privateOrUnavailable = false,
                ),
                details = null,
                removeDetails = true,
            )
            persistState(gen)
            return null
        }

        val played = if (game != null) game.playtimeForever > 0 else true
        if (!played) {
            if (!force && cachedDetails != null && existingSummary != null &&
                !existingSummary.privateOrUnavailable && existingSummary.total == schema.items.size &&
                existingSummary.schemaCheckedAt == schema.fetchedAt && cachedDetails.items.size == schema.items.size
            ) {
                return cachedDetails
            }
            val items = schema.items.map { AchievementItem(info = it, achieved = false, unlockTime = 0L) }
            val details = GameAchievementDetails(
                appId = appId,
                steamAppId = steamAppId,
                loadedAt = now,
                total = items.size,
                unlocked = 0,
                items = items,
            )
            val summary = GameAchievementSummary(
                appId = appId,
                steamAppId = steamAppId,
                gameName = baseGameName,
                total = items.size,
                unlocked = 0,
                lastUnlockTime = 0L,
                checkedAt = existingSummary?.checkedAt ?: 0L,
                schemaCheckedAt = schema.fetchedAt,
                detailsLoaded = true,
                available = true,
                privateOrUnavailable = false,
            )
            if (commitSummary(gen, summary, details, removeDetails = false) != null) persistState(gen)
            return details
        }

        val ttl = game?.let { unlockTtlMs(it, now) } ?: OTHER_UNLOCK_TTL_MS
        val privateFresh = !force && existingSummary?.privateOrUnavailable == true &&
            existingSummary.checkedAt > 0L && now - existingSummary.checkedAt < PRIVATE_RETRY_TTL_MS
        if (privateFresh) {
            if (cachedDetails != null && cachedDetails.items.size == schema.items.size) return cachedDetails
            val fallback = rebuildDetailsFromCached(
                localAppId = appId,
                steamAppId = steamAppId,
                schema = schema,
                cached = cachedDetails ?: GameAchievementDetails(appId, steamAppId),
                loadedAt = now,
                overrideUnachieved = true,
            )
            val summary = GameAchievementSummary(
                appId = appId,
                steamAppId = steamAppId,
                gameName = baseGameName,
                total = schema.items.size,
                unlocked = existingSummary?.unlocked ?: 0,
                lastUnlockTime = existingSummary?.lastUnlockTime ?: 0L,
                checkedAt = existingSummary?.checkedAt ?: now,
                schemaCheckedAt = schema.fetchedAt,
                detailsLoaded = true,
                available = false,
                privateOrUnavailable = true,
            )
            if (commitSummary(gen, summary, fallback, removeDetails = false) != null) persistState(gen)
            return fallback
        }

        val canUseCached = !force && cachedDetails != null && existingSummary != null &&
            !existingSummary.privateOrUnavailable && existingSummary.steamAppId == steamAppId &&
            existingSummary.checkedAt > 0L && now - existingSummary.checkedAt < ttl
        if (canUseCached) {
            val rebuilt = rebuildDetailsFromCached(appId, steamAppId, schema, cachedDetails!!, cachedDetails.loadedAt)
            val summary = GameAchievementSummary(
                appId = appId,
                steamAppId = steamAppId,
                gameName = existingSummary.gameName.ifBlank { baseGameName },
                total = rebuilt.total,
                unlocked = rebuilt.unlocked,
                lastUnlockTime = rebuilt.items.filter { it.achieved }.maxOfOrNull { it.unlockTime } ?: 0L,
                checkedAt = existingSummary.checkedAt,
                schemaCheckedAt = schema.fetchedAt,
                detailsLoaded = true,
                available = true,
                privateOrUnavailable = false,
            )
            if (summary != existingSummary || rebuilt != cachedDetails) {
                if (commitSummary(gen, summary, rebuilt, removeDetails = false) != null) persistState(gen)
            }
            return rebuilt
        }

        val unlockResult = try {
            val key = apiKey()
            val steamIdValue = steamId()
            callApi(breaker = null) { api.playerAchievements(key, steamIdValue, steamAppId, lang) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteamAchievementsException) {
            if (e.kind != Kind.PRIVATE && e.kind != Kind.NO_DATA) throw e
            val fallback = rebuildDetailsFromCached(
                localAppId = appId,
                steamAppId = steamAppId,
                schema = schema,
                cached = cachedDetails ?: GameAchievementDetails(appId, steamAppId),
                loadedAt = now,
                overrideUnachieved = cachedDetails == null,
            )
            val summary = GameAchievementSummary(
                appId = appId,
                steamAppId = steamAppId,
                gameName = baseGameName,
                total = schema.items.size,
                unlocked = fallback.unlocked.takeIf { cachedDetails != null } ?: existingSummary?.unlocked ?: 0,
                lastUnlockTime = fallback.items.filter { it.achieved }.maxOfOrNull { it.unlockTime }
                    ?: existingSummary?.lastUnlockTime ?: 0L,
                checkedAt = now,
                schemaCheckedAt = schema.fetchedAt,
                detailsLoaded = true,
                available = false,
                privateOrUnavailable = true,
            )
            if (commitSummary(gen, summary, fallback, removeDetails = false) != null) persistState(gen)
            return fallback
        }

        val byName = unlockResult.achievements.associateBy { it.apiname }
        val items = schema.items.map { info ->
            val u = byName[info.internalName]
            val achieved = u?.achieved == true
            AchievementItem(info = info, achieved = achieved, unlockTime = if (achieved) u?.unlocktime ?: 0L else 0L)
        }
        val unlocked = items.count { it.achieved }
        val lastUnlock = items.filter { it.achieved }.maxOfOrNull { it.unlockTime } ?: 0L
        val details = GameAchievementDetails(
            appId = appId,
            steamAppId = steamAppId,
            loadedAt = now,
            total = items.size,
            unlocked = unlocked,
            items = items,
        )
        val summary = GameAchievementSummary(
            appId = appId,
            steamAppId = steamAppId,
            gameName = unlockResult.gameName.ifBlank { baseGameName },
            total = items.size,
            unlocked = unlocked,
            lastUnlockTime = lastUnlock,
            checkedAt = now,
            schemaCheckedAt = schema.fetchedAt,
            detailsLoaded = true,
            available = true,
            privateOrUnavailable = false,
        )
        if (commitSummary(gen, summary, details, removeDetails = false) != null) persistState(gen)
        return details
    }

    /**
     * Clears in-memory state and deletes ONLY achievement cache files. In-flight and future writes from
     * previous generations are rejected via the generation counter inside the state lock.
     */
    suspend fun clear() {
        val newGen = generation.incrementAndGet()
        val jobToCancel = activeSyncJob
        activeSyncJob = null
        jobToCancel?.cancel(CancellationException("Achievement cache cleared"))

        val deferreds: List<CompletableDeferred<GameAchievementDetails?>> = stateMutex.withLock {
            val list = inFlightDetails.values.toList()
            inFlightDetails.clear()
            list
        }
        deferreds.forEach { it.cancel(CancellationException("Achievement cache cleared")) }

        withContext(NonCancellable) {
            stateMutex.withLock {
                if (generation.get() >= newGen) {
                    _summaries.value = emptyMap()
                    _details.value = emptyMap()
                    _stats.value = AchievementStats()
                    _milestones.value = emptyList()
                    _syncing.value = false
                    schemas.clear()
                    playtimeMinutes.clear()
                    pendingCursorAppIds = emptyList()
                    storedMilestones = emptyList()
                    loaded = true
                    cache.remove(SUMMARIES_FILE)
                    cache.remove(SCHEMAS_FILE)
                    cache.remove(DETAILS_FILE)
                    cache.remove(STATE_FILE)
                }
            }
        }
    }

    private suspend fun canWork(gen: Long, breaker: AtomicBoolean): Boolean =
        generation.get() == gen && !breaker.get() && currentIsActive()

    private suspend fun currentIsActive(): Boolean = currentCoroutineContext().isActive

    /** Commits in-memory under [stateMutex]; returns null if generation was invalidated by clear(). */
    private suspend fun commitSummary(
        gen: Long,
        summary: GameAchievementSummary,
        details: GameAchievementDetails?,
        removeDetails: Boolean,
    ): GameAchievementSummary? {
        return stateMutex.withLock {
            if (generation.get() != gen) return@withLock null
            _summaries.value = _summaries.value + (summary.appId to summary)
            when {
                details != null -> _details.value = _details.value + (summary.appId to details)
                removeDetails -> if (_details.value.containsKey(summary.appId)) {
                    _details.value = _details.value - summary.appId
                }
            }
            recomputeDerivedLocked()
            summary
        }
    }

    private suspend fun obtainSchema(
        steamAppId: Int,
        fallbackName: String,
        now: Long,
        lang: String,
        key: String,
        force: Boolean,
        breaker: AtomicBoolean?,
    ): CachedSchema {
        val cached = schemas[steamAppId]
        if (!force && cached != null && isSchemaFresh(cached, now, lang)) {
            return maybeRefreshGlobalPercents(cached, now, breaker)
        }
        val result = callApi(breaker) { api.schema(key, steamAppId, lang) }
        val baseItems = result.achievements.map { a ->
            AchievementInfo(
                internalName = a.name,
                displayName = a.displayName.ifBlank { a.name },
                description = a.description,
                iconUrl = a.icon.takeIf { it.isNotBlank() },
                grayIconUrl = a.icongray.takeIf { it.isNotBlank() },
                hidden = a.hidden,
                globalPercent = null,
            )
        }
        val percents = fetchGlobalPercentsBestEffort(steamAppId, breaker)
        val items = if (percents.isEmpty()) {
            baseItems
        } else {
            baseItems.map { it.copy(globalPercent = percents[it.internalName]) }
        }
        val schema = CachedSchema(
            steamAppId = steamAppId,
            gameName = result.gameName.ifBlank { cached?.gameName ?: fallbackName },
            fetchedAt = now,
            language = lang,
            items = items,
            percentCheckedAt = now,
        )
        schemas[steamAppId] = schema
        return schema
    }

    private suspend fun maybeRefreshGlobalPercents(
        cached: CachedSchema,
        now: Long,
        breaker: AtomicBoolean?,
    ): CachedSchema {
        if (cached.items.isEmpty() || now - cached.percentCheckedAt < GLOBAL_PERCENT_TTL_MS) return cached
        val percents = fetchGlobalPercentsBestEffort(cached.steamAppId, breaker)
        val updated = if (percents.isEmpty()) {
            cached.copy(percentCheckedAt = now)
        } else {
            cached.copy(
                items = cached.items.map { it.copy(globalPercent = percents[it.internalName]) },
                percentCheckedAt = now,
            )
        }
        schemas[cached.steamAppId] = updated
        return updated
    }

    private fun isSchemaFresh(schema: CachedSchema, now: Long, lang: String): Boolean =
        now - schema.fetchedAt < SCHEMA_TTL_MS && schema.language.equals(lang, ignoreCase = true)

    private fun unlockTtlMs(game: OwnedGame, now: Long): Long {
        val playedRecently = game.playtime2Weeks > 0 ||
            (game.lastPlayed > 0L && game.lastPlayed <= Long.MAX_VALUE / 1000L && game.lastPlayed * 1000L >= now - RECENT_PLAY_WINDOW_MS)
        return if (playedRecently) RECENT_UNLOCK_TTL_MS else OTHER_UNLOCK_TTL_MS
    }

    private suspend fun fetchGlobalPercentsBestEffort(steamAppId: Int, breaker: AtomicBoolean?): Map<String, Double> {
        httpSemaphore.acquire()
        try {
            if (breaker?.get() == true || !currentCoroutineContext().isActive) return emptyMap()
            return try {
                api.globalPercentages(steamAppId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Public percentages are optional enrichment; schema still succeeds without them.
                emptyMap()
            }
        } finally {
            httpSemaphore.release()
        }
    }

    private suspend fun <T> callApi(breaker: AtomicBoolean?, block: suspend () -> T): T {
        httpSemaphore.acquire()
        try {
            if (breaker?.get() == true) throw CircuitOpenException()
            currentCoroutineContext().ensureActive()
            try {
                return block()
            } catch (e: SteamAchievementsException) {
                if (e.kind == Kind.RATE_LIMITED) breaker?.set(true)
                throw e
            }
        } finally {
            httpSemaphore.release()
        }
    }

    private class CircuitOpenException : Exception()

    private suspend fun persistState(gen: Long, pendingProvider: (() -> List<Int>?)? = null) {
        stateMutex.withLock {
            if (generation.get() != gen) return
            recomputeDerivedLocked()
            val pending = pendingProvider?.invoke() ?: pendingCursorAppIds
            pendingCursorAppIds = pending
            val state = PersistedTrackerState(
                pendingAppIds = pending,
                playtimeMinutes = playtimeMinutes.toMap(),
                milestones = _milestones.value,
            )
            writeQuietly(SUMMARIES_FILE, summariesSerializer, _summaries.value)
            writeQuietly(SCHEMAS_FILE, schemasSerializer, schemas.toMap())
            writeQuietly(DETAILS_FILE, detailsSerializer, _details.value)
            writeQuietly(STATE_FILE, PersistedTrackerState.serializer(), state)
        }
    }

    private suspend fun <T> writeQuietly(name: String, serializer: KSerializer<T>, value: T) {
        try {
            cache.write(name, serializer, value)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A full disk must not discard successfully fetched in-memory data.
        }
    }

    /** Caller must hold [stateMutex]. */
    private fun recomputeDerivedLocked() {
        val currentSummaries = _summaries.value
        val currentDetails = _details.value

        fun isPlayed(summary: GameAchievementSummary): Boolean {
            val minutes = playtimeMinutes[summary.appId]
            return if (minutes != null) minutes > 0 else summary.checkedAt > 0L
        }

        val completedIds = currentSummaries.values
            .filter { it.total > 0 && it.unlocked >= it.total }
            .map { it.appId }
            .sorted()
        val playedSummaries = currentSummaries.values.filter { isPlayed(it) }
        val playedWithAchievements = playedSummaries.filter { it.total > 0 }
        val average = if (playedWithAchievements.isEmpty()) {
            0.0
        } else {
            playedWithAchievements.sumOf { it.unlocked.coerceIn(0, it.total) * 100.0 / it.total } /
                playedWithAchievements.size
        }

        val rarest = ArrayList<RarestAchievement>()
        for ((appId, details) in currentDetails) {
            val gameName = currentSummaries[appId]?.gameName.orEmpty()
            for (item in details.items) {
                if (!item.achieved) continue
                rarest.add(
                    RarestAchievement(
                        appId = appId,
                        gameName = gameName,
                        internalName = item.info.internalName,
                        displayName = item.info.displayName,
                        iconUrl = item.info.iconUrl ?: item.info.grayIconUrl,
                        globalPercent = item.info.globalPercent?.takeIf { p -> p.isFinite() }?.coerceIn(0.0, 100.0),
                        unlockTime = item.unlockTime,
                    ),
                )
            }
        }
        rarest.sortWith(
            compareBy<RarestAchievement> { it.globalPercent == null }
                .thenBy { it.globalPercent ?: Double.MAX_VALUE }
                .thenBy { it.unlockTime }
                .thenBy { it.appId }
                .thenBy { it.internalName },
        )

        val thresholds = milestonesEnabled().filter { it in ALLOWED_THRESHOLDS }.distinct().sorted()
        val derived = ArrayList<AchievementMilestone>()
        for ((appId, details) in currentDetails) {
            val total = details.total
            if (total <= 0) continue
            val gameName = currentSummaries[appId]?.gameName.orEmpty()
            val unlocks = details.items
                .filter { it.achieved && it.unlockTime > 0L }
                .sortedWith(compareBy({ it.unlockTime }, { it.info.internalName }))
            if (unlocks.isEmpty()) continue
            for (threshold in thresholds) {
                val k = ceil(total * threshold / 100.0).toInt().coerceIn(1, total)
                if (unlocks.size < k) continue
                val unlockTime = unlocks[k - 1].unlockTime
                if (unlockTime <= 0L) continue
                derived.add(
                    AchievementMilestone(
                        id = "$appId:$threshold",
                        appId = appId,
                        gameName = gameName,
                        threshold = threshold,
                        achievedAt = unlockTime * 1000L,
                        unlockedAtMoment = k,
                        total = total,
                    ),
                )
            }
        }
        val derivedIds = derived.mapTo(HashSet()) { it.id }
        val carried = storedMilestones.filter {
            it.threshold in thresholds && it.id !in derivedIds && it.appId !in currentDetails.keys
        }
        val allMilestones = (derived + carried).sortedWith(
            compareByDescending<AchievementMilestone> { it.achievedAt }
                .thenBy { it.appId }
                .thenBy { it.threshold },
        )

        _stats.value = AchievementStats(
            completed100Games = completedIds.size,
            averageCompletionPercent = average,
            trackedPlayedGames = playedSummaries.size,
            gamesWithAchievements = playedWithAchievements.size,
            rarestUnlocks = rarest.take(MAX_RAREST),
            completedAppIds = completedIds,
        )
        _milestones.value = allMilestones
        storedMilestones = allMilestones
    }

    companion object {
        const val SUMMARIES_FILE = "achievements_summaries.json"
        const val SCHEMAS_FILE = "achievements_schemas.json"
        const val DETAILS_FILE = "achievements_details.json"
        const val STATE_FILE = "achievements_state.json"

        const val MAX_CONCURRENCY: Int = 3
        const val SCHEMA_TTL_MS: Long = 30L * 24 * 60 * 60 * 1000
        const val GLOBAL_PERCENT_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000
        const val RECENT_UNLOCK_TTL_MS: Long = 6L * 60 * 60 * 1000
        const val OTHER_UNLOCK_TTL_MS: Long = 24L * 60 * 60 * 1000
        const val PRIVATE_RETRY_TTL_MS: Long = 24L * 60 * 60 * 1000
        const val RECENT_PLAY_WINDOW_MS: Long = 14L * 24 * 60 * 60 * 1000

        private const val MAX_RAREST = 10
        private const val CHECKPOINT_EVERY = 5
        private val ALLOWED_THRESHOLDS = setOf(25, 50, 75, 100)

        private val steamAppIdGetter: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            runCatching { OwnedGame::class.java.getMethod("getSteamAppId") }.getOrNull()
        }

        private fun reflectiveSteamAppId(game: OwnedGame): Int? {
            val getter = steamAppIdGetter ?: return null
            return runCatching { (getter.invoke(game) as? Number)?.toInt() }.getOrNull()?.takeIf { it > 0 }
        }

        /** Default Steam AppID lookup: linked IDs in [OwnedGame.externalIds], optional `steamAppId`, or positive appId. */
        fun defaultSteamAppId(game: OwnedGame): Int? {
            for (key in listOf("steam", "steam_app_id", "steam_appid", "steamAppId")) {
                game.externalIds[key]?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
            }
            reflectiveSteamAppId(game)?.let { return it }
            if (game.appId > 0) return game.appId
            return null
        }
    }
}
