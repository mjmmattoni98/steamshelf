package dev.steamshelf.ui.recommendations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.R
import dev.steamshelf.data.LibraryRepository
import dev.steamshelf.model.GameRecommender
import dev.steamshelf.model.LengthFilter
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.RecommendationMode
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.model.RecommendationResult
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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class RecommendationsUiState(
    val loaded: Boolean = false,
    val totalLibraryCount: Int = 0,
    val options: RecommendationOptions = RecommendationOptions(),
    val result: RecommendationResult? = null,
    val availableSources: List<LibrarySource> = emptyList(),
    val hasFamilyGames: Boolean = false,
)

@OptIn(FlowPreview::class)
class RecommendationsViewModel(
    private val repository: LibraryRepository,
) : ViewModel() {

    private val _options = MutableStateFlow(RecommendationOptions())
    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    private val mutationLock = Mutex()

    private val repoData = combine(
        repository.items,
        repository.tagNames,
        repository.lists,
        repository.loaded,
    ) { items, tagNames, lists, loaded ->
        RepoInput(items, tagNames, lists, loaded)
    }.debounce { if (repository.sync.value.running) 3_000L else 0L }

    val state: StateFlow<RecommendationsUiState> = combine(repoData, _options) { data, options ->
        if (!data.loaded) {
            RecommendationsUiState(loaded = false, options = options)
        } else {
            val result = GameRecommender.recommend(data.items, data.tagNames, data.lists, options)
            val sources = data.items.asSequence()
                .filterNot { it.hidden }
                .map { it.source }
                .distinct()
                .sortedBy { it.ordinal }
                .toList()
            val hasFamily = data.items.any { !it.hidden && it.familyShared }
            RecommendationsUiState(
                loaded = true,
                totalLibraryCount = data.items.size,
                options = options,
                result = result,
                availableSources = sources,
                hasFamilyGames = hasFamily,
            )
        }
    }.conflate()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecommendationsUiState())

    private data class RepoInput(
        val items: List<dev.steamshelf.model.GameItem>,
        val tagNames: Map<Int, String>,
        val lists: List<dev.steamshelf.model.GameList>,
        val loaded: Boolean,
    )

    fun setMode(mode: RecommendationMode) = _options.update { it.copy(mode = mode) }

    fun setLength(length: LengthFilter?) = _options.update { it.copy(length = length) }

    fun setSource(source: LibrarySource?) = _options.update { it.copy(source = source) }

    fun toggleCompat() = _options.update { it.copy(linuxOrDeckFriendly = !it.linuxOrDeckFriendly) }

    fun toggleFamily() = _options.update { it.copy(includeFamily = !it.includeFamily) }

    fun resetFilters() {
        _options.value = RecommendationOptions()
    }

    fun rateGame(appId: Int, rating: Double) {
        viewModelScope.launch {
            mutationLock.withLock {
                try {
                    repository.setRating(appId, rating)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = UiText.Res(R.string.detail_save_failed, UiText.Error(e))
                }
            }
        }
    }

    fun errorShown() {
        _error.value = null
    }
}
