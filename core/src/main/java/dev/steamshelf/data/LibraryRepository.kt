package dev.steamshelf.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

import dev.steamshelf.model.GameIdentity.withCanonicalIdentity
import dev.steamshelf.media.*

import dev.steamshelf.data.hltb.HltbApi
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbMatcher
import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.protondb.ProtonDbApi
import dev.steamshelf.data.server.HltbAction
import dev.steamshelf.data.server.HltbUpdate
import dev.steamshelf.data.server.ImportedGameEntry
import dev.steamshelf.data.server.ImportedGameOverride
import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.data.server.ListEntryOverride
import dev.steamshelf.data.server.ListOverride
import dev.steamshelf.data.server.RemoteAccount
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.data.server.ServerUrl
import dev.steamshelf.data.server.SteamMatchAction
import dev.steamshelf.data.server.SteamMatchUpdate
import dev.steamshelf.data.server.UpdateListRequest
import dev.steamshelf.data.server.UserOverridesImport
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamLanguage
import dev.steamshelf.data.steam.SteamMatcher
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.media.CollectionList
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.ArtworkStore
import dev.steamshelf.media.CatalogCache
import dev.steamshelf.media.Change
import dev.steamshelf.media.Operation
import dev.steamshelf.model.CustomTitle
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.model.StoreInfo
import dev.steamshelf.model.SyncPhase
import dev.steamshelf.model.SyncProblem
import dev.steamshelf.model.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import dev.steamshelf.media.asEntry
import dev.steamshelf.media.Entry
import dev.steamshelf.media.GameLog
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.media.UpNext
import dev.steamshelf.media.Work
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class SyncRequestResult { STARTED, QUEUED, ALREADY_RUNNING }

data class ShelfChangeResult(
    val beforeRevision: Long,
    val shelf: Shelf,
    val changedAt: Long,
    val createdListId: String?,
)

data class SyncRequestHandle(
    val result: SyncRequestResult,
    val libraryPhase: Deferred<Unit>,
)

/**
 * Starts and stops the library sync. The app runs it through WorkManager so it outlives the UI and the
 * process; either way the work ends up in [LibraryRepository.runSync].
 */
interface SyncLauncher {
    fun start(force: Boolean)
    fun stop()
}

/**
 * Single source of truth for the library: owned games from Steam plus store metadata, ProtonDB ratings
 * and HowLongToBeat times. Everything is cached on disk and refreshed incrementally in the background.
 */
class LibraryRepository(
    private val steam: SteamApi,
    private val protonDb: ProtonDbApi,
    private val hltb: HltbApi,
    private val cache: CacheStore,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    launcher: SyncLauncher? = null,
    private val storeLanguage: () -> String = { SteamLanguage.forLocale(Locale.getDefault()) },
    /** Two-letter country the store data is requested for (availability differs by region). */
    private val storeCountry: () -> String = { Locale.getDefault().country.takeIf { it.length == 2 } ?: "US" },
    private val serverApi: ServerApi? = null,
    private val artwork: ArtworkStore? = null,
    /** Changes with every app update, which may read more of the server's library than the version before did. */
    private val installId: String = "",
    /** Called when an edit had to wait for the server, so the app can send it once there is a connection. */
    private val onEditWaiting: () -> Unit = {},
    /** Optional IGDB/Wikidata fallback metadata for imported games that have no Steam store match. */
    private val nonSteamStoreProvider: (suspend (OwnedGame) -> StoreInfo?)? = null,
    private val artworkOverridesManager: ArtworkOverrideManager? = null,
    private val imageBlobs: ImageBlobStore? = null,
    private val onLibrarySynced: suspend (List<OwnedGame>) -> Unit = {},
) {
    private val _shelf = MutableStateFlow(Shelf())
    val shelf: StateFlow<Shelf> = _shelf.asStateFlow()
    val catalog = CatalogCache(cache, clock)

    private val corruptUserFiles = ConcurrentHashMap.newKeySet<String>()
    private val _persistenceWarning = MutableStateFlow<String?>(null)
    val persistenceWarning: StateFlow<String?> = _persistenceWarning.asStateFlow()

    fun dismissPersistenceWarning() {
        // Keep the warning visible while user files remain quarantined read-only; recovery notices are dismissable.
        if (corruptUserFiles.isEmpty()) _persistenceWarning.value = null
    }

    private fun requireWritable(file: String) {
        if (file in corruptUserFiles) {
            throw IllegalStateException("$file failed to load and was quarantined; refusing to overwrite until restored or cleared.")
        }
    }
    private val loadGeneration = AtomicLong(0L)
    private val inFlightDetails = ConcurrentHashMap<Int, Deferred<Unit>>()

    /** The library as the API serves it. Flow values are immutable, so comparing references tells whether it changed. */
    private class LibraryContent(
        val games: List<OwnedGame>,
        val store: Map<Int, StoreInfo>,
        val proton: Map<Int, ProtonInfo>,
        val hltb: Map<Int, HltbInfo>,
        val statuses: Map<Int, PlayStatus>,
        val tagNames: Map<Int, String>,
        val lists: List<GameList>,
        val customTitles: Map<Int, String>,
        val ratings: Map<Int, Double>,
        val shelf: Shelf,
        val libraryStale: Boolean,
        val libraryStaleReason: String?,
        val artworkOverrides: Map<Int, ArtworkOverride>,
    ) {
        fun isSameAs(other: LibraryContent): Boolean = games === other.games && store === other.store &&
            proton === other.proton && hltb === other.hltb && statuses === other.statuses &&
            tagNames === other.tagNames && lists === other.lists && customTitles === other.customTitles &&
            ratings === other.ratings && shelf === other.shelf &&
            libraryStale == other.libraryStale && libraryStaleReason == other.libraryStaleReason &&
            artworkOverrides === other.artworkOverrides
    }

    private fun libraryContent() = LibraryContent(
        games.value, store.value, proton.value, hltbTimes.value, statuses.value,
        _tagNames.value, _lists.value, customTitles.value, ratings.value, _shelf.value,
        _libraryStale.value, _libraryStaleReason.value,
        artworkOverridesManager?.overrides?.value.orEmpty(),
    )

    private class ServedEtag(
        val content: LibraryContent, val account: RemoteAccount, val imported: List<OwnedGame>, val etag: String,
    )
    @Volatile private var servedEtag: ServedEtag? = null

    /** The connected server's version of the library, and what this device held right after applying it. */
    private class PulledLibrary(val url: String, val etag: String, val content: LibraryContent)
    @Volatile private var pulled: PulledLibrary? = null

    /** What [PULLED_FILE] holds. Only touched under [persistLock]. */
    private var savedPull: SavedPull? = null

    /** False when a cache file was unreadable or came from its backup, so the files may not match [PULLED_FILE]. */
    @Volatile private var loadedIntact = true

    private fun rememberPull(connection: ServerConnection, etag: String?) {
        pulled = if (etag.isNullOrBlank()) null else PulledLibrary(connection.url, etag, libraryContent())
    }

    /** Null once anything here changed after the pull: the server's version no longer describes this copy. */
    private fun currentPull(): PulledLibrary? = pulled?.takeIf { it.content.isSameAs(libraryContent()) }

    private fun pulledEtag(connection: ServerConnection): String? =
        currentPull()?.takeIf { it.url == connection.url }?.etag

    private suspend fun dropSavedPull() {
        if (savedPull == null) return
        cache.remove(PULLED_FILE)
        savedPull = null
    }

    /** Picks up where the last run left off, so opening the app doesn't download an unchanged library again. */
    private suspend fun restorePull(connection: ServerConnection?) = persistLock.withLock {
        if (connection == null) return@withLock
        val saved = cache.readResult(PULLED_FILE, SavedPull.serializer(), quarantine = false)
        if (saved !is CacheReadResult.Ok) return@withLock
        savedPull = saved.value
        if (loadedIntact && !saved.recoveredFromBackup && saved.value.url == connection.url && saved.value.install == installId) {
            rememberPull(connection, saved.value.etag)
        }
    }

    @Volatile private var lastShelfRefresh: Long = 0L

    // All media writes share the sync lock with incoming snapshots and sign-out.
    private suspend fun storeShelf(value: Shelf) {
        if (value == _shelf.value) return
        if (MEDIA_FILE in corruptUserFiles) {
            throw IllegalStateException("media.json failed to load and was quarantined; refusing to overwrite until restored or cleared.")
        }
        withContext(NonCancellable) {
            try {
                persistLock.withLock { dropSavedPull() }
                cache.write(MEDIA_FILE, Shelf.serializer(), value)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _persistenceWarning.value = "Failed to save $MEDIA_FILE: ${e.message ?: "disk write error"}"
                throw e
            }
            _shelf.value = value
            // A paired phone shows the server's lists (an older server keeps them outside the shelf).
            if (settings.serverConnection.first() == null) _lists.value = UnifiedLists.project(value)
            artwork?.pin(value)
        }
    }

    suspend fun changeShelf(change: Change) {
        changeShelfWithResult(change)
    }

    /** Server-only ingestion of closed desktop agent intervals, deduplicated by report UUID in one atomic write. */
    suspend fun ingestAgentSessions(records: List<SessionRecord>): Pair<Int, Int> {
        awaitLoaded()
        check(settings.serverConnection.first() == null) { "Agent reports must be ingested by the server." }
        return remoteSyncLock.withLock {
            var current = _shelf.value
            var accepted = 0
            var duplicates = 0
            for (record in records) {
                if (current.sessionHistory.any { it.id == record.id }) {
                    duplicates++
                } else {
                    current = current.withSessionRecord(record)
                    accepted++
                }
            }
            if (accepted > 0) storeShelf(current)
            accepted to duplicates
        }
    }

    /** Resolves specific field groups of a [FieldConflict] (MINE = this client's conflicting value, SERVER = current server value). */
    suspend fun resolveShelfConflict(conflictId: String, choices: Map<String, ConflictChoice>) {
        val conflict = _shelf.value.conflicts.firstOrNull { it.id == conflictId } ?: return
        val merged = choices.filterKeys { key -> conflict.group == key }
            .ifEmpty { mapOf(conflict.group to ConflictChoice.MINE) }
        changeShelf(
            Change(
                Operation.RESOLVE_CONFLICT, key = conflict.targetKey, conflictId = conflict.id,
                resolutions = merged, revision = _shelf.value.revision, at = clock(),
            ),
        )
    }

    suspend fun changeShelfWithResult(change: Change): ShelfChangeResult {
        awaitLoaded()
        return remoteSyncLock.withLock {
            val before = _shelf.value
            val now = clock()
            val at = change.at?.coerceIn(0, now) ?: now
            val connection = settings.serverConnection.first()
            val keys = ownedKeys(change)
            val withBases = fillBases(change, before)
            val next = when {
                connection == null -> before.apply(change, keys, at)
                // Edits are sent in the order they were made: this one waits behind those already waiting.
                waitingEdits.isNotEmpty() -> {
                    keepForLater(PendingEdit(change = withBases, at = now, base = waitingEdits.first().base, title = titleOf(change)), keys)
                    val id = _pendingEdits.value.last().id
                    sendWaiting(connection)
                    _pendingEdits.value.firstOrNull { it.id == id && it.conflict != null }?.let {
                        throw ServerApiException(ServerApiException.Reason.INVALID_INPUT, it.conflict)
                    }
                    _shelf.value
                }
                else -> try {
                    if (change.op == Operation.SOUVENIR_SAVE && change.souvenir != null) {
                        uploadSouvenirImage(requireNotNull(serverApi), connection, change.souvenir)
                    }
                    requireNotNull(serverApi).changeShelf(connection, change, before, keys)
                } catch (e: IOException) {
                    if (!e.isUnreachable()) throw e
                    keepForLater(PendingEdit(change = withBases, at = now, base = before.revision, title = titleOf(change)), keys)
                    _shelf.value
                }
            }
            storeShelf(next)
            if (change.op == Operation.SOUVENIR_DELETE && settings.serverConnection.first() == null) {
                pruneUnreferencedSouvenirBlobs()
            }
            if (change.op == Operation.UNDO) UnifiedLists.appIdOf(change.key)?.let { id ->
                statuses.update { if (change.status == null) it - id else it + (id to change.status) }
            }
            if (waitingEdits.isEmpty()) lastShelfRefresh = now
            val createdListId = if (change.op == Operation.CREATE) next.lists.lastOrNull()?.id else null
            ShelfChangeResult(
                beforeRevision = before.revision,
                shelf = next,
                changedAt = at,
                createdListId = createdListId,
            )
        }
    }

    private suspend fun ownedKeys(change: Change): Set<String> = when (change.op) {
        Operation.ADD -> currentItems().filterNot { it.hidden }.mapTo(hashSetOf()) { UnifiedLists.ownedKey(it.appId) }
        Operation.GAME, Operation.UNDO, Operation.SESSION_START ->
            currentItems().mapTo(hashSetOf()) { UnifiedLists.ownedKey(it.appId) }
        else -> emptySet()
    }

    // region edits made while the server can't be reached

    private val _pendingEdits = MutableStateFlow<List<PendingEdit>>(emptyList())

    /** Edits this phone made that the server doesn't have: waiting for a connection, or in conflict with a newer one. */
    val pendingEdits: StateFlow<List<PendingEdit>> = _pendingEdits.asStateFlow()

    private val waitingEdits: List<PendingEdit> get() = _pendingEdits.value.filter { it.conflict == null }

    private suspend fun setPending(edits: List<PendingEdit>) {
        if (edits == _pendingEdits.value) return
        cache.write(PENDING_FILE, ListSerializer(PendingEdit.serializer()), edits)
        _pendingEdits.value = edits
    }

    private suspend fun titleOf(change: Change): String = change.entry?.work?.title
        ?: _shelf.value.entries[change.key]?.work?.title
        ?: UnifiedLists.appIdOf(change.key)?.let { item(it)?.name }
        ?: _shelf.value.lists.firstOrNull { it.id == change.list }?.name ?: change.name

    /** Makes the edit here and remembers it for the server. */
    private suspend fun keepForLater(edit: PendingEdit, keys: Set<String> = emptySet()) {
        val change = edit.change
        val kept = if (change?.op == Operation.CREATE && change.list.isEmpty())
            edit.copy(change = change.copy(list = UUID.randomUUID().toString())) else edit
        if (change != null) {
            // Made on top of what this phone shows, which the change's own revision may be older than.
            // Undoing is the exception: it only takes back what is still there.
            val made = requireNotNull(kept.change)
            val next = _shelf.value.apply(if (made.op == Operation.UNDO) made else made.copy(revision = _shelf.value.revision), keys, edit.at)
            // Only the last desired state of a title matters, but its base snapshot must stay the ORIGINAL
            // server-ancestor from the first offline edit so three-way merge never mistakes an earlier local
            // edit for an untouched field.
            val superseded = if (change.op in STATE_OPERATIONS) {
                waitingEdits.filter { it.change?.op == change.op && it.change.key == change.key }
            } else emptyList()
            val firstBase = superseded.firstOrNull()?.change
            val mergedKept = if (firstBase != null) {
                kept.copy(change = made.copy(
                    baseEntry = firstBase.baseEntry ?: made.baseEntry,
                    baseGame = firstBase.baseGame ?: made.baseGame,
                    baseListKeys = firstBase.baseListKeys ?: made.baseListKeys,
                    baseListName = firstBase.baseListName ?: made.baseListName,
                ))
            } else kept
            setPending(_pendingEdits.value.filterNot { p -> superseded.any { it.id == p.id } } + mergedKept)
            storeShelf(next)
            _lists.value = UnifiedLists.project(next)
        } else {
            setPending(_pendingEdits.value.filterNot {
                it.conflict == null && it.appId == edit.appId && (
                    (edit.status != null && it.status != null) || (edit.rating != null && it.rating != null) ||
                        (edit.artwork != null && it.artwork != null)
                )
            } + kept)
        }
        onEditWaiting()
    }

    /** Sends the waiting edits. Returns whether none are left waiting. */
    suspend fun sendPendingEdits(): Boolean {
        awaitLoaded()
        return remoteSyncLock.withLock {
            val connection = settings.serverConnection.first() ?: return@withLock true
            sendWaiting(connection)
        }
    }

    /**
     * Sends the waiting edits in order. The server refuses one whose title changed there since this phone last saw it;
     * that one is set aside for the owner to decide, and the server's version stays.
     */
    private suspend fun sendWaiting(connection: ServerConnection): Boolean {
        if (waitingEdits.isEmpty()) return true
        val api = requireNotNull(serverApi)
        try {
            var server = api.getShelf(connection)
            val sent = HashSet<String>()
            for (edit in waitingEdits) {
                try {
                    server = send(api, connection, edit, server, if (edit.target in sent) server.revision else minOf(edit.base, server.revision))
                    sent += edit.target
                    setPending(_pendingEdits.value.filterNot { it.id == edit.id })
                } catch (e: ServerApiException) {
                    if (e.isUnreachable() || e.reason == ServerApiException.Reason.UNAUTHORIZED) throw e
                    setPending(_pendingEdits.value.map { if (it.id == edit.id) it.copy(conflict = e.detail ?: e.reason.name) else it })
                }
            }
            storeShelf(server)
            _lists.value = UnifiedLists.project(server)
            lastShelfRefresh = clock()
            // Statuses and ratings set aside or changed there come with the next full library.
            lastRemotePull = 0L
            return true
        } catch (e: IOException) {
            if (e is ServerApiException && !e.isUnreachable()) throw e
            return false
        }
    }

    private suspend fun send(api: ServerApi, connection: ServerConnection, edit: PendingEdit, server: Shelf, revision: Long): Shelf {
        val appId = edit.appId
        if (appId != null) {
            edit.status?.let { api.setPlayStatus(connection, appId, it.value, edit.at) }
            edit.rating?.let { api.setRating(connection, appId, it.value, edit.at) }
            edit.artwork?.let { art ->
                val localUpload = edit.artworkUploadLocalUrl
                val snapshot = if (localUpload != null) {
                    val url = localUpload.toHttpUrlOrNull() ?: throw IOException("Invalid local artwork upload reference")
                    val file = artwork?.get(url) ?: throw IOException("Local artwork upload file missing")
                    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                    api.uploadArtwork(connection, art.appId, slotForEdit(art), bytes)
                } else if (art.isResetAll()) {
                    api.clearArtwork(connection, art.appId)
                } else {
                    api.updateArtwork(connection, art.copy(at = art.at ?: edit.at))
                }
                artworkOverridesManager?.mergeFromServer(snapshot, mergeLocalMissing = true)
                lastRemotePull = 0L
            }
            return api.getShelf(connection, server)
        }
        val change = requireNotNull(edit.change)
        // The answer to an earlier attempt may have been lost on the way (for non-concurrent ops).
        if (change.schema < CHANGE_SCHEMA && server.has(change)) return server
        if (change.op == Operation.SOUVENIR_SAVE && change.souvenir != null) {
            uploadSouvenirImage(api, connection, change.souvenir)
        }
        val concurrencyOps = setOf(
            Operation.SAVE, Operation.GAME, Operation.ADD, Operation.UNLINK,
            Operation.RENAME, Operation.UP, Operation.DOWN, Operation.MOVE,
        )
        val replay = if (change.op in concurrencyOps) {
            fillBases(change, server).copy(
                revision = if (change.op in setOf(Operation.ADD, Operation.UNLINK, Operation.RENAME, Operation.UP, Operation.DOWN, Operation.MOVE))
                    minOf(change.revision, server.revision) else revision,
                at = edit.at,
                schema = CHANGE_SCHEMA,
            )
        } else change.copy(revision = revision, at = edit.at)
        return api.changeShelf(connection, replay, server, ownedKeys(replay))
    }

    /** Decides an edit in conflict: [mine] sends it over the server's version, otherwise it is forgotten. */
    suspend fun resolveConflict(id: String, mine: Boolean) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val edit = _pendingEdits.value.firstOrNull { it.id == id && it.conflict != null } ?: return@withLock
            val connection = settings.serverConnection.first()
            if (mine && connection != null) {
                val api = requireNotNull(serverApi)
                val server = api.getShelf(connection)
                storeShelf(send(api, connection, edit, server, server.revision))
                _lists.value = UnifiedLists.project(_shelf.value)
            }
            setPending(_pendingEdits.value.filterNot { it.id == id })
        }
    }

    // endregion

    /** What the catalogs found out about saved titles, and what comes next in each saga. */
    internal suspend fun applyCatalog(works: Map<String, Work>, upNext: List<UpNext>? = null) {
        awaitLoaded()
        remoteSyncLock.withLock {
            // A paired phone gets this from its server.
            if (settings.serverConnection.first() != null) return@withLock
            storeShelf(_shelf.value.withCatalog(works, upNext ?: _shelf.value.upNext))
        }
    }

    /** Adds titles from an imported history. */
    suspend fun importEntries(entries: List<Entry>) {
        awaitLoaded()
        remoteSyncLock.withLock {
            check(settings.serverConnection.first() == null) { "Import on the server." }
            storeShelf(_shelf.value.importing(entries, clock()))
        }
    }

    /**
     * A game saved from the store that has since been bought becomes the game in the library: its rating, notes, dates
     * and places in lists move over. Family games can go away again, so those are left as they are.
     */
    private suspend fun adoptOwnedGames() {
        if (_shelf.value.entries.values.none { it.work.kind == Kind.GAME && it.work.steamId != null }) return
        if (listOf(MEDIA_FILE, STATUS_FILE, RATINGS_FILE).any { it in corruptUserFiles }) return
        val owned = currentItems().filter { !it.familyShared && it.steamAppId != null }.sortedBy { !it.source.isSteam }
        remoteSyncLock.withLock {
            if (settings.serverConnection.first() != null) return@withLock
            val shelf = _shelf.value
            val moved = shelf.entries.values.mapNotNull { entry ->
                val id = entry.work.steamId.takeIf { entry.work.kind == Kind.GAME } ?: return@mapNotNull null
                owned.firstOrNull { it.steamAppId == id }?.let { entry to it.appId }
            }
            if (moved.isEmpty()) return@withLock
            storeShelf(shelf.adopting(moved.associate { (entry, appId) -> entry.work.key to UnifiedLists.ownedKey(appId) }))
            statuses.update { current ->
                current + moved.filter { it.second !in current }.mapNotNull { (entry, appId) ->
                    when {
                        entry.hidden -> PlayStatus.HIDDEN
                        entry.stage == Stage.DONE -> PlayStatus.FINISHED
                        entry.stage == Stage.DROPPED -> PlayStatus.DROPPED
                        entry.stage == Stage.ACTIVE -> PlayStatus.PLAYING
                        else -> null
                    }?.let { appId to it }
                }
            }
            ratings.update { current ->
                current + moved.filter { it.second !in current }.mapNotNull { (entry, appId) -> entry.rating?.let { appId to it } }
            }
        }
    }

    /** Starts a finished game again, keeping when it was finished before. */
    suspend fun replayGame(appId: Int) {
        // A second tap finds it already started again.
        if (item(appId)?.beaten != true) return
        val key = UnifiedLists.ownedKey(appId)
        val shelf = _shelf.value
        changeShelf(Change(Operation.GAME, key, game = (shelf.gameLogs[key] ?: GameLog.EMPTY).again(clock()), revision = shelf.revision))
        setPlayStatus(appId, PlayStatus.PLAYING)
    }

    /** Writes a change of status or rating down in the history, with the dates it implies. */
    private suspend fun logGame(before: GameItem?, status: PlayStatus?, rated: Boolean, at: Long) {
        if (before == null || status == PlayStatus.HIDDEN || !rated && before.status == PlayStatus.HIDDEN) return
        if (MEDIA_FILE in corruptUserFiles) return
        val after = item(before.appId) ?: return
        val was = before.asEntry(emptyMap()).stage
        val now = after.asEntry(emptyMap()).stage
        if (was == now && before.rating == after.rating) return
        storeShelf(_shelf.value.withGameEvent(UnifiedLists.ownedKey(after.appId), after.name, was, now, after.rating, at))
    }

    // region artwork overrides, private souvenirs and sync replay helpers

    suspend fun setArtworkSlot(appId: Int, slot: ArtworkSlot, url: String?, gameUuid: String = "") {
        val edit = ArtworkOverrideEdit(
            appId = appId,
            cover = if (slot == ArtworkSlot.COVER) url else null,
            hero = if (slot == ArtworkSlot.HERO) url else null,
            logo = if (slot == ArtworkSlot.LOGO) url else null,
            clearCover = slot == ArtworkSlot.COVER && url == null,
            clearHero = slot == ArtworkSlot.HERO && url == null,
            clearLogo = slot == ArtworkSlot.LOGO && url == null,
            gameUuid = gameUuid,
        )
        applyArtworkOverrideInternal(edit, null, null, resetAll = false)
    }

    suspend fun uploadArtworkSlot(appId: Int, slot: ArtworkSlot, bytes: ByteArray, gameUuid: String = "") {
        applyArtworkOverrideInternal(ArtworkOverrideEdit(appId = appId, gameUuid = gameUuid), bytes, slot, resetAll = false)
    }

    suspend fun clearArtworkOverride(appId: Int) {
        applyArtworkOverrideInternal(ArtworkOverrideEdit(appId = appId), null, null, resetAll = true)
    }

    private suspend fun applyArtworkOverrideInternal(
        edit: ArtworkOverrideEdit, uploadBytes: ByteArray?, uploadSlot: ArtworkSlot?, resetAll: Boolean,
    ) {
        awaitLoaded()
        require(edit.appId != 0) { "Invalid game id for artwork." }
        val manager = artworkOverridesManager ?: throw IllegalStateException("Artwork overrides are unavailable.")
        val localEdit = edit.copy(at = edit.at ?: clock())
        if (uploadBytes != null && uploadSlot != null) {
            manager.uploadAndApply(edit.appId, uploadBytes, uploadSlot, force = true, gameUuid = edit.gameUuid)
        } else if (resetAll || localEdit.isResetAll()) {
            manager.clearOverride(edit.appId)
        } else {
            manager.applyEdit(localEdit, force = true)
        }

        val connection = settings.serverConnection.first() ?: return
        val api = serverApi ?: throw IllegalStateException("ServerApi is required when connected to a server")
        val currentLocalSlotUrl = when (uploadSlot ?: slotForEdit(localEdit)) {
            ArtworkSlot.COVER -> manager.overrideFor(edit.appId)?.coverUrl
            ArtworkSlot.HERO -> manager.overrideFor(edit.appId)?.heroUrl
            ArtworkSlot.LOGO -> manager.overrideFor(edit.appId)?.logoUrl
        }
        val pending = PendingEdit(
            at = localEdit.at ?: clock(),
            base = _shelf.value.revision,
            title = currentItems().firstOrNull { it.appId == edit.appId }?.name ?: "Artwork",
            appId = edit.appId,
            artwork = localEdit.copy(cover = null, hero = null, logo = null).let { baseEdit ->
                // Preserve slot target values while sending only the edited slot.
                baseEdit.copy(
                    cover = localEdit.cover, hero = localEdit.hero, logo = localEdit.logo,
                    clearCover = localEdit.clearCover, clearHero = localEdit.clearHero, clearLogo = localEdit.clearLogo,
                )
            },
            artworkUploadLocalUrl = if (uploadBytes != null) currentLocalSlotUrl else null,
        )
        remoteSyncLock.withLock {
            if (waitingEdits.isNotEmpty()) {
                keepForLater(pending)
                sendWaiting(connection)
            } else {
                try {
                    val snapshot = if (uploadBytes != null && uploadSlot != null) {
                        api.uploadArtwork(connection, edit.appId, uploadSlot, uploadBytes)
                    } else if (resetAll || localEdit.isResetAll()) {
                        api.clearArtwork(connection, edit.appId)
                    } else {
                        api.updateArtwork(connection, localEdit)
                    }
                    manager.mergeFromServer(snapshot, mergeLocalMissing = true)
                } catch (e: IOException) {
                    if (!e.isUnreachable()) throw e
                    keepForLater(pending)
                }
            }
        }
    }

    suspend fun attachSouvenir(souvenir: Souvenir, imageBytes: ByteArray) {
        val blobs = imageBlobs ?: throw IllegalStateException("Souvenir storage is unavailable.")
        souvenir.validate()
        blobs.saveWithId(souvenir.imageId, imageBytes)
        changeShelf(
            Change(Operation.SOUVENIR_SAVE, souvenir = souvenir, revision = _shelf.value.revision, at = clock()),
        )
    }

    suspend fun deleteSouvenir(id: String) {
        val existing = _shelf.value.souvenirs.firstOrNull { it.id == id } ?: return
        changeShelf(Change(Operation.SOUVENIR_DELETE, key = id, revision = _shelf.value.revision))
        if (settings.serverConnection.first() == null) {
            pruneUnreferencedSouvenirBlobs()
        } else {
            imageBlobs?.let { blobs ->
                val stillUsed = _shelf.value.souvenirs.any { it.imageId == existing.imageId }
                if (!stillUsed) blobs.delete(existing.imageId)
            }
        }
    }

    /** Fetches a souvenir image (local first, then own server) into local [ImageBlobStore] for offline display. */
    suspend fun souvenirImageFile(imageId: String): java.io.File? {
        val blobs = imageBlobs ?: return null
        blobs.fileFor(imageId)?.let { return it }
        val connection = settings.serverConnection.first() ?: return null
        val api = serverApi ?: return null
        val bytes = api.getSouvenirImage(connection, imageId) ?: return null
        blobs.saveWithId(imageId, bytes)
        return blobs.fileFor(imageId)
    }

    private suspend fun uploadSouvenirImage(api: ServerApi, connection: ServerConnection, souvenir: Souvenir) {
        val blobs = imageBlobs ?: throw IOException("Local souvenir image store unavailable.")
        val file = blobs.fileFor(souvenir.imageId) ?: throw IOException("Local souvenir image missing.")
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        api.putSouvenirImage(connection, souvenir.imageId, bytes)
    }

    private suspend fun pruneUnreferencedSouvenirBlobs() {
        val blobs = imageBlobs ?: return
        val referenced = _shelf.value.souvenirs.mapTo(HashSet()) { it.imageId }
        for (id in blobs.ids()) if (id !in referenced) blobs.delete(id)
    }

    private suspend fun artworkOverrideClearInternal() {
        artworkOverridesManager?.clearAll()
    }

    private fun fillBases(change: Change, base: Shelf): Change = change.copy(
        baseEntry = change.baseEntry ?: base.entries[change.key],
        baseGame = change.baseGame ?: base.gameLogs[change.key],
        baseListKeys = change.baseListKeys ?: base.lists.firstOrNull { it.id == change.list }?.keys,
        baseListName = change.baseListName ?: base.lists.firstOrNull { it.id == change.list }?.name,
    )

    private fun slotForEdit(edit: ArtworkOverrideEdit): ArtworkSlot = when {
        edit.cover != null || edit.clearCover -> ArtworkSlot.COVER
        edit.hero != null || edit.clearHero -> ArtworkSlot.HERO
        else -> ArtworkSlot.LOGO
    }

    // endregion

    /** Everything the owner has made, without account, keys or anything a sync brings back. */
    suspend fun backup(): Backup = Backup(exported = clock(), data = exportUserOverrides(everything = true))

    /** JSON backup plus private souvenir and uploaded artwork images. */
    suspend fun backupArchive(json: kotlinx.serialization.json.Json): ByteArray {
        val blobs = imageBlobs ?: throw IllegalStateException("Souvenir storage is unavailable.")
        val store = artwork ?: throw IllegalStateException("Artwork storage is unavailable.")
        val overrides = artworkOverridesManager?.overrides?.value?.values.orEmpty()
        return BackupBundle.pack(backup(), json, blobs, store, overrides)
    }

    /** Restores a JSON or ZIP backup on this device. Linked phones restore on the server instead. */
    suspend fun restoreBytes(bytes: ByteArray, replace: Boolean, json: kotlinx.serialization.json.Json): Boolean {
        if (BackupBundle.isZip(bytes)) {
            val unpacked = BackupBundle.unpack(bytes, json)
            val blobs = imageBlobs ?: throw IllegalStateException("Souvenir storage is unavailable.")
            val store = artwork ?: throw IllegalStateException("Artwork storage is unavailable.")
            val adjusted = BackupBundle.restoreImages(unpacked, blobs, store)
            return restore(adjusted, replace)
        }
        val backup = try {
            json.decodeFromString(Backup.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            throw IllegalArgumentException("That file isn't an OmniShelf backup.")
        }
        require(backup.app == "OmniShelf") { "That file isn't an OmniShelf backup." }
        return restore(backup, replace)
    }

    /**
     * Puts a backup back. Merging keeps what is here when both have something; [replace] empties the library first, with a
     * copy left in [BEFORE_RESTORE_FILE]. False while the Steam library hasn't been read yet, which the games need.
     */
    suspend fun restore(backup: Backup, replace: Boolean): Boolean {
        awaitLoaded()
        require(backup.format in 1..Backup.FORMAT) { "That backup was made by a newer version." }
        check(settings.serverConnection.first() == null) { "Restore on the server." }
        // Anything wrong with the file has to show up before something is removed.
        backup.data.shelf?.let { Shelf().merge(it) { key -> key } }
        if (!canMerge(backup.data)) return false
        if (replace) {
            listOf(MEDIA_FILE, STATUS_FILE, RATINGS_FILE, TITLES_FILE, HLTB_FILE, STORE_FILE).forEach(::requireWritable)
            cache.write(BEFORE_RESTORE_FILE, Backup.serializer(), backup())
            remoteSyncLock.withLock {
                storeShelf(Shelf(revision = _shelf.value.revision + 1, version = 1))
                statuses.value = emptyMap()
                ratings.value = emptyMap()
                customTitles.value = emptyMap()
                // Matches made by hand and other platforms' games are in the backup too.
                hltbTimes.update { current -> current.filterValues { !it.manual } }
                synchronized(enrichmentLock) { store.value = store.value.filterValues { !it.manual } }
                settings.replaceImportedLibraries(LibrarySource.importable.associateWith { emptyList() })
                artworkOverridesManager?.let { m -> m.clearAll() }
            }
        }
        val merged = mergeUserOverrides(backup.data)
        flush()
        if (settings.serverConnection.first() == null) pruneUnreferencedSouvenirBlobs()
        return merged
    }

    fun shouldRefreshShelf(minIntervalMs: Long = SHELF_AUTO_REFRESH_INTERVAL_MS): Boolean =
        liveServerConnection.value != null && (lastShelfRefresh == 0L || clock() - lastShelfRefresh >= minIntervalMs)

    suspend fun refreshShelf(force: Boolean = true) {
        awaitLoaded()
        if (!force && !shouldRefreshShelf()) return
        remoteSyncLock.withLock {
            val connection = settings.serverConnection.first() ?: return@withLock
            if (waitingEdits.isNotEmpty()) {
                if (!sendWaiting(connection)) throw IOException("The server can't be reached.")
                return@withLock
            }
            storeShelf(requireNotNull(serverApi).getShelf(connection, _shelf.value))
            lastShelfRefresh = clock()
        }
    }

    private val games = MutableStateFlow<List<OwnedGame>>(emptyList())
    /** Steam Family games last fetched with a sign-in token; merged into [games] on every library sync. */
    private val familyGames = MutableStateFlow<List<OwnedGame>>(emptyList())
    private val store = MutableStateFlow<Map<Int, StoreInfo>>(emptyMap())
    private val proton = MutableStateFlow<Map<Int, ProtonInfo>>(emptyMap())
    private val hltbTimes = MutableStateFlow<Map<Int, HltbInfo>>(emptyMap())
    private val statuses = MutableStateFlow<Map<Int, PlayStatus>>(emptyMap())
    private val customTitles = MutableStateFlow<Map<Int, String>>(emptyMap())
    private val ratings = MutableStateFlow<Map<Int, Double>>(emptyMap())
    private val _lists = MutableStateFlow<List<GameList>>(emptyList())
    private val _tagNames = MutableStateFlow<Map<Int, String>>(emptyMap())
    private val tagLanguage = MutableStateFlow<String?>(null)
    private val _sync = MutableStateFlow(SyncStatus())
    private val _libraryStale = MutableStateFlow(false)
    private val _libraryStaleReason = MutableStateFlow<String?>(null)
    private val _loaded = MutableStateFlow(false)

    val lists: StateFlow<List<GameList>> = _lists.asStateFlow()
    val tagNames: StateFlow<Map<Int, String>> = _tagNames.asStateFlow()
    val sync: StateFlow<SyncStatus> = _sync.asStateFlow()
    val libraryStale: StateFlow<Boolean> = _libraryStale.asStateFlow()
    val libraryStaleReason: StateFlow<String?> = _libraryStaleReason.asStateFlow()
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** How many Steam Family games are in the library (also when they come from a connected server). */
    val familyGameCount: Flow<Int> = games.map { list -> list.count { it.familyShared } }.distinctUntilChanged()

    private val itemsCacheLock = Any()
    @Volatile
    private var itemsCache = ItemsSnapshot.EMPTY

    private val gameSources = combine(games, settings.importedGames, settings.serverConnection) { steamGames, imported, server ->
        Triple(steamGames, imported, server != null)
    }

    /** AppIDs currently in the library; only emits when the owned/imported game set changes, not on enrichment updates. */
    val knownAppIds: Flow<Set<Int>> = gameSources.map { (steamGames, imported, hasServer) ->
        val cap = steamGames.size + if (hasServer) 0 else imported.size
        HashSet<Int>((cap * 4 / 3) + 1).apply {
            for (g in steamGames) add(g.appId)
            if (!hasServer) for (g in imported) add(g.appId)
        }
    }.distinctUntilChanged()

    private val userOverrides = combine(statuses, customTitles, ratings) { st, ct, rt -> Triple(st, ct, rt) }

    private val artOverridesFlow: Flow<Map<Int, ArtworkOverride>> = artworkOverridesManager?.overrides ?: MutableStateFlow(emptyMap())
    private val overridesAndArt = combine(userOverrides, artOverridesFlow) { triple, art -> triple to art }

    private val itemSnapshots: Flow<ItemsSnapshot> = combine(gameSources, store, proton, hltbTimes, overridesAndArt) { gameSrc, s, p, h, combined ->
        val st = combined.first.first
        val ct = combined.first.second
        val rt = combined.first.third
        assembleItems(gameSrc.first, gameSrc.second, gameSrc.third, s, p, h, st, ct, rt, combined.second)
    }

    val items: Flow<List<GameItem>> = itemSnapshots.map { it.items }

    /** O(1) reactive lookup for one game; avoids scanning all items on unrelated sync flushes. */
    fun itemFlow(appId: Int): Flow<GameItem?> = itemSnapshots.map { it.byId[appId] }.distinctUntilChanged()

    /** Current library items; O(1) when nothing changed since the last read. */
    suspend fun currentItems(): List<GameItem> {
        awaitLoaded()
        return currentSnapshot().items
    }

    /** Current library indexed by appId; O(1) when nothing changed since the last read. */
    suspend fun itemsById(): Map<Int, GameItem> {
        awaitLoaded()
        return currentSnapshot().byId
    }

    /** O(1) lookup for a single game after the cache has loaded. */
    suspend fun item(appId: Int): GameItem? = itemsById()[appId]

    private suspend fun currentSnapshot(): ItemsSnapshot {
        val hasServer = settings.serverConnection.first() != null
        val imported = if (hasServer) emptyList() else settings.importedGames.first()
        val art = artworkOverridesManager?.overrides?.value.orEmpty()
        return assembleItems(games.value, imported, hasServer, store.value, proton.value, hltbTimes.value, statuses.value, customTitles.value, ratings.value, art)
    }

    private fun assembleItems(
        steamGames: List<OwnedGame>,
        imported: List<OwnedGame>,
        hasServer: Boolean,
        s: Map<Int, StoreInfo>,
        p: Map<Int, ProtonInfo>,
        h: Map<Int, HltbInfo>,
        st: Map<Int, PlayStatus>,
        ct: Map<Int, String>,
        rt: Map<Int, Double>,
        art: Map<Int, ArtworkOverride>,
    ): ItemsSnapshot {
        val cached = itemsCache
        if (cached.matches(steamGames, imported, hasServer, s, p, h, st, ct, rt, art)) return cached
        return synchronized(itemsCacheLock) {
            val current = itemsCache
            if (current.matches(steamGames, imported, hasServer, s, p, h, st, ct, rt, art)) return current
            val prevById = current.byId
            val capacity = steamGames.size + if (hasServer) 0 else imported.size
            val built = ArrayList<GameItem>(capacity)
            val byId = HashMap<Int, GameItem>((capacity * 4 / 3) + 1)
            fun addGame(game: OwnedGame) {
                val id = game.appId
                val si = s[id]
                val pi = p[id]
                val hi = h[id]
                val ps = st[id]
                val title = ct[id]
                val rating = rt[id]
                val artForGame = art[id]
                val existing = prevById[id]
                val item = if (existing != null &&
                    existing.game == game &&
                    existing.store === si &&
                    existing.proton === pi &&
                    existing.hltb === hi &&
                    existing.status == ps &&
                    existing.customTitle == title &&
                    existing.rating == rating &&
                    existing.artwork === artForGame
                ) {
                    existing
                } else {
                    GameItem(game, si, pi, hi, ps, title, rating, artForGame)
                }
                built += item
                byId[id] = item
            }
            steamGames.forEach(::addGame)
            if (!hasServer) imported.forEach(::addGame)
            ItemsSnapshot(steamGames, imported, hasServer, s, p, h, st, ct, rt, art, built, byId).also { itemsCache = it }
        }
    }

    private class ItemsSnapshot(
        val steamGames: List<OwnedGame>,
        val importedGames: List<OwnedGame>,
        val hasServer: Boolean,
        val store: Map<Int, StoreInfo>,
        val proton: Map<Int, ProtonInfo>,
        val hltb: Map<Int, HltbInfo>,
        val statuses: Map<Int, PlayStatus>,
        val customTitles: Map<Int, String>,
        val ratings: Map<Int, Double>,
        val artwork: Map<Int, ArtworkOverride>,
        val items: List<GameItem>,
        val byId: Map<Int, GameItem>,
    ) {
        fun matches(
            steamGames: List<OwnedGame>,
            importedGames: List<OwnedGame>,
            hasServer: Boolean,
            store: Map<Int, StoreInfo>,
            proton: Map<Int, ProtonInfo>,
            hltb: Map<Int, HltbInfo>,
            statuses: Map<Int, PlayStatus>,
            customTitles: Map<Int, String>,
            ratings: Map<Int, Double>,
            artwork: Map<Int, ArtworkOverride>,
        ): Boolean = this.steamGames === steamGames &&
            this.hasServer == hasServer &&
            (hasServer || this.importedGames === importedGames) &&
            this.store === store &&
            this.proton === proton &&
            this.hltb === hltb &&
            this.statuses === statuses &&
            this.customTitles === customTitles &&
            this.ratings === ratings &&
            this.artwork === artwork

        companion object {
            val EMPTY = ItemsSnapshot(
                emptyList(), emptyList(), false,
                emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(),
                emptyList(), emptyMap(),
            )
        }
    }

    suspend fun importLibrary(source: LibrarySource, text: String) {
        val titles = withContext(Dispatchers.Default) { LibraryImport.parse(text) }
        importLibraries(mapOf(source to titles))
    }

    suspend fun importLibraries(libraries: Map<LibrarySource, List<ImportedTitle>>, keepKnownPlaytime: Boolean = true) {
        if (libraries.isEmpty()) return
        settings.replaceImportedLibraries(libraries, keepKnownPlaytime)
        if (libraries.values.any { it.isNotEmpty() }) requestSyncPass()
    }

    suspend fun removeImportedLibrary(source: LibrarySource) = settings.replaceImportedLibraries(mapOf(source to emptyList()))

    private suspend fun findGame(appId: Int): OwnedGame? = when {
        settings.serverConnection.first() != null -> games.value.firstOrNull { it.appId == appId }
        appId < 0 -> settings.importedGames.first().firstOrNull { it.appId == appId }
        else -> games.value.firstOrNull { it.appId == appId }
    }

    private val launcher: SyncLauncher = launcher ?: InProcessLauncher()

    // Guards [syncing], [followUp], [pendingForce], and phase deferreds together, so a change can't slip in while a sync is deciding to end.
    private val syncLock = Any()
    private var syncing = false
    private var followUp = false
    private var pendingForce = false
    @Volatile private var activeSync: Job? = null
    private var currentPhaseDone: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { complete(Unit) }
    private var queuedPhaseDone: CompletableDeferred<Unit>? = null

    /** Completes once the current run has reset the status, which is later than [activeSync] ending. */
    @Volatile private var currentRun: Job? = null
    @Volatile private var initialLoadJob: Job? = null

    /** The sync options as they are now; a running sync checks them to stop a source the user turned off. */
    private val livePrefs = MutableStateFlow<SyncPrefs?>(null)
    private val liveServerConnection = MutableStateFlow<ServerConnection?>(null)
    @Volatile private var lastRemotePull: Long = 0L

    /** The sync options the repository has seen so far; lets tests wait for a settings change to arrive. */
    internal val observedSyncPrefs: StateFlow<SyncPrefs?> = livePrefs.asStateFlow()

    private val persisted = listOf(
        Persisted(games, GAMES_FILE, ListSerializer(OwnedGame.serializer())) { it },
        Persisted(familyGames, FAMILY_FILE, ListSerializer(OwnedGame.serializer())) { it },
        Persisted(store, STORE_FILE, ListSerializer(StoreInfo.serializer())) { it.values.toList() },
        Persisted(proton, PROTON_FILE, ListSerializer(ProtonInfo.serializer())) { it.values.toList() },
        Persisted(hltbTimes, HLTB_FILE, ListSerializer(HltbInfo.serializer())) { it.values.toList() },
        Persisted(statuses, STATUS_FILE, MapSerializer(Int.serializer(), PlayStatus.serializer())) { it },
        Persisted(customTitles, TITLES_FILE, MapSerializer(Int.serializer(), String.serializer())) { it },
        Persisted(ratings, RATINGS_FILE, MapSerializer(Int.serializer(), Double.serializer())) { it },
        // Standalone: a mirror of the lists in the shelf. Paired with a server: the offline copy of its lists.
        Persisted(_lists, LISTS_FILE, ListSerializer(GameList.serializer())) { it },
        Persisted(_tagNames, TAGS_FILE, MapSerializer(Int.serializer(), String.serializer())) { it },
        Persisted(tagLanguage, TAG_LANGUAGE_FILE, String.serializer()) { it ?: SteamLanguage.ENGLISH },
    )
    private val persistLock = Mutex()
    // Serializes server snapshot pulls with server-backed edits so an older snapshot cannot overwrite a newer edit.
    private val remoteSyncLock = Mutex()
    // Serializes read-modify-write updates to custom lists. Lock order: remoteSyncLock -> listLock -> persistLock.
    private val listLock = Mutex()
    // Leaf lock guarding in-memory mutations to [store] and [proton] together so Steam match changes and ProtonDB writes are atomic.
    private val enrichmentLock = Any()

    init {
        initialLoadJob = scope.launch {
            val gen = loadGeneration.get()
            loadFromDisk(gen)
            if (loadGeneration.get() == gen) {
                val connection = settings.serverConnection.first()
                liveServerConnection.value = connection
                persisted.forEach { it.markWritten() }
                restorePull(connection)
            }
            _loaded.value = true
        }
        // Long-lived watchers run directly on [scope] so clearAll() cancelling initialLoadJob never stops them.
        scope.launch {
            awaitLoaded()
            writeChangesPeriodically()
        }
        scope.launch {
            awaitLoaded()
            settings.serverConnection.collect { liveServerConnection.value = it }
        }
        scope.launch {
            awaitLoaded()
            watchSyncPrefs()
        }
        scope.launch {
            awaitLoaded()
            try {
                adoptOwnedGames()
            } catch (e: IOException) {
                // A disk error; it is tried again with the next sync.
            }
        }
    }

    suspend fun awaitLoaded() {
        _loaded.first { it }
    }

    /** Waits up to [timeoutMs] for [phase] (or the current sync's Steam owned-games fetch phase) to finish. */
    suspend fun waitForLibraryPhase(
        phase: Deferred<Unit> = synchronized(syncLock) { queuedPhaseDone ?: currentPhaseDone },
        timeoutMs: Long = 20_000L,
    ): Boolean = withTimeoutOrNull(timeoutMs) { phase.await(); true } ?: false

    /** Checked whenever the app comes to the foreground. */
    suspend fun shouldAutoSync(): Boolean {
        awaitLoaded()
        if (settings.serverConnection.first() != null) {
            return games.value.isEmpty() || clock() - lastRemotePull > REMOTE_AUTO_SYNC_INTERVAL_MS
        }
        if (settings.account.first() == null) return false
        val last = settings.syncPrefs.first().lastLibrarySync
        val languageChanged = _tagNames.value.isNotEmpty() && (tagLanguage.value ?: SteamLanguage.ENGLISH) != storeLanguage()
        val importedNeedsEnrichment = settings.importedGames.first().any { store.value[it.appId] == null }
        return games.value.isEmpty() || clock() - last > AUTO_SYNC_INTERVAL_MS || languageChanged || importedNeedsEnrichment
    }

    /** Reloads the library from Steam (or the connected server), then fills in anything missing or stale. */
    fun sync(force: Boolean = false) {
        requestSync(force)
    }

    /** Starts a sync or queues a forced follow-up pass when a sync is already running. */
    fun requestSync(force: Boolean = false): SyncRequestResult = requestSyncHandle(force).result

    /** Starts or queues a sync and returns a handle whose [SyncRequestHandle.libraryPhase] completes after its library fetch. */
    fun requestSyncHandle(force: Boolean = false): SyncRequestHandle = startSync(force, reusePhase = null)

    private fun startSync(force: Boolean, reusePhase: CompletableDeferred<Unit>?): SyncRequestHandle {
        // Shown as running straight away, so the UI doesn't flicker while the work is being scheduled.
        var targetPhase: CompletableDeferred<Unit>
        while (true) {
            val current = _sync.value
            if (current.running) {
                val phase = synchronized(syncLock) {
                    if (force) {
                        followUp = true
                        pendingForce = true
                        if (!syncing) currentPhaseDone
                        else (queuedPhaseDone ?: (reusePhase ?: CompletableDeferred<Unit>()).also { queuedPhaseDone = it })
                    } else {
                        currentPhaseDone
                    }
                }
                if (reusePhase != null && phase !== reusePhase) {
                    phase.invokeOnCompletion { reusePhase.complete(Unit) }
                }
                return SyncRequestHandle(
                    if (force) SyncRequestResult.QUEUED else SyncRequestResult.ALREADY_RUNNING,
                    phase,
                )
            }
            val next = reusePhase ?: CompletableDeferred()
            val started = synchronized(syncLock) {
                if (_sync.compareAndSet(current, current.copy(running = true, phase = null, done = 0, total = 0))) {
                    currentPhaseDone = next
                    queuedPhaseDone = null
                    true
                } else {
                    false
                }
            }
            if (started) {
                targetPhase = next
                break
            }
        }
        if (liveServerConnection.value != null) {
            scope.launch { runSync(force) }
        } else {
            launcher.start(force)
        }
        return SyncRequestHandle(SyncRequestResult.STARTED, targetPhase)
    }

    fun cancelSync() {
        val wasSyncing = synchronized(syncLock) {
            followUp = false
            pendingForce = false
            currentPhaseDone.complete(Unit)
            queuedPhaseDone?.complete(Unit)
            queuedPhaseDone = null
            syncing
        }
        launcher.stop()
        activeSync?.cancel()
        // Nothing had started yet: clear the "scheduled" state ourselves.
        if (!wasSyncing) finish(null)
    }

    /**
     * Stops the sync and waits until its status is reset. Waiting only for the passes to end isn't enough:
     * a caller that goes on to sync() could still find the old run marked as running and be ignored.
     */
    private suspend fun stopSync() {
        cancelSync()
        currentRun?.join()
    }

    /** As [runSync] below; a forced sync refreshes everything cached so far. */
    suspend fun runSync(force: Boolean) = runSync(refreshBefore = if (force) clock() else null)

    /**
     * Runs a sync in the caller's coroutine (the WorkManager worker, in the app) and returns when it ends.
     * Returns at once if another sync is already running. Cancelling the caller stops the sync cleanly.
     *
     * With [refreshBefore], everything fetched up to that time is fetched again whatever its age ("Refresh
     * everything"). It is a time rather than a flag so that a refresh which is stopped and run again (after
     * the process died, say) carries on where it stopped instead of starting over.
     */
    suspend fun runSync(refreshBefore: Long?) {
        val (run, effectiveRefreshBefore) = synchronized(syncLock) {
            if (syncing) {
                if (refreshBefore != null) {
                    followUp = true
                    pendingForce = true
                    if (queuedPhaseDone == null) queuedPhaseDone = CompletableDeferred()
                }
                return
            }
            syncing = true
            // Preserve any forced request queued between scheduling and acquiring syncLock by folding it into this pass.
            val foldedForce = pendingForce
            followUp = false
            pendingForce = false
            val effective = refreshBefore ?: if (foldedForce) clock() else null
            Job().also { currentRun = it } to effective
        }
        var outcome: SyncProblem? = null
        var completed = false
        try {
            coroutineScope {
                val job = launch {
                    outcome = syncPasses(effectiveRefreshBefore)
                    completed = true
                }
                activeSync = job
                job.join()
            }
        } finally {
            activeSync = null
            val (again, againForce, carriedPhase) = synchronized(syncLock) {
                syncing = false
                finish(outcome)
                val f = followUp.also { followUp = false }
                val pf = pendingForce.also { pendingForce = false }
                val q = queuedPhaseDone.also { queuedPhaseDone = null }
                currentPhaseDone.complete(Unit)
                if (!(f && completed)) q?.complete(Unit)
                Triple(f, pf, if (f && completed) q else null)
            }
            run.complete()
            withContext(NonCancellable) { flush() }
            // A setting or forced refresh was requested right as the last pass ended.
            if (again && completed) startSync(force = againForce, reusePhase = carriedPhase)
        }
    }

    /** Runs passes until no setting changed during the last one; returns the first problem, if any. */
    private suspend fun syncPasses(initialRefreshBefore: Long?): SyncProblem? {
        var refreshBefore = initialRefreshBefore
        val problems = mutableListOf<SyncProblem>()
        return try {
            awaitLoaded()
            while (runPass(refreshBefore, problems)) {
                val (again, nextForce) = synchronized(syncLock) {
                    val f = followUp.also { followUp = false }
                    val pf = pendingForce.also { pendingForce = false }
                    if (f) {
                        currentPhaseDone = queuedPhaseDone ?: CompletableDeferred()
                        queuedPhaseDone = null
                    }
                    f to pf
                }
                if (!again) break
                refreshBefore = if (nextForce) clock() else null
            }
            problems.firstOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncProblem.Failed(e)
        }
    }

    private fun completeCurrentLibraryPhase() {
        synchronized(syncLock) { currentPhaseDone.complete(Unit) }
    }

    /** One sync pass; false if there's no account to sync. */
    private suspend fun runPass(refreshBefore: Long?, problems: MutableList<SyncProblem>): Boolean {
        val server = settings.serverConnection.first()
        if (server != null) return runRemotePass(server, force = refreshBefore != null, problems)

        val account = settings.account.first()?.takeIf { it.apiKey.isNotBlank() } ?: run {
            completeCurrentLibraryPhase()
            return false
        }
        val prefs = settings.syncPrefs.first()
        val imported = settings.importedGames.first()
        setPhase(SyncPhase.LIBRARY, 0, 0)
        val owned = try {
            val rawFresh = steam.getOwnedGames(account.apiKey, account.steamId, prefs.includeFreeGames)
                .map { it.withCanonicalIdentity() }
            val freshOwned = rawFresh.filter { it.source.isSteam && !it.familyShared }
            val previousSteam = games.value.filter { it.source.isSteam && !it.familyShared }
            val drop = previousSteam.size - freshOwned.size
            val freeToggled = prefs.includeFreeGames != prefs.lastSyncedIncludeFree
            val implausibleDrop = previousSteam.isNotEmpty() &&
                (freshOwned.isEmpty() || (!freeToggled && drop > maxOf(20, previousSteam.size / 5)))
            if (implausibleDrop) {
                val reason = LibraryRepositoryReason.IMPLAUSIBLE_DROP.name
                settings.recordLibraryStale(reason, prefs.includeFreeGames)
                _libraryStale.value = true
                _libraryStaleReason.value = reason
                val problem = IllegalStateException(
                    "Steam returned an implausible library shrink (${freshOwned.size} vs ${previousSteam.size}); kept last complete library.",
                )
                problems += SyncProblem.LibraryNotRefreshed(problem)
                games.value
            } else {
                withFamily(rawFresh, familyGames.value).map { it.withCanonicalIdentity() }.also { merged ->
                    games.value = merged
                    flush()
                    settings.recordLibrarySyncComplete(clock(), prefs.includeFreeGames)
                    _libraryStale.value = false
                    _libraryStaleReason.value = null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (games.value.isEmpty() && imported.isEmpty()) throw e
            settings.recordLibraryStale(LibraryRepositoryReason.FETCH_FAILED.name)
            _libraryStale.value = true
            _libraryStaleReason.value = LibraryRepositoryReason.FETCH_FAILED.name
            problems += SyncProblem.LibraryNotRefreshed(e)
            games.value
        } finally {
            completeCurrentLibraryPhase()
        }
        adoptOwnedGames()

        val language = storeLanguage()
        if (refreshBefore != null || _tagNames.value.isEmpty() || (tagLanguage.value ?: SteamLanguage.ENGLISH) != language) {
            attempt { steam.getTagNames(language) }?.let {
                _tagNames.value = it
                tagLanguage.value = language
            }
        }
        syncStore(owned, imported, refreshBefore, language)?.let(problems::add)
        syncNonSteamStore(imported, refreshBefore, language)
        onLibrarySynced(currentItems().map { it.game })
        if (prefs.autoProtonDb) syncProton(owned + imported, refreshBefore)?.let(problems::add)
        if (prefs.autoHltb) syncHltb(owned + imported, refreshBefore)?.let(problems::add)
        return true
    }

    private suspend fun runRemotePass(
        server: ServerConnection,
        force: Boolean,
        problems: MutableList<SyncProblem>,
    ): Boolean {
        val api = requireNotNull(serverApi) { "ServerApi is required when connected to a server" }
        setPhase(SyncPhase.LIBRARY, 0, 0)
        try {
            val triggerAt = if (force) {
                val now = clock()
                api.triggerSync(server, force = true, wait = true)
                now
            } else {
                null
            }
            remoteSyncLock.withLock {
                val current = settings.serverConnection.first() ?: return@withLock
                // The server's library must include this phone's edits before it replaces the copy here.
                if (!sendWaiting(current)) throw IOException("The server can't be reached.")
                val fetch = api.getLibraryConditional(current, ifNoneMatch = if (force) null else pulledEtag(current))
                if (fetch.snapshot != null) {
                    val fresh = triggerAt == null || fetch.snapshot.lastLibrarySync >= triggerAt
                    applyRemoteSnapshot(fetch.snapshot, updateProfile = true, markPulled = fresh)
                    rememberPull(current, fetch.etag)
                } else {
                    fetch.lastLibrarySync?.let { settings.setLastLibrarySync(it) }
                    fetch.libraryStale?.let { stale ->
                        settings.setLibraryStaleFlag(stale, fetch.libraryStaleReason)
                        _libraryStale.value = stale
                        _libraryStaleReason.value = if (stale) fetch.libraryStaleReason else null
                    }
                    lastRemotePull = clock()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (games.value.isEmpty()) throw e
            problems += SyncProblem.LibraryNotRefreshed(e)
        } finally {
            completeCurrentLibraryPhase()
        }
        return true
    }

    /** Complete server-side library snapshot served to connected mobile clients. */
    suspend fun snapshot(): LibrarySnapshot? = versionedSnapshot(withEtag = false)?.snapshot

    /**
     * The snapshot with an ETag made from its content alone, so it stays the same across restarts and syncs that
     * find nothing new. [LibrarySnapshot.lastLibrarySync] isn't part of it. Hashed again only after a change.
     */
    suspend fun versionedSnapshot(): VersionedSnapshot? = versionedSnapshot(withEtag = true)

    private suspend fun versionedSnapshot(withEtag: Boolean): VersionedSnapshot? {
        awaitLoaded()
        val account = settings.account.first()
            ?.let { RemoteAccount(it.steamId, it.personaName, it.avatarUrl, it.profileUrl) } ?: return null
        val imported = settings.importedGames.first()
        val lastSync = settings.syncPrefs.first().lastLibrarySync
        val content = libraryContent()
        val snapshot = LibrarySnapshot(
            account = account,
            games = content.games + imported,
            store = content.store.values.toList(),
            proton = content.proton.values.toList(),
            hltb = content.hltb.values.toList(),
            statuses = content.statuses,
            tagNames = content.tagNames,
            lists = content.lists,
            customTitles = content.customTitles,
            ratings = content.ratings,
            lastLibrarySync = lastSync,
            shelf = content.shelf,
            libraryStale = content.libraryStale,
            libraryStaleReason = content.libraryStaleReason,
            artworkOverrides = content.artworkOverrides,
            artworkOverridesRevision = artworkOverridesManager?.revision?.value ?: 0L,
        )
        if (!withEtag) return VersionedSnapshot(snapshot, etag = "")
        val known = servedEtag?.takeIf {
            it.content.isSameAs(content) && it.account == account && it.imported == imported
        }
        val etag = known?.etag ?: withContext(Dispatchers.Default) { snapshot.contentEtag() }
            .also { servedEtag = ServedEtag(content, account, imported, it) }
        return VersionedSnapshot(snapshot, etag)
    }

    /**
     * Books, films, manual entries and imported non-Steam libraries don't depend on a completed Steam import.
     * Steam game IDs do: without the library, they would all look unknown.
     */
    private suspend fun canMerge(overrides: UserOverridesImport): Boolean {
        fun String.isSteamGame() = startsWith("owned-") && !startsWith("owned--")
        val needsSteamIds = overrides.statuses.isNotEmpty() || overrides.ratings.isNotEmpty() ||
            overrides.manualHltb.isNotEmpty() ||
            overrides.lists.any { list -> list.entries.any { it.appId != null } } ||
            overrides.shelf?.lists.orEmpty().any { list -> list.keys.any { it.isSteamGame() } } ||
            overrides.shelf?.gameLogs.orEmpty().keys.any { it.isSteamGame() } ||
            (overrides.shelf == null && overrides.importedGames.isEmpty() && overrides.imported.isEmpty() && overrides.lists.isEmpty())
        return !needsSteamIds || settings.syncPrefs.first().lastLibrarySync > 0L && games.value.isNotEmpty()
    }

    /**
     * Merges a client's local statuses, manual HLTB/Steam matches, alternative titles and custom lists into the
     * server without overwriting existing server overrides. Returns false if the server hasn't completed its
     * initial Steam library sync yet, so the client can retry without losing local overrides.
     */
    suspend fun mergeUserOverrides(overrides: UserOverridesImport): Boolean {
        awaitLoaded()
        if (!canMerge(overrides)) return false
        val ownedGames = games.value
        if (overrides.importedGames.isNotEmpty()) {
            settings.mergeImportedLibraries(
                overrides.importedGames.map { entry ->
                    OwnedGame(
                        appId = 0,
                        name = entry.name,
                        playtimeForever = entry.minutesPlayed ?: 0,
                        source = entry.source,
                        playtimeKnown = entry.minutesPlayed != null,
                    )
                },
            )
        }
        val steamIds = ownedGames.mapTo(HashSet()) { it.appId }
        val importedByKey = settings.importedGames.first().associateBy {
            it.source to it.name.lowercase(Locale.ROOT)
        }

        val incomingStatuses = HashMap<Int, PlayStatus>()
        for ((appId, status) in overrides.statuses) {
            if (appId > 0 && appId in steamIds) incomingStatuses[appId] = status
        }
        val incomingRatings = HashMap<Int, Double>()
        for ((appId, rating) in overrides.ratings) {
            if (appId > 0 && appId in steamIds) {
                runCatching { GameRating.validate(rating) }.getOrNull()?.let { incomingRatings[appId] = it }
            }
        }
        val incomingHltb = HashMap<Int, HltbInfo>()
        for (info in overrides.manualHltb) {
            if (info.appId > 0 && info.appId in steamIds && info.manual) {
                incomingHltb[info.appId] = info
            }
        }
        val incomingTitles = HashMap<Int, String>()
        val incomingStore = HashMap<Int, StoreInfo>()
        for (entry in overrides.imported) {
            val target = importedByKey[entry.source to entry.name.lowercase(Locale.ROOT)] ?: continue
            entry.status?.let { incomingStatuses[target.appId] = it }
            entry.rating?.let { r ->
                runCatching { GameRating.validate(r) }.getOrNull()?.let { incomingRatings[target.appId] = it }
            }
            entry.hltb?.takeIf { it.manual }?.let { incomingHltb[target.appId] = it.copy(appId = target.appId) }
            runCatching { CustomTitle.normalize(entry.customTitle) }.getOrNull()
                ?.takeIf { it != target.name }
                ?.let { incomingTitles[target.appId] = it }
            entry.store?.takeIf { it.manual }?.let { s ->
                val validSteamId = s.steamAppId?.takeIf { it > 0 }
                incomingStore[target.appId] = if (s.found && validSteamId != null) {
                    s.copy(appId = target.appId, steamAppId = validSteamId, manual = true)
                } else {
                    StoreInfo(appId = target.appId, fetchedAt = s.fetchedAt, found = false, manual = true)
                }
            }
        }

        // Fail atomically before mutating any state if any target user-data file is quarantined read-only.
        if (overrides.shelf != null) requireWritable(MEDIA_FILE)
        if (incomingStatuses.isNotEmpty()) requireWritable(STATUS_FILE)
        if (incomingRatings.isNotEmpty()) requireWritable(RATINGS_FILE)
        if (incomingHltb.isNotEmpty()) requireWritable(HLTB_FILE)
        if (incomingStore.isNotEmpty()) requireWritable(STORE_FILE)
        if (incomingTitles.isNotEmpty()) requireWritable(TITLES_FILE)
        if (overrides.lists.isNotEmpty()) requireWritable(MEDIA_FILE)

        overrides.shelf?.let { other ->
            remoteSyncLock.withLock {
                storeShelf(shelf.value.merge(other) { key ->
                    val id = key.removePrefix("owned-").toIntOrNull()
                    if (id != null && id in steamIds) "owned-$id"
                    else overrides.importedKeys[key]?.let { ref ->
                        importedByKey[ref.source to ref.name?.lowercase(Locale.ROOT)]?.let { "owned-${it.appId}" }
                    }
                })
            }
        }

        if (incomingStatuses.isNotEmpty()) {
            statuses.update { current ->
                val merged = HashMap(current)
                for ((id, st) in incomingStatuses) merged.putIfAbsent(id, st)
                merged
            }
        }
        if (incomingRatings.isNotEmpty()) {
            ratings.update { current ->
                val merged = HashMap(current)
                for ((id, rt) in incomingRatings) merged.putIfAbsent(id, rt)
                merged
            }
        }
        if (incomingHltb.isNotEmpty()) {
            hltbTimes.update { current ->
                val merged = HashMap(current)
                for ((id, info) in incomingHltb) {
                    if (merged[id]?.manual != true) merged[id] = info
                }
                merged
            }
        }
        if (incomingStore.isNotEmpty()) {
            synchronized(enrichmentLock) {
                val merged = HashMap(store.value)
                val staleProton = mutableListOf<Int>()
                for ((id, info) in incomingStore) {
                    val existing = merged[id]
                    if (existing?.manual != true) {
                        if (existing?.steamAppId != info.steamAppId) staleProton += id
                        merged[id] = info
                    }
                }
                store.value = merged
                if (staleProton.isNotEmpty()) proton.value = proton.value - staleProton
            }
        }
        var acceptedTitleIds: List<Int> = emptyList()
        if (incomingTitles.isNotEmpty()) {
            customTitles.update { current ->
                val merged = HashMap(current)
                val added = mutableListOf<Int>()
                for ((id, title) in incomingTitles) {
                    if (merged.putIfAbsent(id, title) == null) added += id
                }
                acceptedTitleIds = added
                merged
            }
        }
        if (overrides.lists.isNotEmpty()) {
            // A phone's game lists join the server's lists (all kept in the shelf) by name.
            remoteSyncLock.withLock {
                listLock.withLock {
                    val before = _shelf.value
                    val merged = before.lists.toMutableList()
                    val touched = LinkedHashSet<String>()
                    for (incoming in overrides.lists) {
                        val cleanName = runCatching { GameList.normalizeName(incoming.name) }.getOrNull() ?: continue
                        val resolved = incoming.entries.mapNotNull { entry ->
                            when {
                                entry.appId != null && entry.appId > 0 && entry.appId in steamIds -> entry.appId
                                entry.source != null && entry.name != null ->
                                    importedByKey[entry.source to entry.name.lowercase(Locale.ROOT)]?.appId
                                else -> null
                            }
                        }.distinct().map(UnifiedLists::ownedKey)
                        val existingIdx = merged.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
                        if (existingIdx >= 0) {
                            val existing = merged[existingIdx]
                            merged[existingIdx] = existing.copy(keys = (existing.keys + resolved).distinct())
                            touched += existing.id
                        } else if (merged.size < UnifiedLists.MAX_LISTS) {
                            val created = CollectionList(UUID.randomUUID().toString(), cleanName, resolved)
                            merged += created
                            touched += created.id
                        }
                    }
                    storeShelf(before.withLists(merged, touched))
                }
            }
        }
        if (acceptedTitleIds.isNotEmpty()) {
            val importedById = importedByKey.values.associateBy { it.appId }
            for (id in acceptedTitleIds) {
                importedById[id]?.let { rematchAfterTitleChange(it) }
            }
        }
        if (overrides.artworkOverrides.isNotEmpty()) {
            artworkOverridesManager?.mergeFromServer(
                ArtworkOverridesSnapshot(overrides.artworkOverrides.associateBy { it.appId }),
                mergeLocalMissing = true,
            )
        }
        return true
    }

    /** Captures local statuses, ratings, manual HLTB/Steam matches, alternative titles and custom lists to migrate when first connecting to a server. */
    /** [everything] also takes a shelf with nothing but lists of games, for a backup. */
    suspend fun exportUserOverrides(everything: Boolean = false): UserOverridesImport {
        awaitLoaded()
        val currentStatuses = statuses.value
        val currentRatings = ratings.value
        val currentHltb = hltbTimes.value
        val currentTitles = customTitles.value
        val currentStore = store.value
        val steamStatuses = currentStatuses.filterKeys { it > 0 }
        val steamRatings = currentRatings.filterKeys { it > 0 }
        val steamHltb = currentHltb.values.filter { it.appId > 0 && it.manual }
        val importedById = settings.importedGames.first().associateBy { it.appId }
        val importedOverrides = importedById.values.mapNotNull { game ->
            val st = currentStatuses[game.appId]
            val h = currentHltb[game.appId]?.takeIf { it.manual }
            val ct = currentTitles[game.appId]
            val s = currentStore[game.appId]?.takeIf { it.manual }
            val r = currentRatings[game.appId]
            if (st == null && h == null && ct == null && s == null && r == null) null
            else ImportedGameOverride(game.source, game.name, st, h, ct, s, r)
        }
        val listOverrides = _lists.value.map { list ->
            val entries = list.appIds.mapNotNull { id ->
                if (id > 0) ListEntryOverride(appId = id)
                else importedById[id]?.let { ListEntryOverride(source = it.source, name = it.name) }
            }
            ListOverride(list.name, entries)
        }
        // Lists of games alone also travel as list overrides, which every server version understands; the shelf
        // goes along only when it holds media (so pairing with a server too old for media still works).
        val media = shelf.value.takeIf { shelf ->
            everything || shelf.entries.isNotEmpty() || shelf.history.isNotEmpty() || shelf.gameLogs.isNotEmpty() || shelf.views.isNotEmpty() ||
                shelf.souvenirs.isNotEmpty() || shelf.activeSessions.isNotEmpty() || shelf.sessionHistory.isNotEmpty() ||
                shelf.lists.any { list -> list.keys.any { UnifiedLists.appIdOf(it) == null } }
        }
        val refs = (media?.lists.orEmpty().flatMap { it.keys } + media?.gameLogs.orEmpty().keys).distinct().mapNotNull { key ->
            importedById[key.removePrefix("owned-").toIntOrNull()]?.let {
                key to ListEntryOverride(source = it.source, name = it.name)
            }
        }.toMap()
        val importedGamesList = importedById.values.map { game ->
            ImportedGameEntry(game.source, game.name, if (game.playtimeKnown) game.playtimeForever else null)
        }
        return UserOverridesImport(
            steamStatuses, steamHltb, importedOverrides, listOverrides, steamRatings, media, refs, importedGamesList,
            artworkOverrides = artworkOverridesManager?.overrides?.value?.values?.toList().orEmpty(),
        )
    }

    /**
     * Connects to a self-hosted SteamShelf server, preserving existing local statuses and manual
     * HLTB matches for the same Steam account when switching from standalone mode.
     */
    suspend fun connectToServer(rawUrl: String, rawToken: String) {
        val url = ServerUrl.normalize(rawUrl)
            ?: throw ServerApiException(ServerApiException.Reason.INVALID_URL)
        val token = rawToken.trim()
        if (token.isEmpty()) throw ServerApiException(ServerApiException.Reason.UNAUTHORIZED)
        val api = requireNotNull(serverApi) { "ServerApi is required to connect to a server" }
        val connection = ServerConnection(url, token)

        awaitLoaded()
        stopSync()
        remoteSyncLock.withLock {
            val initialFetch = api.getLibraryConditional(connection, ifNoneMatch = null)
            val initial = requireNotNull(initialFetch.snapshot)
            val existingServer = settings.serverConnection.first()
            if (existingServer != null && _pendingEdits.value.isNotEmpty()) {
                // Its revisions mean nothing to another server, which must not be overwritten without asking.
                if (existingServer.url != connection.url) setPending(_pendingEdits.value.map { it.copy(conflict = it.conflict ?: OTHER_SERVER) })
                else if (!sendWaiting(connection)) throw IOException("The server can't be reached.")
            }
            val localAccount = settings.account.first()
            if (localAccount != null && localAccount.steamId != initial.account.steamId) {
                throw ServerApiException(ServerApiException.Reason.ACCOUNT_MISMATCH)
            }
            // Known only when the server's copy is used as it came; merging changes it.
            var etag: String? = null
            val shouldMerge = existingServer == null && localAccount != null
            val snapshot = if (shouldMerge) {
                val exported = exportUserOverrides()
                // A server from before the media library can still take the games. Only their history stays behind.
                val gamesOnly = exported.shelf?.let { shelf ->
                    shelf.entries.isEmpty() && shelf.lists.all { list -> list.keys.all { UnifiedLists.appIdOf(it) != null } }
                } == true
                val overrides = if (initial.shelf == null && gamesOnly) exported.copy(shelf = null) else exported
                if (overrides.shelf != null && initial.shelf == null) {
                    throw ServerApiException(ServerApiException.Reason.NOT_FOUND, "Update the server before merging media.")
                }
                if (overrides.shelf != null || overrides.statuses.isNotEmpty() || overrides.ratings.isNotEmpty() ||
                    overrides.manualHltb.isNotEmpty() || overrides.imported.isNotEmpty() ||
                    overrides.importedGames.isNotEmpty() || overrides.lists.isNotEmpty()
                ) {
                    api.mergeOverrides(connection, overrides)
                } else {
                    etag = initialFetch.etag
                    initial
                }
            } else {
                etag = initialFetch.etag
                initial
            }

            settings.saveServerConnection(connection, snapshot.account, snapshot.lastLibrarySync)
            liveServerConnection.value = connection
            applyRemoteSnapshot(snapshot, updateProfile = false)
            rememberPull(connection, etag)
        }
        flush()
    }

    /** Triggers a Steam/ProtonDB/HLTB sync on the connected server and pulls the latest library. */
    suspend fun triggerServerSync(force: Boolean = false) {
        awaitLoaded()
        val server = settings.serverConnection.first() ?: return
        val api = requireNotNull(serverApi)
        val triggerAt = clock()
        api.triggerSync(server, force, wait = true)
        remoteSyncLock.withLock {
            val current = settings.serverConnection.first() ?: return@withLock
            if (!sendWaiting(current)) throw IOException("The server can't be reached.")
            val fetch = api.getLibraryConditional(current, ifNoneMatch = null)
            fetch.snapshot?.let { snap ->
                val fresh = !force || snap.lastLibrarySync >= triggerAt
                applyRemoteSnapshot(snap, updateProfile = true, markPulled = fresh)
                rememberPull(current, fetch.etag)
            }
        }
        flush()
    }

    /** Disconnects from the server; returns to standalone mode if a local API key exists, otherwise signs out. */
    suspend fun disconnectFromServer() {
        awaitLoaded()
        stopSync()
        if (settings.hasLocalApiKey()) {
            remoteSyncLock.withLock {
                listLock.withLock {
                    val localBySourceTitle = settings.importedGames.first().associateBy { it.source to it.name.lowercase(Locale.ROOT) }
                    val remoteById = games.value.associateBy { it.appId }
                    val remoteIdToLocalId: Map<Int, Int> = remoteById.values
                        .filter { it.appId < 0 }
                        .mapNotNull { remote ->
                            localBySourceTitle[remote.source to remote.name.lowercase(Locale.ROOT)]?.let { local ->
                                remote.appId to local.appId
                            }
                        }.toMap()
                    val remoteIds = games.value.associateBy { "owned-${it.appId}" }
                    storeShelf(shelf.value.copy(lists = shelf.value.lists.map { list ->
                        list.copy(keys = list.keys.mapNotNull { key ->
                            if (!key.startsWith("owned--")) key else remoteIds[key]?.let {
                                localBySourceTitle[it.source to it.name.lowercase(Locale.ROOT)]?.let { game -> "owned-${game.appId}" }
                            }
                        })
                    }))
                    settings.clearServerConnection()
                    liveServerConnection.value = null
                    lastRemotePull = 0L
                    pulled = null
                    lastShelfRefresh = 0L
                    games.update { list -> list.filter { it.source.isSteam } }
                    synchronized(enrichmentLock) {
                        store.value = buildMap {
                            for ((id, info) in store.value) {
                                if (id > 0) put(id, info)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, info.copy(appId = localId)) }
                            }
                        }
                        proton.value = buildMap {
                            for ((id, info) in proton.value) {
                                if (id > 0) put(id, info)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, info.copy(appId = localId)) }
                            }
                        }
                    }
                    statuses.update { map ->
                        buildMap {
                            for ((id, v) in map) {
                                if (id > 0) put(id, v)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, v) }
                            }
                        }
                    }
                    customTitles.update { map ->
                        buildMap {
                            for ((id, v) in map) {
                                if (id > 0) put(id, v)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, v) }
                            }
                        }
                    }
                    ratings.update { map ->
                        buildMap {
                            for ((id, v) in map) {
                                if (id > 0) put(id, v)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, v) }
                            }
                        }
                    }
                    hltbTimes.update { map ->
                        buildMap {
                            for ((id, v) in map) {
                                if (id > 0) put(id, v)
                                else remoteIdToLocalId[id]?.let { localId -> put(localId, v.copy(appId = localId)) }
                            }
                        }
                    }
                    // Lists live in the shelf: point the server's imported-game IDs at this phone's own.
                    // The server's lists (from an older server, only in its game list snapshot) stay on the phone too.
                    val before = _shelf.value
                    fun localId(id: Int): Int? = if (id > 0) id else remoteIdToLocalId[id]
                    val remapped = before.lists.map { list ->
                        list.copy(keys = list.keys.mapNotNull { key ->
                            val id = UnifiedLists.appIdOf(key) ?: return@mapNotNull key
                            localId(id)?.let(UnifiedLists::ownedKey)
                        }.distinct())
                    }
                    storeShelf(before.remapGameLogs { key ->
                        UnifiedLists.appIdOf(key)?.let(::localId)?.let(UnifiedLists::ownedKey)
                    })
                    setPending(emptyList())
                    val fromServer = _lists.value.map { list -> list.copy(appIds = list.appIds.mapNotNull(::localId).distinct()) }
                    storeShelf(_shelf.value.withLists(UnifiedLists.adoptServerLists(remapped, fromServer), (remapped.map { it.id } + fromServer.map { it.id })))
                }
            }
            flush()
            sync()
        } else {
            clearAll()
            settings.clearAccount()
        }
    }

    private suspend fun applyRemoteSnapshot(
        snapshot: LibrarySnapshot,
        updateProfile: Boolean,
        markPulled: Boolean = true,
    ) {
        // In server-connected mode the server is the source of truth and any corrupt local copy was already quarantined.
        if (corruptUserFiles.isNotEmpty()) {
            corruptUserFiles.clear()
            _persistenceWarning.value = null
        }
        snapshot.shelf?.let { storeShelf(it) }
        artworkOverridesManager?.mergeFromServer(
            ArtworkOverridesSnapshot(snapshot.artworkOverrides, snapshot.artworkOverridesRevision),
            mergeLocalMissing = _pendingEdits.value.any { it.conflict == null },
        )
        games.value = snapshot.games.map { it.withCanonicalIdentity() }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, OwnedGame::name))
        _libraryStale.value = snapshot.libraryStale
        _libraryStaleReason.value = snapshot.libraryStaleReason
        settings.setLibraryStaleFlag(snapshot.libraryStale, snapshot.libraryStaleReason)
        synchronized(enrichmentLock) {
            store.value = snapshot.store.associateBy(StoreInfo::appId)
            proton.value = snapshot.proton.associateBy(ProtonInfo::appId)
        }
        hltbTimes.value = snapshot.hltb.associateBy(HltbInfo::appId)
        statuses.value = snapshot.statuses
        customTitles.value = snapshot.customTitles
        ratings.value = snapshot.ratings.mapNotNull { (id, v) ->
            runCatching { id to GameRating.validate(v) }.getOrNull()
        }.toMap()
        listLock.withLock { _lists.value = snapshot.lists }
        _tagNames.value = snapshot.tagNames
        if (updateProfile) settings.updateRemoteProfile(snapshot.account, snapshot.lastLibrarySync)
        if (markPulled) lastRemotePull = clock()
    }

    /**
     * Replaces the Steam Family games with the ones shared with the account now. [accessToken] is a
     * short-lived Steam sign-in token; it's used for this request only and never stored. When connected to
     * a server, the server fetches and keeps the list. Returns how many family games the library now has.
     */
    suspend fun importFamilyLibrary(accessToken: String): Int {
        awaitLoaded()
        val server = settings.serverConnection.first()
        if (server != null) {
            val api = requireNotNull(serverApi)
            remoteSyncLock.withLock {
                if (!sendWaiting(server)) throw IOException("The server can't be reached.")
                val snapshot = api.importFamily(server, accessToken)
                applyRemoteSnapshot(snapshot, updateProfile = true)
            }
            flush()
            return games.value.count { it.familyShared }
        }
        val account = settings.account.first() ?: throw IllegalStateException("Sign in first.")
        val shared = steam.getFamilySharedGames(accessToken, account.steamId)
        familyGames.value = shared
        games.update { current -> withFamily(current.filterNot { it.familyShared }, shared) }
        flush()
        // Fetch store details, ratings and times for the new games.
        requestSyncPass()
        return games.value.count { it.familyShared }
    }

    /** Takes the Steam Family games out of the library until they're imported again. */
    suspend fun removeFamilyLibrary() {
        awaitLoaded()
        val server = settings.serverConnection.first()
        if (server != null) {
            val api = requireNotNull(serverApi)
            remoteSyncLock.withLock {
                if (!sendWaiting(server)) throw IOException("The server can't be reached.")
                applyRemoteSnapshot(api.removeFamily(server), updateProfile = true)
            }
        } else {
            familyGames.value = emptyList()
            games.update { current -> current.filterNot { it.familyShared } }
        }
        flush()
    }

    /** Owned games plus the family games the account doesn't own itself, sorted by name. */
    private fun withFamily(owned: List<OwnedGame>, family: List<OwnedGame>): List<OwnedGame> {
        val ownedIds = owned.mapTo(HashSet()) { it.appId }
        return (owned + family.filter { it.appId !in ownedIds }).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, OwnedGame::name))
    }

    /** Fetches whatever is missing for one game right away (used by the detail screen), coalescing duplicate calls. */
    suspend fun ensureDetails(appId: Int) {
        awaitLoaded()
        val deferred = inFlightDetails.compute(appId) { _, existing ->
            if (existing != null && existing.isActive) existing
            else scope.async { ensureDetailsOnce(appId) }.also { created ->
                created.invokeOnCompletion { inFlightDetails.remove(appId, created) }
            }
        }!!
        deferred.await()
    }

    private suspend fun ensureDetailsOnce(appId: Int) = coroutineScope {
        val game = findGame(appId) ?: return@coroutineScope
        val server = settings.serverConnection.first()
        if (server != null) {
            val currentStore = store.value[appId]
            val currentProton = proton.value[appId]
            val currentHltb = hltbTimes.value[appId]
            val missing = currentHltb == null ||
                currentStore == null ||
                (resolvedSteamAppId(game, currentStore) != null && currentProton == null) ||
                needsHltbImageBackfill(game, currentStore, currentHltb)
            if (!missing) return@coroutineScope
            val api = requireNotNull(serverApi)
            // Keep remoteSyncLock unheld during network I/O so shelf/status edits don't stall.
            val details = attempt { api.ensureDetails(server, appId) } ?: return@coroutineScope
            remoteSyncLock.withLock {
                if (settings.serverConnection.first() != server) return@withLock
                synchronized(enrichmentLock) {
                    details.store?.let { info ->
                        val cur = store.value[appId]
                        if (cur === currentStore && cur?.manual != true) {
                            store.value = store.value + (appId to info)
                        }
                    }
                    details.proton?.let { info ->
                        val cur = proton.value[appId]
                        val expectedSteamId = resolvedSteamAppId(game, details.store ?: currentStore)
                        if (cur === currentProton && resolvedSteamAppId(game, store.value[appId]) == expectedSteamId) {
                            proton.value = proton.value + (appId to info)
                        }
                    }
                }
                details.hltb?.let { info ->
                    hltbTimes.update { current ->
                        val cur = current[appId]
                        if (cur === currentHltb && canUpdateHltb(cur, info)) current + (appId to info) else current
                    }
                }
            }
            return@coroutineScope
        }
        val now = clock()
        if (game.source.isSteam) {
            launch {
                if (store.value[appId] == null) {
                    attempt { steam.getStoreItems(listOf(appId), country(), now, storeLanguage()) }
                        ?.let { infos -> synchronized(enrichmentLock) { store.value = store.value + infos.associateBy(StoreInfo::appId) } }
                }
            }
            launch {
                if (proton.value[appId] == null) {
                    attempt { protonDb.summary(appId, now) }?.let { info ->
                        synchronized(enrichmentLock) { proton.value = proton.value + (appId to info) }
                    }
                }
            }
            launch {
                if (hltbTimes.value[appId] == null) {
                    attempt { lookupHltb(game) }?.let { info ->
                        hltbTimes.update { current -> if (appId in current) current else current + (appId to info) }
                    }
                }
            }
        } else {
            val needHltbNow = hltbTimes.value[appId] == null
            launch {
                var currentStore = store.value[appId]
                if (currentStore == null) {
                    val title = effectiveTitle(game)
                    attempt { lookupImportedStore(game, country(), now, storeLanguage(), title) }?.let { info ->
                        synchronized(enrichmentLock) {
                            if (store.value[appId] == null && effectiveTitle(game) == title) {
                                store.value = store.value + (appId to info)
                            }
                            currentStore = store.value[appId]
                        }
                    }
                }
                val steamId = resolvedSteamAppId(game, currentStore)
                if (steamId != null && proton.value[appId] == null) {
                    attempt { protonDb.summary(steamId, now).copy(appId = appId) }?.let { info ->
                        writeProtonIfMatching(game, steamId, info)
                    }
                }
                val existingHltb = hltbTimes.value[appId]
                if (!needHltbNow && existingHltb != null && needsHltbImageBackfill(game, currentStore, existingHltb)) {
                    val title = effectiveTitle(game)
                    val updated = if (existingHltb.manual) {
                        attempt { backfillHltbImage(existingHltb) }
                    } else {
                        attempt { lookupHltb(game, title) }
                    }
                    updated?.let { info ->
                        hltbTimes.update { current ->
                            val cur = current[appId]
                            if (cur === existingHltb && effectiveTitle(game) == title && canUpdateHltb(cur, info)) {
                                current + (appId to info)
                            } else {
                                current
                            }
                        }
                    }
                }
            }
            if (needHltbNow) {
                launch {
                    val title = effectiveTitle(game)
                    attempt { lookupHltb(game, title) }?.let { info ->
                        hltbTimes.update { current ->
                            if (appId in current || effectiveTitle(game) != title) current else current + (appId to info)
                        }
                    }
                }
            }
        }
    }

    suspend fun searchHltb(query: String): List<HltbGame> {
        val server = settings.serverConnection.first()
        if (server != null) return requireNotNull(serverApi).searchHltb(server, query)
        return hltb.search(query, size = 20)
    }

    suspend fun setHltbMatch(appId: Int, match: HltbGame) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateHltb(server, appId, HltbUpdate(HltbAction.PICK, match))
                if (updated != null) {
                    hltbTimes.update { it + (appId to updated) }
                }
                return
            }
            requireWritable(HLTB_FILE)
            hltbTimes.update { it + (appId to match.toInfo(appId, clock(), similarity = 1.0, manual = true)) }
        }
    }

    suspend fun setNoHltbMatch(appId: Int) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateHltb(server, appId, HltbUpdate(HltbAction.NONE))
                if (updated != null) {
                    hltbTimes.update { it + (appId to updated) }
                }
                return
            }
            requireWritable(HLTB_FILE)
            hltbTimes.update { it + (appId to HltbInfo(appId = appId, fetchedAt = clock(), manual = true)) }
        }
    }

    /** Accepts the current automatic match as correct, so it's no longer flagged and never replaced. */
    suspend fun confirmHltbMatch(appId: Int) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateHltb(server, appId, HltbUpdate(HltbAction.CONFIRM))
                if (updated != null) {
                    hltbTimes.update { it + (appId to updated) }
                }
                return
            }
            requireWritable(HLTB_FILE)
            hltbTimes.update { current ->
                val info = current[appId]?.takeIf { it.found } ?: return@update current
                current + (appId to info.copy(manual = true))
            }
        }
    }

    /** Throws away the cached match (manual or not) and runs automatic matching again. */
    suspend fun rematchHltb(appId: Int) {
        awaitLoaded()
        if (settings.serverConnection.first() != null) {
            remoteSyncLock.withLock {
                val server = settings.serverConnection.first() ?: return@withLock
                val updated = requireNotNull(serverApi).updateHltb(server, appId, HltbUpdate(HltbAction.AUTO))
                if (updated != null) {
                    hltbTimes.update { it + (appId to updated) }
                }
                return
            }
        }
        val game = findGame(appId) ?: return
        val info = lookupHltb(game)
        hltbTimes.update { it + (appId to info) }
    }

    /** Searches the Steam store for matching games, falling back to English when a localized search finds nothing. */
    suspend fun searchSteam(query: String): List<SteamStoreMatch> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val server = settings.serverConnection.first()
        if (server != null) return requireNotNull(serverApi).searchSteam(server, trimmed)
        val now = clock()
        val language = storeLanguage()
        val results = steam.searchStore(trimmed, country(), now, language, maxResults = 20)
        if (results.isNotEmpty() || language == SteamLanguage.ENGLISH) return results
        return steam.searchStore(trimmed, country(), now, SteamLanguage.ENGLISH, maxResults = 20)
    }

    /** Saves a hand-picked Steam store match for an imported game and fetches its ProtonDB rating. */
    suspend fun setSteamMatch(appId: Int, match: SteamStoreMatch) {
        require(match.appId > 0) { "Invalid Steam AppID." }
        awaitLoaded()
        remoteSyncLock.withLock {
            val game = findGame(appId) ?: return
            require(!game.source.isSteam) { "Steam games already have a fixed Steam AppID." }
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateSteamMatch(server, appId, SteamMatchUpdate(SteamMatchAction.PICK, match))
                applySteamDetailsUpdate(appId, updated.store, updated.proton)
                return
            }
            requireWritable(STORE_FILE)
            val now = clock()
            val language = storeLanguage()
            val localized = if (match.store.language != language) {
                attempt { steam.getStoreItems(listOf(match.appId), country(), now, language) }
                    ?.firstOrNull()
                    ?.takeIf { it.found }
            } else {
                null
            }
            val info = (localized ?: match.store).copy(
                appId = appId,
                fetchedAt = now,
                found = true,
                steamAppId = match.appId,
                manual = true,
            )
            synchronized(enrichmentLock) {
                store.value = store.value + (appId to info)
                proton.value = proton.value - appId
            }
            attempt { protonDb.summary(match.appId, now).copy(appId = appId) }?.let { rating ->
                writeProtonIfMatching(game, match.appId, rating)
            }
        }
    }

    /** Marks an imported game as not on Steam so auto-sync won't match it; clears any Steam ProtonDB rating. */
    suspend fun setNoSteamMatch(appId: Int) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val game = findGame(appId) ?: return
            require(!game.source.isSteam) { "Steam games already have a fixed Steam AppID." }
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateSteamMatch(server, appId, SteamMatchUpdate(SteamMatchAction.NONE))
                applySteamDetailsUpdate(appId, updated.store, updated.proton)
                return
            }
            requireWritable(STORE_FILE)
            synchronized(enrichmentLock) {
                store.value = store.value + (appId to StoreInfo(appId = appId, fetchedAt = clock(), found = false, manual = true))
                proton.value = proton.value - appId
            }
        }
    }

    /** Throws away the cached Steam match (manual or not) for an imported game and runs automatic matching again. */
    suspend fun rematchSteam(appId: Int) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val game = findGame(appId) ?: return
            require(!game.source.isSteam) { "Steam games already have a fixed Steam AppID." }
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateSteamMatch(server, appId, SteamMatchUpdate(SteamMatchAction.AUTO))
                applySteamDetailsUpdate(appId, updated.store, updated.proton)
                return
            }
            val now = clock()
            val info = lookupImportedStore(game, country(), now, storeLanguage())
            synchronized(enrichmentLock) {
                store.value = store.value + (appId to info)
                proton.value = proton.value - appId
            }
            val steamId = resolvedSteamAppId(game, info)
            if (steamId != null) {
                attempt { protonDb.summary(steamId, now).copy(appId = appId) }?.let { rating ->
                    writeProtonIfMatching(game, steamId, rating)
                }
            }
        }
    }

    /**
     * Sets or clears an alternative title for an imported game, keeping [OwnedGame.name] unchanged so future
     * library imports still match it. Immediately re-matches non-manual Steam/ProtonDB and HLTB entries.
     */
    suspend fun setCustomTitle(appId: Int, rawTitle: String?): String? {
        val normalized = CustomTitle.normalize(rawTitle)
        awaitLoaded()
        return remoteSyncLock.withLock {
            val game = findGame(appId) ?: throw NoSuchElementException("Game not found.")
            require(!game.source.isSteam) { "Alternative titles are only supported for imported games." }
            val effective = normalized?.takeIf { it != game.name }
            val server = settings.serverConnection.first()
            if (server != null) {
                val res = requireNotNull(serverApi).setCustomTitle(server, appId, effective)
                customTitles.update { current ->
                    val saved = res.customTitle
                    if (saved == null) current - appId else current + (appId to saved)
                }
                applySteamDetailsUpdate(appId, res.store, res.proton)
                hltbTimes.update { current ->
                    val h = res.hltb
                    if (h != null) current + (appId to h) else current - appId
                }
                return@withLock res.customTitle
            }

            requireWritable(TITLES_FILE)
            customTitles.update { current ->
                if (effective == null) current - appId else current + (appId to effective)
            }
            rematchAfterTitleChange(game)
            effective
        }
    }

    private suspend fun rematchAfterTitleChange(game: OwnedGame) = coroutineScope {
        val appId = game.appId
        val now = clock()
        val title = effectiveTitle(game)
        val baseStore = store.value[appId]
        val baseHltb = hltbTimes.value[appId]
        val rematchStore = baseStore?.manual != true
        val rematchHltb = baseHltb?.manual != true
        var steamIdForProton: Int? = null
        if (rematchStore) {
            val previousSteamId = baseStore?.steamAppId
            val info = attempt { lookupImportedStore(game, country(), now, storeLanguage(), title) }
            synchronized(enrichmentLock) {
                val cur = store.value[appId]
                if (cur?.manual != true && cur === baseStore && effectiveTitle(game) == title) {
                    if (info != null) {
                        store.value = store.value + (appId to info)
                        steamIdForProton = resolvedSteamAppId(game, info)
                        if (previousSteamId != steamIdForProton) {
                            proton.value = proton.value - appId
                        }
                    } else {
                        store.value = store.value - appId
                        proton.value = proton.value - appId
                    }
                }
            }
        }
        val targetSteamId = steamIdForProton
        if (targetSteamId != null && proton.value[appId] == null) {
            launch {
                attempt { protonDb.summary(targetSteamId, now).copy(appId = appId) }?.let { rating ->
                    writeProtonIfMatching(game, targetSteamId, rating)
                }
            }
        }
        if (rematchHltb) {
            launch {
                val info = attempt { lookupHltb(game, title) }
                hltbTimes.update { current ->
                    val cur = current[appId]
                    if (cur?.manual == true || cur !== baseHltb || effectiveTitle(game) != title) current
                    else if (info != null) current + (appId to info)
                    else current - appId
                }
            }
        }
    }

    private fun writeProtonIfMatching(game: OwnedGame, expectedSteamId: Int, info: ProtonInfo) {
        synchronized(enrichmentLock) {
            if (resolvedSteamAppId(game, store.value[game.appId]) == expectedSteamId) {
                proton.value = proton.value + (game.appId to info)
            }
        }
    }

    private fun applySteamDetailsUpdate(appId: Int, newStore: StoreInfo?, newProton: ProtonInfo?) {
        synchronized(enrichmentLock) {
            store.value = if (newStore != null) store.value + (appId to newStore) else store.value - appId
            proton.value = if (newProton != null) proton.value + (appId to newProton) else proton.value - appId
        }
    }

    /** Sets the user's status for a game; null goes back to automatic. */
    suspend fun setPlayStatus(appId: Int, status: PlayStatus?, at: Long? = null) {
        awaitLoaded()
        remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            val before = item(appId)
            // Behind the edits that already wait, or an older one would be sent after this one.
            var waits = server != null && waitingEdits.isNotEmpty()
            if (server != null) {
                if (!waits) waits = !reaches { requireNotNull(serverApi).setPlayStatus(server, appId, status) }
            } else {
                requireWritable(STATUS_FILE)
            }
            statuses.update { if (status == null) it - appId else it + (appId to status) }
            if (waits) keepForLater(PendingEdit(appId = appId, status = PendingEdit.Status(status), at = clock(), base = pendingBase(), title = before?.name.orEmpty()))
            // The server writes its own history, which arrives with the next refresh.
            if (server == null || waits) logGame(before, status, rated = false, at = at?.coerceIn(0, clock()) ?: clock()) else lastShelfRefresh = 0L
            if (server != null && waits) sendWaiting(server)
        }
    }

    /**
     * Sets playtime for an imported (non-Steam) game. [minutes] null marks playtime as unknown again.
     * Steam playtime always comes from Steam and cannot be edited here.
     */
    suspend fun setImportedPlaytime(appId: Int, minutes: Int?) {
        val validated = ManualPlaytime.validateMinutes(minutes)
        awaitLoaded()
        remoteSyncLock.withLock {
            val game = findGame(appId) ?: throw NoSuchElementException("Game not found.")
            require(!game.source.isSteam) { "Playtime can only be set for imported games." }
            val server = settings.serverConnection.first()
            if (server != null) {
                requireNotNull(serverApi).setPlaytime(server, appId, validated)
                games.update { current ->
                    current.map { owned ->
                        if (owned.appId != appId) owned
                        else owned.copy(playtimeForever = validated ?: 0, playtimeKnown = validated != null)
                    }
                }
            } else {
                settings.updateImportedPlaytime(appId, validated)
            }
        }
    }

    /** Sets the user's rating (1.0–10.0 in 0.5 steps) for a game; null clears the rating. */
    suspend fun setRating(appId: Int, rating: Double?, at: Long? = null) {
        val validated = rating?.let(GameRating::validate)
        awaitLoaded()
        remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            val before = item(appId)
            var waits = server != null && waitingEdits.isNotEmpty()
            if (server != null) {
                if (!waits) waits = !reaches { requireNotNull(serverApi).setRating(server, appId, validated) }
            } else {
                requireWritable(RATINGS_FILE)
            }
            ratings.update { if (validated == null) it - appId else it + (appId to validated) }
            if (waits) keepForLater(PendingEdit(appId = appId, rating = PendingEdit.Rating(validated), at = clock(), base = pendingBase(), title = before?.name.orEmpty()))
            if (server == null || waits) logGame(before, before?.status, rated = true, at = at?.coerceIn(0, clock()) ?: clock()) else lastShelfRefresh = 0L
            if (server != null && waits) sendWaiting(server)
        }
    }

    /** False when the server can't be reached; any other failure is thrown. */
    private suspend fun reaches(call: suspend () -> Unit): Boolean = try {
        call()
        true
    } catch (e: IOException) {
        if (!e.isUnreachable()) throw e
        false
    }

    /** The last revision of the server's shelf this phone saw. */
    private fun pendingBase(): Long = waitingEdits.firstOrNull()?.base ?: _shelf.value.revision

    /** Creates a new empty custom list. Throws [IllegalArgumentException] on invalid or duplicate names. */
    suspend fun createList(name: String): GameList {
        val clean = GameList.normalizeName(name)
        awaitLoaded()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val created = requireNotNull(serverApi).createList(server, clean)
                listLock.withLock { _lists.update { current -> current.filterNot { it.id == created.id } + created } }
                return@withLock created
            }
            requireWritable(MEDIA_FILE)
            listLock.withLock {
                val before = _shelf.value
                require(before.lists.size < UnifiedLists.MAX_LISTS) { "You can create up to ${UnifiedLists.MAX_LISTS} lists." }
                require(before.lists.none { it.name.equals(clean, ignoreCase = true) }) { "A list named \"$clean\" already exists." }
                val created = CollectionList(UUID.randomUUID().toString(), clean)
                storeShelf(before.withLists(before.lists + created, listOf(created.id)))
                UnifiedLists.project(created)
            }
        }
    }

    /** Renames an existing custom list. */
    suspend fun renameList(listId: String, name: String): GameList {
        val clean = GameList.normalizeName(name)
        awaitLoaded()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateList(server, listId, UpdateListRequest(name = clean))
                listLock.withLock { replaceListLocked(updated) }
                return@withLock updated
            }
            require(_shelf.value.lists.none { it.id != listId && it.name.equals(clean, ignoreCase = true) }) {
                "A list named \"$clean\" already exists."
            }
            updateLocalList(listId) { it.copy(name = clean) }
        }
    }

    /** Deletes a custom list (the games themselves stay in the library). Returns false if it didn't exist. */
    suspend fun deleteList(listId: String): Boolean {
        awaitLoaded()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                requireNotNull(serverApi).deleteList(server, listId)
                listLock.withLock { _lists.update { current -> current.filterNot { it.id == listId } } }
                return@withLock true
            }
            requireWritable(MEDIA_FILE)
            listLock.withLock {
                val before = _shelf.value
                val remaining = before.lists.filterNot { it.id == listId }
                if (remaining.size == before.lists.size) return@withLock false
                storeShelf(before.withLists(remaining, listOf(listId)))
                true
            }
        }
    }

    /** Replaces the ordered game IDs in a custom list. */
    suspend fun setListGames(listId: String, appIds: List<Int>): GameList {
        awaitLoaded()
        val distinct = appIds.distinct()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).updateList(server, listId, UpdateListRequest(appIds = distinct))
                listLock.withLock { replaceListLocked(updated) }
                return@withLock updated
            }
            val knownIds = knownAppIds()
            updateLocalList(listId) { list ->
                val existingIds = UnifiedLists.gameIds(list.keys).toSet()
                list.copy(keys = UnifiedLists.replaceGames(list.keys, distinct.filter { it in knownIds || it in existingIds }))
            }
        }
    }

    /** Adds a game to the end of a custom list (no-op if already present). */
    suspend fun addGameToList(listId: String, appId: Int): GameList {
        awaitLoaded()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                var updated: GameList? = null
                if (waitingEdits.isEmpty() && reaches { updated = requireNotNull(serverApi).addGameToList(server, listId, appId) }) {
                    listLock.withLock { replaceListLocked(updated!!) }
                    mirrorList(server, updated!!)
                    return@withLock updated!!
                }
                return@withLock keepListEdit(Operation.ADD, listId, appId, server)
            }
            if (findGame(appId) == null) throw NoSuchElementException("Game not found.")
            val key = UnifiedLists.ownedKey(appId)
            updateLocalList(listId) { list -> if (key in list.keys) list else list.copy(keys = list.keys + key) }
        }
    }

    /** Removes a game from a custom list. */
    suspend fun removeGameFromList(listId: String, appId: Int): GameList {
        awaitLoaded()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                var updated: GameList? = null
                if (waitingEdits.isEmpty() && reaches { updated = requireNotNull(serverApi).removeGameFromList(server, listId, appId) }) {
                    listLock.withLock { replaceListLocked(updated!!) }
                    mirrorList(server, updated!!)
                    return@withLock updated!!
                }
                return@withLock keepListEdit(Operation.UNLINK, listId, appId, server)
            }
            val key = UnifiedLists.ownedKey(appId)
            updateLocalList(listId) { list -> list.copy(keys = list.keys - key) }
        }
    }

    /**
     * Brings over a list the server has just changed. Its revision matters as much as its games: an edit made offline
     * later starts from it, and with the old one it would look like a conflict.
     */
    private suspend fun mirrorList(server: ServerConnection, updated: GameList) {
        val shelf = _shelf.value
        try {
            storeShelf(requireNotNull(serverApi).getShelf(server, shelf))
            lastShelfRefresh = clock()
        } catch (e: IOException) {
            // The edit is saved there. Show its games now; the rest comes with the next refresh.
            storeShelf(shelf.copy(lists = shelf.lists.map {
                if (it.id == updated.id) it.copy(keys = UnifiedLists.replaceGames(it.keys, updated.appIds)) else it
            }))
            lastShelfRefresh = 0L
        }
    }

    private suspend fun keepListEdit(op: Operation, listId: String, appId: Int, server: ServerConnection): GameList {
        val key = UnifiedLists.ownedKey(appId)
        val list = _shelf.value.lists.firstOrNull { it.id == listId } ?: throw NoSuchElementException("List not found.")
        if ((key in list.keys) != (op == Operation.ADD)) {
            keepForLater(PendingEdit(change = Change(op, key, list = listId, revision = _shelf.value.revision), at = clock(),
                base = pendingBase(), title = list.name), setOf(key))
            sendWaiting(server)
        }
        return UnifiedLists.project(_shelf.value.lists.firstOrNull { it.id == listId } ?: list)
    }

    /** Moves a game earlier ([delta] < 0) or later ([delta] > 0) among visible library games in the list. */
    suspend fun moveGameInList(listId: String, appId: Int, delta: Int): GameList {
        awaitLoaded()
        if (delta == 0) return _lists.value.firstOrNull { it.id == listId } ?: throw NoSuchElementException("List not found.")
        val normalizedDelta = if (delta < 0) -1 else 1
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val updated = requireNotNull(serverApi).moveGameInList(server, listId, appId, normalizedDelta)
                listLock.withLock { replaceListLocked(updated) }
                return@withLock updated
            }
            val knownIds = knownAppIds()
            updateLocalList(listId) { list ->
                val ids = UnifiedLists.gameIds(list.keys).toMutableList()
                val idx = ids.indexOf(appId)
                var target = idx + normalizedDelta
                while (idx >= 0 && target in ids.indices && ids[target] !in knownIds) target += normalizedDelta
                if (idx < 0 || target !in ids.indices) return@updateLocalList list
                ids[idx] = ids[target].also { ids[target] = ids[idx] }
                list.copy(keys = UnifiedLists.replaceGames(list.keys, ids))
            }
        }
    }

    /**
     * Reorders the given games in a custom list without dropping games absent from [orderedAppIds]
     * (such as temporarily removed Steam Family titles or games added concurrently on another device).
     */
    suspend fun reorderListGames(listId: String, orderedAppIds: List<Int>): GameList {
        awaitLoaded()
        val distinct = orderedAppIds.distinct()
        return remoteSyncLock.withLock {
            val server = settings.serverConnection.first()
            if (server != null) {
                val api = requireNotNull(serverApi)
                val updated = try {
                    api.reorderListGames(server, listId, distinct)
                } catch (e: ServerApiException) {
                    if (e.reason != ServerApiException.Reason.NOT_FOUND) throw e
                    val local = _lists.value.firstOrNull { it.id == listId } ?: throw e
                    api.updateList(server, listId, UpdateListRequest(appIds = mergeListOrder(local.appIds, distinct)))
                }
                listLock.withLock { replaceListLocked(updated) }
                return@withLock updated
            }
            updateLocalList(listId) { list ->
                val ids = UnifiedLists.gameIds(list.keys)
                val merged = mergeListOrder(ids, distinct)
                if (merged == ids) list else list.copy(keys = UnifiedLists.replaceGames(list.keys, merged))
            }
        }
    }

    private suspend fun knownAppIds(): Set<Int> {
        val steamIds = games.value.mapTo(HashSet()) { it.appId }
        if (settings.serverConnection.first() == null) {
            settings.importedGames.first().forEach { steamIds += it.appId }
        }
        return steamIds
    }

    /** Changes one list in the shelf, where every list lives, and answers with the games in it. */
    private suspend fun updateLocalList(listId: String, change: (CollectionList) -> CollectionList): GameList {
        requireWritable(MEDIA_FILE)
        return listLock.withLock {
            val before = _shelf.value
            val index = before.lists.indexOfFirst { it.id == listId }
            if (index < 0) throw NoSuchElementException("List not found.")
            val updated = change(before.lists[index])
            storeShelf(before.withLists(before.lists.toMutableList().apply { set(index, updated) }, listOf(listId)))
            UnifiedLists.project(updated)
        }
    }

    private fun replaceListLocked(updated: GameList) {
        _lists.update { current ->
            val idx = current.indexOfFirst { it.id == updated.id }
            if (idx >= 0) current.toMutableList().apply { set(idx, updated) } else current + updated
        }
    }

    /** Clears ratings, times and store data (keeping the user's own matches, titles and statuses) and re-syncs. */
    suspend fun clearEnrichment() {
        awaitLoaded()
        stopSync()
        remoteSyncLock.withLock {
            catalog.clear()
            artwork?.clearCacheKeepUploads()
            artwork?.pin(shelf.value)
            artworkOverridesManager?.repin()
        }
        synchronized(enrichmentLock) {
            store.value = store.value.mapNotNull { (id, info) ->
                if (!info.manual) null
                else if (info.found) id to info.copy(fetchedAt = 0L)
                else id to info
            }.toMap()
            proton.value = emptyMap()
        }
        hltbTimes.update { current -> current.filterValues { it.manual } }
        sync()
    }

    /** Sign-out: stop syncing and forget everything about the account, including hand-made matches and statuses. */
    suspend fun clearAll() {
        loadGeneration.incrementAndGet()
        initialLoadJob?.cancel()
        initialLoadJob?.join()
        stopSync()
        remoteSyncLock.withLock {
            listLock.withLock {
                liveServerConnection.value = null
                lastRemotePull = 0L
                pulled = null
                lastShelfRefresh = 0L
                persistLock.withLock {
                    games.value = emptyList()
                    _libraryStale.value = false
                    _libraryStaleReason.value = null
                    familyGames.value = emptyList()
                    synchronized(enrichmentLock) {
                        store.value = emptyMap()
                        proton.value = emptyMap()
                    }
                    hltbTimes.value = emptyMap()
                    statuses.value = emptyMap()
                    customTitles.value = emptyMap()
                    ratings.value = emptyMap()
                    _lists.value = emptyList()
                    _tagNames.value = emptyMap()
                    tagLanguage.value = null
                    synchronized(itemsCacheLock) { itemsCache = ItemsSnapshot.EMPTY }
                    corruptUserFiles.clear()
                    _persistenceWarning.value = null
                    savedPull = null
                    // Marking the empty state as written keeps the periodic writer from recreating the files.
                    persisted.forEach { it.markWritten() }
                    _shelf.value = Shelf()
                    _pendingEdits.value = emptyList()
                    catalog.clear()
                    artworkOverrideClearInternal()
                    artwork?.clear()
                    imageBlobs?.clear()
                    cache.clear()
                }
            }
        }
        _loaded.value = true
        _sync.value = SyncStatus()
    }

    /** Writes every cache file whose data changed since it was last written. Called when the app goes to the background. */
    suspend fun flush() = flushFiles(persisted)

    private suspend fun flushFiles(targets: List<Persisted<*, *>>) {
        // Before the cache is loaded the flows are still empty, and writing them would wipe the files.
        if (!_loaded.value) return
        persistLock.withLock {
            if (pulled == null) dropSavedPull()
            var writeError: String? = null
            targets.forEach { p ->
                if (p.name in corruptUserFiles) return@forEach
                // The saved version promises that the files hold that exact library, so it goes before they change.
                val err = p.writeIfChanged(cache, beforeWrite = ::dropSavedPull)
                if (err != null) writeError = err
            }
            if (writeError == null && corruptUserFiles.isEmpty()) savePull()
            if (writeError != null) {
                _persistenceWarning.value = writeError
            } else if (corruptUserFiles.isEmpty() && _persistenceWarning.value?.startsWith("Failed to save ") == true) {
                _persistenceWarning.value = null
            }
        }
    }

    /** Remembers the pulled version across restarts, once every file holds what was pulled. */
    private suspend fun savePull() {
        val current = currentPull() ?: return
        val value = SavedPull(current.url, current.etag, installId)
        if (value == savedPull || !persisted.all { it.isWritten }) return
        dropSavedPull()
        try {
            cache.write(PULLED_FILE, SavedPull.serializer(), value)
            savedPull = value
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Only costs a full download the next time the app starts.
        }
    }

    // region sync phases

    private suspend fun syncStore(
        owned: List<OwnedGame>,
        imported: List<OwnedGame>,
        refreshBefore: Long?,
        language: String,
    ): SyncProblem? {
        val now = clock()
        fun storeDue(info: StoreInfo?): Boolean =
            info == null || refreshDue(info.fetchedAt, refreshBefore) ||
                now - info.fetchedAt > (if (info.found) STORE_TTL_MS else STORE_MISS_TTL_MS) ||
                // Fetched in another language: the device language changed since.
                (info.found && (info.language ?: SteamLanguage.ENGLISH) != language)

        val batchTargets = mutableListOf<Pair<Int, Int>>()
        val manualBatchIds = HashSet<Int>()
        val batchTitles = HashMap<Int, String?>()
        owned.forEach { game ->
            if (storeDue(store.value[game.appId])) batchTargets += game.appId to game.appId
        }
        val searchTargets = mutableListOf<OwnedGame>()
        imported.forEach { game ->
            val existing = store.value[game.appId]
            if (refreshBefore == null && existing?.fromNonSteamCatalog == true) return@forEach
            if (existing?.manual == true) {
                if (!existing.found) return@forEach
                val knownSteamId = existing.steamAppId?.takeIf { it > 0 } ?: return@forEach
                if (storeDue(existing)) {
                    batchTargets += game.appId to knownSteamId
                    manualBatchIds += game.appId
                }
                return@forEach
            }
            if (!storeDue(existing)) return@forEach
            val knownSteamId = existing?.takeIf { it.found }?.steamAppId?.takeIf { it > 0 }
            if (knownSteamId != null && refreshBefore == null) {
                batchTargets += game.appId to knownSteamId
                batchTitles[game.appId] = customTitles.value[game.appId]
            } else {
                searchTargets += game
            }
        }

        val total = batchTargets.size + searchTargets.size
        if (total == 0) return null
        var done = 0
        val failures = AtomicInteger()
        setPhase(SyncPhase.STORE, 0, total)

        if (batchTargets.isNotEmpty()) {
            val targetsBySteamId = batchTargets.groupBy({ it.second }, { it.first })
            val uniqueSteamIds = targetsBySteamId.keys.toList()
            val batches = uniqueSteamIds.chunked(STORE_BATCH_SIZE)
            val doneCount = AtomicInteger(done)
            val nextBatch = AtomicInteger()
            coroutineScope {
                val workers = minOf(STORE_BATCH_CONCURRENCY, batches.size)
                List(workers) {
                    launch {
                        while (true) {
                            val idx = nextBatch.getAndIncrement()
                            if (idx >= batches.size) break
                            val batch = batches[idx]
                            val infos = attempt { steam.getStoreItems(batch, country(), now, language) }
                            val batchTargetCount = batch.sumOf { targetsBySteamId.getValue(it).size }
                            if (infos == null) {
                                failures.incrementAndGet()
                            } else {
                                synchronized(enrichmentLock) {
                                    val current = store.value
                                    val updates = HashMap<Int, StoreInfo>(batchTargetCount)
                                    val clearedProton = mutableListOf<Int>()
                                    for (info in infos) {
                                        for (localId in targetsBySteamId.getValue(info.appId)) {
                                            if (localId > 0) {
                                                updates[localId] = info
                                            } else {
                                                val cur = current[localId]
                                                val isManualTarget = localId in manualBatchIds
                                                if (!isManualTarget && (cur?.manual == true || cur?.steamAppId != info.appId || customTitles.value[localId] != batchTitles[localId])) continue
                                                if (isManualTarget && (cur?.manual != true || cur.steamAppId != info.appId)) continue
                                                if (info.found) {
                                                    updates[localId] = info.copy(appId = localId, steamAppId = info.appId, manual = isManualTarget)
                                                } else if (isManualTarget && cur != null) {
                                                    updates[localId] = cur.copy(fetchedAt = now)
                                                } else {
                                                    updates[localId] = StoreInfo(appId = localId, fetchedAt = now, found = false)
                                                    clearedProton += localId
                                                }
                                            }
                                        }
                                    }
                                    if (updates.isNotEmpty()) store.value = current + updates
                                    if (clearedProton.isNotEmpty()) proton.value = proton.value - clearedProton
                                }
                            }
                            advancePhase(SyncPhase.STORE, doneCount.addAndGet(batchTargetCount), total)
                        }
                    }
                }.joinAll()
            }
            done = doneCount.get()
        }

        if (searchTargets.isNotEmpty()) {
            val byId = searchTargets.associateBy { it.appId }
            val consecutiveRateLimits = AtomicInteger()
            val lookupInputs = ConcurrentHashMap<Int, LookupInput<StoreInfo>>()
            try {
                runBatched(
                    phase = SyncPhase.STORE,
                    ids = searchTargets.map { it.appId },
                    concurrency = STEAM_SEARCH_CONCURRENCY,
                    target = store,
                    commitLock = enrichmentLock,
                    replace = { id, old, _ ->
                        val input = lookupInputs[id]
                        input != null &&
                            old?.manual != true &&
                            old === input.baseline &&
                            effectiveTitle(byId.getValue(id)) == input.title
                    },
                    onCommitted = { committed ->
                        val toClear = committed.mapNotNull { (id, info) ->
                            val prevSteamId = lookupInputs[id]?.baseline?.steamAppId
                            if (prevSteamId != info.steamAppId) id else null
                        }
                        if (toClear.isNotEmpty()) proton.value = proton.value - toClear
                    },
                    progressOffset = done,
                    progressTotal = total,
                ) { id ->
                    val game = byId.getValue(id)
                    val baseline = store.value[id]
                    if (baseline?.manual == true) return@runBatched null
                    val title = effectiveTitle(game)
                    lookupInputs[id] = LookupInput(title, baseline)
                    val info = lookupImportedStoreForSync(game, title, country(), now, language, consecutiveRateLimits)
                    if (info == null) failures.incrementAndGet()
                    delay(STEAM_SEARCH_SPACING_MS)
                    info
                }
            } catch (_: SteamSearchRateLimited) {
                failures.incrementAndGet()
            }
        }

        return if (failures.get() > 0) SyncProblem.StoreIncomplete else null
    }

    private suspend fun syncNonSteamStore(imported: List<OwnedGame>, refreshBefore: Long?, language: String) {
        val provider = nonSteamStoreProvider ?: return
        if (imported.isEmpty()) return
        val now = clock()
        val due = imported.filter { game ->
            val current = store.value[game.appId]
            current?.manual != true && !(current?.found == true && current.steamAppId != null) && (
                current == null || !current.fromNonSteamCatalog || refreshBefore != null ||
                    now - current.fetchedAt > NON_STEAM_TTL_MS
            )
        }.sortedBy { store.value[it.appId]?.fetchedAt ?: 0L }.take(NON_STEAM_MAX_PER_PASS)
        if (due.isEmpty()) return
        val next = AtomicInteger(0)
        val done = AtomicInteger(0)
        coroutineScope {
            repeat(minOf(2, due.size)) {
                launch {
                    while (true) {
                        val index = next.getAndIncrement()
                        if (index >= due.size) break
                        val game = due[index]
                        val found = try {
                            provider(game)?.takeIf { it.found }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        val entry = found?.copy(
                            appId = game.appId, fetchedAt = now,
                            steamAppId = store.value[game.appId]?.takeIf { it.manual == true }?.steamAppId,
                            fromNonSteamCatalog = true, language = language,
                        ) ?: StoreInfo(
                            appId = game.appId, fetchedAt = now, found = false, language = language, fromNonSteamCatalog = true,
                        )
                        synchronized(enrichmentLock) {
                            val current = store.value[game.appId]
                            if (current?.manual != true && !(current?.found == true && current.steamAppId != null)) {
                                store.value = store.value + (game.appId to entry)
                            }
                        }
                        advancePhase(SyncPhase.STORE, done.incrementAndGet(), due.size)
                    }
                }
            }
        }
    }

    private fun effectiveTitle(game: OwnedGame): String = customTitles.value[game.appId] ?: game.name

    private suspend fun lookupImportedStore(
        game: OwnedGame,
        countryCode: String,
        now: Long,
        language: String,
        title: String = effectiveTitle(game),
    ): StoreInfo {
        val queries = SteamMatcher.searchQueries(title)
        for (query in queries) {
            val candidates = steam.searchStore(query, countryCode, now, language)
            val best = SteamMatcher.bestMatch(title, candidates)
            if (best != null) {
                return best.store.copy(appId = game.appId, steamAppId = best.appId)
            }
        }
        if (language != SteamLanguage.ENGLISH) {
            for (query in queries) {
                val candidates = steam.searchStore(query, countryCode, now, SteamLanguage.ENGLISH)
                val best = SteamMatcher.bestMatch(title, candidates)
                if (best != null) {
                    val localized = attempt { steam.getStoreItems(listOf(best.appId), countryCode, now, language) }
                        ?.firstOrNull()
                        ?.takeIf { it.found }
                    return (localized ?: best.store).copy(appId = game.appId, steamAppId = best.appId)
                }
            }
        }
        return StoreInfo(appId = game.appId, fetchedAt = now, found = false)
    }

    private suspend fun lookupImportedStoreForSync(
        game: OwnedGame,
        title: String,
        countryCode: String,
        now: Long,
        language: String,
        consecutiveRateLimits: AtomicInteger,
    ): StoreInfo? = try {
        lookupImportedStore(game, countryCode, now, language, title).also {
            consecutiveRateLimits.set(0)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: SteamApiException) {
        if (e.reason == SteamApiException.Reason.RATE_LIMITED) {
            if (consecutiveRateLimits.incrementAndGet() >= STEAM_SEARCH_MAX_RATE_LIMITS) {
                throw SteamSearchRateLimited()
            }
        }
        null
    } catch (_: Exception) {
        null
    }

    private suspend fun syncProton(allGames: List<OwnedGame>, refreshBefore: Long?): SyncProblem? {
        val now = clock()
        val freshBySteamId = HashMap<Int, ProtonInfo>()
        val todo = ArrayList<Pair<Int, Int>>()
        for (game in allGames) {
            val steamId = resolvedSteamAppId(game, store.value[game.appId]) ?: continue
            val info = proton.value[game.appId]
            val due = info == null || refreshDue(info.fetchedAt, refreshBefore) || now - info.fetchedAt > PROTON_TTL_MS
            if (due) {
                todo.add(game.appId to steamId)
            } else {
                freshBySteamId.putIfAbsent(steamId, info)
            }
        }
        if (todo.isEmpty()) return null
        val gameById = allGames.associateBy { it.appId }

        // Reuse fresh ProtonDB summaries across copies sharing the same Steam AppID without redundant HTTP calls.
        val reusedUpdates = HashMap<Int, Pair<Int, ProtonInfo>>()
        val remainingTodo = ArrayList<Pair<Int, Int>>(todo.size)
        for (pair in todo) {
            val (localId, steamId) = pair
            val fresh = freshBySteamId[steamId]
            if (fresh != null) {
                reusedUpdates[localId] = steamId to fresh.copy(appId = localId)
            } else {
                remainingTodo.add(pair)
            }
        }
        if (reusedUpdates.isNotEmpty()) {
            synchronized(enrichmentLock) {
                proton.update { current ->
                    val accepted = HashMap<Int, ProtonInfo>(reusedUpdates.size)
                    for ((id, entry) in reusedUpdates) {
                        val game = gameById[id]
                        if (game != null && resolvedSteamAppId(game, store.value[id]) == entry.first) {
                            accepted[id] = entry.second
                        }
                    }
                    if (accepted.isEmpty()) current else current + accepted
                }
            }
        }
        if (remainingTodo.isEmpty()) return null

        val localIdsBySteamId = remainingTodo.groupBy({ it.second }, { it.first })
        val uniqueSteamIds = localIdsBySteamId.keys.toList()
        val total = todo.size
        val done = AtomicInteger(reusedUpdates.size)
        val failures = AtomicInteger()
        val pending = ConcurrentHashMap<Int, Pair<Int, ProtonInfo>>()
        val nextIndex = AtomicInteger()

        fun flushPending() {
            if (pending.isNotEmpty()) {
                val snapshot = HashMap<Int, Pair<Int, ProtonInfo>>(pending.size)
                pending.forEach { (k, v) ->
                    if (pending.remove(k, v)) snapshot[k] = v
                }
                if (snapshot.isNotEmpty()) {
                    synchronized(enrichmentLock) {
                        proton.update { current ->
                            val accepted = HashMap<Int, ProtonInfo>(snapshot.size)
                            for ((id, entry) in snapshot) {
                                val game = gameById[id]
                                if (game != null && resolvedSteamAppId(game, store.value[id]) == entry.first) {
                                    accepted[id] = entry.second
                                }
                            }
                            if (accepted.isEmpty()) current else current + accepted
                        }
                    }
                }
            }
            setPhase(SyncPhase.PROTONDB, done.get(), total)
        }

        return try {
            coroutineScope {
                setPhase(SyncPhase.PROTONDB, done.get(), total)
                val flusher = launch {
                    while (isActive) {
                        delay(FLUSH_INTERVAL_MS)
                        flushPending()
                    }
                }
                try {
                    val workers = minOf(PROTON_CONCURRENCY, uniqueSteamIds.size)
                    List(workers) {
                        launch {
                            while (true) {
                                val idx = nextIndex.getAndIncrement()
                                if (idx >= uniqueSteamIds.size) break
                                if (livePrefs.value?.autoProtonDb == false) throw SourceTurnedOff()
                                val steamId = uniqueSteamIds[idx]
                                val localIds = localIdsBySteamId.getValue(steamId)
                                val stillMatched = localIds.filter { id ->
                                    resolvedSteamAppId(gameById.getValue(id), store.value[id]) == steamId
                                }
                                if (stillMatched.isNotEmpty()) {
                                    val fetched = attempt { protonDb.summary(steamId, now) }
                                    if (fetched == null) {
                                        failures.addAndGet(stillMatched.size)
                                    } else {
                                        for (id in stillMatched) {
                                            pending[id] = steamId to fetched.copy(appId = id)
                                        }
                                    }
                                }
                                done.addAndGet(localIds.size)
                            }
                        }
                    }.joinAll()
                } finally {
                    flusher.cancel()
                    flushPending()
                }
            }
            failures.get().takeIf { it > 0 }?.let { SyncProblem.ProtonIncomplete(it) }
        } catch (_: SourceTurnedOff) {
            null
        }
    }

    private class HltbSearchCache(private val maxEntries: Int = 1_024) {
        private val entries = object : LinkedHashMap<Pair<String, Int>, List<HltbGame>>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Int>, List<HltbGame>>) = size > maxEntries
        }

        suspend fun search(hltb: HltbApi, query: String, size: Int = 10): List<HltbGame> {
            val key = query.trim().lowercase(Locale.ROOT) to size
            entries[key]?.let { return it }
            return hltb.search(query, size).also { entries[key] = it }
        }
    }

    private suspend fun syncHltb(owned: List<OwnedGame>, refreshBefore: Long?): SyncProblem? {
        val now = clock()
        val freshHltbBySteamId = HashMap<Int, HltbInfo>()
        for (game in owned) {
            if (customTitles.value[game.appId] != null) continue
            val info = hltbTimes.value[game.appId] ?: continue
            if (!info.found) continue
            if (refreshDue(info.fetchedAt, refreshBefore) || now - info.fetchedAt > HLTB_TTL_MS) continue
            val sid = resolvedSteamAppId(game, store.value[game.appId]) ?: continue
            freshHltbBySteamId.putIfAbsent(sid, info)
        }
        val todo = owned
            .filter { game ->
                val info = hltbTimes.value[game.appId]
                when {
                    info == null -> true
                    needsHltbImageBackfill(game, store.value[game.appId], info) -> true
                    info.manual -> false
                    refreshDue(info.fetchedAt, refreshBefore) -> true
                    else -> now - info.fetchedAt > if (info.found) HLTB_TTL_MS else HLTB_MISS_TTL_MS
                }
            }
            // Recently played and never-played games first: that's what backlog planning needs.
            .sortedWith(compareByDescending<OwnedGame> { it.playtime2Weeks > 0 }.thenByDescending { it.playtimeForever == 0 })
        if (todo.isEmpty()) return null
        val byId = todo.associateBy { it.appId }
        val consecutiveFailures = AtomicInteger()
        val lookupInputs = ConcurrentHashMap<Int, LookupInput<HltbInfo>>()
        val searchCache = HltbSearchCache()
        return try {
            runBatched(
                phase = SyncPhase.HLTB,
                ids = todo.map { it.appId },
                concurrency = 1,
                target = hltbTimes,
                replace = { id, old, incoming ->
                    val input = lookupInputs[id]
                    input != null &&
                        old === input.baseline &&
                        effectiveTitle(byId.getValue(id)) == input.title &&
                        canUpdateHltb(old, incoming)
                },
            ) { id ->
                if (livePrefs.value?.autoHltb == false) throw SourceTurnedOff()
                val game = byId.getValue(id)
                val existing = hltbTimes.value[id]
                val title = effectiveTitle(game)
                lookupInputs[id] = LookupInput(title, existing)
                val outcome = if (existing?.manual == true && needsHltbImageBackfill(game, store.value[id], existing)) {
                    withHltbRetry { backfillHltbImage(existing, searchCache) }
                } else if (existing?.manual == true) {
                    return@runBatched null
                } else {
                    // Reuse an already-fresh HLTB match from another owned copy sharing the exact same Steam AppID.
                    val steamId = if (customTitles.value[id] == null) resolvedSteamAppId(game, store.value[id]) else null
                    val shared = steamId?.let { freshHltbBySteamId[it] }?.takeIf { it.appId != id }
                    if (shared != null) {
                        HltbOutcome.Ok(shared.copy(appId = id, manual = false))
                    } else {
                        withHltbRetry { lookupHltb(game, title, searchCache) }
                    }
                }
                when (outcome) {
                    is HltbOutcome.Ok -> {
                        consecutiveFailures.set(0)
                        if (outcome.info.found && customTitles.value[id] == null) {
                            resolvedSteamAppId(game, store.value[id])?.let { sid ->
                                freshHltbBySteamId.putIfAbsent(sid, outcome.info)
                            }
                        }
                        outcome.info
                    }
                    HltbOutcome.RateLimited -> {
                        // Pause and resume instead of burning through the unavailable-service counter.
                        delay(HLTB_RATE_LIMIT_BACKOFF_MS)
                        null
                    }
                    HltbOutcome.Failed -> {
                        if (consecutiveFailures.incrementAndGet() >= HLTB_MAX_CONSECUTIVE_FAILURES) throw HltbUnavailable()
                        null
                    }
                }
            }
            null
        } catch (_: HltbUnavailable) {
            SyncProblem.HltbUnavailable
        } catch (_: SourceTurnedOff) {
            null
        }
    }

    /** Whether a forced refresh asked for at [refreshBefore] still has to refetch data from [fetchedAt]. */
    private fun refreshDue(fetchedAt: Long, refreshBefore: Long?): Boolean =
        refreshBefore != null && fetchedAt <= refreshBefore

    private class HltbUnavailable : Exception()

    private class SteamSearchRateLimited : Exception()

    /** The user switched a source off in settings while its phase was running. */
    private class SourceTurnedOff : Exception()

    private fun resolvedSteamAppId(game: OwnedGame, info: StoreInfo?): Int? = when {
        game.source.isSteam -> game.appId
        info?.found == true -> info.steamAppId?.takeIf { it > 0 }
        else -> null
    }

    /** Pre-upgrade HLTB cache entries lacked [HltbInfo.imageUrl]; backfill once for non-Steam games without Steam art. */
    private fun needsHltbImageBackfill(game: OwnedGame, storeInfo: StoreInfo?, hltbInfo: HltbInfo?): Boolean =
        !game.source.isSteam &&
            storeInfo?.found != true &&
            hltbInfo != null &&
            hltbInfo.found &&
            hltbInfo.imageUrl == null

    /** A match the user picked while a sync ran wins, except when backfilling missing artwork onto the same match. */
    private fun canUpdateHltb(old: HltbInfo?, incoming: HltbInfo): Boolean =
        old?.manual != true || (incoming.manual && old.hltbId == incoming.hltbId && old.imageUrl == null)

    private sealed interface HltbOutcome {
        data class Ok(val info: HltbInfo) : HltbOutcome
        data object RateLimited : HltbOutcome
        data object Failed : HltbOutcome
    }

    private suspend fun withHltbRetry(block: suspend () -> HltbInfo): HltbOutcome {
        repeat(3) { attemptNo ->
            try {
                return HltbOutcome.Ok(block())
            } catch (_: HltbRateLimitedException) {
                if (attemptNo == 2) return HltbOutcome.RateLimited
                delay(HLTB_RATE_LIMIT_BACKOFF_MS * (attemptNo + 1))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return HltbOutcome.Failed
            }
        }
        return HltbOutcome.RateLimited
    }

    private suspend fun backfillHltbImage(
        existing: HltbInfo,
        searchCache: HltbSearchCache? = null,
    ): HltbInfo {
        val targetId = existing.hltbId ?: return existing
        val name = existing.name?.takeIf { it.isNotBlank() } ?: return existing.copy(imageUrl = "")
        val queries = (listOf(name, HltbMatcher.searchQuery(name)) + HltbMatcher.fallbackQueries(name)).distinct()
        for (query in queries) {
            val candidates = searchCache?.search(hltb, query, size = 20) ?: hltb.search(query, size = 20)
            val hit = candidates.firstOrNull { it.id == targetId }
            if (hit != null) return existing.copy(imageUrl = hit.imageUrl.orEmpty())
        }
        return existing.copy(imageUrl = "")
    }

    private class LookupInput<T>(val title: String, val baseline: T?)

    private suspend fun lookupHltb(
        game: OwnedGame,
        title: String = effectiveTitle(game),
        searchCache: HltbSearchCache? = null,
    ): HltbInfo {
        val now = clock()
        val year = store.value[game.appId]?.releaseDate?.takeIf { it > 0 }
            ?.let { Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year }
        suspend fun search(q: String): List<HltbGame> =
            searchCache?.search(hltb, q) ?: hltb.search(q)
        var best = HltbMatcher.bestMatch(title, year, search(HltbMatcher.searchQuery(title)))
        if (best == null) {
            for (query in HltbMatcher.fallbackQueries(title)) {
                best = HltbMatcher.bestMatch(title, year, search(query))
                if (best != null) break
            }
        }
        return best?.let { (match, score) -> match.toInfo(game.appId, now, score, manual = false) }
            ?: HltbInfo(appId = game.appId, fetchedAt = now)
    }

    /** Runs [fetch] over [ids] with a fixed worker pool, publishing results in batches to keep the UI smooth. */
    private suspend fun <T : Any> runBatched(
        phase: SyncPhase,
        ids: List<Int>,
        concurrency: Int,
        target: MutableStateFlow<Map<Int, T>>,
        commitLock: Any? = null,
        replace: (id: Int, old: T?, incoming: T) -> Boolean = { _, _, _ -> true },
        onCommitted: (Map<Int, T>) -> Unit = {},
        progressOffset: Int = 0,
        progressTotal: Int = ids.size,
        fetch: suspend (Int) -> T?,
    ) = coroutineScope {
        if (ids.isEmpty()) return@coroutineScope
        val pending = ConcurrentHashMap<Int, T>()
        val done = AtomicInteger()
        val nextIndex = AtomicInteger()
        fun flushPending() {
            if (pending.isNotEmpty()) {
                val snapshot = HashMap<Int, T>(pending.size)
                pending.forEach { (k, v) ->
                    if (pending.remove(k, v)) snapshot[k] = v
                }
                if (snapshot.isNotEmpty()) {
                    fun commit() {
                        var committed: Map<Int, T> = emptyMap()
                        target.update { current ->
                            val accepted = snapshot.filter { (id, incoming) -> replace(id, current[id], incoming) }
                            committed = accepted
                            if (accepted.isEmpty()) current else current + accepted
                        }
                        if (committed.isNotEmpty()) onCommitted(committed)
                    }
                    if (commitLock != null) synchronized(commitLock) { commit() } else commit()
                }
            }
            setPhase(phase, progressOffset + done.get(), progressTotal)
        }
        setPhase(phase, progressOffset, progressTotal)
        val flusher = launch {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                flushPending()
            }
        }
        try {
            val workers = minOf(concurrency.coerceAtLeast(1), ids.size)
            List(workers) {
                launch {
                    while (true) {
                        val index = nextIndex.getAndIncrement()
                        if (index >= ids.size) break
                        val id = ids[index]
                        fetch(id)?.let { pending[id] = it }
                        done.incrementAndGet()
                    }
                }
            }.joinAll()
        } finally {
            flusher.cancel()
            flushPending()
        }
    }

    // endregion

    /**
     * Keeps [livePrefs] current, and fetches what a changed setting needs: a source that was turned on, or
     * the library again when "Include free games" changes. A running sync picks the change up in an
     * extra pass when it finishes, since it read its options when it started.
     */
    private suspend fun watchSyncPrefs() {
        var previous: SyncPrefs? = null
        settings.syncPrefs.collect { prefs ->
            livePrefs.value = prefs
            val old = previous
            previous = prefs
            val needsSync = old != null && (
                (prefs.autoProtonDb && !old.autoProtonDb) ||
                    (prefs.autoHltb && !old.autoHltb) ||
                    prefs.includeFreeGames != old.includeFreeGames
                )
            if (needsSync && settings.serverConnection.first() == null && settings.account.first() != null) requestSyncPass()
        }
    }

    private fun requestSyncPass() {
        val running = synchronized(syncLock) {
            if (syncing) followUp = true
            syncing
        }
        if (!running) sync()
    }

    private fun setPhase(phase: SyncPhase, done: Int, total: Int) =
        _sync.update { it.copy(running = true, phase = phase, done = done, total = total) }

    private fun advancePhase(phase: SyncPhase, done: Int, total: Int) =
        _sync.update { current ->
            val monotonicDone = if (current.phase == phase) maxOf(current.done, done) else done
            current.copy(running = true, phase = phase, done = monotonicDone, total = total)
        }

    private fun finish(problem: SyncProblem?) = _sync.update {
        if (problem == null) SyncStatus(errorId = it.errorId) else SyncStatus(error = problem, errorId = it.errorId + 1)
    }

    private suspend fun loadFromDisk(generation: Long) = coroutineScope {
        fun <T> readAsync(name: String, serializer: KSerializer<T>) = async {
            name to cache.readResult(name, serializer, quarantine = true)
        }
        val loadedGames = readAsync(GAMES_FILE, ListSerializer(OwnedGame.serializer()))
        val loadedFamily = readAsync(FAMILY_FILE, ListSerializer(OwnedGame.serializer()))
        val loadedStore = readAsync(STORE_FILE, ListSerializer(StoreInfo.serializer()))
        val loadedProton = readAsync(PROTON_FILE, ListSerializer(ProtonInfo.serializer()))
        val loadedHltb = readAsync(HLTB_FILE, ListSerializer(HltbInfo.serializer()))
        val loadedStatuses = readAsync(STATUS_FILE, MapSerializer(Int.serializer(), PlayStatus.serializer()))
        val loadedTitles = readAsync(TITLES_FILE, MapSerializer(Int.serializer(), String.serializer()))
        val loadedRatings = readAsync(RATINGS_FILE, MapSerializer(Int.serializer(), Double.serializer()))
        val loadedLists = readAsync(LISTS_FILE, ListSerializer(GameList.serializer()))
        val loadedListsBackup = readAsync(LISTS_BACKUP_FILE, ListSerializer(GameList.serializer()))
        val loadedTags = readAsync(TAGS_FILE, MapSerializer(Int.serializer(), String.serializer()))
        val loadedTagLang = readAsync(TAG_LANGUAGE_FILE, String.serializer())
        val loadedMedia = readAsync(MEDIA_FILE, Shelf.serializer())
        val loadedPending = readAsync(PENDING_FILE, ListSerializer(PendingEdit.serializer()))

        fun <T> unwrap(pair: Pair<String, CacheReadResult<T>>): T? {
            val (name, result) = pair
            if (result is CacheReadResult.Corrupt || (result is CacheReadResult.Ok && result.recoveredFromBackup)) loadedIntact = false
            return when (result) {
                is CacheReadResult.Ok -> {
                    if (result.recoveredFromBackup && name in USER_DATA_FILES && corruptUserFiles.isEmpty()) {
                        _persistenceWarning.value = "Recovered $name from backup after detecting a corrupt file (corrupt copy saved)."
                    }
                    result.value
                }
                CacheReadResult.Missing -> null
                is CacheReadResult.Corrupt -> {
                    if (name in USER_DATA_FILES) {
                        corruptUserFiles += name
                        val backupHint = result.quarantineFile?.name?.let { " (quarantined as $it)" }.orEmpty()
                        _persistenceWarning.value = "Could not read $name$backupHint. Automatic overwrites are paused to protect your data."
                    }
                    null
                }
            }
        }

        val mediaVal = unwrap(loadedMedia.await())
        val gamesVal = unwrap(loadedGames.await())
        val familyVal = unwrap(loadedFamily.await())
        val initialStore = unwrap(loadedStore.await())
        val initialProton = unwrap(loadedProton.await())
        val hltbVal = unwrap(loadedHltb.await())
        val statusesVal = unwrap(loadedStatuses.await())
        val titlesVal = unwrap(loadedTitles.await())
        val ratingsVal = unwrap(loadedRatings.await())
        val listsVal = unwrap(loadedLists.await())
        val tagsVal = unwrap(loadedTags.await())
        val tagLangVal = unwrap(loadedTagLang.await())

        if (loadGeneration.get() != generation) return@coroutineScope

        // A paired phone gets the dates its server recovered.
        mediaVal?.let { _shelf.value = if (settings.serverConnection.first() == null) it.withDatesFromHistory() else it }
        (loadedPending.await().second as? CacheReadResult.Ok)?.let { _pendingEdits.value = it.value }
        artwork?.pin(_shelf.value)
        gamesVal?.let { loadedGames -> games.value = loadedGames.map { it.withCanonicalIdentity() } }
        familyVal?.let { loadedFamily -> familyGames.value = loadedFamily.map { it.withCanonicalIdentity() } }
        val initialPrefs = settings.syncPrefs.first()
        _libraryStale.value = initialPrefs.libraryStale
        _libraryStaleReason.value = initialPrefs.libraryStaleReason
        synchronized(enrichmentLock) {
            initialStore?.let { list -> store.value = list.associateBy { it.appId } }
            initialProton?.let { list -> proton.value = list.associateBy { it.appId } }
        }
        hltbVal?.let { list -> hltbTimes.value = list.associateBy { it.appId } }
        statusesVal?.let { statuses.value = it }
        titlesVal?.let { customTitles.value = it }
        ratingsVal?.let { map ->
            ratings.value = map.mapNotNull { (id, v) ->
                runCatching { id to GameRating.validate(v) }.getOrNull()
            }.toMap()
        }
        // Game lists used to live only in lists.json. Fold them into the shelf once; the backup marks it done.
        val standalone = settings.serverConnection.first() == null
        val legacyLists = listsVal.orEmpty()
        val alreadyMerged = loadedListsBackup.await().second !is CacheReadResult.Missing
        // Runs once even with no lists, so the lists.json mirror written afterwards is never merged again.
        if (standalone && !alreadyMerged && MEDIA_FILE !in corruptUserFiles && LISTS_FILE !in corruptUserFiles) {
            val migrated = UnifiedLists.migrate(_shelf.value, legacyLists)
            try {
                cache.write(LISTS_BACKUP_FILE, ListSerializer(GameList.serializer()), legacyLists)
                if (migrated != _shelf.value) cache.write(MEDIA_FILE, Shelf.serializer(), migrated)
                _shelf.value = migrated
                artwork?.pin(migrated)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _persistenceWarning.value = "Could not move lists.json into media.json: ${e.message ?: "disk write error"}"
            }
        }
        _lists.value = if (standalone) UnifiedLists.project(_shelf.value) else listsVal.orEmpty()
        tagsVal?.let { _tagNames.value = it }
        tagLangVal?.let { tagLanguage.value = it }
    }

    /**
     * Writes changed lightweight files at most every [PERSIST_INTERVAL_MS], and multi-MB enrichment files
     * (`store.json`, `protondb.json`, `hltb.json`) at most every [ENRICHMENT_PERSIST_INTERVAL_MS] during sync
     * (all files are also written immediately on [flush] and sync completion).
     */
    private suspend fun writeChangesPeriodically() = coroutineScope {
        val (enrichment, regular) = persisted.partition { it.name in ENRICHMENT_FILES }
        launch {
            merge(*regular.map { it.flow }.toTypedArray()).conflate().collect {
                flushFiles(regular)
                delay(PERSIST_INTERVAL_MS)
            }
        }
        launch {
            merge(*enrichment.map { it.flow }.toTypedArray()).conflate().collect {
                flushFiles(enrichment)
                delay(ENRICHMENT_PERSIST_INTERVAL_MS)
            }
        }
    }

    /** One cache file and the flow it mirrors. Only touched under [persistLock]. */
    private class Persisted<S, T>(
        val flow: StateFlow<S>,
        val name: String,
        val serializer: KSerializer<T>,
        val transform: (S) -> T,
    ) {
        // Flow values are immutable, so identity tells whether anything changed since the last write.
        private var written: Any? = null

        val isWritten: Boolean get() = flow.value === written

        fun markWritten() {
            written = flow.value
        }

        suspend fun writeIfChanged(cache: CacheStore, beforeWrite: suspend () -> Unit): String? {
            val value = flow.value
            if (value === written) return null
            return try {
                beforeWrite()
                cache.write(name, serializer, transform(value))
                written = value
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Failed to save $name: ${e.message ?: "disk write error"}"
            }
        }
    }

    private fun country(): String = storeCountry()

    private fun HltbGame.toInfo(appId: Int, now: Long, similarity: Double, manual: Boolean) = HltbInfo(
        appId = appId,
        fetchedAt = now,
        hltbId = id,
        name = name,
        mainSeconds = main,
        plusSeconds = plus,
        completionistSeconds = completionist,
        allStylesSeconds = allStyles,
        mainCount = mainCount,
        plusCount = plusCount,
        completionistCount = completionistCount,
        reviewScore = reviewScore,
        releaseYear = releaseYear,
        similarity = similarity,
        manual = manual,
        imageUrl = imageUrl.orEmpty(),
    )

    /** Runs [block], turning failures into null but letting cancellation through. */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** Runs syncs in [scope]; used when no launcher is given (tests). */
    private inner class InProcessLauncher : SyncLauncher {
        override fun start(force: Boolean) {
            scope.launch { runSync(force) }
        }

        override fun stop() {
            activeSync?.cancel()
        }
    }

    companion object {
        private const val GAMES_FILE = "games.json"
        private const val STORE_FILE = "store.json"
        private const val PROTON_FILE = "protondb.json"
        private const val HLTB_FILE = "hltb.json"
        private const val STATUS_FILE = "statuses.json"
        private const val TITLES_FILE = "titles.json"
        private const val RATINGS_FILE = "ratings.json"
        private const val LISTS_FILE = "lists.json"
        private const val LISTS_BACKUP_FILE = "lists-before-merge.json"
        private const val TAGS_FILE = "tags.json"
        private const val TAG_LANGUAGE_FILE = "tags-language.json"
        private const val FAMILY_FILE = "family.json"
        private const val MEDIA_FILE = "media.json"
        private const val PULLED_FILE = "server-library.json"
        private const val PENDING_FILE = "pending-edits.json"
        private const val OTHER_SERVER = "This change was made on another server."
        const val BEFORE_RESTORE_FILE = "before-restore.json"
        private val STATE_OPERATIONS = setOf(Operation.SAVE, Operation.GAME, Operation.PACE)
        private val USER_DATA_FILES = setOf(MEDIA_FILE, STATUS_FILE, TITLES_FILE, RATINGS_FILE, LISTS_FILE, HLTB_FILE, STORE_FILE)
        private val ENRICHMENT_FILES = setOf(STORE_FILE, PROTON_FILE, HLTB_FILE)

        private const val DAY_MS = 24 * 60 * 60 * 1000L
        const val AUTO_SYNC_INTERVAL_MS = 6 * 60 * 60 * 1000L
        const val REMOTE_AUTO_SYNC_INTERVAL_MS = 3 * 60 * 1000L
        const val SHELF_AUTO_REFRESH_INTERVAL_MS = 60 * 1000L
        const val STORE_TTL_MS = 14 * DAY_MS
        const val STORE_MISS_TTL_MS = 7 * DAY_MS
        const val PROTON_TTL_MS = 7 * DAY_MS
        const val HLTB_TTL_MS = 30 * DAY_MS
        const val HLTB_MISS_TTL_MS = 14 * DAY_MS

        private const val STORE_BATCH_SIZE = 50
        private const val STORE_BATCH_CONCURRENCY = 4
        private const val PROTON_CONCURRENCY = 8
        private const val STEAM_SEARCH_CONCURRENCY = 3
        private const val STEAM_SEARCH_SPACING_MS = 100L
        private const val STEAM_SEARCH_MAX_RATE_LIMITS = 3
        const val FLUSH_INTERVAL_MS = 750L
        const val PERSIST_INTERVAL_MS = 3_000L
        const val ENRICHMENT_PERSIST_INTERVAL_MS = 30_000L
        private const val HLTB_RATE_LIMIT_BACKOFF_MS = 30_000L
        const val HLTB_MAX_CONSECUTIVE_FAILURES = 8

        /**
         * Places the IDs present in both [existing] and [ordered] into their occupied slots in the order of
         * [ordered], leaving all other IDs in [existing] in place and ignoring unknown IDs.
         */
        fun mergeListOrder(existing: List<Int>, ordered: List<Int>): List<Int> {
            val existingSet = existing.toHashSet()
            val valid = ordered.distinct().filter { it in existingSet }
            if (valid.size <= 1) return existing
            val inOrder = valid.toHashSet()
            val next = valid.iterator()
            return existing.map { id -> if (id in inOrder) next.next() else id }
        }
    }
}


private enum class LibraryRepositoryReason { IMPLAUSIBLE_DROP, FETCH_FAILED, INCOMPLETE_COUNT }
private const val NON_STEAM_TTL_MS = 7L * 24L * 60L * 60L * 1000L
private const val NON_STEAM_MAX_PER_PASS = 80
