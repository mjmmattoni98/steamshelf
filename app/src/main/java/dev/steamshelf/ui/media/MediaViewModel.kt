package dev.steamshelf.ui.media

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import java.io.IOException

class MediaViewModel(private val container: AppContainer, val initialKey: String) : ViewModel() {
    var view by mutableStateOf<View?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var browse by mutableStateOf(Browse(key = initialKey))
        private set
    private var job: Job? = null
    private var saving = false

    init {
        viewModelScope.launch {
            container.repository.sync.map { it.running }.distinctUntilChanged().drop(1).collect { running ->
                if (!running && !busy && browse.key.isEmpty() && browse.section in listOf(Section.HOME, Section.SHELF)) {
                    show()
                }
            }
        }
    }

    fun show(target: Browse = browse, refresh: Boolean = false, analyze: Boolean = false) {
        if (saving) return
        job?.cancel()
        browse = target
        if (view?.browse != target) view = null
        job = viewModelScope.launch {
            busy = true
            error = null
            try {
                if (refresh && view == null && (target.key.isNotEmpty() || target.section == Section.HOME)) {
                    try {
                        view = container.media.page(target, cachedOnly = true, deferOpinions = true)
                    } catch (_: NoSuchElementException) {
                        // A new work may only exist on the server until the next snapshot arrives.
                    }
                }
                val offline = refresh && try {
                    withTimeoutOrNull(4500) { container.repository.refreshShelf() } == null
                } catch (_: IOException) {
                    true
                }
                if (offline) error = "No se pudo actualizar. Mostrando la última biblioteca descargada."
                view = container.media.page(target, analyze, cachedOnly = offline)
            } catch (e: CancellationException) {
                throw e
            } catch (_: NoSuchElementException) {
                error = "La ficha ha caducado. Vuelve a buscar el título en Explorar."
            } catch (_: Exception) {
                error = "No se pudo abrir esta vista. Inténtalo de nuevo."
            } finally {
                if (isActive) busy = false
            }
        }
    }

    fun change(action: () -> Change, after: (() -> Unit)? = null) {
        if (busy) return
        val change = try { action() } catch (e: IllegalArgumentException) {
            error = e.message ?: "Datos no válidos."
            return
        }
        saving = true
        busy = true
        error = null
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
                view = container.media.page(target)
                after?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message
            } catch (e: ServerApiException) {
                error = e.detail ?: "Actualiza la biblioteca e inténtalo de nuevo."
            } catch (_: Exception) {
                error = "No se pudo guardar. Comprueba la conexión y actualiza la biblioteca."
            } finally {
                saving = false
                busy = false
            }
        }
    }
}
