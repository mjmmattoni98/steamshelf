package dev.steamshelf.ui.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.media.*
import dev.steamshelf.model.ServerConnection
import dev.steamshelf.ui.common.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class IntegrationViewModel(private val container: AppContainer) : ViewModel() {
    val connection = container.settings.serverConnection.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    var state by mutableStateOf<IntegrationState?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<UiText?>(null)
        private set

    init {
        viewModelScope.launch {
            connection.collectLatest { server ->
                state = null
                if (server != null) perform(server, null)
            }
        }
    }

    fun submit(edit: IntegrationEdit? = null) {
        val server = connection.value ?: return
        if (!busy) viewModelScope.launch { perform(server, edit) }
    }

    fun noticeShown() {
        notice = null
    }

    private suspend fun perform(server: ServerConnection, edit: IntegrationEdit?) {
        busy = true
        notice = null
        try {
            val result = container.serverApi.integrations(server, edit)
            if (server != connection.value) return
            state = result
            if (edit != null) container.media.invalidateProviderStatus()
            notice = when {
                edit == null -> null
                edit.remove -> UiText.Res(R.string.integrations_notice_removed)
                edit.provider == null -> UiText.Res(R.string.integrations_notice_permissions_saved)
                else -> UiText.Res(R.string.integrations_notice_saved)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerApiException) {
            notice = when (e.reason) {
                ServerApiException.Reason.NOT_FOUND -> UiText.Res(R.string.integrations_error_update_server)
                ServerApiException.Reason.INVALID_INPUT -> e.detail?.takeIf { it.isNotBlank() }?.let(UiText::Plain)
                    ?: UiText.Res(R.string.integrations_error_check_credential)
                else -> UiText.Res(R.string.integrations_error_server_access)
            }
        } catch (_: Exception) {
            notice = UiText.Res(R.string.integrations_error_network)
        } finally {
            busy = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntegrationScreen(vm: IntegrationViewModel, onBack: () -> Unit, onConnect: () -> Unit) {
    val server by vm.connection.collectAsStateWithLifecycle()
    val state = vm.state
    val res = LocalResources.current
    val locale = deviceMediaLocale()
    val notifications = remember { SnackbarHostState() }
    LaunchedEffect(vm.notice) {
        vm.notice?.let {
            notifications.showSnackbar(it.resolve(res))
            vm.noticeShown()
        }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(notifications) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.integrations_title)) },
                navigationIcon = {
                    IconButton(onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (server != null) {
                        TextButton({ vm.submit() }, enabled = !vm.busy) {
                            Text(stringResource(R.string.integrations_refresh))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (server == null) {
                Text(stringResource(R.string.integrations_connect_prompt))
                Button(onConnect) { Text(stringResource(R.string.integrations_connect_button)) }
                return@Column
            }
            Text(stringResource(R.string.integrations_encrypted_hint))
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state == null) {
                if (!vm.busy) Text(vm.notice?.resolve(res) ?: stringResource(R.string.integrations_loading))
                return@Column
            }
            if (state.unreadable) {
                Text(stringResource(R.string.integrations_unreadable))
                return@Column
            }
            Integration.entries.forEach { provider ->
                key(provider, server, state.revision) {
                    ProviderCard(provider, state, vm, locale)
                }
            }
        }
    }
}

@Composable
private fun ProviderCard(provider: Integration, state: IntegrationState, vm: IntegrationViewModel, locale: MediaLocale) {
    val handler = LocalUriHandler.current
    val saved = provider in state.saved
    var secret by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    val router = provider == Integration.OPENROUTER
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(provider.label, style = MaterialTheme.typography.titleLarge)
            Text(state.status(provider, locale), color = MaterialTheme.colorScheme.primary)
            Text(provider.description(locale), style = MaterialTheme.typography.bodyMedium)
            if (router && state.customModel) Text(stringResource(R.string.integrations_custom_model_hint))
            TextButton({ runCatching { handler.openUri(provider.url) } }) {
                Text(stringResource(R.string.integrations_get_credential, provider.credential))
            }
            OutlinedTextField(
                value = secret,
                onValueChange = { secret = it.take(2048) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(provider.credential) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            )
            Button(
                onClick = {
                    vm.submit(IntegrationEdit(state.revision, provider, secret))
                    secret = ""
                },
                enabled = secret.isNotBlank() && !vm.busy,
            ) { Text(stringResource(R.string.integrations_verify_save)) }
            if (saved) {
                TextButton({ remove = true }, enabled = !vm.busy) {
                    Text(stringResource(R.string.integrations_remove_key))
                }
            }
            if (router) {
                Text(
                    stringResource(R.string.integrations_openrouter_privacy),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (saved) {
                    var choices by remember { mutableStateOf(state.summaries) }
                    HorizontalDivider()
                    Text(stringResource(R.string.integrations_review_analysis), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.integrations_review_analysis_hint))
                    summarySources.forEach { (id, label) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .toggleable(id in choices, enabled = !vm.busy, role = Role.Checkbox) {
                                    choices = if (it) choices + id else choices - id
                                }
                                .heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(id in choices, null, Modifier.padding(end = 12.dp), enabled = !vm.busy)
                            Text(label)
                        }
                    }
                    OutlinedButton(
                        onClick = { vm.submit(IntegrationEdit(state.revision, summaries = choices)) },
                        enabled = choices != state.summaries && !vm.busy,
                    ) { Text(stringResource(R.string.integrations_save_permissions)) }
                }
            }
        }
    }
    if (remove) {
        AlertDialog(
            onDismissRequest = { remove = false },
            title = { Text(stringResource(R.string.integrations_remove_title, provider.label)) },
            text = { Text(stringResource(R.string.integrations_remove_message)) },
            confirmButton = {
                TextButton({ remove = false; vm.submit(IntegrationEdit(state.revision, provider, remove = true)) }) {
                    Text(stringResource(R.string.lists_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton({ remove = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
