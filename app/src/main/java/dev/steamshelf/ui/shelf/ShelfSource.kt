package dev.steamshelf.ui.shelf

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfIndexCache
import dev.steamshelf.shelf.ShelfList
import dev.steamshelf.shelf.ShelfSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * The unified library as the app sees it: both stores joined into one [ShelfIndex], rebuilt only when the games,
 * their tag names or the media shelf change. Shared by Home and Library so the join runs once.
 */
class ShelfSource(repository: LibraryRepository, scope: CoroutineScope) {
    private val cache = ShelfIndexCache()

    val index: StateFlow<ShelfIndex?> = combine(repository.items, repository.tagNames, repository.shelf) { games, tags, shelf ->
        cache.get(games, tags, shelf)
    }.conflate().flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /** Collections first, then game lists, as the Lists filter offers them. */
    val lists: Flow<List<ShelfList>> = combine(repository.shelf, repository.lists) { shelf, gameLists ->
        ShelfList.all(shelf.lists, gameLists)
    }.distinctUntilChanged()
}

/** The Library's last view. The search text is left out on purpose. */
@Serializable
data class ShelfPrefs(
    val filter: ShelfFilter = ShelfFilter(),
    /** Null groups the titles by status. */
    val sort: ShelfSort? = null,
    val grid: Boolean = true,
)

/** Keeps [ShelfPrefs] in its own small preferences file, next to the app's settings. */
class ShelfViewStore(private val store: DataStore<Preferences>, private val json: Json) {
    private val key = stringPreferencesKey("library_view")

    suspend fun load(): ShelfPrefs {
        val raw = try {
            store.data.first()[key]
        } catch (_: IOException) {
            null
        } ?: return ShelfPrefs()
        return try {
            json.decodeFromString(ShelfPrefs.serializer(), raw)
        } catch (_: IllegalArgumentException) {
            ShelfPrefs()
        }
    }

    suspend fun save(prefs: ShelfPrefs) {
        store.edit { it[key] = json.encodeToString(ShelfPrefs.serializer(), prefs) }
    }
}
