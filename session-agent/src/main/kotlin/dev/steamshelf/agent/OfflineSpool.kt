package dev.steamshelf.agent

import dev.steamshelf.session.SessionReport
import dev.steamshelf.session.SessionReportAck
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class SpoolFullException(message: String) : Exception(message)

/**
 * Crash-safe, write-ahead offline spool stored as a single JSON array file.
 *
 * - Writes always go to `<file>.tmp` in the same directory, `fsync` the file, then atomically move over [file]
 *   (with non-atomic replace fallback on filesystems without atomic rename), then best-effort directory fsync.
 * - New entries are deduplicated by `SessionReport.id` against already spooled entries AND within the batch, so
 *   retrying deterministic report IDs never creates duplicate spool rows.
 * - Overflow drops the OLDEST entries first (FIFO). If serialized size exceeds [maxBytes], oldest entries are
 *   dropped until it fits; if not even a single remaining report can fit, [SpoolFullException] is thrown BEFORE
 *   touching memory or disk — the previous spool is never corrupted or partially applied.
 * - All operations are serialized with a [Mutex]. [removeIds] only removes IDs passed to it, so a report appended
 *   while an HTTP upload was in flight survives when the earlier upload is acknowledged.
 */
class OfflineSpool(
    private val file: File,
    private val json: Json,
    private val maxBytes: Long = 16L * 1024 * 1024,
    private val maxEntries: Int = 20_000,
    private val onLog: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val listSerializer = ListSerializer(SessionReport.serializer())
    private val itemSerializer = SessionReport.serializer()
    private val storageJson: Json = Json(json) {
        prettyPrint = false
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    private val entries = ArrayList<SessionReport>()
    private val entrySizes = ArrayList<Int>() // UTF-8 byte size of each entry's serialized JSON object
    private var currentBytes: Long = 2L

    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
        require(maxBytes >= 64L) { "maxBytes must be >= 64" }
        loadFromDisk()
    }

    /**
     * Appends reports not already in the spool (deduped by `id`), persisting atomically before returning.
     * Deduplication by deterministic ID is what makes write-ahead retry safe across crashes.
     */
    suspend fun append(batch: List<SessionReport>) = mutex.withLock {
        if (batch.isEmpty()) return@withLock
        val knownIds = HashSet<String>(entries.size + batch.size)
        for (e in entries) knownIds.add(e.id)

        val combined = ArrayList<SessionReport>(entries.size + batch.size)
        val combinedSizes = ArrayList<Int>(entrySizes.size + batch.size)
        combined.addAll(entries)
        combinedSizes.addAll(entrySizes)
        var added = 0
        for (r in batch) {
            if (knownIds.add(r.id)) {
                val size = storageJson.encodeToString(itemSerializer, r).toByteArray(Charsets.UTF_8).size
                if (2L + size > maxBytes) {
                    throw SpoolFullException("Un intervalo no cabe en el límite de bytes del spool / single report exceeds spool byte limit")
                }
                combined.add(r)
                combinedSizes.add(size)
                added++
            }
        }
        if (added == 0) return@withLock

        var dropCount = 0
        var total = arrayBytes(combinedSizes)
        while (combined.size - dropCount > maxEntries || total > maxBytes) {
            val remaining = combined.size - dropCount
            if (remaining <= 1) {
                throw SpoolFullException("No cabe ni un intervalo en el spool (maxBytes=$maxBytes) / spool byte limit exceeded")
            }
            total -= (combinedSizes[dropCount].toLong() + 1L)
            dropCount++
        }

        val nextEntries = ArrayList(combined.subList(dropCount, combined.size))
        val nextSizes = ArrayList(combinedSizes.subList(dropCount, combined.size))
        val payload = storageJson.encodeToString(listSerializer, nextEntries).toByteArray(Charsets.UTF_8)
        if (payload.size.toLong() > maxBytes) {
            throw SpoolFullException("Spool size exceeds maxBytes ($maxBytes)")
        }
        writeBytesAtomically(payload) // Commit memory only AFTER disk write succeeds.
        entries.clear()
        entries.addAll(nextEntries)
        entrySizes.clear()
        entrySizes.addAll(nextSizes)
        currentBytes = payload.size.toLong()
        if (dropCount > 0) {
            onLog("Spool límite alcanzado: $dropCount intervalos antiguos descartados por overflow (FIFO) / oldest entries dropped")
        }
    }

    /** Oldest-first copy of up to [maxCount] entries. Never removes anything. */
    suspend fun peek(maxCount: Int = 100): List<SessionReport> = mutex.withLock {
        if (maxCount <= 0) emptyList() else ArrayList(entries.take(minOf(maxCount, entries.size)))
    }

    /**
     * Removes ONLY reports whose IDs are in [ids]. Pass the exact IDs that were sent in an HTTP request — never
     * clear by position — so entries appended concurrently during the network call are never deleted.
     */
    suspend fun removeIds(ids: Set<String>) = mutex.withLock {
        if (ids.isEmpty() || entries.isEmpty()) return@withLock
        val kept = ArrayList<SessionReport>(entries.size)
        val keptSizes = ArrayList<Int>(entries.size)
        var changed = false
        for (i in entries.indices) {
            val e = entries[i]
            if (e.id in ids) {
                changed = true
            } else {
                kept.add(e)
                keptSizes.add(entrySizes[i])
            }
        }
        if (!changed) return@withLock
        val payload = storageJson.encodeToString(listSerializer, kept).toByteArray(Charsets.UTF_8)
        writeBytesAtomically(payload)
        entries.clear()
        entries.addAll(kept)
        entrySizes.clear()
        entrySizes.addAll(keptSizes)
        currentBytes = payload.size.toLong()
    }

    /**
     * Acknowledges a 2xx response for the IDs in [sentIds]: removes all of [sentIds] from the spool and nothing else.
     * Accepted and duplicate reports are done; report IDs present in [SessionReportAck.errors] (only those also in
     * [sentIds]) were permanently rejected by server validation and are removed too so a poison item cannot loop forever.
     * `ack.errors` keys outside [sentIds] are ignored.
     */
    suspend fun acknowledge(ack: SessionReportAck, sentIds: List<String>) = removeHandled(ack, sentIds)

    /** Alias matching runtime semantics for handling a 2xx [SessionReportAck] over [sentIds]. */
    suspend fun removeHandled(ack: SessionReportAck, sentIds: List<String>) {
        val sentSet = sentIds.toSet()
        val permanentRejected = ack.errors.keys.count { it in sentSet }
        if (permanentRejected > 0) {
            onLog("Servidor rechazó permanentemente $permanentRejected intervalos por validación; retirados del spool / dropped permanently rejected")
        }
        removeIds(sentSet)
    }

    suspend fun clear() = mutex.withLock {
        val payload = "[]".toByteArray(Charsets.UTF_8)
        writeBytesAtomically(payload)
        entries.clear()
        entrySizes.clear()
        currentBytes = payload.size.toLong()
    }

    suspend fun size(): Int = mutex.withLock { entries.size }

    suspend fun bytes(): Long = mutex.withLock { currentBytes }

    fun file(): File = file

    private fun tmpFile(): File = File(file.absoluteFile.parentFile, file.name + ".tmp")

    private fun arrayBytes(sizes: List<Int>): Long {
        if (sizes.isEmpty()) return 2L
        var sum = 0L
        for (s in sizes) sum += s.toLong()
        return 2L + sum + (sizes.size - 1L)
    }

    private fun encodeItemSize(r: SessionReport): Int =
        storageJson.encodeToString(itemSerializer, r).toByteArray(Charsets.UTF_8).size

    private fun loadFromDisk() {
        val parent = file.absoluteFile.parentFile ?: File(".")
        parent.mkdirs()
        val tmp = tmpFile()
        val hardReadCap = 64L * 1024 * 1024 // Never read more than 64 MiB even if a file is hostile/corrupt.

        fun readList(candidate: File): List<SessionReport>? {
            return try {
                if (!candidate.exists() || !candidate.isFile || candidate.length() > hardReadCap) return null
                val bytes = candidate.inputStream().use { it.readNBytes(hardReadCap.toInt() + 1) }
                if (bytes.size.toLong() > hardReadCap) return null
                storageJson.decodeFromString(listSerializer, String(bytes, Charsets.UTF_8))
            } catch (_: Exception) {
                null
            }
        }

        val mainList = readList(file)
        if (mainList != null) {
            val (trimmed, sizes) = trimLoadedToLimits(mainList)
            entries.clear()
            entries.addAll(trimmed)
            entrySizes.clear()
            entrySizes.addAll(sizes)
            // Normalize (also persists a trimmed list or trims stale temp).
            val payload = storageJson.encodeToString(listSerializer, trimmed).toByteArray(Charsets.UTF_8)
            writeBytesAtomically(payload)
            currentBytes = payload.size.toLong()
            if (tmp.exists()) tmp.delete()
            return
        }

        // Main missing or corrupt: try recovering an uncommitted .tmp before quarantining a corrupt main.
        val tmpList = readList(tmp)
        if (file.exists()) {
            quarantineCorruptMain(parent)
        } else if (tmp.exists() && tmpList == null) {
            tmp.delete()
        }

        val recovered = tmpList?.let { trimLoadedToLimits(it) }
        if (recovered != null) {
            entries.clear()
            entries.addAll(recovered.first)
            entrySizes.clear()
            entrySizes.addAll(recovered.second)
            onLog("Spool recuperado desde archivo temporal / spool recovered from temp file")
        } else {
            entries.clear()
            entrySizes.clear()
            if (tmp.exists()) tmp.delete()
        }
        val payload = storageJson.encodeToString(listSerializer, entries.toList()).toByteArray(Charsets.UTF_8)
        writeBytesAtomically(payload)
        currentBytes = payload.size.toLong()
    }

    private fun trimLoadedToLimits(loaded: List<SessionReport>): Pair<List<SessionReport>, List<Int>> {
        // Dedupe by ID (keep first occurrence) while computing sizes.
        val seen = HashSet<String>()
        val clean = ArrayList<SessionReport>(loaded.size)
        val sizes = ArrayList<Int>(loaded.size)
        for (r in loaded) {
            if (seen.add(r.id)) {
                clean.add(r)
                sizes.add(encodeItemSize(r))
            }
        }
        var firstKeep = 0
        var total = arrayBytes(sizes)
        while (clean.size - firstKeep > maxEntries || total > maxBytes) {
            if (clean.size - firstKeep <= 1) {
                // Keep disk consistent under new smaller limits: drop the oversized item too.
                firstKeep++
                break
            }
            total -= (sizes[firstKeep].toLong() + 1L)
            firstKeep++
        }
        val kept = ArrayList(clean.subList(firstKeep.coerceAtMost(clean.size), clean.size))
        val keptSizes = ArrayList(sizes.subList(firstKeep.coerceAtMost(sizes.size), sizes.size))
        return kept to keptSizes
    }

    private fun quarantineCorruptMain(parent: File) {
        var n = 0
        var target: File
        while (true) {
            val suffix = if (n == 0) ".corrupt" else ".corrupt.$n"
            target = File(parent, file.name + suffix)
            if (!target.exists()) break
            n++
        }
        try {
            Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            // Never delete outside files; only remove our own unreadable spool file if move failed.
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }
        onLog("Spool corrupto puesto en cuarentena (${target.name}) / corrupt spool quarantined")
    }

    private fun writeBytesAtomically(payload: ByteArray) {
        val target = file.absoluteFile
        val parent = target.parentFile ?: File(".")
        parent.mkdirs()
        val tmp = tmpFile()
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload)
                out.flush()
                out.fd.sync()
            }
            setOwnerOnlyPermissions(tmp)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            setOwnerOnlyPermissions(target)
            try {
                FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
            } catch (_: Exception) {
                // Directory fsync is best-effort (unsupported on some filesystems/OSes).
            }
        } catch (t: Throwable) {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
            throw t
        }
    }
}
