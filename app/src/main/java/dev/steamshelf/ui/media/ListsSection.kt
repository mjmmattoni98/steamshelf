package dev.steamshelf.ui.media

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.steamshelf.R
import dev.steamshelf.media.Change
import dev.steamshelf.media.CollectionList
import dev.steamshelf.media.Operation
import dev.steamshelf.media.View
import dev.steamshelf.shelf.ShelfIndex
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.ui.lists.ListNameDialog
import dev.steamshelf.ui.shelf.ShelfCover
import dev.steamshelf.ui.shelf.formatDuration
import dev.steamshelf.ui.shelf.kindLine

/**
 * The Lists tab: pick a list, then open its titles. Moving and removing them only shows while [editing], so
 * browsing stays free of buttons.
 */
internal fun LazyListScope.lists(
    v: View,
    vm: MediaViewModel,
    index: ShelfIndex?,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    onOpen: (String) -> Unit,
    onOpenInLibrary: ((String) -> Unit)?,
) {
    val all = v.shelf.lists
    val list = v.selectedList ?: all.firstOrNull()
    val revision = v.shelf.revision

    if (list == null) {
        item(key = "lists-none") {
            EmptyLists(stringResource(R.string.lists_none_title), stringResource(R.string.media_lists_caption)) {
                NewList(vm, revision) { open ->
                    Button(onClick = open, enabled = !vm.busy) { IconLabel(Icons.Default.Add, stringResource(R.string.lists_new)) }
                }
            }
        }
        return
    }

    item(key = "lists-picker") {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NewList(vm, revision) { open ->
                AssistChip(
                    onClick = open,
                    enabled = !vm.busy,
                    label = { Text(stringResource(R.string.lists_new)) },
                    leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, Modifier.size(18.dp)) },
                )
            }
            all.forEach { item ->
                FilterChip(
                    selected = item.id == list.id,
                    onClick = {
                        if (item.id != list.id) {
                            onEditing(false)
                            vm.show(v.browse.copy(list = item.id))
                        }
                    },
                    label = {
                        Text("${item.name} · ${item.keys.size}", Modifier.widthIn(max = 240.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                )
            }
        }
    }

    fun item(key: String): ShelfItem? = index?.get(key) ?: v.library.entries[key]?.let { ShelfItem.of(it) }

    item(key = "lists-header-${list.id}") {
        ListHeader(
            list = list,
            minutesLeft = list.keys.sumOf { item(it)?.minutesLeft?.toLong() ?: 0L },
            vm = vm,
            revision = revision,
            editing = editing,
            onEditing = onEditing,
            onOpenInLibrary = onOpenInLibrary,
        )
    }
    if (list.keys.isEmpty()) {
        item(key = "lists-empty-${list.id}") {
            EmptyLists(stringResource(R.string.lists_empty_title), stringResource(R.string.lists_empty_message))
        }
    }
    itemsIndexed(list.keys, key = { _, key -> "lists-item-${list.id}-$key" }) { i, key ->
        fun change(op: Operation) = vm.change({ Change(op, key, list = list.id, revision = revision) })
        ListRow(
            position = i + 1,
            item = item(key),
            editing = editing,
            // The buttons stay lit while a move is saved; the view model ignores taps until it is.
            canMoveUp = i > 0,
            canMoveDown = i < list.keys.lastIndex,
            onOpen = { onOpen(key) },
            onMoveUp = { change(Operation.UP) },
            onMoveDown = { change(Operation.DOWN) },
            onRemove = { change(Operation.UNLINK) },
            modifier = Modifier.animateItem(),
        )
    }
}

@Composable
private fun ListHeader(
    list: CollectionList,
    minutesLeft: Long,
    vm: MediaViewModel,
    revision: Long,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    onOpenInLibrary: ((String) -> Unit)?,
) {
    var menu by rememberSaveable(list.id) { mutableStateOf(false) }
    var renaming by rememberSaveable(list.id) { mutableStateOf(false) }
    var deleting by rememberSaveable(list.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    list.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                val count = pluralStringResource(R.plurals.shelf_count, list.keys.size, list.keys.size.toString())
                Text(
                    if (minutesLeft > 0) stringResource(R.string.shelf_count_left, count, formatDuration(LocalResources.current, minutesLeft)) else count,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.lists_options, list.name))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_rename)) },
                        onClick = { menu = false; renaming = true },
                        enabled = !vm.busy,
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_delete_list), color = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; deleting = true },
                        enabled = !vm.busy,
                    )
                }
            }
        }
        if (list.keys.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editing) {
                    Button(onClick = { onEditing(false) }) { IconLabel(Icons.Default.Check, stringResource(R.string.lists_edit_done)) }
                } else {
                    if (onOpenInLibrary != null) {
                        FilledTonalButton(onClick = { onOpenInLibrary(list.id) }) {
                            IconLabel(Icons.AutoMirrored.Filled.LibraryBooks, stringResource(R.string.tonight_open_in_library))
                        }
                    }
                    OutlinedButton(onClick = { onEditing(true) }) {
                        IconLabel(Icons.Default.Edit, stringResource(R.string.lists_edit))
                    }
                }
            }
        }
    }
    if (renaming) {
        NameDialog(
            vm = vm,
            title = stringResource(R.string.media_rename),
            initialName = list.name,
            confirmLabel = stringResource(R.string.media_rename),
            change = { Change(Operation.RENAME, list = list.id, name = it, revision = revision) },
            onClose = { renaming = false },
        )
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.media_delete_list_title)) },
            text = { Text(stringResource(R.string.media_delete_list_message, list.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = false
                        onEditing(false)
                        vm.change({ Change(Operation.DELETE, list = list.id, revision = revision) })
                    },
                ) { Text(stringResource(R.string.lists_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** One title: its place, cover, name and progress. Tapping opens it, except while editing. */
@Composable
private fun ListRow(
    position: Int,
    item: ShelfItem?,
    editing: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onOpen: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = item?.title ?: stringResource(R.string.media_unavailable_work)
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    val content: @Composable () -> Unit = {
        Row(
            Modifier.heightIn(min = 76.dp).padding(start = 4.dp, top = 8.dp, bottom = 8.dp, end = if (editing) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                position.toString(),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.widthIn(min = 32.dp).padding(horizontal = 4.dp),
            )
            if (item != null) {
                ShelfCover(item, Modifier.width(40.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)))
            }
            Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (item != null) {
                    Text(
                        kindLine(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (editing) {
                RowAction(Icons.Default.ArrowUpward, stringResource(R.string.lists_move_title_up, title), canMoveUp, onMoveUp)
                RowAction(Icons.Default.ArrowDownward, stringResource(R.string.lists_move_title_down, title), canMoveDown, onMoveDown)
                RowAction(Icons.Default.Close, stringResource(R.string.lists_remove_title, title), true, onRemove)
            }
        }
    }
    if (editing || item == null) {
        Card(modifier.fillMaxWidth(), colors = colors) { content() }
    } else {
        Card(onOpen, modifier.fillMaxWidth(), colors = colors) { content() }
    }
}

@Composable
private fun RowAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = label, Modifier.size(20.dp)) }
}

@Composable
private fun IconLabel(icon: ImageVector, label: String) {
    Icon(icon, contentDescription = null, Modifier.padding(end = ButtonDefaults.IconSpacing).size(ButtonDefaults.IconSize))
    Text(label)
}

@Composable
private fun EmptyLists(title: String, message: String, action: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        action()
    }
}

/** A button that asks for a name and creates the list. */
@Composable
private fun NewList(vm: MediaViewModel, revision: Long, button: @Composable (open: () -> Unit) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    button { open = true }
    if (open) {
        NameDialog(
            vm = vm,
            title = stringResource(R.string.lists_new),
            initialName = "",
            confirmLabel = stringResource(R.string.lists_create),
            change = { Change(Operation.CREATE, name = it, revision = revision) },
            onClose = { open = false },
        )
    }
}

/** Stays open with the reason when the name can't be saved. */
@Composable
private fun NameDialog(
    vm: MediaViewModel,
    title: String,
    initialName: String,
    confirmLabel: String,
    change: (String) -> Change,
    onClose: () -> Unit,
) {
    var sent by rememberSaveable { mutableStateOf(false) }
    ListNameDialog(
        title = title,
        initialName = initialName,
        confirmLabel = confirmLabel,
        busy = vm.busy,
        error = vm.error?.takeIf { sent && !vm.busy }?.resolve(LocalResources.current),
        onNameChange = { sent = false },
        onConfirm = {
            sent = true
            vm.change({ change(it) }, after = onClose)
        },
        onDismiss = onClose,
    )
}
