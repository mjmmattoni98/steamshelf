package dev.steamshelf.media

import dev.steamshelf.data.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/**
 * Keeps what the catalogs say about saved titles up to date without anybody opening them: lengths, which episodes are
 * out, when the next one airs, and the next title of each saga under way. It asks little and slowly.
 */
class CatalogKeeper(
    private val repository: LibraryRepository, private val sources: MediaProvider,
    private val clock: () -> Long = System::currentTimeMillis, private val pauseMs: Long = 700,
) {
    private val lock = Mutex()
    /** Titles whose catalog failed, and when to try again. */
    private val retryAt = HashMap<String, Long>()

    /** Brings up to [limit] titles up to date. Returns whether more are waiting. */
    suspend fun refresh(limit: Int = 40): Boolean = lock.withLock {
        repository.awaitLoaded()
        val now = clock()
        val due = repository.shelf.value.entries.values.mapNotNull { entry -> entry.lengthDueAt()?.let { entry to it } }
            .filter { (entry, at) -> at <= now && (retryAt[entry.work.key] ?: 0L) <= now }
            // What is being watched or read first, then what waits, then the rest.
            .sortedWith(compareBy({ (entry, _) -> entry.stage.ordinal.let { if (it == Stage.ACTIVE.ordinal) -1 else it } }, { -it.first.changed }))
            .map { it.first.work }
        val found = LinkedHashMap<String, Work>()
        for (work in due.take(limit)) {
            attempt(work.key) { sources.length(work) ?: work.copy(checked = now) }?.let { found[work.key] = it }
            // Saved in small groups, so a page shows the first ones without waiting for the last.
            if (found.size >= 8) {
                repository.applyCatalog(found)
                found.clear()
            }
            delay(pauseMs)
        }
        if (found.isNotEmpty()) repository.applyCatalog(found)
        val moreSagas = refreshSagas(now)
        due.size > limit || moreSagas
    }

    private suspend fun <T> attempt(key: String, action: suspend () -> T): T? = try {
        action().also { retryAt.remove(key) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        retryAt[key] = clock() + RETRY_MS
        null
    }

    /** Titles finished lately, most recent first, as the catalogs know them. */
    private suspend fun finishedWorks(): List<Pair<Work, Long>> {
        val shelf = repository.shelf.value
        val saved = shelf.entries.values.filter { it.stage == Stage.DONE && !it.hidden }.map { it.work to (it.finished ?: 0L) }
        val games = repository.currentItems().filter { it.beaten && !it.hidden && it.steamAppId != null }.map {
            it.asEntry(emptyMap()).work to (shelf.gameLogs["owned-${it.appId}"]?.finished ?: 0L)
        }
        return (saved + games).filter { it.first.canHaveRelated }.sortedByDescending { it.second }.take(MAX_FINISHED)
    }

    private suspend fun refreshSagas(now: Long): Boolean {
        val finished = finishedWorks()
        val cache = repository.catalog
        var asked = 0
        var waiting = false
        for ((work, _) in finished) {
            val known = cache.sagaWith(work.key)
            if (known != null || (retryAt["saga:${work.key}"] ?: 0L) > now) continue
            if (asked++ >= SAGAS_AT_ONCE) {
                waiting = true
                break
            }
            attempt("saga:${work.key}") { cache.rememberSaga(work.key, sources.saga(work)) }
            delay(pauseMs * 2)
        }
        val shelf = repository.shelf.value
        val games = repository.currentItems().associateBy { it.steamAppId }
        val year = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).year
        val sagas = finished.mapNotNull { cache.sagaWith(it.first.key)?.saga }.distinctBy { saga -> saga.works.map { it.key } }
        val stages = { work: Work ->
            val owned = work.gameId?.let { id -> games.values.firstOrNull { it.appId == id } } ?: work.steamId?.let { games[it] }
            when {
                owned != null -> owned.asEntry(emptyMap()).stage
                else -> (shelf.entries[work.key] ?: shelf.sameTitle(work))?.stage
            }
        }
        val next = sagas.mapNotNull { nextOf(it, year, stages) }
            .filter { it.work.key !in shelf.dismissed }.distinctBy { it.work.key }.take(MAX_NEXT)
        if (next != shelf.upNext) repository.applyCatalog(emptyMap(), next)
        return waiting
    }

    companion object {
        internal const val RETRY_MS = 6 * 3_600_000L
        internal const val MAX_FINISHED = 80
        internal const val SAGAS_AT_ONCE = 5
        internal const val MAX_NEXT = 12
        /** A universe this wide without numbers has no next title. */
        internal const val MAX_UNNUMBERED = 12

        /**
         * The first title after the last finished one. Nothing while that one is already under way or dropped, or when it
         * isn't out yet. In a numbered saga the novellas between volumes are skipped.
         */
        fun nextOf(saga: Related, year: Int, stageOf: (Work) -> Stage?): UpNext? {
            fun whole(work: Work) = saga.positions[work.key]?.toDoubleOrNull()?.let { it % 1.0 == 0.0 } == true
            val numbered = saga.works.filter(::whole)
            val works = if (numbered.size >= 2) numbered else saga.works.takeIf { it.size <= MAX_UNNUMBERED } ?: return null
            val stages = works.map(stageOf)
            val last = stages.indexOfLast { it == Stage.DONE }
            if (last < 0) return null
            val next = works.getOrNull(last + 1) ?: return null
            if (stages[last + 1] in setOf(Stage.ACTIVE, Stage.DROPPED) || next.year == null || next.year > year) return null
            return UpNext(saga.name, works[last].title, stages.count { it == Stage.DONE }, works.size,
                next.copy(description = next.description.take(300)), saga.positions[next.key])
        }
    }
}

/** What comes next in a saga shown on a title's page; null for other groups or when there is nothing to suggest. */
fun Group.upNext(year: Int, stageOf: (Work) -> Stage?): UpNext? =
    if (relation != Relation.SAGA) null else CatalogKeeper.nextOf(Related(Relation.SAGA, title, picks.map { it.work }, positions), year, stageOf)

private fun Shelf.sameTitle(work: Work): Entry? = work.year?.let { year ->
    entries.values.firstOrNull { it.work.kind == work.kind && it.work.year == year && it.work.title.titleWords() == work.title.titleWords() }
}
