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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.steamshelf.AppContainer
import dev.steamshelf.data.server.ServerApiException
import dev.steamshelf.media.*
import dev.steamshelf.model.ServerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class IntegrationViewModel(private val container: AppContainer) : ViewModel() {
    val connection = container.settings.serverConnection.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    var state by mutableStateOf<IntegrationState?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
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

    private suspend fun perform(server: ServerConnection, edit: IntegrationEdit?) {
        busy = true
        notice = null
        try {
            val result = container.serverApi.integrations(server, edit)
            if (server != connection.value) return
            state = result
            notice = when {
                edit == null -> null
                edit.remove -> "Credencial eliminada."
                edit.provider == null -> "Permisos guardados."
                else -> "Conexión comprobada y guardada en el servidor."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerApiException) {
            notice = when (e.reason) {
                ServerApiException.Reason.NOT_FOUND -> "Actualiza el servidor para gestionar las conexiones."
                ServerApiException.Reason.INVALID_INPUT -> e.detail ?: "Comprueba la credencial."
                else -> "No se pudo acceder al servidor. Comprueba la conexión y el token."
            }
        } catch (_: Exception) {
            notice = "No se pudo contactar con el servidor."
        } finally { busy = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntegrationScreen(vm: IntegrationViewModel, onBack: () -> Unit, onConnect: () -> Unit) {
    val server by vm.connection.collectAsStateWithLifecycle()
    val state = vm.state
    val notifications = remember { SnackbarHostState() }
    LaunchedEffect(vm.notice) {
        vm.notice?.let { notifications.showSnackbar(it) }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(notifications) },
        topBar = {
            TopAppBar(
                title = { Text("IA y opiniones") },
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver") } },
                actions = {
                    if (server != null) TextButton({ vm.submit() }, enabled = !vm.busy) { Text("Actualizar") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).imePadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (server == null) {
                Text("Conecta la app a tu servidor OmniShelf para gestionar OpenRouter, TMDB y Trakt desde el móvil.")
                Button(onConnect) { Text("Conectar servidor") }
                return@Column
            }
            Text("Las credenciales se guardan cifradas en tu servidor y se comparten con la web.")
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state == null) {
                if (!vm.busy) Text(vm.notice ?: "Cargando ajustes…")
                return@Column
            }
            if (state.unreadable) {
                Text("Restaura integrations.key en el servidor para recuperar tus credenciales.")
                return@Column
            }
            Integration.entries.forEach { provider ->
                key(provider, server, state.revision) {
                    ProviderCard(provider, state, vm)
                }
            }
        }
    }
}

@Composable
private fun ProviderCard(provider: Integration, state: IntegrationState, vm: IntegrationViewModel) {
    val handler = LocalUriHandler.current
    val saved = provider in state.saved
    var secret by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    val router = provider == Integration.OPENROUTER
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(provider.label, style = MaterialTheme.typography.titleLarge)
            Text(state.status(provider), color = MaterialTheme.colorScheme.primary)
            Text(provider.description, style = MaterialTheme.typography.bodyMedium)
            if (router && state.customModel) Text("Al desconectar OpenRouter se usará el modelo del servidor.")
            TextButton({ runCatching { handler.openUri(provider.url) } }) { Text("Obtener ${provider.credential}") }
            OutlinedTextField(
                value = secret, onValueChange = { secret = it.take(2048) }, modifier = Modifier.fillMaxWidth(),
                label = { Text(provider.credential) }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            )
            Button({
                vm.submit(IntegrationEdit(state.revision, provider, secret))
                secret = ""
            }, enabled = secret.isNotBlank() && !vm.busy) { Text("Comprobar y guardar") }
            if (saved) TextButton({ remove = true }, enabled = !vm.busy) { Text("Eliminar clave") }
            if (router) {
                Text("Solo al consultarlo se enviarán la petición, tus temas y los candidatos a OpenRouter y al proveedor del modelo. Tus notas privadas quedan fuera.",
                    style = MaterialTheme.typography.bodySmall)
                if (saved) {
                    var choices by remember { mutableStateOf(state.summaries) }
                    HorizontalDivider()
                    Text("Análisis de opiniones", style = MaterialTheme.typography.titleMedium)
                    Text("Activa solo las fuentes cuyos extractos puedas compartir al pulsar «Analizar».")
                    summarySources.forEach { (id, label) ->
                        Row(Modifier.fillMaxWidth().toggleable(id in choices, enabled = !vm.busy, role = Role.Checkbox) {
                            choices = if (it) choices + id else choices - id
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(id in choices, null, Modifier.padding(end = 12.dp), enabled = !vm.busy)
                            Text(label)
                        }
                    }
                    OutlinedButton({ vm.submit(IntegrationEdit(state.revision, summaries = choices)) },
                        enabled = choices != state.summaries && !vm.busy) { Text("Guardar permisos") }
                }
            }
        }
    }
    if (remove) AlertDialog(
        onDismissRequest = { remove = false },
        title = { Text("¿Eliminar la clave de ${provider.label}?") },
        text = { Text("Este cambio afecta a todos los dispositivos vinculados al servidor.") },
        confirmButton = {
            TextButton({ remove = false; vm.submit(IntegrationEdit(state.revision, provider, remove = true)) }) { Text("Eliminar") }
        },
        dismissButton = { TextButton({ remove = false }) { Text("Cancelar") } },
    )
}
