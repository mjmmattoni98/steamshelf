package dev.steamshelf.ui.detail

import kotlinx.coroutines.flow.map
import dev.steamshelf.data.UnifiedLists
import dev.steamshelf.media.Operation
import dev.steamshelf.media.GameLog
import dev.steamshelf.media.Change
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.hltb.HltbGame
import dev.steamshelf.data.hltb.HltbMatcher
import dev.steamshelf.data.hltb.HltbRateLimitedException
import dev.steamshelf.data.steam.SteamApiException
import dev.steamshelf.data.steam.SteamMatcher
import dev.steamshelf.data.steam.SteamStoreMatch
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.ManualPlaytime
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MatchSearchState(
    val query: String,
    val searching: Boolean = false,
    val results: List<HltbGame> = emptyList(),
    val error: UiText? = null,
)

data class SteamMatchSearchState(
    val query: String,
    val searching: Boolean = false,
    val results: List<SteamStoreMatch> = emptyList(),
    val error: UiText? = null,
)

data class ListMembershipUi(
    val list: GameList,
    val member: Boolean,
    val position: Int,
    val total: Int,
)

sealed interface GameLoadState {
    data object Loading : GameLoadState
    data class Ready(val item: GameItem) : GameLoadState
    data object NotFound : GameLoadState
}

class GameDetailViewModel(
    private val appId: Int,
    private val repository: LibraryRepository,
) : ViewModel() {

    private val targetItem = repository.itemFlow(appId)

    private val knownIds = repository.knownAppIds

    val loadState: StateFlow<GameLoadState> = combine(targetItem, repository.loaded) { found, loaded ->
        when {
            found != null -> GameLoadState.Ready(found)
            !loaded -> GameLoadState.Loading
            else -> GameLoadState.NotFound
        }
    }.distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, GameLoadState.Loading)

    val tagNames: StateFlow<Map<Int, String>> = repository.tagNames
    val lists: StateFlow<List<ListMembershipUi>> = combine(repository.lists, knownIds) { lists, known ->
        lists.map { list ->
            val visible = list.appIds.filter { it in known }
            val idx = visible.indexOf(appId)
            ListMembershipUi(list = list, member = idx >= 0, position = idx, total = visible.size)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _listDialogBusy = MutableStateFlow(false)
    val listDialogBusy: StateFlow<Boolean> = _listDialogBusy.asStateFlow()

    private val _listDialogError = MutableStateFlow<UiText?>(null)
    val listDialogError: StateFlow<UiText?> = _listDialogError.asStateFlow()

    private val _matchSearch = MutableStateFlow<MatchSearchState?>(null)
    val matchSearch: StateFlow<MatchSearchState?> = _matchSearch.asStateFlow()

    private val _steamSearch = MutableStateFlow<SteamMatchSearchState?>(null)
    val steamSearch: StateFlow<SteamMatchSearchState?> = _steamSearch.asStateFlow()

    private val _titleBusy = MutableStateFlow(false)
    val titleBusy: StateFlow<Boolean> = _titleBusy.asStateFlow()

    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    private var searchJob: Job? = null
    private var steamSearchJob: Job? = null
    private val mutationLock = Mutex()

    init {
        viewModelScope.launch {
            repository.awaitLoaded()
            repository.ensureDetails(appId)
            _loading.value = false
        }
    }

    fun openMatchDialog() {
        val name = (loadState.value as? GameLoadState.Ready)?.item?.name ?: return
        val queries = listOf(HltbMatcher.searchQuery(name)) + HltbMatcher.fallbackQueries(name)
        _matchSearch.value = MatchSearchState(queries.first())
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            for (query in queries) {
                _matchSearch.update { it?.copy(query = query) }
                runSearch(query)
                val current = _matchSearch.value ?: return@launch
                if (current.results.isNotEmpty() || current.error != null) return@launch
            }
        }
    }

    fun closeMatchDialog() {
        searchJob?.cancel()
        _matchSearch.value = null
    }

    fun onQueryChange(query: String) {
        searchJob?.cancel()
        if (query.isBlank()) {
            _matchSearch.update { it?.copy(query = query, searching = false, results = emptyList(), error = null) }
            return
        }
        _matchSearch.update { it?.copy(query = query, searching = true, error = null) }
        searchJob = viewModelScope.launch {
            delay(450)
            runSearch(query)
        }
    }

    fun search(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch { runSearch(query) }
    }

    private suspend fun runSearch(query: String) {
        if (query.isBlank()) return
        _matchSearch.update { it?.copy(searching = true, error = null) }
        try {
            val results = repository.searchHltb(query)
            _matchSearch.update { it?.copy(searching = false, results = results) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HltbRateLimitedException) {
            _matchSearch.update { it?.copy(searching = false, error = UiText.Error(e)) }
        } catch (e: Exception) {
            _matchSearch.update { it?.copy(searching = false, error = UiText.Res(R.string.match_search_failed, UiText.Error(e))) }
        }
    }

    fun pick(match: HltbGame) {
        closeMatchDialog()
        mutate { repository.setHltbMatch(appId, match) }
    }

    fun openSteamMatchDialog() {
        val item = (loadState.value as? GameLoadState.Ready)?.item ?: return
        if (item.source.isSteam) return
        val queries = SteamMatcher.searchQueries(item.name).ifEmpty { listOf(item.name) }
        _steamSearch.value = SteamMatchSearchState(queries.first())
        steamSearchJob?.cancel()
        steamSearchJob = viewModelScope.launch {
            for (query in queries) {
                _steamSearch.update { it?.copy(query = query) }
                runSteamSearch(query)
                val current = _steamSearch.value ?: return@launch
                if (current.results.isNotEmpty() || current.error != null) return@launch
            }
        }
    }

    fun closeSteamMatchDialog() {
        steamSearchJob?.cancel()
        _steamSearch.value = null
    }

    fun onSteamQueryChange(query: String) {
        steamSearchJob?.cancel()
        if (query.isBlank()) {
            _steamSearch.update { it?.copy(query = query, searching = false, results = emptyList(), error = null) }
            return
        }
        _steamSearch.update { it?.copy(query = query, searching = true, error = null) }
        steamSearchJob = viewModelScope.launch {
            delay(450)
            runSteamSearch(query)
        }
    }

    fun searchSteam(query: String) {
        steamSearchJob?.cancel()
        steamSearchJob = viewModelScope.launch { runSteamSearch(query) }
    }

    private suspend fun runSteamSearch(query: String) {
        if (query.isBlank()) return
        _steamSearch.update { it?.copy(searching = true, error = null) }
        try {
            val results = repository.searchSteam(query)
            _steamSearch.update { it?.copy(searching = false, results = results) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteamApiException) {
            _steamSearch.update { it?.copy(searching = false, error = UiText.Error(e)) }
        } catch (e: Exception) {
            _steamSearch.update { it?.copy(searching = false, error = UiText.Res(R.string.match_search_failed, UiText.Error(e))) }
        }
    }

    fun pickSteam(match: SteamStoreMatch) {
        closeSteamMatchDialog()
        viewModelScope.launch {
            mutationLock.withLock {
                _loading.value = true
                try {
                    repository.setSteamMatch(appId, match)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                } finally {
                    _loading.value = false
                }
            }
        }
    }

    fun pickNoSteamMatch() {
        closeSteamMatchDialog()
        mutate { repository.setNoSteamMatch(appId) }
    }

    fun autoMatchSteam() {
        closeSteamMatchDialog()
        viewModelScope.launch {
            mutationLock.withLock {
                _loading.value = true
                try {
                    repository.rematchSteam(appId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                } finally {
                    _loading.value = false
                }
            }
        }
    }

    fun saveCustomTitle(rawTitle: String?) {
        viewModelScope.launch {
            mutationLock.withLock {
                _titleBusy.value = true
                try {
                    repository.setCustomTitle(appId, rawTitle)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                } finally {
                    _titleBusy.value = false
                }
            }
        }
    }

    /** The automatic match is right: stop flagging it and never replace it. */
    fun confirmMatch() = mutate { repository.confirmHltbMatch(appId) }

    fun setStatus(status: PlayStatus?) = mutate { repository.setPlayStatus(appId, status) }

    fun setPlaytime(hoursText: String, minutesText: String) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    repository.setImportedPlaytime(appId, ManualPlaytime.parse(hoursText, minutesText))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalArgumentException) {
                    _error.value = UiText.Res(R.string.playtime_invalid)
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                }
            }
        }
    }

    fun clearPlaytime() = mutate { repository.setImportedPlaytime(appId, null) }

    /** Notes and dates, kept with the shelf. */
    val log: StateFlow<GameLog> = repository.shelf.map { it.gameLogs[UnifiedLists.ownedKey(appId)] ?: GameLog.EMPTY }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GameLog.EMPTY)

    fun saveLog(log: GameLog) = mutate {
        repository.changeShelf(Change(Operation.GAME, UnifiedLists.ownedKey(appId), game = log, revision = repository.shelf.value.revision))
    }

    fun playAgain() = mutate { repository.replayGame(appId) }

    fun setRating(rating: Double?) = mutate { repository.setRating(appId, rating) }

    fun toggleList(listId: String, currentlyInList: Boolean) = mutate {
        if (currentlyInList) repository.removeGameFromList(listId, appId)
        else repository.addGameToList(listId, appId)
    }

    fun moveInList(listId: String, delta: Int) = mutate {
        repository.moveGameInList(listId, appId, delta)
    }

    fun createListAndAdd(name: String, onCreated: () -> Unit) {
        viewModelScope.launch {
            mutationLock.withLock {
                _listDialogBusy.value = true
                try {
                    val created = repository.createList(name)
                    repository.addGameToList(created.id, appId)
                    _listDialogError.value = null
                    onCreated()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _listDialogError.value = UiText.Error(e)
                } finally {
                    _listDialogBusy.value = false
                }
            }
        }
    }

    fun clearListDialogError() {
        _listDialogError.value = null
    }

    fun pickNoMatch() {
        closeMatchDialog()
        mutate { repository.setNoHltbMatch(appId) }
    }

    fun autoMatch() {
        closeMatchDialog()
        viewModelScope.launch {
            mutationLock.withLock {
                _loading.value = true
                try {
                    repository.rematchHltb(appId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                } finally {
                    _loading.value = false
                }
            }
        }
    }

    fun errorShown() {
        _error.value = null
    }

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                }
            }
        }
    }
}
