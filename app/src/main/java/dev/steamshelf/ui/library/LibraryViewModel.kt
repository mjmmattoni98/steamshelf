package dev.steamshelf.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.model.Account
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.LibraryStats
import dev.steamshelf.model.SortField
import dev.steamshelf.model.SortOption
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.model.ViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TagOption(val id: Int, val name: String, val count: Int)

data class LibraryContent(
    val loaded: Boolean = false,
    /** Every owned game, hidden ones included. */
    val totalCount: Int = 0,
    /** Games the current view can show at most: hidden ones only count when "show hidden" is on. */
    val shownTotal: Int = 0,
    /** Visible games whose HLTB match should be checked. */
    val reviewCount: Int = 0,
    val items: List<GameItem> = emptyList(),
    val stats: LibraryStats = LibraryStats(),
    val tags: List<TagOption> = emptyList(),
    val lists: List<GameList> = emptyList(),
)

data class LibraryUiState(
    val content: LibraryContent = LibraryContent(),
    val sync: SyncStatus = SyncStatus(),
    val account: Account? = null,
    val connectedToServer: Boolean = false,
)

@OptIn(FlowPreview::class)
class LibraryViewModel(
    private val repository: LibraryRepository,
    private val settings: SettingsStore,
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _prefs = MutableStateFlow<LibraryPrefs?>(null)
    val prefs: StateFlow<LibraryPrefs?> = _prefs.asStateFlow()

    private var shownErrorId = 0L

    private val repoData = combine(
        repository.items,
        repository.tagNames,
        repository.lists,
        repository.loaded,
    ) { items, tagNames, lists, loaded ->
        RepoSnapshot(items, tagNames, lists, loaded)
    }

    private val content = combine(
        repoData,
        _prefs.filterNotNull(),
        _query,
    ) { data, prefs, query ->
        val validListId = prefs.filter.listId?.takeIf { id -> data.lists.any { it.id == id } }
        val effectiveFilter = if (validListId == prefs.filter.listId) prefs.filter else prefs.filter.copy(listId = null)
        val visible = LibraryQuery.apply(data.items, effectiveFilter, query, prefs.sort, data.lists)
        val shown = if (effectiveFilter.showHidden) data.items else data.items.filterNot { it.hidden }
        LibraryContent(
            loaded = data.loaded,
            totalCount = data.items.size,
            shownTotal = shown.size,
            reviewCount = shown.count { it.hltbNeedsReview },
            items = visible,
            stats = LibraryStats.of(visible),
            tags = tagOptions(data.items, effectiveFilter.tags, data.tagNames),
            lists = data.lists,
        )
    }.conflate().flowOn(Dispatchers.Default)

    private data class RepoSnapshot(
        val items: List<GameItem>,
        val tagNames: Map<Int, String>,
        val lists: List<GameList>,
        val loaded: Boolean,
    )

    val state: StateFlow<LibraryUiState> = combine(
        content,
        repository.sync,
        settings.account,
        settings.serverConnection,
    ) { c, sync, account, server ->
        LibraryUiState(c, sync, account, connectedToServer = server != null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryUiState())

    init {
        viewModelScope.launch {
            _prefs.value = settings.libraryPrefs.first()
            _prefs.filterNotNull().drop(1).debounce(400).collect { settings.saveLibraryPrefs(it) }
        }
        viewModelScope.launch {
            combine(repository.loaded, repository.lists) { loaded, lists -> loaded to lists }
                .collect { (loaded, lists) ->
                    if (!loaded) return@collect
                    _prefs.update { prefs ->
                        val id = prefs?.filter?.listId
                        if (id != null && lists.none { it.id == id }) prefs.copy(filter = prefs.filter.copy(listId = null))
                        else prefs
                    }
                }
        }
    }

    fun selectList(listId: String?) = updateFilter { it.copy(listId = listId) }

    fun setQuery(value: String) {
        _query.value = value
    }

    fun updateFilter(transform: (LibraryFilter) -> LibraryFilter) =
        _prefs.update { it?.copy(filter = transform(it.filter)) }

    fun clearFilters() = _prefs.update { it?.copy(filter = LibraryFilter()) }

    /** Picking the active field flips direction; a new field starts in its natural direction. */
    fun setSort(field: SortField) = _prefs.update { prefs ->
        prefs ?: return@update null
        val sort = if (prefs.sort.field == field) prefs.sort.copy(descending = !prefs.sort.descending)
        else SortOption(field, field.defaultDescending)
        prefs.copy(sort = sort)
    }

    fun toggleViewMode() = _prefs.update {
        it?.copy(viewMode = if (it.viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST)
    }

    fun refresh() = repository.sync()

    fun cancelSync() = repository.cancelSync()

    fun randomPick(): Int? = state.value.content.items.randomOrNull()?.appId

    /** Returns true the first time a given sync error should be shown. */
    fun consumeError(id: Long): Boolean {
        if (id <= shownErrorId) return false
        shownErrorId = id
        return true
    }

    private fun tagOptions(items: List<GameItem>, selected: Set<Int>, names: Map<Int, String>): List<TagOption> {
        val counts = HashMap<Int, Int>()
        items.forEach { item -> item.store?.tagIds?.forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        return counts.entries
            .filter { (id, count) -> names.containsKey(id) && (count >= 2 || id in selected) }
            .sortedByDescending { it.value }
            .map { (id, count) -> TagOption(id, names.getValue(id), count) }
    }
}
