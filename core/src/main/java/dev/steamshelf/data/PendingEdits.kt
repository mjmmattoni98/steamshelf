package dev.steamshelf.data

import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.media.Change
import dev.steamshelf.media.ArtworkOverrideEdit
import dev.steamshelf.media.Operation
import dev.steamshelf.media.SESSION_OPERATIONS
import dev.steamshelf.media.Shelf
import dev.steamshelf.model.PlayStatus
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.UUID

/**
 * An edit made while the server couldn't be reached: a [change] to the shelf, or the [status] or [rating] of the game
 * [appId]. [base] is the server's revision the phone had then. [conflict] says why the server refused it.
 */
@Serializable
data class PendingEdit(
    val id: String = UUID.randomUUID().toString(), val at: Long, val base: Long, val title: String,
    val change: Change? = null, val appId: Int? = null, val status: Status? = null, val rating: Rating? = null,
    val conflict: String? = null,
    val artwork: ArtworkOverrideEdit? = null,
    /** Local ArtworkStore upload URL whose bytes are uploaded before applying [artwork]. */
    val artworkUploadLocalUrl: String? = null,
) {
    // Wrapped, because null is a value of its own: automatic, or unrated.
    @Serializable data class Status(val value: PlayStatus?)
    @Serializable data class Rating(val value: Double?)

    /** What it changes; a second edit to the same thing follows the first. */
    val target: String get() = when {
        artwork != null -> "artwork:${artwork.appId}"
        appId != null -> UnifiedLists.ownedKey(appId)
        change == null -> ""
        change.op in setOf(Operation.SAVE, Operation.REMOVE, Operation.GAME, Operation.UNDO) -> change.key
        change.op in SESSION_OPERATIONS -> change.sessionId.ifBlank { change.key }.ifBlank { change.opId }
        change.op == Operation.SOUVENIR_SAVE || change.op == Operation.SOUVENIR_DELETE ->
            change.souvenir?.id?.ifBlank { null } ?: change.key.ifBlank { change.opId }
        change.op == Operation.RESOLVE_CONFLICT -> change.conflictId.ifBlank { change.key }
        else -> change.list
    }
}

/** Whether the server never got the request, or something in front of it answered that it is down. */
internal fun IOException.isUnreachable(): Boolean = when (this) {
    is ServerApiException -> reason == ServerApiException.Reason.HTTP_ERROR && detail in setOf("502", "503", "504")
    is HltbRateLimitedException -> false
    else -> true
}

/** Whether the shelf already says what [change] would make it say. */
internal fun Shelf.has(change: Change): Boolean {
    val list = lists.firstOrNull { it.id == change.list }
    return when (change.op) {
        Operation.SAVE -> entries[change.key]?.let { now ->
            val wanted = change.entry?.keepingLength(now)
            // The server fills in dates, and the catalog says what airs next; anything else that differs is the edit.
            wanted?.copy(work = wanted.work.copy(checked = now.work.checked, next = now.work.next, ongoing = now.work.ongoing), changed = now.changed,
                started = wanted.started ?: now.started, finished = wanted.finished ?: now.finished) == now
        } == true
        Operation.REMOVE -> change.key !in entries
        Operation.GAME -> gameLogs[change.key] == change.game
        Operation.CREATE -> list != null
        Operation.DELETE -> list == null
        Operation.ADD -> list != null && change.key in list.keys
        Operation.UNLINK -> list != null && change.key !in list.keys
        Operation.RENAME -> list?.name == change.name
        Operation.DISMISS -> change.key in dismissed
        Operation.PACE -> pagesPerHour == change.value
        Operation.RESOLVE_CONFLICT -> conflicts.none { it.id == change.conflictId }
        Operation.SOUVENIR_SAVE -> change.souvenir?.let { s -> souvenirs.any { it.id == s.id && it.updatedAt >= s.updatedAt } } == true
        Operation.SOUVENIR_DELETE -> {
            val id = change.souvenir?.id?.takeIf { it.isNotBlank() } ?: change.key
            souvenirs.none { it.id == id }
        }
        else -> false
    }
}
