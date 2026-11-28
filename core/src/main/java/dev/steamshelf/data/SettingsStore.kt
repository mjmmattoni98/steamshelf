package dev.steamshelf.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.steamshelf.model.Account
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibrarySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

data class SyncPrefs(
    val autoProtonDb: Boolean = true,
    val autoHltb: Boolean = true,
    val includeFreeGames: Boolean = true,
    val lastLibrarySync: Long = 0,
)

/** Account, sync options and library view preferences, persisted with DataStore. */
class SettingsStore(private val store: DataStore<Preferences>, private val json: Json) {

    private object Keys {
        val STEAM_ID = stringPreferencesKey("steam_id")
        val API_KEY = stringPreferencesKey("api_key")
        val PERSONA = stringPreferencesKey("persona_name")
        val AVATAR = stringPreferencesKey("avatar_url")
        val PROFILE = stringPreferencesKey("profile_url")
        val AUTO_PROTON = booleanPreferencesKey("auto_protondb")
        val AUTO_HLTB = booleanPreferencesKey("auto_hltb")
        val INCLUDE_FREE = booleanPreferencesKey("include_free_games")
        val LAST_SYNC = longPreferencesKey("last_library_sync")
        val LIBRARY_PREFS = stringPreferencesKey("library_prefs")
        val IMPORTED_LIBRARIES = stringPreferencesKey("imported_libraries")
    }

    val account: Flow<Account?> = store.data.map { p ->
        val id = p[Keys.STEAM_ID]
        val key = p[Keys.API_KEY]
        if (id.isNullOrBlank() || key.isNullOrBlank()) null
        else Account(id, key, p[Keys.PERSONA].orEmpty(), p[Keys.AVATAR], p[Keys.PROFILE])
    }.distinctUntilChanged()

    val syncPrefs: Flow<SyncPrefs> = store.data.map { p ->
        SyncPrefs(
            autoProtonDb = p[Keys.AUTO_PROTON] ?: true,
            autoHltb = p[Keys.AUTO_HLTB] ?: true,
            includeFreeGames = p[Keys.INCLUDE_FREE] ?: true,
            lastLibrarySync = p[Keys.LAST_SYNC] ?: 0,
        )
    }.distinctUntilChanged()

    val libraryPrefs: Flow<LibraryPrefs> = store.data.map { p ->
        p[Keys.LIBRARY_PREFS]?.let { runCatching { json.decodeFromString<LibraryPrefs>(it) }.getOrNull() }
            ?: LibraryPrefs()
    }.distinctUntilChanged()

    val importedGames = store.data.map { it[Keys.IMPORTED_LIBRARIES] }.distinctUntilChanged()
        .map { decodeImportedLibraries(it).games }

    private fun decodeImportedLibraries(encoded: String?): ImportedLibraries =
        encoded?.let { json.decodeFromString<ImportedLibraries>(it) } ?: ImportedLibraries()

    internal suspend fun replaceImportedLibraries(lists: Map<LibrarySource, List<ImportedTitle>>, keepKnownPlaytime: Boolean = false) {
        require(LibrarySource.STEAM !in lists)
        store.edit { prefs ->
            check(!prefs[Keys.STEAM_ID].isNullOrBlank() && !prefs[Keys.API_KEY].isNullOrBlank())
            val libraries = lists.entries.fold(decodeImportedLibraries(prefs[Keys.IMPORTED_LIBRARIES])) { libraries, (source, titles) ->
                libraries.replace(source, titles, keepKnownPlaytime)
            }
            prefs[Keys.IMPORTED_LIBRARIES] = json.encodeToString(libraries)
        }
    }

    suspend fun saveAccount(account: Account) = store.edit { p ->
        p[Keys.STEAM_ID] = account.steamId
        p[Keys.API_KEY] = account.apiKey
        p[Keys.PERSONA] = account.personaName
        p.setOrRemove(Keys.AVATAR, account.avatarUrl)
        p.setOrRemove(Keys.PROFILE, account.profileUrl)
    }

    suspend fun clearAccount() = store.edit { p ->
        listOf(Keys.STEAM_ID, Keys.API_KEY, Keys.PERSONA, Keys.AVATAR, Keys.PROFILE, Keys.LAST_SYNC, Keys.IMPORTED_LIBRARIES)
            .forEach { p.remove(it) }
    }

    suspend fun setAutoProtonDb(enabled: Boolean) = store.edit { it[Keys.AUTO_PROTON] = enabled }
    suspend fun setAutoHltb(enabled: Boolean) = store.edit { it[Keys.AUTO_HLTB] = enabled }
    suspend fun setIncludeFreeGames(enabled: Boolean) = store.edit { it[Keys.INCLUDE_FREE] = enabled }
    suspend fun setLastLibrarySync(epochMillis: Long) = store.edit { it[Keys.LAST_SYNC] = epochMillis }

    suspend fun saveLibraryPrefs(prefs: LibraryPrefs) = store.edit {
        it[Keys.LIBRARY_PREFS] = json.encodeToString(LibraryPrefs.serializer(), prefs)
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.setOrRemove(
        key: Preferences.Key<String>,
        value: String?,
    ) {
        if (value == null) remove(key) else this[key] = value
    }
}
