package dev.steamshelf.ui.settings

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.data.Backup
import dev.steamshelf.media.Change
import dev.steamshelf.media.Operation
import dev.steamshelf.media.PACE_RANGE
import dev.steamshelf.shelf.DEFAULT_PAGES_PER_HOUR
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate

/** The whole file, or an error once it is over [limit] bytes. */
internal fun InputStream.readUpTo(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toByteArray()
        out.write(buffer, 0, read)
        require(out.size() <= limit) { "The file is too large." }
    }
}

/** Reading pace and backups, on this phone or on the server it is paired with. */
class DataViewModel(private val container: AppContainer) : ViewModel() {
    private val repository = container.repository
    val pace: StateFlow<Int> = repository.shelf.map { it.pagesPerHour ?: DEFAULT_PAGES_PER_HOUR }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), repository.shelf.value.pagesPerHour ?: DEFAULT_PAGES_PER_HOUR)

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = _message.asStateFlow()

    fun setPace(pages: Int) = run {
        repository.changeShelf(Change(Operation.PACE, value = pages, revision = repository.shelf.value.revision))
        null
    }

    fun saveBackup(resolver: ContentResolver, target: Uri) = run {
        val connection = container.settings.serverConnection.first()
        val backup = if (connection != null) container.serverApi.backup(connection) else repository.backup()
        withContext(Dispatchers.IO) {
            val out = resolver.openOutputStream(target, "wt") ?: throw IOException("The file can't be written.")
            out.use { it.write(container.json.encodeToString(Backup.serializer(), backup).toByteArray()) }
        }
        UiText.Res(R.string.settings_backup_saved)
    }

    fun restore(resolver: ContentResolver, source: Uri, replace: Boolean) = run {
        val backup = withContext(Dispatchers.IO) {
            val bytes = resolver.openInputStream(source)?.use { it.readUpTo(MAX_BACKUP) } ?: throw IOException("The file can't be read.")
            runCatching { container.json.decodeFromString(Backup.serializer(), bytes.decodeToString()) }.getOrNull()?.takeIf { it.app == "OmniShelf" }
        } ?: return@run UiText.Res(R.string.settings_backup_invalid)
        val connection = container.settings.serverConnection.first()
        val done = if (connection != null) container.serverApi.restore(connection, backup, replace).also { if (it) repository.triggerServerSync() }
            else repository.restore(backup, replace)
        UiText.Res(if (done) R.string.settings_backup_restored else R.string.settings_backup_wait)
    }

    private fun run(action: suspend () -> UiText?) {
        if (_busy.value) return
        _busy.value = true
        _message.value = null
        viewModelScope.launch {
            _message.value = try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiText.Error(e)
            } finally {
                _busy.value = false
            }
        }
    }

    private companion object {
        const val MAX_BACKUP = 16 * 1024 * 1024
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DataSections(vm: DataViewModel, onImport: () -> Unit) {
    val pace by vm.pace.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val resolver = LocalContext.current.contentResolver
    val res = LocalResources.current
    var restoring by rememberSaveable { mutableStateOf<Uri?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) vm.saveBackup(resolver, uri)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> restoring = uri }

    SectionCard(stringResource(R.string.settings_pace)) {
        var text by rememberSaveable(pace) { mutableStateOf(pace.toString()) }
        val value = text.toIntOrNull()?.takeIf { it in PACE_RANGE }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter(Char::isDigit).take(3) },
                label = { Text(stringResource(R.string.settings_pace_label)) },
                singleLine = true,
                isError = value == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(160.dp),
            )
            OutlinedButton(onClick = { value?.let(vm::setPace) }, enabled = !busy && value != null && value != pace) { Text(stringResource(R.string.save)) }
        }
        Hint(stringResource(R.string.settings_pace_hint))
    }

    SectionCard(stringResource(R.string.settings_backup)) {
        Hint(stringResource(R.string.settings_backup_hint))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { save.launch("omnishelf-${LocalDate.now()}.json") }, enabled = !busy) { Text(stringResource(R.string.settings_backup_save)) }
            // File managers disagree on the type of a .json file, so its content decides.
            OutlinedButton(onClick = { open.launch(arrayOf("*/*")) }, enabled = !busy) { Text(stringResource(R.string.settings_backup_restore)) }
            OutlinedButton(onClick = onImport) { Text(stringResource(R.string.settings_import_history)) }
        }
        message?.let { Text(it.resolve(res), style = MaterialTheme.typography.bodyMedium) }
    }

    restoring?.let { uri ->
        fun restore(replace: Boolean) {
            restoring = null
            vm.restore(resolver, uri, replace)
        }
        AlertDialog(
            onDismissRequest = { restoring = null },
            title = { Text(stringResource(R.string.settings_backup_restore)) },
            text = { Text(stringResource(R.string.settings_backup_question)) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = { restore(false) }) { Text(stringResource(R.string.settings_backup_merge)) }
                    TextButton(onClick = { restore(true) }) { Text(stringResource(R.string.settings_backup_replace), color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { restoring = null }) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
}

@Composable
internal fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
