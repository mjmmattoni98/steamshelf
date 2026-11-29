package dev.steamshelf.ui.lists

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.TextNormalizer
import dev.steamshelf.ui.common.HltbPill
import dev.steamshelf.ui.common.LibrarySourcePill
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.common.StatusPill
import dev.steamshelf.ui.common.formatHours
import java.text.NumberFormat

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ListsScreen(
    viewModel: ListsViewModel,
    onBack: () -> Unit,
    onOpenGame: (Int) -> Unit,
    onOpenListInLibrary: (String) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val dialogError by viewModel.dialogError.collectAsStateWithLifecycle()
    val snackbarError by viewModel.snackbarError.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val res = LocalResources.current

    var creating by rememberSaveable { mutableStateOf(false) }
    var renamingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingForListId by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(snackbarError) {
        snackbarError?.let {
            snackbar.showSnackbar(it.resolve(res))
            viewModel.snackbarErrorShown()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.lists_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { creating = true }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.lists_new))
            }
        },
    ) { padding ->
        when {
            !state.loaded -> Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            state.lists.isEmpty() -> Column(
                Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(stringResource(R.string.lists_empty_title), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.size(8.dp))
                Text(
                    stringResource(R.string.lists_empty_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(16.dp))
                OutlinedButton(onClick = { creating = true }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.lists_new))
                }
            }
            else -> LazyColumn(
                Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .navigationBarsPadding(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(state.lists, key = { it.list.id }) { card ->
                    ListCard(
                        card = card,
                        onOpenGame = onOpenGame,
                        onAddGame = { pickingForListId = card.list.id },
                        onOpenInLibrary = { onOpenListInLibrary(card.list.id) },
                        onRename = { renamingId = card.list.id },
                        onDelete = { deletingId = card.list.id },
                        onMoveUp = { appId -> viewModel.moveGame(card.list.id, appId, -1) },
                        onMoveDown = { appId -> viewModel.moveGame(card.list.id, appId, 1) },
                        onRemoveGame = { appId -> viewModel.removeGame(card.list.id, appId) },
                    )
                }
            }
        }
    }

    if (creating) {
        ListNameDialog(
            title = stringResource(R.string.lists_new),
            initialName = "",
            confirmLabel = stringResource(R.string.lists_create),
            busy = busy,
            error = dialogError?.resolve(res),
            onNameChange = viewModel::clearDialogError,
            onConfirm = { name -> viewModel.createList(name) { creating = false } },
            onDismiss = {
                if (!busy) {
                    viewModel.clearDialogError()
                    creating = false
                }
            },
        )
    }

    renamingId?.let { id ->
        val list = state.lists.firstOrNull { it.list.id == id }?.list
        if (list == null) {
            renamingId = null
        } else {
            ListNameDialog(
                title = stringResource(R.string.lists_rename_title),
                initialName = list.name,
                confirmLabel = stringResource(R.string.save),
                busy = busy,
                error = dialogError?.resolve(res),
                onNameChange = viewModel::clearDialogError,
                onConfirm = { name -> viewModel.renameList(list.id, name) { renamingId = null } },
                onDismiss = {
                    if (!busy) {
                        viewModel.clearDialogError()
                        renamingId = null
                    }
                },
            )
        }
    }

    deletingId?.let { id ->
        val list = state.lists.firstOrNull { it.list.id == id }?.list
        if (list == null) {
            deletingId = null
        } else {
            AlertDialog(
                onDismissRequest = { deletingId = null },
                title = { Text(stringResource(R.string.lists_delete_title)) },
                text = { Text(stringResource(R.string.lists_delete_message, list.name)) },
                confirmButton = {
                    TextButton(onClick = {
                        deletingId = null
                        viewModel.deleteList(list.id)
                    }) { Text(stringResource(R.string.lists_delete), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { deletingId = null }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
    }

    pickingForListId?.let { id ->
        val card = state.lists.firstOrNull { it.list.id == id }
        if (card == null) {
            pickingForListId = null
        } else {
            AddGameToListDialog(
                listName = card.list.name,
                allItems = state.allItems,
                existingIds = card.list.appIds.toSet(),
                onPick = { appId -> viewModel.addGame(card.list.id, appId) },
                onDismiss = { pickingForListId = null },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListCard(
    card: ListCardUi,
    onOpenGame: (Int) -> Unit,
    onAddGame: () -> Unit,
    onOpenInLibrary: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRemoveGame: (Int) -> Unit,
) {
    val res = LocalResources.current
    val number = NumberFormat.getIntegerInstance()
    val countText = pluralStringResource(R.plurals.library_count, card.items.size, number.format(card.items.size))
    val subtitle = if (card.stats.withHltb > 0) {
        stringResource(R.string.stats_left_to_beat, countText, formatHours(res, card.stats.remainingHours))
    } else {
        countText
    }

    SectionCard(card.list.name) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRename) {
                Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.lists_rename))
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.lists_delete))
            }
        }

        if (card.items.isEmpty()) {
            Text(
                stringResource(R.string.lists_card_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            card.items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenGame(item.appId) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(24.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!item.source.isSteam) LibrarySourcePill(item.source)
                            StatusPill(item.status)
                            HltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
                        }
                    }
                    if (index > 0) {
                        IconButton(onClick = { onMoveUp(item.appId) }) {
                            Icon(Icons.Default.ArrowUpward, contentDescription = stringResource(R.string.lists_move_up))
                        }
                    }
                    if (index < card.items.lastIndex) {
                        IconButton(onClick = { onMoveDown(item.appId) }) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = stringResource(R.string.lists_move_down))
                        }
                    }
                    IconButton(onClick = { onRemoveGame(item.appId) }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.lists_remove_game))
                    }
                }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onAddGame) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.lists_add_game))
            }
            if (card.items.isNotEmpty()) {
                OutlinedButton(onClick = onOpenInLibrary) {
                    Text(stringResource(R.string.lists_open_in_library))
                }
            }
        }
    }
}

@Composable
fun ListNameDialog(
    title: String,
    initialName: String,
    confirmLabel: String,
    busy: Boolean,
    error: String?,
    onNameChange: () -> Unit,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it.take(GameList.MAX_NAME_LENGTH)
                        onNameChange()
                    },
                    label = { Text(stringResource(R.string.lists_name_label)) },
                    placeholder = { Text(stringResource(R.string.lists_name_placeholder)) },
                    singleLine = true,
                    enabled = !busy,
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && name.isNotBlank(), onClick = { onConfirm(name) }) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun AddGameToListDialog(
    listName: String,
    allItems: List<GameItem>,
    existingIds: Set<Int>,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val needle = TextNormalizer.normalize(query)
    val candidates = remember(allItems, existingIds, needle) {
        allItems.asSequence()
            .filter { !it.hidden && it.appId !in existingIds && (needle.isEmpty() || it.searchKey.contains(needle)) }
            .take(50)
            .toList()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lists_add_game_title, listName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.lists_add_game_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (candidates.isEmpty()) {
                    Text(
                        stringResource(R.string.lists_add_game_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(candidates, key = { it.appId }) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(item.appId) }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
