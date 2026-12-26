package dev.steamshelf.data

import dev.steamshelf.data.server.LibrarySnapshot
import dev.steamshelf.model.HltbInfo
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.ProtonInfo
import dev.steamshelf.model.StoreInfo
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** A library snapshot and the version paired phones compare theirs with. */
class VersionedSnapshot(val snapshot: LibrarySnapshot, val etag: String)

/** The server version this device's cache files hold, kept next to them. */
@Serializable
internal data class SavedPull(val url: String, val etag: String, val install: String)

/**
 * Hashes the serialized content rather than hashCode(): enum hash codes differ in every process. Order is ignored
 * where it carries no meaning, so Steam listing the same games differently isn't a change.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun LibrarySnapshot.contentEtag(): String {
    val stable = copy(
        games = games.sortedBy(OwnedGame::appId),
        store = store.sortedBy(StoreInfo::appId),
        proton = proton.sortedBy(ProtonInfo::appId),
        hltb = hltb.sortedBy(HltbInfo::appId),
        statuses = statuses.toSortedMap(),
        tagNames = tagNames.toSortedMap(),
        customTitles = customTitles.toSortedMap(),
        ratings = ratings.toSortedMap(),
        artworkOverrides = artworkOverrides.toSortedMap(),
        lastLibrarySync = 0,
    )
    val digest = MessageDigest.getInstance("SHA-256")
    Json.encodeToStream(LibrarySnapshot.serializer(), stable, DigestSink(digest))
    return "\"lib-${Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest().copyOf(16))}\""
}

private class DigestSink(private val digest: MessageDigest) : OutputStream() {
    override fun write(b: Int) = digest.update(b.toByte())
    override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
}
