package dev.steamshelf.ui.settings

import android.webkit.CookieManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.data.SyncPrefs
import dev.steamshelf.data.SyncRequestResult
import dev.steamshelf.data.server.AgentTokenPublic
import dev.steamshelf.data.server.ServerApi
import dev.steamshelf.data.steam.SteamApi
import dev.steamshelf.model.Account
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.model.ThemeMode
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

class SettingsViewModel(
    private val settings: SettingsStore,
    private val repository: LibraryRepository,
    private val steam: SteamApi,
    private val serverApi: ServerApi,
) : ViewModel() {

    val account: StateFlow<Account?> = settings.account
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val serverConnection: StateFlow<ServerConnection?> = settings.serverConnection
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val syncPrefs: StateFlow<SyncPrefs> = settings.syncPrefs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncPrefs())
    val themeMode: StateFlow<ThemeMode> = settings.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.DEFAULT)
    val sync: StateFlow<SyncStatus> = repository.sync
    val importedGames = settings.importedGames.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val familyGameCount: StateFlow<Int> = repository.familyGameCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val steamGridDbApiKey: StateFlow<String> = settings.steamGridDbApiKey
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")
    private val _agentTokens = MutableStateFlow<List<AgentTokenPublic>>(emptyList())
    val agentTokens: StateFlow<List<AgentTokenPublic>> = _agentTokens.asStateFlow()
    private val _newAgentSecret = MutableStateFlow<String?>(null)
    val newAgentSecret: StateFlow<String?> = _newAgentSecret.asStateFlow()

    private val _familyBusy = MutableStateFlow(false)
    val familyBusy: StateFlow<Boolean> = _familyBusy.asStateFlow()

    /** Fetches the Steam Family library with a sign-in token that's used once and dropped. */
    fun importFamily(token: String) = viewModelScope.launch {
        if (!_familyBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            val count = repository.importFamilyLibrary(token)
            _message.value = if (count == 0) UiText.Res(R.string.family_imported_none)
            else UiText.Plural(R.plurals.family_imported, count, count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        } finally {
            _familyBusy.value = false
        }
    }

    fun removeFamily() = viewModelScope.launch {
        if (!_familyBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            repository.removeFamilyLibrary()
            _message.value = UiText.Res(R.string.family_removed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        } finally {
            _familyBusy.value = false
        }
    }

    private val _serverBusy = MutableStateFlow(false)
    val serverBusy: StateFlow<Boolean> = _serverBusy.asStateFlow()

    private val _serverError = MutableStateFlow<UiText?>(null)
    val serverError: StateFlow<UiText?> = _serverError.asStateFlow()

    private val _libraryBusy = MutableStateFlow(false)
    val libraryBusy = _libraryBusy.asStateFlow()

    private val _libraryError = MutableStateFlow<UiText?>(null)
    val libraryError = _libraryError.asStateFlow()

    fun saveLibrary(source: LibrarySource, text: String, onSaved: () -> Unit) = changeLibrary(onSaved) {
        repository.importLibrary(source, text)
    }

    fun removeLibrary(source: LibrarySource, onRemoved: () -> Unit) = changeLibrary(onRemoved) {
        repository.removeImportedLibrary(source)
    }

    private fun changeLibrary(onSuccess: () -> Unit, write: suspend () -> Unit) = viewModelScope.launch {
        if (!_libraryBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            write()
            clearLibraryError()
            onSuccess()
        } catch (e: IllegalArgumentException) {
            _libraryError.value = UiText.Res(R.string.settings_library_error, e.message.orEmpty())
        } catch (_: IOException) {
            _libraryError.value = UiText.Res(R.string.settings_library_save_failed)
        } finally {
            _libraryBusy.value = false
        }
    }

    fun clearLibraryError() {
        _libraryError.value = null
    }

    private val _keyBusy = MutableStateFlow(false)
    val keyBusy: StateFlow<Boolean> = _keyBusy.asStateFlow()

    private val _keyError = MutableStateFlow<UiText?>(null)
    val keyError: StateFlow<UiText?> = _keyError.asStateFlow()

    private val _message = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = _message.asStateFlow()

    fun setAutoProtonDb(enabled: Boolean) = viewModelScope.launch { settings.setAutoProtonDb(enabled) }
    fun setAutoHltb(enabled: Boolean) = viewModelScope.launch { settings.setAutoHltb(enabled) }
    fun setIncludeFreeGames(enabled: Boolean) = viewModelScope.launch { settings.setIncludeFreeGames(enabled) }
    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { settings.setThemeMode(mode) }

    fun saveSteamGridDbKey(raw: String) = viewModelScope.launch {
        try {
            settings.saveSteamGridDbApiKey(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        }
    }

    fun refreshAgentTokens() = viewModelScope.launch {
        val server = settings.serverConnection.first() ?: return@launch
        try {
            _agentTokens.value = serverApi.agentTokens(server).tokens
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        }
    }

    fun createAgentToken(label: String) = viewModelScope.launch {
        val server = settings.serverConnection.first() ?: return@launch
        try {
            val created = serverApi.createAgentToken(server, label)
            _newAgentSecret.value = created.secret
            _agentTokens.value = serverApi.agentTokens(server).tokens
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        }
    }

    fun revokeAgentToken(id: String) = viewModelScope.launch {
        val server = settings.serverConnection.first() ?: return@launch
        try {
            serverApi.revokeAgentToken(server, id)
            _agentTokens.value = serverApi.agentTokens(server).tokens
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        }
    }

    fun agentSecretShown() {
        _newAgentSecret.value = null
    }

    fun refreshEverything() {
        val result = repository.requestSync(force = true)
        _message.value = UiText.Res(
            if (result == SyncRequestResult.QUEUED) R.string.settings_refresh_queued else R.string.settings_refreshing,
        )
    }

    fun clearCachedData() = viewModelScope.launch {
        repository.clearEnrichment()
        _message.value = UiText.Res(R.string.settings_cleared)
    }

    fun messageShown() {
        _message.value = null
    }

    /** Validates the new key against the current account before saving it. */
    fun updateApiKey(key: String, onSaved: () -> Unit) = viewModelScope.launch {
        if (!_keyBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            val trimmed = key.trim()
            val current = settings.account.first() ?: return@launch
            if (!Regex("^[A-Fa-f0-9]{32}$").matches(trimmed)) {
                _keyError.value = UiText.Res(R.string.error_api_key_format)
                return@launch
            }
            steam.getPlayerSummary(trimmed, current.steamId)
            settings.saveAccount(current.copy(apiKey = trimmed))
            _keyError.value = null
            onSaved()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _keyError.value = UiText.Error(e)
        } finally {
            _keyBusy.value = false
        }
    }

    fun clearKeyError() {
        _keyError.value = null
    }

    fun connectToServer(url: String, token: String, onConnected: () -> Unit) = viewModelScope.launch {
        if (!_serverBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            repository.connectToServer(url, token)
            _serverError.value = null
            _message.value = UiText.Res(R.string.settings_server_connected)
            onConnected()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _serverError.value = UiText.Error(e)
        } finally {
            _serverBusy.value = false
        }
    }

    fun clearServerError() {
        _serverError.value = null
    }

    fun refreshFromServer() {
        repository.sync()
    }

    fun syncServer(force: Boolean = false) = viewModelScope.launch {
        if (!_serverBusy.compareAndSet(expect = false, update = true)) return@launch
        try {
            repository.triggerServerSync(force)
            _message.value = UiText.Res(R.string.settings_server_sync_started)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = UiText.Error(e)
        } finally {
            _serverBusy.value = false
        }
    }

    fun disconnectFromServer() = viewModelScope.launch {
        val hadLocalKey = settings.hasLocalApiKey()
        repository.disconnectFromServer()
        if (hadLocalKey) _message.value = UiText.Res(R.string.settings_server_disconnected)
    }

    fun signOut() = viewModelScope.launch {
        repository.clearAll()
        settings.clearAccount()
        // Forget the Steam web session used by "Sign in through Steam".
        CookieManager.getInstance().removeAllCookies(null)
    }
}
