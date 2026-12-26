package dev.steamshelf.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.steamshelf.BuildConfig
import dev.steamshelf.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import dev.steamshelf.data.LibraryImport
import dev.steamshelf.model.LibrarySource
import dev.steamshelf.model.ThemeMode
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.openUrl

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit, onIntegrations: () -> Unit, data: @Composable () -> Unit = {}) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val serverConnection by viewModel.serverConnection.collectAsStateWithLifecycle()
    val serverBusy by viewModel.serverBusy.collectAsStateWithLifecycle()
    val serverError by viewModel.serverError.collectAsStateWithLifecycle()
    val prefs by viewModel.syncPrefs.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val sync by viewModel.sync.collectAsStateWithLifecycle()
    val keyBusy by viewModel.keyBusy.collectAsStateWithLifecycle()
    val keyError by viewModel.keyError.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val importedGames by viewModel.importedGames.collectAsStateWithLifecycle()
    val libraryBusy by viewModel.libraryBusy.collectAsStateWithLifecycle()
    val libraryError by viewModel.libraryError.collectAsStateWithLifecycle()
    val familyCount by viewModel.familyGameCount.collectAsStateWithLifecycle()
    val familyBusy by viewModel.familyBusy.collectAsStateWithLifecycle()
    val steamGridDbKey by viewModel.steamGridDbApiKey.collectAsStateWithLifecycle()
    val agentTokens by viewModel.agentTokens.collectAsStateWithLifecycle()
    val newAgentSecret by viewModel.newAgentSecret.collectAsStateWithLifecycle()
    var signingInFamily by rememberSaveable { mutableStateOf(false) }
    var confirmRemoveFamily by rememberSaveable { mutableStateOf(false) }
    var confirmClearCache by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var editingKey by rememberSaveable { mutableStateOf(false) }
    var editingServer by rememberSaveable { mutableStateOf(false) }
    var confirmDisconnect by rememberSaveable { mutableStateOf(false) }
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    var editingSource by rememberSaveable { mutableStateOf<LibrarySource?>(null) }
    var sgdbDraft by rememberSaveable { mutableStateOf("") }
    var agentLabel by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(serverConnection) {
        if (serverConnection != null) viewModel.refreshAgentTokens()
    }
    LaunchedEffect(steamGridDbKey) {
        if (sgdbDraft.isEmpty()) sgdbDraft = steamGridDbKey
    }

    val res = LocalResources.current
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it.resolve(res))
            viewModel.messageShown()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (serverConnection != null) SectionCard(stringResource(R.string.settings_integrations_title)) {
                Text(stringResource(R.string.settings_integrations_subtitle), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = onIntegrations) { Text(stringResource(R.string.settings_integrations_action)) }
            }
            account?.let { acc ->
                SectionCard(stringResource(R.string.settings_account)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (acc.avatarUrl != null) {
                            AsyncImage(
                                model = acc.avatarUrl,
                                contentDescription = null,
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape),
                            )
                        } else {
                            Icon(
                                Icons.Default.AccountCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(56.dp),
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(acc.personaName.ifEmpty { stringResource(R.string.settings_steam_user) }, style = MaterialTheme.typography.titleMedium)
                            Text(
                                acc.steamId,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        acc.profileUrl?.let { url ->
                            OutlinedButton(onClick = { openUrl(context, url, externalApp = true) }) { Text(stringResource(R.string.settings_view_profile)) }
                        }
                        OutlinedButton(onClick = { confirmSignOut = true }) { Text(stringResource(R.string.settings_sign_out)) }
                    }
                    if (serverConnection == null && acc.apiKey.isNotBlank()) {
                        HorizontalDivider()
                        SettingRow(
                            title = stringResource(R.string.settings_api_key),
                            subtitle = "••••••••••••" + acc.apiKey.takeLast(4),
                            monospace = true,
                            trailing = { TextButton(onClick = { editingKey = true }) { Text(stringResource(R.string.change)) } },
                        )
                    }
                }
            }

            SectionCard(stringResource(R.string.settings_server_title)) {
                val connection = serverConnection
                if (connection == null) {
                    Text(
                        stringResource(R.string.settings_server_disconnected_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { editingServer = true }) {
                        Text(stringResource(R.string.settings_server_connect))
                    }
                } else {
                    Text(
                        connection.url,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        when {
                            sync.running -> stringResource(R.string.settings_sync_running, stringResource(R.string.sync_starting))
                            prefs.lastLibrarySync > 0 -> stringResource(
                                R.string.settings_last_synced,
                                android.text.format.DateUtils.getRelativeTimeSpanString(prefs.lastLibrarySync).toString(),
                            )
                            else -> stringResource(R.string.settings_not_synced)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = viewModel::refreshFromServer, enabled = !sync.running && !serverBusy) {
                            Text(stringResource(R.string.settings_server_refresh))
                        }
                        OutlinedButton(onClick = { viewModel.syncServer(force = false) }, enabled = !sync.running && !serverBusy) {
                            Text(stringResource(R.string.settings_server_sync))
                        }
                        OutlinedButton(onClick = { openUrl(context, "${connection.url}/settings") }) {
                            Text(stringResource(R.string.settings_server_open_web))
                        }
                        OutlinedButton(onClick = { editingServer = true }, enabled = !serverBusy) {
                            Text(stringResource(R.string.settings_server_change))
                        }
                        OutlinedButton(onClick = { confirmDisconnect = true }, enabled = !serverBusy) {
                            Text(stringResource(R.string.settings_server_disconnect))
                        }
                    }
                    Text(
                        stringResource(R.string.settings_server_connected_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (account != null) {
                SectionCard(stringResource(R.string.family_title)) {
                    Text(
                        stringResource(R.string.family_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingRow(
                        title = stringResource(R.string.family_games),
                        subtitle = if (familyCount == 0) stringResource(R.string.family_none)
                        else pluralStringResource(R.plurals.settings_library_count, familyCount, familyCount),
                        trailing = {
                            if (familyBusy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { signingInFamily = true }, enabled = !familyBusy) {
                            Text(stringResource(if (familyCount == 0) R.string.family_import else R.string.family_refresh))
                        }
                        if (familyCount > 0) {
                            OutlinedButton(onClick = { confirmRemoveFamily = true }, enabled = !familyBusy) {
                                Text(stringResource(R.string.family_remove))
                            }
                        }
                    }
                }
            }

            if (serverConnection == null) {
                SectionCard(stringResource(R.string.settings_other_libraries)) {
                    Text(
                        stringResource(R.string.settings_other_libraries_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val counts = importedGames.groupingBy { it.source }.eachCount()
                    LibrarySource.importable.forEach { source ->
                        val count = counts[source] ?: 0
                        SettingRow(
                            title = source.label,
                            subtitle = if (count == 0) stringResource(R.string.settings_library_empty)
                            else pluralStringResource(R.plurals.settings_library_count, count, count),
                            trailing = {
                                TextButton(onClick = { editingSource = source }) {
                                    Text(stringResource(if (count == 0) R.string.settings_library_import else R.string.change))
                                }
                            },
                        )
                    }
                }

                SectionCard(stringResource(R.string.settings_data_sources)) {
                    SwitchRow(
                        stringResource(R.string.settings_protondb),
                        stringResource(R.string.settings_protondb_hint),
                        prefs.autoProtonDb,
                        viewModel::setAutoProtonDb,
                    )
                    SwitchRow(
                        stringResource(R.string.settings_hltb),
                        stringResource(R.string.settings_hltb_hint),
                        prefs.autoHltb,
                        viewModel::setAutoHltb,
                    )
                    SwitchRow(
                        stringResource(R.string.settings_free_games),
                        stringResource(R.string.settings_free_games_hint),
                        prefs.includeFreeGames,
                        viewModel::setIncludeFreeGames,
                    )
                }

                SectionCard(stringResource(R.string.settings_sync)) {
                    val phase = stringResource(sync.phase?.labelRes() ?: R.string.sync_starting)
                    Text(
                        when {
                            sync.running && sync.total > 0 -> stringResource(R.string.settings_sync_running_count, phase, sync.done, sync.total)
                            sync.running -> stringResource(R.string.settings_sync_running, phase)
                            prefs.lastLibrarySync > 0 -> stringResource(
                                R.string.settings_last_synced,
                                android.text.format.DateUtils.getRelativeTimeSpanString(prefs.lastLibrarySync).toString(),
                            )
                            else -> stringResource(R.string.settings_not_synced)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = viewModel::refreshEverything) { Text(stringResource(R.string.settings_refresh_everything)) }
                        OutlinedButton(onClick = { confirmClearCache = true }) { Text(stringResource(R.string.settings_clear_cache)) }
                    }
                    Text(
                        stringResource(R.string.settings_sync_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            data()

            if (serverConnection == null) {
                SectionCard(stringResource(R.string.pf_sgdb_key_local)) {
                    Text(
                        stringResource(R.string.pf_sgdb_key_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = sgdbDraft,
                        onValueChange = { sgdbDraft = it.take(512) },
                        label = { Text(stringResource(R.string.pf_sgdb_key_local)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = { viewModel.saveSteamGridDbKey(sgdbDraft) }) {
                        Text(stringResource(R.string.pf_sgdb_key_save))
                    }
                }
            } else {
                SectionCard(stringResource(R.string.pf_agent_tokens)) {
                    Text(
                        stringResource(R.string.pf_agent_tokens_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = agentLabel,
                        onValueChange = { agentLabel = it.take(60) },
                        label = { Text(stringResource(R.string.pf_agent_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = { viewModel.createAgentToken(agentLabel) }) {
                        Text(stringResource(R.string.pf_agent_create))
                    }
                    newAgentSecret?.let { secret ->
                        Text(stringResource(R.string.pf_agent_secret_once, secret), fontFamily = FontFamily.Monospace)
                        TextButton(onClick = viewModel::agentSecretShown) { Text(stringResource(R.string.close)) }
                    }
                    agentTokens.forEach { token ->
                        SettingRow(
                            title = token.label,
                            subtitle = if (token.lastUsedAt > 0) {
                                android.text.format.DateUtils.getRelativeTimeSpanString(token.lastUsedAt).toString()
                            } else {
                                stringResource(R.string.pf_agent_never_used)
                            },
                            trailing = {
                                TextButton(onClick = { viewModel.revokeAgentToken(token.id) }) {
                                    Text(stringResource(R.string.pf_agent_revoke), color = MaterialTheme.colorScheme.error)
                                }
                            },
                        )
                    }
                }
            }

            SectionCard(stringResource(R.string.settings_appearance)) {
                Text(
                    stringResource(R.string.settings_appearance_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        Triple(ThemeMode.SYSTEM, R.string.theme_system, Icons.Default.BrightnessAuto),
                        Triple(ThemeMode.LIGHT, R.string.theme_light, Icons.Default.LightMode),
                        Triple(ThemeMode.DARK, R.string.theme_dark, Icons.Default.DarkMode),
                    ).forEach { (mode, labelRes, icon) ->
                        FilterChip(
                            selected = themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            label = { Text(stringResource(labelRes)) },
                            leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        )
                    }
                }
            }

            SectionCard(stringResource(R.string.settings_about)) {
                Text(
                    stringResource(R.string.settings_about_text, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { openUrl(context, "https://www.protondb.com") }) { Text(stringResource(R.string.settings_link_protondb)) }
                    TextButton(onClick = { openUrl(context, "https://howlongtobeat.com") }) { Text(stringResource(R.string.settings_link_hltb)) }
                }
            }
        }
    }

    editingSource?.let { source ->
        val games = importedGames.filter { it.source == source }
        var draft by rememberSaveable(source) { mutableStateOf(LibraryImport.format(games)) }
        var removing by rememberSaveable(source) { mutableStateOf(false) }
        fun closeEditor() {
            viewModel.clearLibraryError()
            editingSource = null
        }
        if (removing) {
            AlertDialog(
                onDismissRequest = { if (!libraryBusy) removing = false },
                title = { Text(stringResource(R.string.settings_library_remove_title)) },
                text = {
                    Text(libraryError?.resolve(res) ?: stringResource(R.string.settings_library_remove_hint, source.label))
                },
                confirmButton = {
                    TextButton(enabled = !libraryBusy, onClick = { viewModel.removeLibrary(source, ::closeEditor) }) {
                        Text(stringResource(R.string.settings_library_remove), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(enabled = !libraryBusy, onClick = {
                        viewModel.clearLibraryError()
                        removing = false
                    }) { Text(stringResource(R.string.cancel)) }
                },
            )
        } else {
            AlertDialog(
                onDismissRequest = { if (!libraryBusy) closeEditor() },
                title = { Text(stringResource(R.string.settings_library_title, source.label)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.settings_library_format), style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(
                            value = draft,
                            onValueChange = {
                                draft = it.take(LibraryImport.MAX_CHARS + 1)
                                viewModel.clearLibraryError()
                            },
                            label = { Text(stringResource(R.string.settings_library_titles)) },
                            minLines = 3,
                            maxLines = 6,
                            enabled = !libraryBusy,
                            isError = libraryError != null,
                            supportingText = libraryError?.let { error -> { Text(error.resolve(res)) } },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (games.isNotEmpty()) {
                            TextButton(enabled = !libraryBusy, onClick = {
                                viewModel.clearLibraryError()
                                removing = true
                            }) { Text(stringResource(R.string.settings_library_remove)) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !libraryBusy, onClick = { viewModel.saveLibrary(source, draft, ::closeEditor) }) {
                        Text(stringResource(R.string.save))
                    }
                },
                dismissButton = {
                    TextButton(enabled = !libraryBusy, onClick = ::closeEditor) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
    }

    if (editingKey) {
        var key by rememberSaveable { mutableStateOf("") }
        var keyVisible by rememberSaveable { mutableStateOf(false) }
        fun closeKeyDialog() {
            editingKey = false
            viewModel.clearKeyError()
        }
        AlertDialog(
            onDismissRequest = { if (!keyBusy) closeKeyDialog() },
            title = { Text(stringResource(R.string.settings_new_key_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = key,
                        onValueChange = {
                            key = it
                            viewModel.clearKeyError()
                        },
                        label = { Text(stringResource(R.string.settings_api_key)) },
                        singleLine = true,
                        enabled = !keyBusy,
                        isError = keyError != null,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { keyVisible = !keyVisible }, enabled = !keyBusy) {
                                Icon(
                                    if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = stringResource(if (keyVisible) R.string.login_hide_key else R.string.login_show_key),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    keyError?.let { Text(it.resolve(res), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = { openUrl(context, "https://steamcommunity.com/dev/apikey") }, enabled = !keyBusy) {
                        Text(stringResource(R.string.settings_open_key_page))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !keyBusy && key.isNotBlank(),
                    onClick = { viewModel.updateApiKey(key, ::closeKeyDialog) },
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(enabled = !keyBusy, onClick = ::closeKeyDialog) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (editingServer) {
        var url by rememberSaveable { mutableStateOf(serverConnection?.url.orEmpty()) }
        var token by rememberSaveable { mutableStateOf("") }
        fun closeServerDialog() {
            editingServer = false
            viewModel.clearServerError()
        }
        AlertDialog(
            onDismissRequest = { if (!serverBusy) closeServerDialog() },
            title = { Text(stringResource(R.string.login_server_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.login_server_explanation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            viewModel.clearServerError()
                        },
                        label = { Text(stringResource(R.string.login_server_url_label)) },
                        placeholder = { Text(stringResource(R.string.login_server_url_placeholder)) },
                        singleLine = true,
                        enabled = !serverBusy,
                        isError = serverError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = {
                            token = it
                            viewModel.clearServerError()
                        },
                        label = { Text(stringResource(R.string.login_server_token_label)) },
                        singleLine = true,
                        enabled = !serverBusy,
                        isError = serverError != null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    serverError?.let { Text(it.resolve(res), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !serverBusy && url.isNotBlank() && token.isNotBlank(),
                    onClick = { viewModel.connectToServer(url, token, ::closeServerDialog) },
                ) { Text(stringResource(R.string.login_connect)) }
            },
            dismissButton = {
                TextButton(enabled = !serverBusy, onClick = ::closeServerDialog) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (confirmDisconnect) {
        val hasLocalKey = account?.apiKey?.isNotBlank() == true
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text(stringResource(R.string.settings_server_disconnect_title)) },
            text = {
                Text(
                    stringResource(
                        if (hasLocalKey) R.string.settings_server_disconnect_local_message
                        else R.string.settings_server_disconnect_sign_out_message,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisconnect = false
                    viewModel.disconnectFromServer()
                }) { Text(stringResource(R.string.settings_server_disconnect), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (signingInFamily) {
        SteamFamilyLoginDialog(
            onToken = { token ->
                signingInFamily = false
                viewModel.importFamily(token)
            },
            onDismiss = { signingInFamily = false },
        )
    }

    if (confirmRemoveFamily) {
        AlertDialog(
            onDismissRequest = { confirmRemoveFamily = false },
            title = { Text(stringResource(R.string.family_remove_title)) },
            text = { Text(stringResource(R.string.family_remove_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoveFamily = false
                    viewModel.removeFamily()
                }) { Text(stringResource(R.string.family_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveFamily = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (confirmClearCache) {
        AlertDialog(
            onDismissRequest = { confirmClearCache = false },
            title = { Text(stringResource(R.string.settings_clear_cache_title)) },
            text = { Text(stringResource(R.string.settings_clear_cache_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearCache = false
                    viewModel.clearCachedData()
                }) { Text(stringResource(R.string.settings_clear_cache)) }
            },
            dismissButton = { TextButton(onClick = { confirmClearCache = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.settings_sign_out_title)) },
            text = { Text(stringResource(R.string.settings_sign_out_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    viewModel.signOut()
                }) { Text(stringResource(R.string.settings_sign_out), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit,
    monospace: Boolean = false,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle, fontFamily = if (monospace) FontFamily.Monospace else null) },
        trailingContent = trailing,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
