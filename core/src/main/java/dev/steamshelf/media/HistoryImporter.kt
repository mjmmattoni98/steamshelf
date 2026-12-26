package dev.steamshelf.media

import dev.steamshelf.data.CacheStore
import dev.steamshelf.data.LibraryRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.UUID

@Serializable
enum class ImportPhase { MATCHING, /** A catalog stopped answering; it can go on later. */ PAUSED, REVIEW, DONE }

@Serializable
data class ImportItem(val row: HistoryRow, val match: HistoryMatch? = null)

@Serializable
data class ImportJob(
    val id: String, val source: HistorySource, val phase: ImportPhase, val items: List<ImportItem>, val saved: Int = 0,
) {
    val sure: List<ImportItem> get() = items.filter { it.match?.sure == true }
    val unsure: List<ImportItem> get() = items.filter { it.match?.work != null && !it.match.sure }
    val missing: List<ImportItem> get() = items.filter { it.match != null && it.match.work == null }

    /** What a screen needs. The sure ones only count, so a phone doesn't download thousands of titles. */
    fun summary() = ImportSummary(id, source, phase, items.size, items.count { it.match != null }, sure.size, unsure, missing.map { it.row }, saved)
}

@Serializable
data class ImportSummary(
    val id: String, val source: HistorySource, val phase: ImportPhase, val total: Int, val done: Int, val sure: Int,
    val unsure: List<ImportItem> = emptyList(), val missing: List<HistoryRow> = emptyList(), val saved: Int = 0,
)

@Serializable
data class ImportStatus(val job: ImportSummary? = null)

/** [accept]: the uncertain matches that are right. The other titles are added by hand when [addMissing]. */
@Serializable
data class ImportChoice(val id: String, val accept: Set<Int> = emptySet(), val addMissing: Boolean = false)

/**
 * Brings in a history exported from another service. It looks every title up first and saves nothing until the owner
 * has seen the result. The work is kept on disk, so a restart goes on where it was.
 */
class HistoryImporter(
    private val repository: LibraryRepository, private val sources: MediaProvider, private val store: CacheStore,
    private val scope: CoroutineScope, private val pauseMs: Long = 400,
) {
    private val _job = MutableStateFlow<ImportJob?>(null)
    val job: StateFlow<ImportJob?> = _job.asStateFlow()
    private val lock = Mutex()
    private var work: Job? = null
    /** Counts what was thrown away, so a file still being read then doesn't come back as a new import. */
    @Volatile private var discarded = 0

    suspend fun restore() = lock.withLock {
        if (_job.value != null) return@withLock
        val saved = store.read(FILE, ImportJob.serializer()) ?: return@withLock
        _job.value = saved
        if (saved.phase == ImportPhase.MATCHING) launchMatching()
    }

    /** Reads [bytes] and starts looking its titles up, in place of any import before it. */
    suspend fun start(bytes: ByteArray): ImportJob {
        val before = discarded
        val (source, rows) = withContext(Dispatchers.Default) { HistoryFiles.parse(bytes) }
        return lock.withLock {
            require(discarded == before) { "The import was cancelled." }
            work?.cancelAndJoin()
            val job = ImportJob(UUID.randomUUID().toString(), source, ImportPhase.MATCHING, rows.map { ImportItem(it) })
            set(job)
            launchMatching()
            job
        }
    }

    suspend fun resume() = lock.withLock {
        val job = _job.value?.takeIf { it.phase == ImportPhase.PAUSED } ?: return@withLock
        set(job.copy(phase = ImportPhase.MATCHING))
        launchMatching()
    }

    suspend fun discard() = lock.withLock {
        discarded++
        work?.cancelAndJoin()
        _job.value = null
        store.remove(FILE)
    }

    private suspend fun set(job: ImportJob) {
        _job.value = job
        try {
            store.write(FILE, ImportJob.serializer(), job)
        } catch (_: IOException) {
            // It only means a restart begins again.
        }
    }

    private fun launchMatching() {
        work = scope.launch {
            var failures = 0
            var unsaved = 0
            while (true) {
                val job = _job.value ?: return@launch
                val waiting = job.items.withIndex().filter { it.value.match == null }
                val kind = waiting.firstOrNull()?.value?.row?.kind
                if (kind == null) {
                    set(job.copy(phase = ImportPhase.REVIEW))
                    return@launch
                }
                val batch = waiting.filter { it.value.row.kind == kind }.take(kind.matchBatch())
                val found = try {
                    sources.match(batch.map { it.value.row }).also { failures = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (++failures >= MAX_FAILURES) {
                        set(job.copy(phase = ImportPhase.PAUSED))
                        return@launch
                    }
                    delay(pauseMs * 10 * failures)
                    continue
                }
                val items = job.items.toMutableList()
                batch.zip(found) { (index, item), match ->
                    items[index] = item.copy(match = match.takeIf { it.work == null || runCatching { it.work.validate() }.isSuccess } ?: HistoryMatch())
                }
                val next = job.copy(items = items)
                if (++unsaved % SAVE_EVERY == 0) set(next) else _job.value = next
                delay(pauseMs)
            }
        }
    }

    /** Saves the matched titles. Those already in the library only get what they were missing. */
    suspend fun apply(choice: ImportChoice): ImportJob = lock.withLock {
        val job = requireNotNull(_job.value?.takeIf { it.id == choice.id && it.phase == ImportPhase.REVIEW }) { "That import has changed. Refresh and try again." }
        val saved = repository.shelf.value.entries.values.associateBy { Triple(it.work.kind, it.work.title.titleWords(), it.work.year) }
        val entries = job.items.mapNotNull { item ->
            val match = item.match
            val found = match?.work?.takeIf { match.sure || item.row.id in choice.accept }
            val work = when {
                // The same film can be here from another catalog.
                found != null -> repository.shelf.value.entries[found.key]?.work
                    ?: saved[Triple(found.kind, found.title.titleWords(), found.year)]?.work?.takeIf { found.year != null } ?: found
                choice.addMissing -> item.row.manualWork()
                else -> return@mapNotNull null
            }
            item.row.entry(work).takeIf { runCatching { it.validate() }.isSuccess }
        }
        val before = repository.shelf.value.revision
        repository.importEntries(entries)
        job.copy(phase = ImportPhase.DONE, saved = if (repository.shelf.value.revision == before) 0 else entries.distinctBy { it.work.key }.size,
            // The rows have done their job.
            items = emptyList()).also { set(it) }
    }

    private companion object {
        const val FILE = "history-import.json"
        const val MAX_FAILURES = 4
        const val SAVE_EVERY = 10
    }
}

/** Always the same key for the same row, so importing the file again doesn't add it twice. */
internal fun HistoryRow.manualWork(): Work {
    if (kind == Kind.GAME) {
        val seed = externalIds["igdb"]?.let { "igdb:$it" }
            ?: gameUuid.takeIf { it.isNotBlank() }
            ?: "${dev.steamshelf.model.GameIdentity.normalizePart(title)}|${year ?: 0}|${platform.lowercase()}"
        val uuid = GameIdentityUuid(seed)
        val ids = (externalIds + ("igdb" to "")).filterValues { it.isNotBlank() }
            .entries.filter { (k, _) -> k.matches(Regex("[a-z0-9_]{1,24}")) }.take(16).associate { it.key to it.value }
        return Work(
            "manual-$uuid", Kind.GAME, title.take(300), year, by = author.take(300),
            platforms = (platforms + listOfNotNull(platform.takeIf { it.isNotBlank() })).distinct().take(16),
            externalIds = ids, gameUuid = uuid, addedAt = addedAt,
            steamId = ids["steam"]?.toIntOrNull()?.takeIf { it > 0 },
        ).also { it.validate() }
    }
    return Work("manual-${UUID.nameUUIDFromBytes("$kind:${title.titleWords()}:$year:${author.titleWords()}".toByteArray())}",
        kind, title, year, by = author, total = total, isbn = isbn, addedAt = addedAt)
}

private fun GameIdentityUuid(seed: String): String =
    UUID.nameUUIDFromBytes("omnishelf-game:$seed".toByteArray(Charsets.UTF_8)).toString()

internal fun HistoryRow.entry(work: Work): Entry {
    val end = work.total
    val resolved = if (kind == Kind.GAME) {
        val mergedIds = (externalIds + work.externalIds).filterValues { it.isNotBlank() }.entries
            .filter { (k, v) -> k.matches(Regex("[a-z0-9_]{1,24}")) && v.length <= 100 }.take(16).associate { it.key to it.value }
        work.copy(
            steamId = work.steamId ?: mergedIds["steam"]?.toIntOrNull()?.takeIf { it > 0 },
            platforms = (work.platforms + platforms + listOfNotNull(platform.takeIf { it.isNotBlank() })).distinct().take(16),
            externalIds = mergedIds,
            gameUuid = work.gameUuid.ifBlank { gameUuid }.ifBlank { GameIdentityUuid("${title}|$platform") },
            addedAt = work.addedAt ?: addedAt,
        )
    } else work
    val resolvedProgress = if (kind == Kind.GAME) {
        (if (minutesPlayed > 0) minutesPlayed else progress).coerceIn(0, 10_000_000)
    } else if (kind == Kind.ANIME && end != null) progress.coerceAtMost(end)
    else if (stage == Stage.DONE && kind == Kind.BOOK) end ?: progress else progress
    val resolvedStage = if (kind == Kind.GAME && stage == Stage.PENDING && resolvedProgress > 0) Stage.ACTIVE else stage
    return Entry(resolved, resolvedStage, progress = resolvedProgress,
        rating = rating, notes = notes, started = started, finished = finished, runs = runs)
}
