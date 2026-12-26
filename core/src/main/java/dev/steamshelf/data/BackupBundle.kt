package dev.steamshelf.data

import dev.steamshelf.media.Artwork
import dev.steamshelf.media.ArtworkOverride
import dev.steamshelf.media.ArtworkStore
import dev.steamshelf.media.ImageBlobStore
import dev.steamshelf.media.ImageQuotaExceededException
import dev.steamshelf.media.RestoredImage
import dev.steamshelf.media.Shelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Optional full backup bundle: `backup.json` plus private souvenir images and user-uploaded artwork images.
 * Plain `.json` backups are unchanged and still accepted everywhere. Notes/captions stay private inside JSON;
 * secrets (API keys, tokens) are never part of `Backup`.
 */
object BackupBundle {
    const val MAX_ARCHIVE_BYTES = 128L * 1024 * 1024
    const val MAX_UNCOMPRESSED_BYTES = 256L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 4L * 1024 * 1024
    private val SOUVENIR_ENTRY = Regex("souvenirs/([0-9a-fA-F-]{36})\\.(jpg|png|webp)")
    private val ARTWORK_ENTRY = Regex("artwork/([0-9]{1,6})\\.(jpg|png|webp)")

    data class Unpacked(
        val backup: Backup,
        val souvenirs: List<RestoredImage>,
        /** Original artwork URL to uploaded bytes (re-stored deterministically on restore). */
        val artworkUploads: List<Pair<String, ByteArray>>,
    )

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())

    suspend fun pack(
        backup: Backup,
        json: Json,
        souvenirStore: ImageBlobStore,
        artworkStore: ArtworkStore,
        overrides: Collection<ArtworkOverride>,
        maxZipBytes: Long = MAX_ARCHIVE_BYTES,
    ): ByteArray = withContext(Dispatchers.IO) {
        val backupJson = json.encodeToString(Backup.serializer(), backup).toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(64 * 1024)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("backup.json"))
            zip.write(backupJson)
            zip.closeEntry()
            checkZipLimit(out.size(), maxZipBytes)

            for (souvenir in backup.data.shelf?.souvenirs.orEmpty().distinctBy { it.imageId }) {
                val file = souvenirStore.fileFor(souvenir.imageId) ?: continue
                require(ImageBlobStore.VALID_ID.matches(souvenir.imageId)) { "Invalid souvenir id." }
                zip.putNextEntry(ZipEntry("souvenirs/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                checkZipLimit(out.size(), maxZipBytes)
            }

            val uploadUrls = LinkedHashSet<String>()
            for (override in overrides) {
                for (raw in listOfNotNull(override.coverUrl, override.heroUrl, override.logoUrl)) {
                    val parsed = raw.toHttpUrlOrNull()
                    if (parsed != null && Artwork.isSyntheticUploadUrl(parsed)) uploadUrls += raw
                }
            }
            val map = LinkedHashMap<String, String>()
            var index = 0
            for (rawUrl in uploadUrls) {
                val url = rawUrl.toHttpUrlOrNull() ?: continue
                val bytes = artworkStore.get(url)?.takeIf { it.isFile && it.length() in 1..MAX_IMAGE_BYTES }?.readBytes() ?: continue
                val ext = url.encodedPath.substringAfterLast('.', "jpg")
                val base = "artwork/${index++}"
                map[base] = rawUrl
                zip.putNextEntry(ZipEntry("$base.$ext"))
                zip.write(bytes)
                zip.closeEntry()
                checkZipLimit(out.size(), maxZipBytes)
            }
            if (map.isNotEmpty()) {
                val encoded = json.encodeToString(MapSerializer(String.serializer(), String.serializer()), map)
                zip.putNextEntry(ZipEntry("artwork-map.json"))
                zip.write(encoded.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                checkZipLimit(out.size(), maxZipBytes)
            }
        }
        out.toByteArray()
    }

    suspend fun unpack(bytes: ByteArray, json: Json): Unpacked = withContext(Dispatchers.IO) {
        require(isZip(bytes)) { "Not a ZIP backup." }
        require(bytes.size.toLong() <= MAX_ARCHIVE_BYTES) { "Backup archive too large." }
        var backupJson: ByteArray? = null
        var mapJson: ByteArray? = null
        val souvenirFiles = LinkedHashMap<String, RestoredImage>()
        val artworkFiles = LinkedHashMap<String, Pair<String, ByteArray>>()
        val seen = HashSet<String>()
        var total = 0L
        var entries = 0
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                require(entries <= 10_000) { "Too many backup entries." }
                val name = entry.name
                require(seen.add(name)) { "Duplicate backup entry." }
                require(!name.startsWith("/") && !name.split('/').any { it == ".." }) { "Unsafe backup entry path." }
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var entrySize = 0L
                val recognized = name == "backup.json" || name == "artwork-map.json" ||
                    SOUVENIR_ENTRY.matches(name) || ARTWORK_ENTRY.matches(name)
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    entrySize += read
                    total += read
                    require(total <= MAX_UNCOMPRESSED_BYTES) { "Backup uncompressed data is too large." }
                    if (recognized) {
                        val limit = if (name == "backup.json") MAX_BACKUP_BYTES else if (name == "artwork-map.json") 4L * 1024 * 1024 else MAX_IMAGE_BYTES
                        require(entrySize <= limit) { "Backup entry exceeds size limit." }
                        out.write(buffer, 0, read)
                    }
                }
                when {
                    name == "backup.json" && !entry.isDirectory -> backupJson = out.toByteArray()
                    name == "artwork-map.json" && !entry.isDirectory -> mapJson = out.toByteArray()
                    SOUVENIR_ENTRY.matches(name) && !entry.isDirectory -> {
                        val match = SOUVENIR_ENTRY.matchEntire(name)!!
                        val id = match.groupValues[1]
                        val data = out.toByteArray()
                        require(validMagic(data)) { "Invalid souvenir image in backup." }
                        souvenirFiles[id] = RestoredImage(id, match.groupValues[2], data)
                    }
                    ARTWORK_ENTRY.matches(name) && !entry.isDirectory -> {
                        val match = ARTWORK_ENTRY.matchEntire(name)!!
                        val base = "artwork/${match.groupValues[1]}"
                        val data = out.toByteArray()
                        require(validMagic(data)) { "Invalid artwork image in backup." }
                        artworkFiles[base] = base to data
                    }
                    else -> Unit // Ignored entries still counted toward total uncompressed cap above.
                }
                zip.closeEntry()
            }
        }
        val jsonText = checkNotNull(backupJson) { "Backup archive is missing backup.json." }.decodeToString(throwOnInvalidSequence = true)
        val backup = try {
            json.decodeFromString(Backup.serializer(), jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("Backup JSON is invalid.", e)
        }
        require(backup.app == "OmniShelf") { "Not an OmniShelf backup." }
        val map: Map<String, String> = mapJson?.let {
            runCatching {
                json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), it.decodeToString())
            }.getOrThrow()
        }.orEmpty()
        val artworkUploads = artworkFiles.values.mapNotNull { (base, data) ->
            val originalUrl = map[base]?.takeIf { it.length <= 1024 } ?: return@mapNotNull null
            val parsed = originalUrl.toHttpUrlOrNull() ?: return@mapNotNull null
            require(Artwork.isSyntheticUploadUrl(parsed)) { "Artwork bundle entry is not a local upload reference." }
            originalUrl to data
        }
        Unpacked(backup, souvenirFiles.values.toList(), artworkUploads)
    }

    /** Restores images into local stores and rewrites override URLs if upload references changed, before Shelf writes. */
    suspend fun restoreImages(
        unpacked: Unpacked,
        souvenirStore: ImageBlobStore,
        artworkStore: ArtworkStore,
    ): Backup {
        // Stage souvenirs and artwork with quota checks before replacing Shelf references.
        dev.steamshelf.media.ImageBlobArchive.restoreInto(souvenirStore, unpacked.souvenirs)
        val remap = HashMap<String, String>()
        for ((original, bytes) in unpacked.artworkUploads) {
            val stored = artworkStore.storeBytes(bytes)
                ?: throw IllegalArgumentException("Stored artwork image in backup is invalid.")
            remap[original] = stored.url.toString()
        }
        fun String?.mapped(): String? = this?.let { remap[it] ?: it }
        val oldOverrides = unpacked.backup.data.artworkOverrides.map { override ->
            override.copy(
                coverUrl = override.coverUrl.mapped(),
                heroUrl = override.heroUrl.mapped(),
                logoUrl = override.logoUrl.mapped(),
            )
        }
        return unpacked.backup.copy(data = unpacked.backup.data.copy(artworkOverrides = oldOverrides))
    }

    private fun checkZipLimit(size: Int, max: Long) {
        require(size.toLong() <= max) { "Backup archive exceeds limit." }
    }

    private fun validMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 24 || bytes.size.toLong() > MAX_IMAGE_BYTES) return false
        val isJpg = bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
        val isPng = bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() &&
            bytes[3] == 'G'.code.toByte() && bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte()
        val isWebp = bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP"
        return isJpg || isPng || isWebp
    }

}
