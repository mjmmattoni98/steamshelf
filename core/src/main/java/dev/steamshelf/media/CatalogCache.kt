package dev.steamshelf.media

import dev.steamshelf.data.CacheStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Only public Open Library and Wikidata fields. Never serialize a lookup, a user's Work or reviews. */
@Serializable
internal data class CatalogFacts(
    val scores: List<Score> = emptyList(), val imdb: String? = null,
    val minutes: Int? = null, val expires: Long = 0,
    val cover: Int? = null, val pages: Int? = null, val synopsis: String = "",
)

/** The saga a title belongs to, or that it has none, as last looked up. */
@Serializable
internal data class SagaMemo(val checked: Long, val saga: Related? = null)

class CatalogCache(private val disk: CacheStore, private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Mutex()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<CatalogFacts>>()
    private val serializer = MapSerializer(String.serializer(), CatalogFacts.serializer())
    private var data: Map<String, CatalogFacts>? = null
    private var generation = 0L

    private suspend fun read() = data ?: disk.read(FILE, serializer).orEmpty().also { data = it }

    /** Search already includes an aggregate rating for many books. Reuse it on the first detail view. */
    internal suspend fun books(search: suspend () -> List<Work>): List<Work> {
        val start = lock.withLock { generation }
        val books = search()
        save(books.mapNotNull { work ->
            work.score?.let { work.key to CatalogFacts(scores = listOf(it)) }
        }.toMap(), start)
        return books
    }

    internal suspend fun get(key: String, load: suspend () -> CatalogFacts): CatalogFacts {
        val start = lock.withLock {
            read()[key]?.takeIf { it.expires > clock() }?.let { return it }
            generation
        }
        val created = CompletableDeferred<CatalogFacts>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) return existing.await()
        return try {
            val fresh = load()
            save(mapOf(key to fresh), start)
            created.complete(fresh)
            fresh
        } catch (t: Throwable) {
            created.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, created)
        }
    }

    private suspend fun save(facts: Map<String, CatalogFacts>, start: Long) = lock.withLock {
        if (generation != start || facts.isEmpty()) return@withLock
        val now = clock()
        val current = read().filterValues { it.expires > now }
        // Avoid rewriting the entire JSON file when incoming facts match unexpired cached entries.
        val changed = facts.filter { (k, v) ->
            val old = current[k]
            old == null || old.copy(expires = 0) != v.copy(expires = 0)
        }
        if (changed.isEmpty()) return@withLock
        val updated = current + changed.mapValues { it.value.copy(expires = now + DAY) }
        val bounded = if (updated.size <= 512) updated else
            updated.entries.sortedByDescending { it.value.expires }.take(512).associate { it.toPair() }
        data = bounded
        try {
            disk.write(FILE, serializer, bounded)
        } catch (_: IOException) {
            // A full disk should not hide successfully fetched facts.
        }
    }

    private val sagaSerializer = MapSerializer(String.serializer(), SagaMemo.serializer())
    private var sagas: Map<String, SagaMemo>? = null

    private suspend fun readSagas() = sagas ?: disk.read(SAGA_FILE, sagaSerializer).orEmpty().also { sagas = it }

    /** The remembered answer for [key], or a saga remembered for another of its titles; null when it's time to ask. */
    internal suspend fun sagaWith(key: String): SagaMemo? = lock.withLock {
        val fresh = readSagas().filterValues { it.checked > clock() - SAGA_TTL }
        fresh[key] ?: fresh.values.firstOrNull { memo -> memo.saga?.works?.any { it.key == key } == true }
    }

    internal suspend fun rememberSaga(key: String, saga: Related?) = lock.withLock {
        // Only titles, order and covers are used; synopses would make this file many times larger.
        val slim = saga?.let { it.copy(works = it.works.map { work -> work.copy(description = work.description.take(300), genres = work.genres.take(4)) }) }
        val updated = (readSagas() + (key to SagaMemo(clock(), slim))).entries.sortedByDescending { it.value.checked }.take(300).associate { it.toPair() }
        sagas = updated
        try {
            disk.write(SAGA_FILE, sagaSerializer, updated)
        } catch (_: IOException) {
            // It is asked again after a restart.
        }
    }

    internal suspend fun clear() = lock.withLock {
        generation++
        data = emptyMap()
        sagas = emptyMap()
        disk.remove(FILE)
        disk.remove(SAGA_FILE)
    }

    private companion object {
        const val FILE = "catalog-facts.json"
        const val SAGA_FILE = "sagas.json"
        const val SAGA_TTL = 30 * 24 * 60 * 60 * 1000L
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
