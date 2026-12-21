package dev.steamshelf.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

sealed interface CacheReadResult<out T> {
    data object Missing : CacheReadResult<Nothing>
    data class Ok<T>(val value: T, val recoveredFromBackup: Boolean = false) : CacheReadResult<T>
    data class Corrupt(val cause: Throwable, val quarantineFile: File? = null) : CacheReadResult<Nothing>
}

/**
 * Small JSON-file cache for the library and enrichment data (a few MB even for huge libraries).
 * Uses per-file locks, fsync'd temp writes, rolling `.bak` backups, and quarantine on decode failure.
 */
class CacheStore(
    private val dir: File,
    private val json: Json,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val fileLocks = ConcurrentHashMap<String, Mutex>()
    private val clearLock = Mutex()

    private fun lockFor(name: String): Mutex = fileLocks.computeIfAbsent(name) { Mutex() }

    suspend fun <T> read(name: String, serializer: KSerializer<T>): T? =
        when (val result = readResult(name, serializer, quarantine = false)) {
            is CacheReadResult.Ok -> result.value
            CacheReadResult.Missing, is CacheReadResult.Corrupt -> null
        }

    suspend fun <T> readResult(
        name: String,
        serializer: KSerializer<T>,
        quarantine: Boolean = true,
    ): CacheReadResult<T> = withContext(io) {
        lockFor(name).withLock {
            val file = File(dir, name)
            val backup = File(dir, "$name.bak")
            if (!file.exists()) {
                if (backup.exists()) {
                    val recovered = decodeFile(backup, serializer)
                    if (recovered.isSuccess) {
                        if (restoreFromBackup(backup, file)) {
                            return@withLock CacheReadResult.Ok(recovered.getOrThrow(), recoveredFromBackup = true)
                        }
                        return@withLock CacheReadResult.Corrupt(IOException("Failed to restore $name from backup"))
                    }
                    val cause = recovered.exceptionOrNull() ?: IOException("Failed to decode $name.bak")
                    val quarantined = if (quarantine) quarantineAndRemove(backup, "$name.bak") else null
                    return@withLock CacheReadResult.Corrupt(cause, quarantined)
                }
                return@withLock CacheReadResult.Missing
            }
            val primary = decodeFile(file, serializer)
            if (primary.isSuccess) {
                return@withLock CacheReadResult.Ok(primary.getOrThrow())
            }
            val cause = primary.exceptionOrNull() ?: IOException("Failed to decode $name")
            val quarantined = if (quarantine) quarantineAndRemove(file, name) else null
            if (backup.exists()) {
                val recovered = decodeFile(backup, serializer)
                if (recovered.isSuccess) {
                    if (restoreFromBackup(backup, file)) {
                        return@withLock CacheReadResult.Ok(recovered.getOrThrow(), recoveredFromBackup = true)
                    }
                    return@withLock CacheReadResult.Corrupt(IOException("Failed to restore $name from backup", cause), quarantined)
                }
                if (quarantine) quarantineAndRemove(backup, "$name.bak")
            }
            CacheReadResult.Corrupt(cause, quarantined)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T> write(name: String, serializer: KSerializer<T>, value: T) = withContext(io) {
        lockFor(name).withLock {
            dir.mkdirs()
            val target = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            val bakTmp = File(dir, "$name.bak.tmp")
            val bak = File(dir, "$name.bak")
            try {
                writeAndSync(tmp, serializer, value)
            } catch (e: Throwable) {
                tmp.delete()
                throw e
            }
            if (target.isFile && target.length() > 0) {
                runCatching {
                    val bakTmpPath = bakTmp.toPath()
                    Files.deleteIfExists(bakTmpPath)
                    // Hard-link the already-fsync'd target inode so rolling backups don't copy & re-fsync multi-MB files.
                    // Falls back to copy + fsync on filesystems without hard-link support.
                    try {
                        Files.createLink(bakTmpPath, target.toPath())
                    } catch (_: Exception) {
                        Files.copy(target.toPath(), bakTmpPath, StandardCopyOption.REPLACE_EXISTING)
                        fsyncPath(bakTmp)
                    }
                    moveReplacing(bakTmp, bak)
                }
            }
            moveReplacing(tmp, target)
            fsyncDir(dir)
        }
    }

    internal suspend fun remove(name: String) = withContext(io) {
        lockFor(name).withLock {
            File(dir, name).delete()
            File(dir, "$name.bak").delete()
            File(dir, "$name.tmp").delete()
            File(dir, "$name.bak.tmp").delete()
        }
    }

    suspend fun clear() = withContext(io) {
        clearLock.withLock {
            val locks = fileLocks.values.toList()
            locks.forEach { it.lock() }
            try {
                dir.deleteRecursively()
            } finally {
                locks.forEach { it.unlock() }
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T> decodeFile(file: File, serializer: KSerializer<T>): Result<T> = runCatching {
        BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { input ->
            json.decodeFromStream(serializer, input)
        }
    }

    private fun quarantineAndRemove(file: File, name: String): File? = runCatching {
        val dest = File(dir, "$name.corrupt-${System.currentTimeMillis()}")
        try {
            moveReplacing(file, dest)
        } catch (_: IOException) {
            Files.copy(file.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            file.delete()
        }
        fsyncDir(dir)
        dest
    }.getOrNull()

    private fun restoreFromBackup(backup: File, target: File): Boolean {
        val tmp = File(dir, "${target.name}.restore.tmp")
        return try {
            Files.copy(backup.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            fsyncPath(tmp)
            moveReplacing(tmp, target)
            fsyncDir(dir)
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T> writeAndSync(file: File, serializer: KSerializer<T>, value: T) {
        FileOutputStream(file).use { fos ->
            val buffered = BufferedOutputStream(fos, STREAM_BUFFER_BYTES)
            json.encodeToStream(serializer, value, buffered)
            buffered.flush()
            fos.channel.force(true)
        }
    }

    private fun fsyncPath(file: File) {
        runCatching {
            FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        }
    }

    private fun fsyncDir(directory: File) {
        runCatching {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val STREAM_BUFFER_BYTES = 32 * 1024
    }
}
