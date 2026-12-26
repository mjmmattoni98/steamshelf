package dev.steamshelf.ui.shelf

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.data.PendingEdit
import dev.steamshelf.media.Browse
import dev.steamshelf.media.Change
import dev.steamshelf.media.Entry
import dev.steamshelf.media.Operation
import dev.steamshelf.media.Section
import dev.steamshelf.media.Shelf
import dev.steamshelf.media.Stage
import dev.steamshelf.media.UpNext
import dev.steamshelf.media.View
import dev.steamshelf.model.GameRecommendation
import dev.steamshelf.model.GameRecommender
import dev.steamshelf.model.PlayStatus
import dev.steamshelf.model.RecommendationOptions
import dev.steamshelf.shelf.LogAction
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.Upcoming
import dev.steamshelf.shelf.logged
import dev.steamshelf.shelf.upcoming
import dev.steamshelf.ui.common.UiText
import dev.steamshelf.ui.media.deviceMediaLocale
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One pick for the owner, from either recommender. [reason] explains a saved title, [game] an owned game. */
data class ForYou(val item: ShelfItem, val reason: String = "", val game: GameRecommendation? = null)

data class HomeState(
    val upcoming: List<Upcoming> = emptyList(),
    val upNext: List<UpNext> = emptyList(),
    val forYou: List<ForYou> = emptyList(),
    val index: ShelfIndex = ShelfIndex.EMPTY,
)

/** Something for the snackbar; [undo] takes the last log back. */
data class HomeMessage(val id: Long, val text: UiText, val undo: (suspend () -> Unit)? = null)

/** Optional post-finish prompt for a rating and a short private review (never published). */
data class CompletionPrompt(val id: Long, val key: String, val appId: Int?, val title: String)

/** The parts of Home the web has too, and one-tap logging for its cards. */
class HomeViewModel(private val container: AppContainer) : ViewModel() {
    private val repository = container.repository
    private val lock = Mutex()
    private var nextId = 0L

    private val _message = MutableStateFlow<HomeMessage?>(null)
    val message: StateFlow<HomeMessage?> = _message.asStateFlow()
    private val _completionPrompt = MutableStateFlow<CompletionPrompt?>(null)
    val completionPrompt: StateFlow<CompletionPrompt?> = _completionPrompt.asStateFlow()
    val pending: StateFlow<List<PendingEdit>> = repository.pendingEdits

    val state: StateFlow<HomeState> = combine(container.shelfSource.index.filterNotNull(), repository.shelf) { index, shelf ->
        build(index, shelf)
    }.conflate().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeState())

    private suspend fun build(index: ShelfIndex, shelf: Shelf): HomeState {
        val view: View = container.media.page(Browse(Section.HOME), cachedOnly = true, locale = deviceMediaLocale())
        val media = view.groups.lastOrNull()?.picks.orEmpty()
            .mapNotNull { pick -> index[pick.work.key]?.takeIf { !it.isGame }?.let { ForYou(it, pick.reason) } }.take(8)
        val games = GameRecommender.recommend(repository.currentItems(), repository.tagNames.value, repository.lists.value, RecommendationOptions(limit = 8))
            .recommendations.mapNotNull { rec -> index[ShelfItem.ownedKey(rec.item.appId)]?.let { ForYou(it, game = rec) } }
        val mixed = (0 until maxOf(media.size, games.size)).flatMap { listOfNotNull(media.getOrNull(it), games.getOrNull(it)) }
        return HomeState(index.upcoming(System.currentTimeMillis()), shelf.upNext, mixed.distinctBy { it.item.key }, index)
    }

    fun log(item: ShelfItem, step: LogStep) = mutate {
        val shelf = repository.shelf.value
        val game = item.game
        val undo: suspend () -> Unit
        var justFinished = false
        if (game != null) {
            val before = game.status
            justFinished = step.action == LogAction.FINISH && before != PlayStatus.FINISHED
            when (step.action) {
                LogAction.FINISH -> repository.setPlayStatus(game.appId, PlayStatus.FINISHED)
                LogAction.AGAIN -> repository.replayGame(game.appId)
                else -> return@mutate
            }
            val log = shelf.gameLogs[item.key]
            // The server dates it and gives it a revision; offline, taking it back is one more change that waits.
            val reached = try { repository.refreshShelf(); repository.pendingEdits.value.isEmpty() } catch (_: IOException) { false }
            val revision = repository.shelf.value.entryRevisions[item.key]
            undo = {
                if (reached && revision != null) repository.changeShelf(Change(Operation.UNDO, item.key, game = log, status = before, revision = revision))
                else repository.setPlayStatus(game.appId, before)
            }
        } else {
            val before = shelf.entries[item.key] ?: return@mutate
            val updated = before.logged(step, System.currentTimeMillis())
            justFinished = updated.stage == Stage.DONE && before.stage != Stage.DONE
            save(updated)
            val revision = repository.shelf.value.let { it.entryRevisions[item.key] ?: it.revision }
            undo = { repository.changeShelf(Change(Operation.UNDO, item.key, before, revision = revision)) }
        }
        val finished = if (game != null) step.action == LogAction.FINISH
        else container.repository.shelf.value.entries[item.key]?.stage == Stage.DONE
        show(UiText.Res(if (finished) R.string.log_saved_finished else R.string.log_saved, item.title), undo)
        if (justFinished) _completionPrompt.value = CompletionPrompt(++nextId, item.key, game?.appId, item.title)
    }

    fun dismissCompletionPrompt() {
        _completionPrompt.value = null
    }

    fun saveCompletionPrompt(rating: Double?, note: String) = mutate {
        val prompt = _completionPrompt.value ?: return@mutate
        val cleanRating = rating?.let { dev.steamshelf.model.GameRating.validate(it) }
        val cleanNote = note.trim().take(dev.steamshelf.media.MAX_NOTES)
        val shelf = repository.shelf.value
        if (prompt.appId != null) {
            if (cleanRating != null) repository.setRating(prompt.appId, cleanRating)
            if (cleanNote.isNotBlank()) {
                val existing = repository.shelf.value.gameLogs[prompt.key] ?: dev.steamshelf.media.GameLog.EMPTY
                val merged = listOf(existing.notes, cleanNote).filter { it.isNotBlank() }.joinToString("\n\n").take(dev.steamshelf.media.MAX_NOTES)
                repository.changeShelf(
                    Change(Operation.GAME, prompt.key, game = existing.copy(notes = merged), revision = repository.shelf.value.revision),
                )
            }
        } else {
            val current = shelf.entries[prompt.key]
            if (current != null) {
                val merged = listOf(current.notes, cleanNote).filter { it.isNotBlank() }.joinToString("\n\n").take(dev.steamshelf.media.MAX_NOTES)
                repository.changeShelf(
                    Change(
                        Operation.SAVE, prompt.key,
                        current.copy(rating = cleanRating ?: current.rating, notes = merged),
                        revision = shelf.revision,
                    ),
                )
            }
        }
        _completionPrompt.value = null
    }

    private suspend fun save(entry: Entry) =
        repository.changeShelf(Change(Operation.SAVE, entry.work.key, entry, revision = repository.shelf.value.revision))

    fun undo(message: HomeMessage) {
        _completionPrompt.value = null
        mutate { message.undo?.invoke() }
    }

    fun saveNext(next: UpNext) = mutate {
        save(Entry(next.work))
        show(UiText.Res(R.string.log_saved, next.work.title))
    }

    fun dismissNext(next: UpNext) = mutate {
        repository.changeShelf(Change(Operation.DISMISS, next.work.key, revision = repository.shelf.value.revision))
    }

    fun sendPending() = mutate { if (!repository.sendPendingEdits()) show(UiText.Res(R.string.error_network)) }

    fun resolve(edit: PendingEdit, mine: Boolean) = mutate { repository.resolveConflict(edit.id, mine) }

    fun messageShown(id: Long) = _message.update { if (it?.id == id) null else it }

    private fun show(text: UiText, undo: (suspend () -> Unit)? = null) {
        _message.value = HomeMessage(++nextId, text, undo)
    }

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            lock.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    show(UiText.Error(e))
                }
            }
        }
    }
}
