package dev.steamshelf.ui.media

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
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
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.ReorderableLazyListState
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * The Lists tab: pick a list, then open its titles. Moving and removing them only shows while [editing], so
 * browsing stays free of buttons.
 */
internal fun LazyListScope.lists(
    v: View,
    vm: MediaViewModel,
    index: ShelfIndex?,
    order: ListOrder,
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
    val keys = order.shown(list)
    itemsIndexed(keys, key = { _, key -> ListItemKey(list.id, key).toString() }) { i, key ->
        val rowKey = ListItemKey(list.id, key).toString()
        ReorderableItem(order.lazy, key = rowKey, enabled = editing) { dragging ->
            val haptics = LocalHapticFeedback.current
            ListRow(
                position = i + 1,
                item = item(key),
                dragging = dragging,
                onOpen = { onOpen(key) }.takeUnless { editing },
                actions = {
                    if (editing) {
                        RowAction(Icons.Default.Close, R.string.lists_remove_title, item(key)?.title) {
                            vm.change({ Change(Operation.UNLINK, key, list = list.id, revision = revision) })
                        }
                        MoveHandle(
                            title = item(key)?.title,
                            position = i,
                            last = keys.lastIndex,
                            onMove = { order.moveTo(list, key, it) },
                            modifier = Modifier.draggableHandle(
                                onDragStarted = {
                                    haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    order.start(list, key)
                                },
                                onDragStopped = {
                                    haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    order.drop()
                                },
                            ),
                        )
                    }
                },
            )
        }
    }
}

/** What a row is called in the page's lazy list; saved with its scroll position, so it has to be a string there. */
private data class ListItemKey(val list: String, val title: String) {
    override fun toString() = "$PREFIX$list-$title"

    companion object {
        private const val PREFIX = "lists-item-"
        fun title(list: String, rowKey: Any): String? = (rowKey as? String)?.removePrefix("$PREFIX$list-")?.takeIf { it != rowKey }
    }
}

/**
 * The order of the open list while a title is being dragged and until that move is saved, so the row stays where it
 * was dropped. Moves made meanwhile wait their turn; if one can't be saved the list goes back to the saved order.
 */
@Stable
internal class ListOrder {
    lateinit var lazy: ReorderableLazyListState
    private var list by mutableStateOf("")
    private var keys by mutableStateOf<List<String>?>(null)
    var dragged by mutableStateOf<String?>(null)
        private set
    private var from = 0

    data class Move(val list: String, val key: String, val to: Int)

    val waiting = mutableStateListOf<Move>()

    /** Whether the last change was one of these moves, so an error is about it. */
    var sending = false

    /** Titles added or removed by a sync meanwhile win over the order being shown. */
    fun shown(of: CollectionList): List<String> =
        keys?.takeIf { list == of.id && it.size == of.keys.size && it.toSet() == of.keys.toSet() } ?: of.keys

    fun start(of: CollectionList, key: String) {
        keys = shown(of)
        list = of.id
        dragged = key
        from = shown(of).indexOf(key)
    }

    fun over(fromKey: Any, toKey: Any) {
        val now = keys ?: return
        val a = now.indexOf(ListItemKey.title(list, fromKey))
        val b = now.indexOf(ListItemKey.title(list, toKey))
        if (a >= 0 && b >= 0) keys = now.toMutableList().apply { add(b, removeAt(a)) }
    }

    fun drop() {
        val key = dragged ?: return
        dragged = null
        val to = keys?.indexOf(key) ?: return
        if (to >= 0 && to != from) waiting += Move(list, key, to)
    }

    fun moveTo(of: CollectionList, key: String, to: Int) {
        start(of, key)
        keys = keys?.let { now -> (now - key).toMutableList().apply { add(to.coerceIn(0, size), key) } }
        drop()
    }

    fun settle() {
        if (dragged == null) keys = null
        waiting.clear()
    }
}

@Composable
internal fun rememberListOrder(vm: MediaViewModel, listState: LazyListState): ListOrder {
    val order = remember { ListOrder() }
    val haptics = LocalHapticFeedback.current
    order.lazy = rememberReorderableLazyListState(listState) { from, to ->
        order.over(from.key, to.key)
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
    }
    LaunchedEffect(vm.busy, order.waiting.size, order.dragged) {
        if (vm.busy) return@LaunchedEffect
        val move = order.waiting.firstOrNull()
        val revision = vm.view?.shelf?.revision
        if (move == null || revision == null || vm.error != null && order.sending) {
            order.sending = false
            order.settle()
        } else {
            order.sending = true
            order.waiting.removeAt(0)
            vm.change({ Change(Operation.MOVE, move.key, list = move.list, value = move.to, revision = revision) })
        }
    }
    return order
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

/** One title: its place, cover, name and progress. */
@Composable
private fun ListRow(
    position: Int,
    item: ShelfItem?,
    dragging: Boolean,
    /** Null while editing, when a tap would be a missed handle. */
    onOpen: (() -> Unit)?,
    actions: @Composable () -> Unit,
) {
    val container by animateColorAsState(
        if (dragging) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow,
    )
    val colors = CardDefaults.cardColors(containerColor = container)
    val content: @Composable () -> Unit = {
        Row(
            Modifier.heightIn(min = 76.dp).padding(start = 4.dp, top = 8.dp, bottom = 8.dp, end = if (onOpen == null) 0.dp else 12.dp),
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
                Text(
                    item?.title ?: stringResource(R.string.media_unavailable_work),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
            actions()
        }
    }
    if (onOpen == null || item == null) {
        Card(Modifier.fillMaxWidth(), colors = colors) { content() }
    } else {
        Card(onOpen, Modifier.fillMaxWidth(), colors = colors) { content() }
    }
}

@Composable
private fun RowAction(icon: ImageVector, @StringRes label: Int, title: String?, modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(icon, contentDescription = stringResource(label, title ?: stringResource(R.string.media_unavailable_work)), Modifier.size(20.dp))
    }
}

/** Drag it to move the title, or tap it to choose where to: the way without dragging, and the quick one in a long list. */
@Composable
private fun MoveHandle(title: String?, position: Int, last: Int, onMove: (Int) -> Unit, modifier: Modifier) {
    var menu by remember { mutableStateOf(false) }
    Box {
        RowAction(Icons.Default.DragHandle, R.string.lists_move_title, title, modifier) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            @Composable
            fun option(@StringRes label: Int, to: Int, enabled: Boolean) = DropdownMenuItem(
                text = { Text(stringResource(label)) },
                onClick = { menu = false; onMove(to) },
                enabled = enabled,
            )
            option(R.string.lists_move_first, 0, position > 0)
            option(R.string.lists_move_up, position - 1, position > 0)
            option(R.string.lists_move_down, position + 1, position < last)
            option(R.string.lists_move_last, last, position < last)
        }
    }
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
