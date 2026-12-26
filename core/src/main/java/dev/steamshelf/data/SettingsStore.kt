package dev.steamshelf.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.steamshelf.data.server.RemoteAccount
import dev.steamshelf.model.Account
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.OwnedGame
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

data class SyncPrefs(
    val autoProtonDb: Boolean = true,
    val autoHltb: Boolean = true,
    val includeFreeGames: Boolean = true,
    val lastLibrarySync: Long = 0,
    val autoAchievements: Boolean = true,
    val achievementMilestones: Set<Int> = setOf(50, 100),
    val libraryStale: Boolean = false,
    val libraryStaleReason: String? = null,
    val lastSyncedIncludeFree: Boolean = true,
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
        val SERVER_URL = stringPreferencesKey("server_url")
        val SERVER_TOKEN = stringPreferencesKey("server_token")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val AUTO_ACHIEVEMENTS = booleanPreferencesKey("auto_achievements")
        val ACHIEVEMENT_MILESTONES = stringPreferencesKey("achievement_milestones")
        val STEAMGRIDDB_KEY = stringPreferencesKey("steamgriddb_api_key")
        val LIBRARY_STALE = booleanPreferencesKey("library_stale")
        val LIBRARY_STALE_REASON = stringPreferencesKey("library_stale_reason")
        val LAST_SYNC_INCLUDE_FREE = booleanPreferencesKey("last_sync_include_free")
    }

    val steamGridDbApiKey: Flow<String> = store.data.map { it[Keys.STEAMGRIDDB_KEY].orEmpty() }.distinctUntilChanged()

    suspend fun steamGridDbKeyNow(): String = store.data.first()[Keys.STEAMGRIDDB_KEY].orEmpty()

    /** Stored locally like the Steam key: excluded from backups and cleared on sign-out. */
    suspend fun saveSteamGridDbApiKey(raw: String) = store.edit { p ->
        val key = raw.trim()
        require(key.length <= 512 && key.none(Char::isWhitespace)) { "Invalid SteamGridDB API key." }
        if (key.isEmpty()) p.remove(Keys.STEAMGRIDDB_KEY) else p[Keys.STEAMGRIDDB_KEY] = key
    }

    val serverConnection: Flow<ServerConnection?> = store.data.map { p ->
        val url = p[Keys.SERVER_URL]
        val token = p[Keys.SERVER_TOKEN]
        if (url.isNullOrBlank() || token.isNullOrBlank()) null else ServerConnection(url, token)
    }.distinctUntilChanged()

    val account: Flow<Account?> = store.data.map { p ->
        val id = p[Keys.STEAM_ID]
        val key = p[Keys.API_KEY]
        val hasServer = !p[Keys.SERVER_URL].isNullOrBlank() && !p[Keys.SERVER_TOKEN].isNullOrBlank()
        if (id.isNullOrBlank() || (key.isNullOrBlank() && !hasServer)) null
        else Account(id, key.orEmpty(), p[Keys.PERSONA].orEmpty(), p[Keys.AVATAR], p[Keys.PROFILE])
    }.distinctUntilChanged()

    val syncPrefs: Flow<SyncPrefs> = store.data.map { p ->
        SyncPrefs(
            autoProtonDb = p[Keys.AUTO_PROTON] ?: true,
            autoHltb = p[Keys.AUTO_HLTB] ?: true,
            includeFreeGames = p[Keys.INCLUDE_FREE] ?: true,
            lastLibrarySync = p[Keys.LAST_SYNC] ?: 0,
            autoAchievements = p[Keys.AUTO_ACHIEVEMENTS] ?: true,
            achievementMilestones = decodeMilestones(p[Keys.ACHIEVEMENT_MILESTONES]),
            libraryStale = p[Keys.LIBRARY_STALE] ?: false,
            libraryStaleReason = p[Keys.LIBRARY_STALE_REASON],
            lastSyncedIncludeFree = p[Keys.LAST_SYNC_INCLUDE_FREE] ?: true,
        )
    }.distinctUntilChanged()

    val libraryPrefs: Flow<LibraryPrefs> = store.data.map { p ->
        p[Keys.LIBRARY_PREFS]?.let { runCatching { json.decodeFromString<LibraryPrefs>(it) }.getOrNull() }
            ?: LibraryPrefs()
    }.distinctUntilChanged()

    val themeMode: Flow<ThemeMode> = store.data.map { p ->
        ThemeMode.parse(p[Keys.THEME_MODE])
    }.distinctUntilChanged()

    @Volatile
    private var cachedImports: Pair<String?, ImportedLibraries> = null to ImportedLibraries()

    val importedGames = store.data.map { it[Keys.IMPORTED_LIBRARIES] }.distinctUntilChanged()
        .map { decodeImportedLibraries(it).games }

    private fun decodeImportedLibraries(encoded: String?): ImportedLibraries {
        val cached = cachedImports
        if (encoded == cached.first) return cached.second
        val decoded = encoded?.let { json.decodeFromString<ImportedLibraries>(it) } ?: ImportedLibraries()
        cachedImports = encoded to decoded
        return decoded
    }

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

    /** Sets or clears playtime for one imported game. [minutes] null marks playtime as unknown. */
    internal suspend fun updateImportedPlaytime(appId: Int, minutes: Int?) {
        store.edit { prefs ->
            check(!prefs[Keys.STEAM_ID].isNullOrBlank() && !prefs[Keys.API_KEY].isNullOrBlank())
            val current = decodeImportedLibraries(prefs[Keys.IMPORTED_LIBRARIES])
            val index = current.games.indexOfFirst { it.appId == appId }
            require(index >= 0) { "Game not found." }
            val game = current.games[index]
            require(!game.source.isSteam) { "Playtime can only be set for imported games." }
            val updated = game.copy(
                playtimeForever = minutes ?: 0,
                playtimeKnown = minutes != null,
            )
            if (updated != game) {
                val games = current.games.toMutableList().also { it[index] = updated }
                prefs[Keys.IMPORTED_LIBRARIES] = json.encodeToString(current.copy(games = games))
            }
        }
    }

    internal suspend fun mergeImportedLibraries(incoming: List<OwnedGame>) {
        if (incoming.isEmpty()) return
        store.edit { prefs ->
            if (prefs[Keys.STEAM_ID].isNullOrBlank() || prefs[Keys.API_KEY].isNullOrBlank()) return@edit
            val current = decodeImportedLibraries(prefs[Keys.IMPORTED_LIBRARIES])
            val merged = current.merge(incoming)
            if (merged != current) {
                prefs[Keys.IMPORTED_LIBRARIES] = json.encodeToString(merged)
            }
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
        listOf(
            Keys.STEAM_ID,
            Keys.API_KEY,
            Keys.PERSONA,
            Keys.AVATAR,
            Keys.PROFILE,
            Keys.LAST_SYNC,
            Keys.IMPORTED_LIBRARIES,
            Keys.SERVER_URL,
            Keys.SERVER_TOKEN,
            Keys.STEAMGRIDDB_KEY,
            Keys.LIBRARY_STALE,
            Keys.LIBRARY_STALE_REASON,
        ).forEach { p.remove(it) }
    }

    suspend fun saveServerConnection(connection: ServerConnection, remote: RemoteAccount, lastLibrarySync: Long) = store.edit { p ->
        p[Keys.SERVER_URL] = connection.url
        p[Keys.SERVER_TOKEN] = connection.token
        p[Keys.STEAM_ID] = remote.steamId
        p[Keys.PERSONA] = remote.personaName
        p.setOrRemove(Keys.AVATAR, remote.avatarUrl)
        p.setOrRemove(Keys.PROFILE, remote.profileUrl)
        if (lastLibrarySync > 0) p[Keys.LAST_SYNC] = lastLibrarySync
    }

    suspend fun updateRemoteProfile(remote: RemoteAccount, lastLibrarySync: Long) = store.edit { p ->
        if (p[Keys.SERVER_URL].isNullOrBlank() || p[Keys.SERVER_TOKEN].isNullOrBlank()) return@edit
        p[Keys.STEAM_ID] = remote.steamId
        p[Keys.PERSONA] = remote.personaName
        p.setOrRemove(Keys.AVATAR, remote.avatarUrl)
        p.setOrRemove(Keys.PROFILE, remote.profileUrl)
        if (lastLibrarySync > 0) p[Keys.LAST_SYNC] = lastLibrarySync
    }

    suspend fun clearServerConnection() = store.edit { p ->
        p.remove(Keys.SERVER_URL)
        p.remove(Keys.SERVER_TOKEN)
    }

    suspend fun hasLocalApiKey(): Boolean = !store.data.first()[Keys.API_KEY].isNullOrBlank()

    suspend fun setAutoProtonDb(enabled: Boolean) = store.edit { it[Keys.AUTO_PROTON] = enabled }
    suspend fun setAutoHltb(enabled: Boolean) = store.edit { it[Keys.AUTO_HLTB] = enabled }
    suspend fun setIncludeFreeGames(enabled: Boolean) = store.edit { it[Keys.INCLUDE_FREE] = enabled }
    suspend fun setAutoAchievements(enabled: Boolean) = store.edit { it[Keys.AUTO_ACHIEVEMENTS] = enabled }
    suspend fun setAchievementMilestones(thresholds: Set<Int>) = store.edit {
        require(thresholds.all { it in ALLOWED_MILESTONE_THRESHOLDS }) { "Invalid achievement milestone." }
        it[Keys.ACHIEVEMENT_MILESTONES] = thresholds.sorted().joinToString(",")
    }
    suspend fun setLastLibrarySync(epochMillis: Long) = store.edit { it[Keys.LAST_SYNC] = epochMillis }

    suspend fun recordLibrarySyncComplete(epochMillis: Long, includeFreeGames: Boolean) = store.edit { p ->
        p[Keys.LAST_SYNC] = epochMillis
        p[Keys.LAST_SYNC_INCLUDE_FREE] = includeFreeGames
        p[Keys.LIBRARY_STALE] = false
        p.remove(Keys.LIBRARY_STALE_REASON)
    }

    suspend fun recordLibraryStale(reason: String, includeFreeGames: Boolean? = null) = store.edit { p ->
        p[Keys.LIBRARY_STALE] = true
        p[Keys.LIBRARY_STALE_REASON] = reason.take(120)
        includeFreeGames?.let { p[Keys.LAST_SYNC_INCLUDE_FREE] = it }
    }

    suspend fun setLibraryStaleFlag(stale: Boolean, reason: String?) = store.edit { p ->
        p[Keys.LIBRARY_STALE] = stale
        if (stale) p[Keys.LIBRARY_STALE_REASON] = reason.orEmpty().take(120) else p.remove(Keys.LIBRARY_STALE_REASON)
    }

    private fun decodeMilestones(raw: String?): Set<Int> {
        if (raw == null) return setOf(50, 100)
        return raw.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in ALLOWED_MILESTONE_THRESHOLDS }.toSet()
    }

    suspend fun saveLibraryPrefs(prefs: LibraryPrefs) = store.edit {
        it[Keys.LIBRARY_PREFS] = json.encodeToString(LibraryPrefs.serializer(), prefs)
    }

    suspend fun setThemeMode(mode: ThemeMode) = store.edit {
        if (mode == ThemeMode.DEFAULT) it.remove(Keys.THEME_MODE) else it[Keys.THEME_MODE] = mode.name
    }

    companion object {
        val ALLOWED_MILESTONE_THRESHOLDS = setOf(25, 50, 75, 100)
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.setOrRemove(
        key: Preferences.Key<String>,
        value: String?,
    ) {
        if (value == null) remove(key) else this[key] = value
    }
}
