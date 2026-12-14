package dev.steamshelf.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Small JSON-file cache for the library and enrichment data (a few MB even for huge libraries). */
class CacheStore(
    private val dir: File,
    private val json: Json,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Mutex()

    suspend fun <T> read(name: String, serializer: KSerializer<T>): T? = withContext(io) {
        val text = lock.withLock {
            val file = File(dir, name)
            if (!file.exists()) return@withLock null
            runCatching { file.readText() }.getOrNull()
        } ?: return@withContext null
        runCatching { json.decodeFromString(serializer, text) }.getOrNull()
    }

    suspend fun <T> write(name: String, serializer: KSerializer<T>, value: T) = withContext(io) {
        val text = json.encodeToString(serializer, value)
        lock.withLock {
            dir.mkdirs()
            val tmp = File(dir, "$name.tmp")
            val target = File(dir, name)
            tmp.writeText(text)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    internal suspend fun remove(name: String) = withContext(io) {
        lock.withLock { File(dir, name).delete() }
    }

    suspend fun clear() = withContext(io) {
        lock.withLock { dir.deleteRecursively() }
    }
}
