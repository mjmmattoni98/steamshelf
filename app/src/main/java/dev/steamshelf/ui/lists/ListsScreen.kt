package dev.steamshelf.ui.lists

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import dev.steamshelf.ui.common.StatusPill
import dev.steamshelf.ui.common.SteamImage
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
            ExtendedFloatingActionButton(
                onClick = { creating = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.lists_new)) },
            )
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
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.lists, key = { it.list.id }) { card ->
                    ListCard(
                        card = card,
                        onOpenGame = onOpenGame,
                        onAddGame = { pickingForListId = card.list.id },
                        onOpenInLibrary = { onOpenListInLibrary(card.list.id) },
                        onRename = { renamingId = card.list.id },
                        onDelete = { deletingId = card.list.id },
                        onMove = { appId, delta -> viewModel.moveGame(card.list.id, appId, delta) },
                        onMoveToEdge = { appId, toTop -> viewModel.moveGameToEdge(card.list.id, appId, toTop) },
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
            val inList = remember(card.list.appIds) { card.list.appIds.toSet() }
            AddGamesSheet(
                listName = card.list.name,
                allItems = state.allItems,
                inList = inList,
                onAdd = { appId -> viewModel.addGame(card.list.id, appId) },
                onRemove = { appId -> viewModel.removeGame(card.list.id, appId) },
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
    onMove: (appId: Int, delta: Int) -> Unit,
    onMoveToEdge: (appId: Int, toTop: Boolean) -> Unit,
    onRemoveGame: (Int) -> Unit,
) {
    val res = LocalResources.current
    val number = remember { NumberFormat.getIntegerInstance() }
    var menuOpen by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    card.list.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.lists_more_actions, card.list.name))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.lists_rename)) },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.lists_delete), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(end = 12.dp),
            ) {
                ListStat(Icons.Default.SportsEsports, pluralStringResource(R.plurals.library_count, card.items.size, number.format(card.items.size)))
                if (card.stats.withHltb > 0) {
                    ListStat(Icons.Default.Schedule, stringResource(R.string.lists_stat_left, formatHours(res, card.stats.remainingHours)))
                }
                if (card.stats.playedHours > 0) {
                    ListStat(Icons.Default.History, stringResource(R.string.lists_stat_played, formatHours(res, card.stats.playedHours)))
                }
            }

            Spacer(Modifier.height(8.dp))
            if (card.items.isEmpty()) {
                Text(
                    stringResource(R.string.lists_card_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                card.items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(Modifier.padding(end = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    ListGameRow(
                        rank = index + 1,
                        item = item,
                        isFirst = index == 0,
                        isLast = index == card.items.lastIndex,
                        onClick = { onOpenGame(item.appId) },
                        onMove = { delta -> onMove(item.appId, delta) },
                        onMoveToEdge = { toTop -> onMoveToEdge(item.appId, toTop) },
                        onRemove = { onRemoveGame(item.appId) },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(end = 12.dp),
            ) {
                FilledTonalButton(
                    onClick = onAddGame,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.lists_add_games))
                }
                if (card.items.isNotEmpty()) {
                    TextButton(onClick = onOpenInLibrary) {
                        Text(stringResource(R.string.lists_open_in_library))
                    }
                }
            }
        }
    }
}

@Composable
private fun ListStat(icon: ImageVector, text: String) {
    Row(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One ranked game: artwork with its position, name and badges, and the controls to reorder it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListGameRow(
    rank: Int,
    item: GameItem,
    isFirst: Boolean,
    isLast: Boolean,
    onClick: () -> Unit,
    onMove: (Int) -> Unit,
    onMoveToEdge: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            SteamImage(
                urls = item.headerUrls,
                contentDescription = null,
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(460f / 215f)
                    .clip(RoundedCornerShape(6.dp)),
            )
            RankBadge(rank, Modifier.align(Alignment.TopStart).padding(4.dp))
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                item.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LibrarySourcePill(item.source, item.familyShared)
                StatusPill(item.status)
                HltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
            }
            item.progress?.takeIf { item.game.playtimeForever > 0 || item.status != null }?.let { progress ->
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                )
            }
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 36.dp) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(onClick = { onMove(-1) }, enabled = !isFirst, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.lists_move_up))
                }
                IconButton(onClick = { onMove(1) }, enabled = !isLast, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.lists_move_down))
                }
            }
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.lists_game_actions, item.name))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (!isFirst) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.lists_move_top)) },
                        leadingIcon = { Icon(Icons.Default.VerticalAlignTop, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMoveToEdge(true)
                        },
                    )
                }
                if (!isLast) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.lists_move_bottom)) },
                        leadingIcon = { Icon(Icons.Default.VerticalAlignBottom, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMoveToEdge(false)
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.lists_remove_game)) },
                    leadingIcon = { Icon(Icons.Default.RemoveCircleOutline, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onRemove()
                    },
                )
            }
        }
    }
}

@Composable
private fun RankBadge(rank: Int, modifier: Modifier = Modifier) {
    val top = rank == 1
    Box(
        modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (top) MaterialTheme.colorScheme.primary else Color(0xD9000000)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "$rank",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = if (top) MaterialTheme.colorScheme.onPrimary else Color.White,
        )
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

/** Search the library and tap games to add them to the list (or tap again to take them out). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AddGamesSheet(
    listName: String,
    allItems: List<GameItem>,
    inList: Set<Int>,
    onAdd: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val needle = TextNormalizer.normalize(query)
    val candidates = remember(allItems, needle) {
        val filtered = allItems.filter { !it.hidden && (needle.isEmpty() || it.searchKey.contains(needle)) }
        if (needle.isEmpty()) filtered else filtered.sortedBy { !it.searchKey.startsWith(needle) }
    }
    val number = remember { NumberFormat.getIntegerInstance() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxHeight()
                .imePadding(),
        ) {
            Row(
                Modifier.padding(start = 20.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.lists_add_game_title, listName),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        pluralStringResource(R.plurals.lists_in_list, inList.size, number.format(inList.size)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.lists_add_game_search)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.search_clear))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (candidates.isEmpty()) {
                Text(
                    stringResource(R.string.lists_add_game_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                )
            } else {
                LazyColumn(
                    Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(candidates, key = { it.appId }) { item ->
                        val added = item.appId in inList
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { if (added) onRemove(item.appId) else onAdd(item.appId) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SteamImage(
                                urls = item.headerUrls,
                                contentDescription = null,
                                modifier = Modifier
                                    .width(88.dp)
                                    .aspectRatio(460f / 215f)
                                    .clip(RoundedCornerShape(6.dp)),
                            )
                            Column(
                                Modifier
                                    .weight(1f)
                                    .padding(horizontal = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    item.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (added) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    LibrarySourcePill(item.source, item.familyShared)
                                    StatusPill(item.status)
                                    HltbPill(item.beatHours, uncertain = item.hltbNeedsReview)
                                }
                            }
                            if (added) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = stringResource(R.string.lists_remove_game),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp),
                                )
                            } else {
                                Icon(
                                    Icons.Default.AddCircleOutline,
                                    contentDescription = stringResource(R.string.lists_add_game),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
