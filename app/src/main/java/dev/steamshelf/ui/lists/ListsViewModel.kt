package dev.steamshelf.ui.lists

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryStats
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ListCardUi(
    val list: GameList,
    val items: List<GameItem>,
    val stats: LibraryStats,
)

data class ListsUiState(
    val loaded: Boolean = false,
    val lists: List<ListCardUi> = emptyList(),
    val allItems: List<GameItem> = emptyList(),
)

class ListsViewModel(
    private val repository: LibraryRepository,
) : ViewModel() {

    val state: StateFlow<ListsUiState> = combine(
        repository.lists,
        repository.items,
        repository.loaded,
    ) { lists, items, loaded ->
        val byId = items.associateBy { it.appId }
        val cards = lists.map { list ->
            val resolved = list.appIds.mapNotNull(byId::get)
            ListCardUi(list, resolved, LibraryStats.of(resolved))
        }
        ListsUiState(
            loaded = loaded,
            lists = cards,
            allItems = items.sortedWith { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name) },
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ListsUiState())

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _dialogError = MutableStateFlow<UiText?>(null)
    val dialogError: StateFlow<UiText?> = _dialogError.asStateFlow()

    private val _snackbarError = MutableStateFlow<UiText?>(null)
    val snackbarError: StateFlow<UiText?> = _snackbarError.asStateFlow()

    private val mutationLock = Mutex()

    fun createList(name: String, onSuccess: () -> Unit) = runDialogMutation(onSuccess) {
        repository.createList(name)
    }

    fun renameList(listId: String, name: String, onSuccess: () -> Unit) = runDialogMutation(onSuccess) {
        repository.renameList(listId, name)
    }

    fun deleteList(listId: String) = runInlineMutation {
        repository.deleteList(listId)
    }

    fun addGame(listId: String, appId: Int) = runInlineMutation {
        repository.addGameToList(listId, appId)
    }

    fun removeGame(listId: String, appId: Int) = runInlineMutation {
        repository.removeGameFromList(listId, appId)
    }

    fun moveGame(listId: String, appId: Int, delta: Int) = runInlineMutation {
        repository.moveGameInList(listId, appId, delta)
    }

    /** Moves a game to the start ([toTop]) or the end of its list. */
    fun moveGameToEdge(listId: String, appId: Int, toTop: Boolean) = runInlineMutation {
        val list = repository.lists.value.firstOrNull { it.id == listId } ?: return@runInlineMutation
        if (appId !in list.appIds) return@runInlineMutation
        val rest = list.appIds.filter { it != appId }
        repository.setListGames(listId, if (toTop) listOf(appId) + rest else rest + appId)
    }

    fun clearDialogError() {
        _dialogError.value = null
    }

    fun snackbarErrorShown() {
        _snackbarError.value = null
    }

    private fun runDialogMutation(onSuccess: () -> Unit, block: suspend () -> Unit) {
        viewModelScope.launch {
            mutationLock.withLock {
                _busy.value = true
                try {
                    block()
                    _dialogError.value = null
                    onSuccess()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _dialogError.value = UiText.Error(e)
                } finally {
                    _busy.value = false
                }
            }
        }
    }

    private fun runInlineMutation(block: suspend () -> Unit) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _snackbarError.value = UiText.Error(e)
                }
            }
        }
    }
}
