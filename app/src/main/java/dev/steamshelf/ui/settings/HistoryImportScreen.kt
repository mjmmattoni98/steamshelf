package dev.steamshelf.ui.settings

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.media.HistoryFiles
import dev.steamshelf.media.HistoryRow
import dev.steamshelf.media.ImportChoice
import dev.steamshelf.media.ImportPhase
import dev.steamshelf.media.ImportSummary
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

data class HistoryImportState(val loaded: Boolean = false, val busy: Boolean = false, val job: ImportSummary? = null, val error: UiText? = null)

/** Follows an import, which runs on the server when the phone is paired with one and here otherwise. */
class HistoryImportViewModel(private val container: AppContainer) : ViewModel() {
    private val importer = container.importer
    private val _state = MutableStateFlow(HistoryImportState())
    val state: StateFlow<HistoryImportState> = _state.asStateFlow()
    private var following: Job? = null

    init {
        act({ container.serverApi.historyImport(it) }) { importer.restore() }
    }

    fun start(resolver: ContentResolver, file: Uri) {
        suspend fun bytes() = withContext(Dispatchers.IO) {
            resolver.openInputStream(file)?.use { it.readUpTo(HistoryFiles.MAX_BYTES) } ?: throw IOException("The file can't be read.")
        }
        act({ container.serverApi.startImport(it, bytes()) }) { importer.start(bytes()) }
    }

    fun resume() = act({ container.serverApi.resumeImport(it) }) { importer.resume() }

    fun discard() = act({ container.serverApi.discardImport(it) }) { importer.discard() }

    fun apply(choice: ImportChoice) = act({ connection ->
        container.serverApi.applyImport(connection, choice).also {
            // Saved in the server either way; without this the phone just shows it a little later.
            try { container.repository.refreshShelf() } catch (_: IOException) { }
        }
    }) { importer.apply(choice) }

    private fun act(remote: suspend (ServerConnection) -> ImportSummary?, local: suspend () -> Unit) {
        if (_state.value.busy) return
        following?.cancel()
        _state.value = _state.value.copy(busy = true, error = null)
        viewModelScope.launch {
            try {
                val connection = container.settings.serverConnection.first()
                val job = if (connection != null) remote(connection) else {
                    local()
                    importer.job.value?.summary()
                }
                _state.value = HistoryImportState(loaded = true, job = job)
                follow(connection)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(loaded = true, busy = false, error = UiText.Error(e))
            }
        }
    }

    private fun follow(connection: ServerConnection?) {
        following = viewModelScope.launch {
            if (connection == null) {
                importer.job.map { it?.summary() }.collect { _state.value = _state.value.copy(job = it) }
            } else while (_state.value.job?.phase == ImportPhase.MATCHING) {
                delay(2_500)
                try {
                    _state.value = _state.value.copy(job = container.serverApi.historyImport(connection), error = null)
                } catch (_: IOException) {
                    // It carries on in the server; the next question may get through.
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryImportScreen(vm: HistoryImportViewModel, onBack: () -> Unit, onLibrary: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val resolver = LocalContext.current.contentResolver
    val res = LocalResources.current
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.start(resolver, uri) }
    val job = state.job
    var accepted by remember(job?.id) { mutableStateOf(emptySet<Int>()) }
    var addMissing by rememberSaveable(job?.id) { mutableStateOf(true) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.import_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
    ) { insets ->
        LazyColumn(Modifier.padding(insets).fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            state.error?.let { error -> item(key = "error") { Text(error.resolve(res), color = MaterialTheme.colorScheme.error) } }
            if (!state.loaded) {
                item(key = "loading") { CircularProgressIndicator() }
                return@LazyColumn
            }
            if (job == null || job.phase == ImportPhase.DONE) {
                if (job != null) item(key = "done") {
                    Text(pluralStringResource(R.plurals.import_done, job.saved, job.saved), style = MaterialTheme.typography.titleMedium)
                    Button(onClick = onLibrary) { Text(stringResource(R.string.library_title)) }
                }
                item(key = "how") {
                    Text(stringResource(R.string.import_how))
                    Button(onClick = { choose.launch(arrayOf("*/*")) }, enabled = !state.busy) { Text(stringResource(R.string.import_choose)) }
                }
                return@LazyColumn
            }
            if (job.phase != ImportPhase.REVIEW) {
                item(key = "matching") {
                    Text(stringResource(R.string.import_looking, job.source.label), style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(progress = { job.done.toFloat() / job.total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    Text(stringResource(R.string.import_count, job.done, job.total))
                    if (job.phase == ImportPhase.PAUSED) {
                        Text(stringResource(R.string.import_paused), color = MaterialTheme.colorScheme.error)
                        Button(onClick = vm::resume, enabled = !state.busy) { Text(stringResource(R.string.import_continue)) }
                    }
                }
            } else {
                item(key = "result") {
                    Text(stringResource(R.string.import_result, job.sure, job.unsure.size, job.missing.size), style = MaterialTheme.typography.titleMedium)
                    Hint(stringResource(R.string.import_keep))
                }
                if (job.unsure.isNotEmpty()) item(key = "check") { Text(stringResource(R.string.import_check), style = MaterialTheme.typography.titleSmall) }
                items(job.unsure, key = { it.row.id }) { item ->
                    val work = item.match?.work ?: return@items
                    CheckRow(stringResource(R.string.import_match, item.row.line(), listOfNotNull(work.title, work.by.ifBlank { null }, work.year).joinToString(" · ")),
                        item.row.id in accepted) { accepted = if (it) accepted + item.row.id else accepted - item.row.id }
                }
                if (job.unsure.isNotEmpty() || job.missing.isNotEmpty()) item(key = "missing") {
                    CheckRow(stringResource(R.string.import_missing), addMissing) { addMissing = it }
                }
                items(job.missing, key = { it.id }) { Hint(it.line()) }
                item(key = "save") {
                    Button(onClick = { vm.apply(ImportChoice(job.id, accepted, addMissing)) }, enabled = !state.busy) { Text(stringResource(R.string.import_save)) }
                }
            }
            item(key = "discard") { OutlinedButton(onClick = vm::discard, enabled = !state.busy) { Text(stringResource(R.string.import_discard)) } }
        }
    }
}

private fun HistoryRow.line() = listOfNotNull(title, author.ifBlank { null }, year).joinToString(" · ")

@Composable
private fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onChange).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(text, Modifier.weight(1f))
    }
}
