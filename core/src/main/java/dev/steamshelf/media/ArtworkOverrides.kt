package dev.steamshelf.media

import dev.steamshelf.data.CacheReadResult
import dev.steamshelf.data.CacheStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * User artwork overrides for a Steam appId. Slot values are full URL strings: either an allowed HTTPS
 * artwork URL (official CDN or public custom HTTPS URL) or a canonical local upload URL
 * (`https://user-artwork.omnishelf.invalid/<sha256>.<ext>`). Null means "no override in this slot"
 * (fall back to shelf metadata artwork).
 */
@Serializable
data class ArtworkOverride(
    val appId: Int,
    val gameUuid: String = "",
    val coverUrl: String? = null,
    val heroUrl: String? = null,
    val logoUrl: String? = null,
    val updatedAt: Long = 0,
    val revision: Long = 0,
)

@Serializable
data class ArtworkOverridesSnapshot(
    val overrides: Map<Int, ArtworkOverride> = emptyMap(),
    val revision: Long = 0,
)

@Serializable
enum class ArtworkSlot { COVER, HERO, LOGO }

/**
 * Unambiguous slot edit for API / offline outbox JSON:
 * - a non-null `cover`/`hero`/`logo` sets that slot (after validation);
 * - `clearCover`/`clearHero`/`clearLogo` explicitly clears that slot to null;
 * - neither leaves the slot unchanged.
 * `baseRevision` is an optimistic concurrency check (ignored when `applyEdit(force = true)` or null).
 * `at` optionally supplies the edit timestamp used for LWW `updatedAt` (defaults to clock).
 */
@Serializable
data class ArtworkOverrideEdit(
    val appId: Int,
    val cover: String? = null,
    val hero: String? = null,
    val logo: String? = null,
    val clearCover: Boolean = false,
    val clearHero: Boolean = false,
    val clearLogo: Boolean = false,
    val gameUuid: String = "",
    val baseRevision: Long? = null,
    val at: Long? = null,
)

fun ArtworkOverrideEdit.isResetAll(): Boolean =
    clearCover && clearHero && clearLogo && cover == null && hero == null && logo == null

/** True when [value] is an allowed HTTPS artwork URL or canonical synthetic upload URL of at most 1024 chars. */
fun isValidArtworkOverrideUrl(value: String): Boolean {
    if (value.isBlank() || value.length > 1024) return false
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps && Artwork.isAllowedUrl(url)
}

/**
 * Standalone (server or Android) manager for custom cover/hero/logo overrides.
 *
 * Persistence & sync notes for wiring:
 * - Stored in [CacheStore] as [FILE_NAME] (`artwork-overrides.json`, atomic + rolling `.bak` via CacheStore).
 *   [load] uses [CacheStore.readResult] with quarantine enabled and tolerates missing/corrupt files.
 * - [revision] is a monotonic counter bumped by local mutations (for `baseRevision` optimistic concurrency),
 *   distinct from per-entry [ArtworkOverride.updatedAt] used for cross-device/server LWW merges.
 * - Offline -> server merge: call [mergeFromServer] with `mergeLocalMissing = true` on both sides and push
 *   [snapshot] back to the server (or push dirty local overrides whose `updatedAt` is newer).
 * - Server -> client authoritative refresh (including server deletions): call [mergeFromServer] with
 *   `mergeLocalMissing = false` so local entries absent from [remote] are removed (local entries that exist
 *   in [remote] still win per-appId when their `updatedAt` is strictly newer).
 * - Every mutation calls `ArtworkStore.pinOverrides` with all referenced override URLs so downloads run in
 *   background, survive `pin(shelf)` updates, and stay pinned. Unreferenced local uploads are cleaned up
 *   automatically (plus [extraUploadReferences] if wired by the caller for souvenirs/other features).
 */
class ArtworkOverrideManager(
    private val store: ArtworkStore,
    private val cache: CacheStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val extraUploadReferences: () -> Set<HttpUrl> = { emptySet() },
) {
    private val mutex = Mutex()
    private val _overrides = MutableStateFlow<Map<Int, ArtworkOverride>>(emptyMap())
    val overrides: StateFlow<Map<Int, ArtworkOverride>> = _overrides.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    suspend fun load() = mutex.withLock {
        val result = cache.readResult(FILE_NAME, ArtworkOverridesSnapshot.serializer(), quarantine = true)
        val loaded: ArtworkOverridesSnapshot? = when (result) {
            is CacheReadResult.Ok -> result.value
            CacheReadResult.Missing, is CacheReadResult.Corrupt -> null
        }
        val cleanMap = loaded?.let { sanitizeMap(it.overrides) }.orEmpty()
        val rev = loaded?.let { maxOf(it.revision, cleanMap.values.maxOfOrNull { o -> o.revision } ?: 0L) } ?: 0L
        _overrides.value = cleanMap
        _revision.value = rev
        store.pinOverrides(collectUrls(cleanMap))
    }

    /**
     * Sets non-null slot URLs, clears slots flagged with `clearCover`/`clearHero`/`clearLogo`, and leaves
     * other slots untouched. `coverUrl`/`heroUrl`/`logoUrl` = null alone means "keep existing"; use
     * [clearOverride] to remove the whole override or [setSlot]/[applyEdit] to clear a single slot.
     */
    suspend fun setArtwork(
        appId: Int,
        coverUrl: String? = null,
        heroUrl: String? = null,
        logoUrl: String? = null,
        gameUuid: String = "",
        baseRevision: Long? = null,
        clearCover: Boolean = false,
        clearHero: Boolean = false,
        clearLogo: Boolean = false,
    ): ArtworkOverride = applyEdit(
        ArtworkOverrideEdit(
            appId = appId,
            cover = coverUrl,
            hero = heroUrl,
            logo = logoUrl,
            clearCover = clearCover,
            clearHero = clearHero,
            clearLogo = clearLogo,
            gameUuid = gameUuid,
            baseRevision = baseRevision,
        ),
    )

    /** Sets a single slot to [url], or clears only that slot when [url] is null. */
    suspend fun setSlot(appId: Int, slot: ArtworkSlot, url: String?, baseRevision: Long? = null): ArtworkOverride =
        applyEdit(
            ArtworkOverrideEdit(
                appId = appId,
                cover = if (slot == ArtworkSlot.COVER) url else null,
                hero = if (slot == ArtworkSlot.HERO) url else null,
                logo = if (slot == ArtworkSlot.LOGO) url else null,
                clearCover = slot == ArtworkSlot.COVER && url == null,
                clearHero = slot == ArtworkSlot.HERO && url == null,
                clearLogo = slot == ArtworkSlot.LOGO && url == null,
                baseRevision = baseRevision,
            ),
        )

    suspend fun applyEdit(edit: ArtworkOverrideEdit, force: Boolean = false): ArtworkOverride = mutex.withLock {
        require(edit.appId != 0) { "appId must not be zero" }
        val currentRevision = _revision.value
        if (!force && edit.baseRevision != null && edit.baseRevision != currentRevision) {
            throw IllegalArgumentException(
                "Artwork changed elsewhere (expected baseRevision ${edit.baseRevision}, current revision $currentRevision)",
            )
        }
        validateProvided(edit.cover, "cover")
        validateProvided(edit.hero, "hero")
        validateProvided(edit.logo, "logo")

        val existing = _overrides.value[edit.appId]
        val cover = when {
            edit.clearCover -> null
            edit.cover != null -> edit.cover
            else -> existing?.coverUrl
        }
        val hero = when {
            edit.clearHero -> null
            edit.hero != null -> edit.hero
            else -> existing?.heroUrl
        }
        val logo = when {
            edit.clearLogo -> null
            edit.logo != null -> edit.logo
            else -> existing?.logoUrl
        }
        val gameUuid = edit.gameUuid.ifBlank { existing?.gameUuid.orEmpty() }
        val updatedAt = edit.at ?: maxOf(clock(), existing?.updatedAt ?: 0L)
        val nextRevision = currentRevision + 1
        val updated = ArtworkOverride(
            appId = edit.appId,
            gameUuid = gameUuid,
            coverUrl = cover,
            heroUrl = hero,
            logoUrl = logo,
            updatedAt = updatedAt,
            revision = nextRevision,
        )
        val nextMap = LinkedHashMap(_overrides.value)
        nextMap[edit.appId] = updated
        persistLocked(nextMap, nextRevision)
        store.pinOverrides(collectUrls(nextMap))
        cleanUploadsLocked(nextMap)
        updated
    }

    suspend fun clearOverride(appId: Int): Boolean = mutex.withLock {
        val current = _overrides.value
        if (appId !in current) return@withLock false
        val nextMap = LinkedHashMap(current)
        nextMap.remove(appId)
        val nextRevision = _revision.value + 1
        persistLocked(nextMap, nextRevision)
        store.pinOverrides(collectUrls(nextMap))
        cleanUploadsLocked(nextMap)
        true
    }

    /** Validates and stores image bytes locally (no network), returning the canonical upload URL string. */
    suspend fun storeUpload(bytes: ByteArray): String {
        val stored = store.storeBytes(bytes)
            ?: throw IllegalArgumentException("Upload must be a JPEG, PNG, or WebP image up to 4 MiB")
        mutex.withLock {
            store.pinOverrides(collectUrls(_overrides.value))
        }
        return stored.url.toString()
    }

    /**
     * Stores uploaded bytes locally, applies them to [slot] of [appId], pins all override artwork, and
     * removes previously referenced uploads that are no longer referenced by any override.
     * Throws [IllegalArgumentException] for invalid image bytes, invalid appId, or baseRevision mismatch.
     */
    suspend fun uploadAndApply(
        appId: Int,
        bytes: ByteArray,
        slot: ArtworkSlot,
        baseRevision: Long? = null,
        force: Boolean = false,
        gameUuid: String = "",
    ): ArtworkOverride {
        require(appId != 0) { "appId must not be zero" }
        if (!force && baseRevision != null && baseRevision != _revision.value) {
            throw IllegalArgumentException(
                "Artwork changed elsewhere (expected baseRevision $baseRevision, current revision ${_revision.value})",
            )
        }
        val stored = store.storeBytes(bytes)
            ?: throw IllegalArgumentException("Upload must be a JPEG, PNG, or WebP image up to 4 MiB")
        val url = stored.url.toString()
        val edit = when (slot) {
            ArtworkSlot.COVER -> ArtworkOverrideEdit(appId = appId, cover = url, gameUuid = gameUuid, baseRevision = baseRevision)
            ArtworkSlot.HERO -> ArtworkOverrideEdit(appId = appId, hero = url, gameUuid = gameUuid, baseRevision = baseRevision)
            ArtworkSlot.LOGO -> ArtworkOverrideEdit(appId = appId, logo = url, gameUuid = gameUuid, baseRevision = baseRevision)
        }
        try {
            return applyEdit(edit, force = force)
        } catch (t: Throwable) {
            runCatching { store.removeUnreferencedUploads(currentUrlsSnapshot() + safeExtraRefs()) }
            throw t
        }
    }

    /**
     * Per-appId last-writer-wins merge by [ArtworkOverride.updatedAt] (ties go to remote for determinism).
     * Entries only in [remote] are always added. Entries only in local are kept when [mergeLocalMissing]
     * is true, and removed (treated as deleted on server) when false.
     */
    suspend fun mergeFromServer(
        remote: ArtworkOverridesSnapshot,
        mergeLocalMissing: Boolean = true,
    ): ArtworkOverridesSnapshot = mutex.withLock {
        val remoteMap = sanitizeMap(remote.overrides)
        val localMap = _overrides.value
        val keys = LinkedHashSet<Int>()
        keys.addAll(remoteMap.keys)
        keys.addAll(localMap.keys)
        val merged = LinkedHashMap<Int, ArtworkOverride>()
        for (appId in keys) {
            val r = remoteMap[appId]
            val l = localMap[appId]
            val winner = when {
                r != null && l != null -> if (l.updatedAt > r.updatedAt) l else r
                r != null -> r
                mergeLocalMissing -> l
                else -> null
            }
            if (winner != null) merged[winner.appId] = winner
        }
        if (merged != localMap) {
            val nextRevision = _revision.value + 1
            persistLocked(merged, nextRevision)
        }
        store.pinOverrides(collectUrls(merged))
        cleanUploadsLocked(merged)
        ArtworkOverridesSnapshot(merged, _revision.value)
    }

    suspend fun repin() {
        store.pinOverrides(collectUrls(_overrides.value))
    }

    suspend fun clearAll() = mutex.withLock {
        if (_overrides.value.isEmpty()) return@withLock
        persistLocked(emptyMap(), _revision.value + 1)
        store.pinOverrides(emptySet())
        store.removeUnreferencedUploads(emptySet())
    }

    fun snapshot(): ArtworkOverridesSnapshot = ArtworkOverridesSnapshot(_overrides.value, _revision.value)

    fun overrideFor(appId: Int): ArtworkOverride? = _overrides.value[appId]

    fun effectiveCover(itemCover: String?, appId: Int): String? = overrideFor(appId)?.coverUrl ?: itemCover

    fun effectiveHero(itemHero: String?, appId: Int): String? = overrideFor(appId)?.heroUrl ?: itemHero

    fun effectiveLogo(itemLogo: String?, appId: Int): String? = overrideFor(appId)?.logoUrl ?: itemLogo

    private suspend fun persistLocked(map: Map<Int, ArtworkOverride>, revision: Long) {
        val copy = map.toMap()
        cache.write(FILE_NAME, ArtworkOverridesSnapshot.serializer(), ArtworkOverridesSnapshot(copy, revision))
        _overrides.value = copy
        _revision.value = revision
    }

    private suspend fun cleanUploadsLocked(map: Map<Int, ArtworkOverride>) {
        runCatching { store.removeUnreferencedUploads((collectUrls(map) + safeExtraRefs()).toSet()) }
    }

    private fun safeExtraRefs(): Set<HttpUrl> = runCatching { extraUploadReferences() }.getOrDefault(emptySet())

    private fun currentUrlsSnapshot(): Set<HttpUrl> = collectUrls(_overrides.value).toSet()

    private fun validateProvided(value: String?, label: String) {
        if (value != null && !isValidArtworkOverrideUrl(value)) {
            throw IllegalArgumentException("Invalid $label artwork URL (must be allowed HTTPS artwork URL <= 1024 chars)")
        }
    }

    private fun cleanSlot(value: String?): String? = value?.takeIf(::isValidArtworkOverrideUrl)

    private fun sanitizeMap(raw: Map<Int, ArtworkOverride>): Map<Int, ArtworkOverride> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, ArtworkOverride>(raw.size)
        for ((key, entry) in raw) {
            val appId = if (entry.appId > 0) entry.appId else key
            if (appId <= 0) continue
            val clean = entry.copy(
                appId = appId,
                coverUrl = cleanSlot(entry.coverUrl),
                heroUrl = cleanSlot(entry.heroUrl),
                logoUrl = cleanSlot(entry.logoUrl),
            )
            out[appId] = clean
        }
        return out
    }

    private fun collectUrls(map: Map<Int, ArtworkOverride>): List<HttpUrl> {
        val urls = LinkedHashSet<HttpUrl>()
        for (entry in map.values) {
            listOfNotNull(entry.coverUrl, entry.heroUrl, entry.logoUrl).forEach { raw ->
                if (isValidArtworkOverrideUrl(raw)) raw.toHttpUrlOrNull()?.let(urls::add)
            }
        }
        return urls.toList()
    }

    companion object {
        const val FILE_NAME = "artwork-overrides.json"
    }
}
