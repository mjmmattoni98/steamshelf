package dev.steamshelf.data

import dev.steamshelf.media.CollectionList
import dev.steamshelf.media.Shelf
import dev.steamshelf.model.GameList

/**
 * One kind of list. Every list lives in [Shelf.lists] and can hold any category; owned games are keyed
 * `owned-<appId>`. [GameList] is now a read-only view of the games in each list, for the screens and APIs that
 * only deal with games (game page, recommendations, `/api/v1/lists`).
 */
object UnifiedLists {
    const val MAX_LISTS = 100
    private const val OWNED = "owned-"

    fun ownedKey(appId: Int) = "$OWNED$appId"

    fun appIdOf(key: String): Int? = if (key.startsWith(OWNED)) key.removePrefix(OWNED).toIntOrNull() else null

    fun gameIds(keys: List<String>): List<Int> = keys.mapNotNull(::appIdOf)

    /** The games in every list, in list order. */
    fun project(shelf: Shelf): List<GameList> = shelf.lists.map { GameList(it.id, it.name, gameIds(it.keys)) }

    fun project(list: CollectionList): GameList = GameList(list.id, list.name, gameIds(list.keys))

    /**
     * Puts [gameIds] in the game slots of [keys], in order, leaving every other title where it is. Games no
     * longer wanted drop out; extra games go at the end.
     */
    fun replaceGames(keys: List<String>, gameIds: List<Int>): List<String> {
        val next = gameIds.distinct().map(::ownedKey).iterator()
        val result = ArrayList<String>(keys.size + gameIds.size)
        for (key in keys) {
            if (appIdOf(key) == null) result += key
            else if (next.hasNext()) result += next.next()
        }
        next.forEachRemaining { result += it }
        return result.distinct()
    }

    /**
     * Folds the old game lists into the shelf once. A list keeps its ID; one whose name a shelf list already
     * uses joins it, shelf titles first. Nothing is dropped except over the list limit.
     */
    fun migrate(shelf: Shelf, legacy: List<GameList>): Shelf {
        if (legacy.isEmpty()) return shelf
        val lists = shelf.lists.toMutableList()
        val touched = LinkedHashSet<String>()
        for (old in legacy) {
            val keys = old.appIds.map(::ownedKey)
            val byId = lists.indexOfFirst { it.id == old.id }
            val byName = lists.indexOfFirst { it.name.equals(old.name, ignoreCase = true) }
            val index = if (byId >= 0) byId else byName
            if (index >= 0) {
                val existing = lists[index]
                lists[index] = existing.copy(keys = (existing.keys + keys).distinct())
                touched += existing.id
            } else if (lists.size < MAX_LISTS) {
                lists += CollectionList(old.id, old.name, keys.distinct())
                touched += old.id
            }
        }
        return shelf.withLists(lists, touched)
    }
}

/**
 * Leaving a server: its lists are the current ones. Each replaces the phone's list with the same ID or name
 * (that one was merged into the server's when the phone paired); media in it keep their places.
 * The phone's other lists stay.
 */
fun UnifiedLists.adoptServerLists(local: List<CollectionList>, server: List<GameList>): List<CollectionList> {
    val used = HashSet<String>()
    val adopted = server.map { srv ->
        val match = local.firstOrNull { it.id == srv.id } ?: local.firstOrNull { it.name.equals(srv.name, ignoreCase = true) }
        match?.let { used += it.id }
        // The server's games fill the game slots, so media keep their places in a mixed list.
        val keys = match?.let { replaceGames(it.keys, srv.appIds) } ?: srv.appIds.map(::ownedKey).distinct()
        CollectionList(srv.id, srv.name, keys)
    }
    return adopted + local.filterNot { it.id in used || adopted.any { a -> a.id == it.id } }
}

/** The shelf with new lists, its revision moved on and the touched lists marked, as [Shelf.apply] does. */
fun Shelf.withLists(lists: List<CollectionList>, touched: Collection<String>): Shelf {
    if (lists == this.lists) return this
    val next = revision + 1
    return copy(
        lists = lists,
        revision = next,
        listRevisions = listRevisions + touched.associateWith { next },
    )
}
