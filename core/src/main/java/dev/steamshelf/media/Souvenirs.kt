package dev.steamshelf.media

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * Private screenshot/photo attached to an achievement milestone or journal item ("souvenir").
 * Never public; binary lives in [ImageBlobStore] and is optional in exported backups.
 */
@Serializable
data class Souvenir(
    val id: String = UUID.randomUUID().toString(),
    /** Milestone id (`appId:threshold`), `owned-<appId>` or a Shelf entry key. */
    val targetKey: String,
    val title: String = "",
    val caption: String = "",
    /** UUID key in [ImageBlobStore]. */
    val imageId: String,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
) {
    fun validate() {
        require(ImageBlobStore.VALID_ID.matches(id)) { "Invalid souvenir id." }
        require(ImageBlobStore.VALID_ID.matches(imageId)) { "Invalid souvenir image id." }
        require(targetKey.isNotBlank() && targetKey.length <= 80 && targetKey.none { it.isISOControl() || it.isWhitespace() }) {
            "Invalid souvenir target."
        }
        require(title.length <= 200 && title.none { it.isISOControl() }) { "Invalid souvenir title." }
        require(caption.length <= 500 && caption.none { it.isISOControl() && it != '\n' }) { "Invalid souvenir caption." }
        require(createdAt in 0..32_503_680_000_000L && updatedAt in 0..32_503_680_000_000L) { "Invalid souvenir date." }
    }
}

const val MAX_SOUVENIRS = 1_000
