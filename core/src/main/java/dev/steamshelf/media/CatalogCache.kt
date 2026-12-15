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

    internal suspend fun clear() = lock.withLock {
        generation++
        data = emptyMap()
        disk.remove(FILE)
    }

    private companion object {
        const val FILE = "catalog-facts.json"
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
