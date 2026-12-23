package dev.steamshelf.ui.shelf

import kotlinx.coroutines.flow.map
import dev.steamshelf.shelf.savedView
import dev.steamshelf.shelf.open
import dev.steamshelf.shelf.ViewState
import dev.steamshelf.media.SavedView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.data.SettingsStore
import dev.steamshelf.media.Change
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Stage
import dev.steamshelf.model.Account
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.shelf.GamePack
import dev.steamshelf.shelf.GenreOption
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfList
import dev.steamshelf.shelf.ShelfQuery
import dev.steamshelf.shelf.ShelfSort
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.ShelfStats
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

sealed interface ShelfFeedback {
    val id: Long

    data class VisibilityChanged(
        override val id: Long,
        val item: ShelfItem,
        val hidden: Boolean,
        /** For games: the play status to put back on undo. */
        val previousStatus: PlayStatus?,
    ) : ShelfFeedback

    data class Error(override val id: Long, val message: UiText) : ShelfFeedback
}

/** One status section of the grouped view. */
data class StageSection(val stage: Stage, val items: List<ShelfItem>)

data class ShelfQueryKey(val filter: ShelfFilter, val sort: ShelfSort?, val query: String)

data class ShelfContent(
    val loaded: Boolean = false,
    /** Every title in the library, hidden ones included. */
    val totalCount: Int = 0,
    /** Titles the selected categories can show at most (hidden ones only when "show hidden" is on). */
    val shownTotal: Int = 0,
    /** Matching titles, sorted (by last activity when grouped). */
    val items: List<ShelfItem> = emptyList(),
    /** Status sections when the view is grouped; empty otherwise. */
    val sections: List<StageSection> = emptyList(),
    val stats: ShelfStats = ShelfStats.of(emptyList()),
    /** Matching titles per category, ignoring the category filter. */
    val kindCounts: Map<Kind, Int> = emptyMap(),
    /** Visible games whose HowLongToBeat match should be checked. */
    val reviewCount: Int = 0,
    val lists: List<ShelfList> = emptyList(),
    val genres: List<GenreOption> = emptyList(),
    val applied: ShelfQueryKey? = null,
)

data class ShelfUiState(
    val content: ShelfContent = ShelfContent(),
    val sync: SyncStatus = SyncStatus(),
    val account: Account? = null,
    val connectedToServer: Boolean = false,
    val persistenceWarning: String? = null,
)

/**
 * The unified Library: every owned game and saved title in one list, filtered and sorted by the shared
 * [ShelfQuery]. Writes go to the store that owns the title: play status for games, the media shelf otherwise.
 */
@OptIn(FlowPreview::class)
class ShelfViewModel(
    private val repository: LibraryRepository,
    settings: SettingsStore,
    private val source: ShelfSource,
    private val viewStore: ShelfViewStore,
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _prefs = MutableStateFlow<ShelfPrefs?>(null)
    val prefs: StateFlow<ShelfPrefs?> = _prefs.asStateFlow()
    private val prefsLoaded = CompletableDeferred<Unit>()

    private val _feedback = MutableStateFlow<ShelfFeedback?>(null)
    val feedback: StateFlow<ShelfFeedback?> = _feedback.asStateFlow()

    private val feedbackIds = AtomicLong(0L)
    private val mutationLock = Mutex()
    private var shownErrorId = 0L

    private val debouncedQuery = _query
        .debounce { if (it.isEmpty()) 0L else SEARCH_DEBOUNCE_MS }
        .distinctUntilChanged()

    private val content = combine(
        source.index.filterNotNull(),
        source.lists,
        _prefs.filterNotNull(),
        debouncedQuery,
        repository.loaded,
    ) { index, lists, prefs, query, loaded ->
        build(index, lists, prefs, query, loaded)
    }.conflate().flowOn(Dispatchers.Default)

    val state: StateFlow<ShelfUiState> = combine(
        content,
        repository.sync,
        settings.account,
        settings.serverConnection,
        repository.persistenceWarning,
    ) { c, sync, account, server, warning ->
        ShelfUiState(c, sync, account, connectedToServer = server != null, persistenceWarning = warning)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShelfUiState())

    init {
        viewModelScope.launch {
            val saved = viewStore.load()
            _prefs.update { it ?: saved }
            prefsLoaded.complete(Unit)
            _prefs.filterNotNull().drop(1).debounce(400).collect {
                try {
                    viewStore.save(it)
                } catch (_: IOException) {
                    // The view is a convenience; losing it is not worth an error.
                }
            }
        }
    }

    // ---- Saved views ----

    val views: StateFlow<List<SavedView>> = repository.shelf.map { it.views }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun openView(view: SavedView) {
        val state = view.open() ?: return
        whenLoaded {
            _query.value = state.query
            _prefs.update { it?.copy(filter = state.filter, sort = state.sort) }
        }
    }

    fun saveView(name: String) = mutate {
        prefsLoaded.await()
        val prefs = _prefs.value ?: return@mutate
        repository.changeShelf(Change(Operation.VIEW, view = savedView(name, ViewState(prefs.filter, prefs.sort, _query.value.trim())),
            revision = repository.shelf.value.revision))
    }

    fun deleteView(view: SavedView) = mutate {
        repository.changeShelf(Change(Operation.VIEW_DELETE, list = view.id, revision = repository.shelf.value.revision))
    }

    // ---- Opening the Library from elsewhere ----

    /** Replaces the filter (Tonight's “Open in Library”, a list, a tag) and clears the search. */
    fun show(filter: ShelfFilter) = whenLoaded {
        _query.value = ""
        _prefs.update { it?.copy(filter = filter) }
    }

    fun showList(listId: String) = show(ShelfFilter(listId = listId))

    /** A Steam tag from a game page: games with that tag, matched by name like the Genres & tags filter. */
    fun showTag(tagId: Int) {
        val name = repository.tagNames.value[tagId]
        show(
            if (name != null) ShelfFilter(kinds = setOf(Kind.GAME), genres = setOf(ShelfItem.genreKey(name)))
            else ShelfFilter(kinds = setOf(Kind.GAME), games = GamePack(tags = setOf(tagId))),
        )
    }

    private fun whenLoaded(block: () -> Unit) {
        if (prefsLoaded.isCompleted) block() else viewModelScope.launch { prefsLoaded.await(); block() }
    }

    // ---- View ----

    fun setQuery(value: String) {
        _query.value = value
    }

    fun updateFilter(transform: (ShelfFilter) -> ShelfFilter) = _prefs.update { it?.copy(filter = transform(it.filter)) }

    /** Clears every filter but the categories, which have their own chips. */
    fun clearFilters() = _prefs.update { it?.copy(filter = ShelfFilter(kinds = it.filter.kinds)) }

    /** One category at a time from the chips; tapping the selected one shows everything again. */
    fun selectKind(kind: Kind?) = updateFilter {
        it.copy(kinds = if (kind == null || it.kinds == setOf(kind)) emptySet() else setOf(kind))
    }

    /** Null groups by status. Picking the active field flips direction; a new field starts in its natural one. */
    fun setSort(field: ShelfSortField?) = _prefs.update { prefs ->
        prefs ?: return@update null
        val current = prefs.sort
        val sort = when {
            field == null -> null
            current?.field == field -> current.copy(descending = !current.descending)
            else -> ShelfSort(field)
        }
        prefs.copy(sort = sort)
    }

    fun toggleGrid() = _prefs.update { it?.copy(grid = !it.grid) }

    fun randomPick(): String? = state.value.content.items.randomOrNull()?.key

    // ---- Sync ----

    fun refresh() {
        repository.sync()
        viewModelScope.launch {
            try {
                repository.refreshShelf(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: the local copy stays; the next refresh tries again.
            }
        }
    }

    fun cancelSync() = repository.cancelSync()

    fun dismissPersistenceWarning() = repository.dismissPersistenceWarning()

    /** Returns true the first time a given sync error should be shown. */
    fun consumeError(id: Long): Boolean {
        if (id <= shownErrorId) return false
        shownErrorId = id
        return true
    }

    // ---- Hide / unhide ----

    fun toggleHidden(item: ShelfItem) {
        val hidden = !item.hidden
        mutate {
            val game = item.game
            if (game != null) {
                repository.setPlayStatus(game.appId, if (hidden) PlayStatus.HIDDEN else null)
            } else {
                setMediaHidden(item.key, hidden)
            }
            _feedback.value = ShelfFeedback.VisibilityChanged(feedbackIds.incrementAndGet(), item, hidden, item.game?.status)
        }
    }

    fun undo(event: ShelfFeedback.VisibilityChanged) {
        mutate {
            val game = event.item.game
            if (game != null) repository.setPlayStatus(game.appId, event.previousStatus)
            else setMediaHidden(event.item.key, !event.hidden)
        }
    }

    private suspend fun setMediaHidden(key: String, hidden: Boolean) {
        val shelf = repository.shelf.value
        val entry = shelf.entries[key] ?: return
        if (entry.hidden == hidden) return
        repository.changeShelf(Change(Operation.SAVE, key, entry.copy(hidden = hidden), revision = shelf.revision))
    }

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _feedback.value = ShelfFeedback.Error(
                        feedbackIds.incrementAndGet(),
                        UiText.Res(R.string.detail_save_failed, UiText.Error(e)),
                    )
                }
            }
        }
    }

    fun feedbackShown(id: Long) {
        _feedback.update { if (it?.id == id) null else it }
    }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 150L
        private val SECTION_ORDER = listOf(Stage.ACTIVE, Stage.PENDING, Stage.DONE, Stage.DROPPED)

        /** Grouped into status sections: no sort chosen and not narrowed to one status. */
        fun grouped(prefs: ShelfPrefs): Boolean = prefs.sort == null && prefs.filter.stages.size != 1

        internal fun build(index: ShelfIndex, lists: List<ShelfList>, prefs: ShelfPrefs, query: String, loaded: Boolean): ShelfContent {
            // A list that no longer exists stops filtering instead of emptying the library.
            val filter = prefs.filter.listId
                ?.takeIf { id -> lists.none { it.id == id } }
                ?.let { prefs.filter.copy(listId = null) }
                ?: prefs.filter
            val sort = prefs.sort ?: ShelfSort(ShelfSortField.LAST_ACTIVITY)
            val anyKind = ShelfQuery.filter(index, filter.copy(kinds = emptySet()), query, lists)
            val items = (if (filter.kinds.isEmpty()) anyKind else anyKind.filter { it.kind in filter.kinds })
                .sortedWith(ShelfQuery.comparator(sort))
            val sections = if (!grouped(prefs)) emptyList() else {
                val byStage = items.groupBy { it.stage }
                SECTION_ORDER.mapNotNull { stage -> byStage[stage]?.let { StageSection(stage, it) } }
            }
            var shownTotal = 0
            var reviewCount = 0
            val inScope = ArrayList<ShelfItem>()
            for (item in index.items) {
                val visible = filter.showHidden || !item.hidden
                // Counted across categories: the chip switches the view to games.
                if (visible && item.game?.hltbNeedsReview == true) reviewCount++
                if (filter.kinds.isNotEmpty() && item.kind !in filter.kinds) continue
                inScope += item
                if (visible) shownTotal++
            }
            return ShelfContent(
                loaded = loaded,
                totalCount = index.items.size,
                shownTotal = shownTotal,
                items = items,
                sections = sections,
                stats = ShelfStats.of(items),
                kindCounts = anyKind.groupingBy { it.kind }.eachCount(),
                reviewCount = reviewCount,
                lists = lists,
                genres = ShelfQuery.genreOptions(inScope, filter.genres),
                applied = ShelfQueryKey(filter, prefs.sort, query),
            )
        }
    }
}
