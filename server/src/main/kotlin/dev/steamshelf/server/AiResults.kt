package dev.steamshelf.server

import dev.steamshelf.media.Results
import java.util.UUID

/**
 * Answers from the AI for five minutes, so Post/Redirect/Get can show them without running a slow model call
 * again on refresh. Each answer is tied to the question it answers ([scope]).
 */
class AiResults(private val clock: () -> Long) {
    private class Cached(val scope: String, val results: Results, val expiresAt: Long)

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Cached>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>) = size > 64
    }

    fun store(scope: String, results: Results): String {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        synchronized(lock) { cache[id] = Cached(scope, results, clock() + 5 * 60 * 1000L) }
        return id
    }

    fun read(id: String?, scope: String): Results? {
        if (id.isNullOrBlank()) return null
        val now = clock()
        return synchronized(lock) { cache[id]?.takeIf { it.scope == scope && it.expiresAt > now }?.results }
    }

    companion object {
        fun home(ask: String) = "home:$ask"
        fun analyze(key: String) = "analyze:$key"
    }
}
