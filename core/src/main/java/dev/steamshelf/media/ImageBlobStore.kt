package dev.steamshelf.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ImageQuotaExceededException(message: String) : IllegalStateException(message)

data class StoredBlob(
    val id: String,
    val extension: String,
    val byteCount: Long,
    val contentType: String,
)

data class RestoredImage(val id: String, val extension: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is RestoredImage && id == other.id &&
        extension == other.extension && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = 31 * (31 * id.hashCode() + extension.hashCode()) + bytes.contentHashCode()
}

/**
 * Private image attachments ("souvenirs") stored locally on the server or Android.
 * Strict ID allowlist + canonical parent check prevent path traversal; magic bytes determine format (never MIME).
 */
class ImageBlobStore(
    private val dir: File,
    private val maxBytesPerFile: Long = 4L * 1024 * 1024,
    private val maxTotalBytes: Long = 256L * 1024 * 1024,
    private val maxFiles: Int = 2_000,
) {
    private val mutex = Mutex()
    @Volatile private var cachedTotal: Long? = null

    suspend fun save(bytes: ByteArray): StoredBlob = saveStream(UUID.randomUUID().toString(), bytes.inputStream(), replace = false)

    suspend fun save(input: InputStream): StoredBlob = saveStream(UUID.randomUUID().toString(), input, replace = false)

    suspend fun saveWithId(id: String, bytes: ByteArray): StoredBlob {
        require(VALID_ID.matches(id)) { "Invalid image id." }
        return saveStream(id, bytes.inputStream(), replace = true)
    }

    suspend fun saveWithId(id: String, input: InputStream): StoredBlob {
        require(VALID_ID.matches(id)) { "Invalid image id." }
        return saveStream(id, input, replace = true)
    }

    private suspend fun saveStream(id: String, input: InputStream, replace: Boolean): StoredBlob = withContext(Dispatchers.IO) {
        val staged = stage(input) ?: throw IllegalArgumentException("Unsupported image format or size.")
        try {
            mutex.withLock { commitStagedLocked(id, staged, replace) }
        } finally {
            staged.tmp.delete()
        }
    }

    /** Validates every item first, checks projected quotas, then commits with in-memory rollback on I/O failure. */
    suspend fun saveAllAtomic(items: List<Pair<String, ByteArray>>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        val staged = items.map { (id, bytes) ->
            require(VALID_ID.matches(id)) { "Invalid image id." }
            require(bytes.size.toLong() <= maxBytesPerFile && magicFormat(bytes) != null) { "Unsupported or oversized image." }
            id to bytes
        }.also { list -> require(list.map { it.first }.distinct().size == list.size) { "Duplicate image id in batch." } }

        mutex.withLock {
            val totalBefore = totalBytesLocked()
            val affectedIds = staged.map { it.first }.toSet()
            val oldFiles = affectedIds.mapNotNull { id -> existingFileFor(id) }
            val oldTotalBytes = oldFiles.sumOf { it.length() }
            val projectedTotal = totalBefore - oldTotalBytes + staged.sumOf { it.second.size.toLong() }
            val projectedCount = fileCountLocked() - oldFiles.size + staged.size
            if (projectedTotal > maxTotalBytes || projectedCount > maxFiles) {
                throw ImageQuotaExceededException("Image storage quota exceeded.")
            }
            val backups = oldFiles.associate { it to it.readBytes() }
            val written = mutableListOf<File>()
            try {
                dir.mkdirs()
                for ((id, bytes) in staged) {
                    val ext = magicExtension(bytes)!!
                    val target = fileInside(id, ext) ?: throw IllegalArgumentException("Invalid target path.")
                    val tmp = File(dir, ".commit-$id-${System.nanoTime()}.tmp")
                    try {
                        tmp.writeBytes(bytes)
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        tmp.delete()
                    }
                    written.add(target)
                }
                // Remove stale extension siblings (for example a PNG replacing a JPG with same id).
                for (old in oldFiles) if (old !in written && old.exists()) old.delete()
                cachedTotal = projectedTotal
            } catch (failure: Exception) {
                // Roll back every affected ID to its exact pre-commit state.
                for (old in oldFiles) if (old.exists() && old !in written) old.delete()
                for (file in written) if (!backups.containsKey(file) && file.exists()) file.delete()
                for ((original, bytes) in backups) original.writeBytes(bytes)
                cachedTotal = null
                throw failure
            }
        }
    }

    private class Staged(val ext: String, val contentType: String, val size: Long, val tmp: File)

    private fun stage(input: InputStream): Staged? {
        dir.mkdirs()
        val parent = dir.parentFile?.takeIf { it.isDirectory } ?: dir
        val tmp = File(parent, ".souvenir-${System.nanoTime()}.tmp")
        var count = 0L
        val header = ByteArray(24)
        var headerLen = 0
        try {
            input.use { source ->
                tmp.outputStream().use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (headerLen < header.size) {
                            val take = minOf(read, header.size - headerLen)
                            System.arraycopy(buffer, 0, header, headerLen, take)
                            headerLen += take
                        }
                        count += read
                        if (count > maxBytesPerFile) {
                            tmp.delete()
                            return null
                        }
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                    runCatching { FileChannel.open(tmp.toPath(), StandardOpenOption.WRITE).use { it.force(true) } }
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        if (count < 24) {
            tmp.delete()
            return null
        }
        val fmt = magicFormat(header) ?: run {
            tmp.delete()
            return null
        }
        return Staged(fmt.first, fmt.second, count, tmp)
    }

    private fun commitStagedLocked(id: String, staged: Staged, replace: Boolean): StoredBlob {
        cleanupOldTempsLocked()
        val target = fileInside(id, staged.ext) ?: throw IllegalArgumentException("Invalid target path.")
        val existing = existingFileFor(id)
        if (existing == null && !replace && target.exists()) throw IllegalStateException("Image id collision.")
        val total = totalBytesLocked()
        val replacing = existing != null
        val projectedTotal = total - (existing?.length() ?: 0L) + staged.size
        if ((!replacing && fileCountLocked() >= maxFiles) || projectedTotal > maxTotalBytes) {
            throw ImageQuotaExceededException("Image storage quota exceeded.")
        }
        val oldSiblings = dir.listFiles().orEmpty().filter { it.isFile && it.nameWithoutExtension == id }
        Files.move(staged.tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        oldSiblings.filter { it != target }.forEach { it.delete() }
        cachedTotal = projectedTotal
        return StoredBlob(id, staged.ext, staged.size, staged.contentType)
    }

    private fun cleanupOldTempsLocked() {
        val cutoff = System.currentTimeMillis() - 3_600_000L
        dir.parentFile?.listFiles()?.forEach { f ->
            if (f.name.startsWith(".souvenir-") && f.name.endsWith(".tmp") && f.lastModified() < cutoff) f.delete()
        }
    }

    suspend fun totalBytes(): Long = withContext(Dispatchers.IO) { mutex.withLock { totalBytesLocked() } }

    private fun totalBytesLocked(): Long {
        cachedTotal?.let { return it }
        val sum = dir.listFiles().orEmpty().filter { it.isFile && it.extension in VALID_EXTS }.sumOf { it.length() }
        cachedTotal = sum
        return sum
    }

    private fun fileCountLocked(): Int = dir.listFiles().orEmpty().count { it.isFile && it.extension in VALID_EXTS }

    suspend fun ids(): List<String> = withContext(Dispatchers.IO) {
        dir.listFiles().orEmpty().filter { it.isFile && it.extension in VALID_EXTS && VALID_ID.matches(it.nameWithoutExtension) }
            .map { it.nameWithoutExtension }.distinct()
    }

    suspend fun read(id: String): StoredBlob? = withContext(Dispatchers.IO) {
        fileFor(id)?.let { file ->
            val ext = file.extension
            val mime = when (ext) { "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg" }
            StoredBlob(id, ext, file.length(), mime)
        }
    }

    fun fileFor(id: String): File? {
        if (!VALID_ID.matches(id)) return null
        return existingFileFor(id)
    }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!VALID_ID.matches(id)) return@withLock false
            val existing = existingFileFor(id) ?: return@withLock false
            val oldSize = existing.length()
            val ok = existing.delete()
            if (ok) cachedTotal = (totalBytesLocked() - oldSize).coerceAtLeast(0L)
            ok
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            dir.listFiles().orEmpty().filter { it.isFile && it.extension in VALID_EXTS }.forEach { it.delete() }
            cachedTotal = 0L
        }
    }

    private fun existingFileFor(id: String): File? {
        if (!VALID_ID.matches(id)) return null
        val canonicalDir = dir.canonicalFile
        return dir.listFiles().orEmpty().firstOrNull { f ->
            f.isFile && f.extension in VALID_EXTS && f.nameWithoutExtension == id &&
                runCatching { f.canonicalFile.parentFile == canonicalDir }.getOrDefault(false)
        }
    }

    private fun fileInside(id: String, ext: String): File? {
        if (ext !in VALID_EXTS || !VALID_ID.matches(id)) return null
        val file = File(dir, "$id.$ext")
        return if (file.canonicalFile.parentFile == dir.canonicalFile) file else null
    }

    private fun magicExtension(bytes: ByteArray): String? = magicFormat(bytes)?.first

    private fun magicFormat(bytes: ByteArray): Pair<String, String>? {
        if (bytes.size < 24) return null
        return when {
            bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "jpg" to "image/jpeg"
            bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() &&
                bytes[3] == 'G'.code.toByte() && bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
                bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> "png" to "image/png"
            bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "webp" to "image/webp"
            else -> null
        }
    }

    companion object {
        val VALID_ID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val VALID_EXTS = setOf("jpg", "png", "webp")
    }
}

/** Optional ZIP bundle: `backup.json` plus `images/<uuid>.<ext>`. Plain JSON backups still work everywhere. */
object ImageBlobArchive {
    const val MAX_BACKUP_JSON_BYTES = 48L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 4L * 1024 * 1024
    private val IMAGE_ENTRY = Regex("images/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\\.(jpg|png|webp)")

    fun isZip(bytes: ByteArray): Boolean = bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()

    suspend fun packZip(
        backupJson: ByteArray,
        store: ImageBlobStore,
        ids: List<String>,
        maxZipBytes: Long = 128L * 1024 * 1024,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(backupJson.size.toLong() <= MAX_BACKUP_JSON_BYTES) { "Backup JSON too large." }
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val seen = HashSet<String>()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("backup.json"))
            zip.write(backupJson)
            zip.closeEntry()
            require(out.size().toLong() <= maxZipBytes) { "Backup archive too large." }
            for (id in ids.distinct()) {
                if (!seen.add(id)) continue
                val file = store.fileFor(id) ?: continue
                val name = "images/${file.name}"
                require(name.matches(IMAGE_ENTRY)) { "Invalid image entry name." }
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                require(out.size().toLong() <= maxZipBytes) { "Backup archive too large." }
            }
        }
        out.toByteArray()
    }

    suspend fun unpackZip(
        bytes: ByteArray,
        maxUncompressedBytes: Long = 256L * 1024 * 1024,
        maxEntries: Int = 5_000,
    ): Pair<ByteArray, List<RestoredImage>> = withContext(Dispatchers.IO) {
        require(isZip(bytes)) { "Not a ZIP archive." }
        var jsonBytes: ByteArray? = null
        val images = mutableListOf<RestoredImage>()
        val seenNames = HashSet<String>()
        var totalUnpacked = 0L
        var entryCount = 0
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                require(entryCount <= maxEntries) { "Too many archive entries." }
                val name = entry.name
                require(seenNames.add(name)) { "Duplicate archive entry name." }
                val sink = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var entryBytes = 0L
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    entryBytes += read
                    totalUnpacked += read
                    require(totalUnpacked <= maxUncompressedBytes) { "Archive uncompressed data is too large." }
                    if (name == "backup.json" || name.matches(IMAGE_ENTRY)) {
                        val limit = if (name == "backup.json") MAX_BACKUP_JSON_BYTES else MAX_IMAGE_BYTES
                        require(entryBytes <= limit) { "Archive entry is too large." }
                        sink.write(buffer, 0, read)
                    }
                }
                if (name == "backup.json") {
                    require(!entry.isDirectory && jsonBytes == null) { "Invalid backup.json entry." }
                    jsonBytes = sink.toByteArray()
                } else {
                    val match = IMAGE_ENTRY.matchEntire(name)
                    if (match != null && !entry.isDirectory) {
                        val id = match.groupValues[1]
                        val ext = match.groupValues[2]
                        val data = sink.toByteArray()
                        require(data.size.toLong() <= MAX_IMAGE_BYTES && magicFormatOf(data)) { "Invalid image in archive." }
                        images.add(RestoredImage(id, ext, data))
                    }
                }
                zip.closeEntry()
            }
        }
        val json = jsonBytes ?: throw IllegalArgumentException("Archive is missing backup.json.")
        Pair(json, images)
    }

    suspend fun extract(input: ByteArray): Pair<ByteArray, List<RestoredImage>> =
        if (isZip(input)) unpackZip(input) else Pair(input, emptyList())

    suspend fun restoreInto(store: ImageBlobStore, images: List<RestoredImage>) =
        store.saveAllAtomic(images.map { it.id to it.bytes })

    private fun magicFormatOf(bytes: ByteArray): Boolean {
        if (bytes.size < 24) return false
        return (bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) ||
            (bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()) ||
            (bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP")
    }
}
