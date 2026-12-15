package dev.steamshelf.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.model.Account
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.LibraryFilter
import dev.steamshelf.model.LibraryPrefs
import dev.steamshelf.model.LibraryQuery
import dev.steamshelf.model.LibraryStats
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.SortField
import dev.steamshelf.model.SortOption
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.model.TagOption
import dev.steamshelf.model.ViewMode
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

sealed interface LibraryFeedback {
    val id: Long

    data class VisibilityChanged(
        override val id: Long,
        val appId: Int,
        val gameName: String,
        val hidden: Boolean,
        val previousStatus: PlayStatus?,
    ) : LibraryFeedback

    data class Error(
        override val id: Long,
        val message: UiText,
    ) : LibraryFeedback
}

data class LibraryQueryKey(
    val filter: LibraryFilter = LibraryFilter(),
    val sort: SortOption = SortOption(),
    val query: String = "",
)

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
    /** The filter, sort and debounced query that produced [items]; null before the first emission. */
    val appliedQuery: LibraryQueryKey? = null,
)

data class LibraryUiState(
    val content: LibraryContent = LibraryContent(),
    val sync: SyncStatus = SyncStatus(),
    val account: Account? = null,
    val connectedToServer: Boolean = false,
    val persistenceWarning: String? = null,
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

    private val _feedback = MutableStateFlow<LibraryFeedback?>(null)
    val feedback: StateFlow<LibraryFeedback?> = _feedback.asStateFlow()

    private val feedbackIds = AtomicLong(0L)
    private val mutationLock = Mutex()
    private var shownErrorId = 0L

    private val repoData = combine(
        repository.items,
        repository.lists,
        repository.loaded,
    ) { items, lists, loaded ->
        RepoSnapshot(items, lists, loaded)
    }

    private val selectedTags = _prefs.filterNotNull()
        .map { it.filter.tags }
        .distinctUntilChanged()

    // Tag frequencies only depend on the library and selected tags, not on search text or sort order.
    private val tagsFlow = combine(
        repository.items,
        repository.tagNames,
        selectedTags,
    ) { items, tagNames, selected ->
        LibraryQuery.tagOptions(items, selected, tagNames)
    }.conflate().distinctUntilChanged().flowOn(Dispatchers.Default)

    private val debouncedQuery = _query
        .debounce { if (it.isEmpty()) 0L else SEARCH_DEBOUNCE_MS }
        .distinctUntilChanged()

    private val filteredContent = combine(
        repoData,
        _prefs.filterNotNull(),
        debouncedQuery,
    ) { data, prefs, query ->
        val validListId = prefs.filter.listId?.takeIf { id -> data.lists.any { it.id == id } }
        val effectiveFilter = if (validListId == prefs.filter.listId) prefs.filter else prefs.filter.copy(listId = null)
        val visible = LibraryQuery.apply(data.items, effectiveFilter, query, prefs.sort, data.lists)
        var shownTotal = 0
        var reviewCount = 0
        val showHidden = effectiveFilter.showHidden
        for (item in data.items) {
            if (showHidden || !item.hidden) {
                shownTotal++
                if (item.hltbNeedsReview) reviewCount++
            }
        }
        LibraryContent(
            loaded = data.loaded,
            totalCount = data.items.size,
            shownTotal = shownTotal,
            reviewCount = reviewCount,
            items = visible,
            stats = LibraryStats.of(visible),
            lists = data.lists,
            appliedQuery = LibraryQueryKey(effectiveFilter, prefs.sort, query),
        )
    }.conflate().flowOn(Dispatchers.Default)

    private val content = combine(filteredContent, tagsFlow) { filtered, tags ->
        filtered.copy(tags = tags)
    }

    private data class RepoSnapshot(
        val items: List<GameItem>,
        val lists: List<GameList>,
        val loaded: Boolean,
    )

    val state: StateFlow<LibraryUiState> = combine(
        content,
        repository.sync,
        settings.account,
        settings.serverConnection,
        repository.persistenceWarning,
    ) { c, sync, account, server, warning ->
        LibraryUiState(c, sync, account, connectedToServer = server != null, persistenceWarning = warning)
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

    fun filterByTag(tagId: Int) {
        _query.value = ""
        _prefs.update { it?.copy(filter = LibraryFilter(tags = setOf(tagId))) }
    }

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

    fun dismissPersistenceWarning() = repository.dismissPersistenceWarning()

    fun randomPick(): Int? = state.value.content.items.randomOrNull()?.appId

    fun toggleHidden(item: GameItem) {
        val target = if (item.hidden) null else PlayStatus.HIDDEN
        val previous = item.status
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    repository.setPlayStatus(item.appId, target)
                    _feedback.value = LibraryFeedback.VisibilityChanged(
                        id = feedbackIds.incrementAndGet(),
                        appId = item.appId,
                        gameName = item.name,
                        hidden = target == PlayStatus.HIDDEN,
                        previousStatus = previous,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _feedback.value = LibraryFeedback.Error(
                        id = feedbackIds.incrementAndGet(),
                        message = UiText.Res(R.string.detail_save_failed, UiText.Error(e)),
                    )
                }
            }
        }
    }

    fun restorePlayStatus(appId: Int, status: PlayStatus?) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    repository.setPlayStatus(appId, status)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _feedback.value = LibraryFeedback.Error(
                        id = feedbackIds.incrementAndGet(),
                        message = UiText.Res(R.string.detail_save_failed, UiText.Error(e)),
                    )
                }
            }
        }
    }

    fun feedbackShown(id: Long) {
        _feedback.update { if (it?.id == id) null else it }
    }

    /** Returns true the first time a given sync error should be shown. */
    fun consumeError(id: Long): Boolean {
        if (id <= shownErrorId) return false
        shownErrorId = id
        return true
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 150L
    }
}
