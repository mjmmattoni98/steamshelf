package dev.steamshelf.ui.media

import androidx.compose.runtime.*
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.media.*
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.util.Locale

internal fun deviceMediaLocale(): MediaLocale =
    if (Locale.getDefault().language.equals("es", ignoreCase = true)) MediaLocale.ES else MediaLocale.EN

class MediaViewModel(
    private val container: AppContainer,
    val initialKey: String,
    private val savedState: SavedStateHandle = SavedStateHandle(),
    /** The section this screen opens on and returns to with Back (Home, Explore, Lists or Stats). */
    val baseSection: Section = Section.HOME,
) : ViewModel() {
    val syncStatus: StateFlow<SyncStatus> = container.repository.sync
    val persistenceWarning: StateFlow<String?> = container.repository.persistenceWarning

    var view by mutableStateOf<View?>(null)
        private set
    var error by mutableStateOf<UiText?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var browse by mutableStateOf(restoreBrowse())
        private set
    /** The open title's saga and look-alikes, or the sagas a search names; null until they arrive. */
    var related by mutableStateOf<View?>(null)
        private set
    private var job: Job? = null
    private var relatedJob: Job? = null
    private var relatedTo: Browse? = null
    private var saving = false
    private var shownSyncErrorId = 0L

    init {
        viewModelScope.launch {
            container.repository.sync.map { it.running }.distinctUntilChanged().drop(1).collect { running ->
                if (!running && !busy && browse.key.isEmpty() && browse.section in listOf(Section.HOME, Section.SHELF)) {
                    show(refresh = false)
                }
            }
        }
    }

    private fun restoreBrowse(): Browse {
        if (initialKey.isNotEmpty()) return Browse(key = initialKey)
        val section = savedState.get<String>(KEY_SECTION)?.let { name -> Section.entries.find { it.name == name } } ?: baseSection
        val kind = savedState.get<String>(KEY_KIND)?.let { name -> Kind.entries.find { it.name == name } }
        val stage = savedState.get<String>(KEY_STAGE)?.let { name -> Stage.entries.find { it.name == name } }
        return Browse(
            section = section,
            query = savedState.get<String>(KEY_QUERY).orEmpty(),
            kind = kind,
            stage = stage,
            key = savedState.get<String>(KEY_WORK).orEmpty(),
            list = savedState.get<String>(KEY_LIST).orEmpty(),
            page = savedState.get<Int>(KEY_PAGE) ?: 0,
            topic = savedState.get<Boolean>(KEY_TOPIC) ?: false,
        )
    }

    private fun persistBrowse(target: Browse) {
        if (initialKey.isNotEmpty()) return
        savedState[KEY_SECTION] = target.section.name
        savedState[KEY_QUERY] = target.query
        savedState[KEY_KIND] = target.kind?.name
        savedState[KEY_STAGE] = target.stage?.name
        savedState[KEY_WORK] = target.key
        savedState[KEY_LIST] = target.list
        savedState[KEY_PAGE] = target.page
        savedState[KEY_TOPIC] = target.topic
    }

    fun cancelSync() = container.repository.cancelSync()

    fun dismissPersistenceWarning() = container.repository.dismissPersistenceWarning()

    fun consumeSyncError(id: Long): Boolean {
        if (id <= shownSyncErrorId) return false
        shownSyncErrorId = id
        return true
    }

    fun onResume() {
        val needsRemote = container.repository.shouldRefreshShelf()
        if (view == null || needsRemote) {
            show(target = browse, refresh = needsRemote, forceRefresh = false)
        }
    }

    /** Loads next to the page itself, so neither waits for the other. Asks again if a catalog failed. */
    private fun loadRelated(target: Browse) {
        val wanted = target.takeIf { it.key.isNotEmpty() || it.namesSaga }
        val current = related?.takeIf { it.browse == wanted }
        if (wanted == relatedTo && (relatedJob?.isActive == true || current?.results?.warnings?.isEmpty() == true)) return
        relatedJob?.cancel()
        relatedTo = wanted
        related = current
        if (wanted == null) return
        relatedJob = viewModelScope.launch {
            try {
                related = container.media.related(wanted, deviceMediaLocale())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The page stands on its own without them.
            }
        }
    }

    fun show(
        target: Browse = browse,
        refresh: Boolean = false,
        analyze: Boolean = false,
        forceRefresh: Boolean = refresh,
    ) {
        if (saving) return
        job?.cancel()
        browse = target
        persistBrowse(target)
        loadRelated(target)
        // Only clear the existing view when navigating to a different work detail or crossing between detail and list.
        if (view?.browse?.key != target.key) view = null
        val locale = deviceMediaLocale()
        job = viewModelScope.launch {
            busy = true
            error = null
            try {
                var cachedView: View? = null
                if (view == null && (target.key.isNotEmpty() || target.section != Section.SEARCH || target.query.isBlank())) {
                    try {
                        cachedView = container.media.page(target, cachedOnly = true, deferOpinions = true, locale = locale)
                        view = cachedView
                    } catch (_: NoSuchElementException) {
                        // A new work may only exist on the server until the next snapshot arrives.
                    }
                }
                if (cachedView != null && !refresh && !analyze && target.key.isEmpty() && target.section in LOCAL_ONLY_SECTIONS) {
                    view = cachedView.copy(offline = false)
                    return@launch
                }
                var networkOffline = false
                if (refresh) {
                    val refreshed = try {
                        withTimeoutOrNull(SHELF_REFRESH_TIMEOUT_MS) {
                            container.repository.refreshShelf(force = forceRefresh)
                            true
                        }
                    } catch (_: IOException) {
                        networkOffline = true
                        false
                    }
                    if (networkOffline) {
                        error = UiText.Res(R.string.media_error_offline)
                    } else if (refreshed == null) {
                        // Slow server sync timed out: keep showing local shelf without falsely disabling live detail opinions.
                        error = UiText.Res(R.string.media_error_offline)
                    }
                }
                val deferDetailOpinions = target.key.isNotEmpty() && !analyze && !networkOffline
                val primary = container.media.page(
                    target,
                    analyze = analyze,
                    cachedOnly = networkOffline,
                    deferOpinions = deferDetailOpinions,
                    locale = locale,
                )
                view = primary
                if (primary.loadingOpinions && !networkOffline) {
                    try {
                        val hydrated = container.media.page(
                            target,
                            analyze = false,
                            cachedOnly = false,
                            deferOpinions = false,
                            locale = locale,
                        )
                        view = hydrated
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep the rendered work details even if live opinion providers fail.
                        view = primary.copy(loadingOpinions = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: NoSuchElementException) {
                error = UiText.Res(R.string.media_error_expired)
            } catch (_: Exception) {
                error = UiText.Res(R.string.media_error_open)
            } finally {
                if (isActive) busy = false
            }
        }
    }

    fun change(action: () -> Change, after: (() -> Unit)? = null) {
        if (busy) return
        val change = try {
            action()
        } catch (e: IllegalArgumentException) {
            error = e.message?.takeIf { it.isNotBlank() }?.let(UiText::Plain) ?: UiText.Res(R.string.media_error_invalid_data)
            return
        }
        job?.cancel()
        saving = true
        busy = true
        error = null
        val locale = deviceMediaLocale()
        job = viewModelScope.launch {
            try {
                container.repository.changeShelf(change)
                val target = when (change.op) {
                    Operation.REMOVE -> Browse(Section.SHELF)
                    Operation.DELETE -> Browse(Section.LISTS)
                    Operation.CREATE -> Browse(Section.LISTS, list = container.repository.shelf.value.lists.lastOrNull()?.id.orEmpty())
                    else -> browse
                }
                browse = target
                persistBrowse(target)
                loadRelated(target)
                val deferOpinions = target.key.isNotEmpty()
                val updated = container.media.page(target, deferOpinions = deferOpinions, locale = locale)
                view = updated
                saving = false
                busy = false
                after?.invoke()
                // Hydrate live opinions in a separate cancellable job so tab switches or navigation are never blocked.
                if (updated.loadingOpinions) {
                    job = viewModelScope.launch {
                        try {
                            view = container.media.page(target, deferOpinions = false, locale = locale)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            view = updated.copy(loadingOpinions = false)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message?.takeIf { it.isNotBlank() }?.let(UiText::Plain) ?: UiText.Res(R.string.media_error_invalid_data)
            } catch (e: ServerApiException) {
                error = e.detail?.takeIf { it.isNotBlank() }?.let(UiText::Plain) ?: UiText.Res(R.string.media_error_conflict)
            } catch (_: Exception) {
                error = UiText.Res(R.string.media_error_save)
            } finally {
                saving = false
                busy = false
            }
        }
    }

    private companion object {
        val LOCAL_ONLY_SECTIONS = setOf(Section.SHELF, Section.LISTS, Section.STATS)
        const val SHELF_REFRESH_TIMEOUT_MS = 10_000L
        const val KEY_SECTION = "browse_section"
        const val KEY_QUERY = "browse_query"
        const val KEY_KIND = "browse_kind"
        const val KEY_STAGE = "browse_stage"
        const val KEY_WORK = "browse_key"
        const val KEY_LIST = "browse_list"
        const val KEY_PAGE = "browse_page"
        const val KEY_TOPIC = "browse_topic"
    }
}
