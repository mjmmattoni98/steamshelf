package dev.steamshelf.ui.lists

import android.os.SystemClock
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.model.GameItem
import dev.steamshelf.model.GameList
import dev.steamshelf.model.TextNormalizer
import dev.steamshelf.ui.common.HltbPill
import dev.steamshelf.ui.common.LibrarySourcePill
import dev.steamshelf.ui.common.RatingPill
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
    val pendingOrders by viewModel.pendingOrders.collectAsStateWithLifecycle()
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
            else -> ReorderableListsContent(
                cards = state.lists,
                pendingOrders = pendingOrders,
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .navigationBarsPadding(),
                onOpenGame = onOpenGame,
                onAddGame = { pickingForListId = it },
                onOpenInLibrary = onOpenListInLibrary,
                onRename = { renamingId = it },
                onDelete = { deletingId = it },
                onMove = { listId, appId, delta -> viewModel.moveGame(listId, appId, delta) },
                onMoveToEdge = { listId, appId, toTop -> viewModel.moveGameToEdge(listId, appId, toTop) },
                onRemoveGame = { listId, appId -> viewModel.removeGame(listId, appId) },
                onReorder = { listId, orderedIds -> viewModel.reorderGames(listId, orderedIds) },
            )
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

private fun headerKey(listId: String) = "header:$listId"
private fun footerKey(listId: String) = "footer:$listId"
private fun gameRowPrefix(listId: String) = "game:$listId:"
private fun gameRowKey(listId: String, appId: Int) = "game:$listId:$appId"

private fun parseGameRowKey(key: String): Pair<String, Int>? {
    if (!key.startsWith("game:")) return null
    val appId = key.substringAfterLast(':').toIntOrNull() ?: return null
    val listId = key.substringBeforeLast(':').removePrefix("game:")
    return if (listId.isEmpty()) null else listId to appId
}

/** Coordinates live drag-and-drop reordering of games inside flattened custom-list cards. */
private class ListReorderState(
    val lazyListState: LazyListState,
    var cardsProvider: () -> List<ListCardUi>,
    var onCommit: (listId: String, orderedAppIds: List<Int>) -> Unit,
    var onHapticSwap: () -> Unit,
) {
    var containerCoords: LayoutCoordinates? = null
    val handleCoords = HashMap<String, LayoutCoordinates>()
    val rowContentCoords = HashMap<String, LayoutCoordinates>()

    var draggedKey by mutableStateOf<String?>(null)
        private set
    var activeListId by mutableStateOf<String?>(null)
        private set
    var workingIds by mutableStateOf<List<Int>>(emptyList())
        private set
    var fingerY by mutableFloatStateOf(0f)
        private set

    private var draggedAppId: Int? = null
    private var grabOffset: Float = 0f
    private var draggedHeight: Int = 0
    private var initialIds: List<Int> = emptyList()
    private var lastDragEndUptimeMs: Long = 0L

    fun canClick(): Boolean = draggedKey == null && SystemClock.uptimeMillis() - lastDragEndUptimeMs > 250L

    fun findHandleAt(position: Offset): String? {
        val root = containerCoords?.takeIf { it.isAttached } ?: return null
        for ((key, coords) in handleCoords) {
            if (!coords.isAttached) continue
            if (root.localBoundingBoxOf(coords, clipBounds = true).contains(position)) return key
        }
        return null
    }

    fun findRowAt(position: Offset): String? {
        findHandleAt(position)?.let { return it }
        val root = containerCoords?.takeIf { it.isAttached } ?: return null
        val reorderableLists = cardsProvider().filter { it.items.size > 1 }.mapTo(HashSet()) { it.list.id }
        for ((key, coords) in rowContentCoords) {
            if (!coords.isAttached) continue
            val listId = parseGameRowKey(key)?.first ?: continue
            if (listId !in reorderableLists) continue
            if (root.localBoundingBoxOf(coords, clipBounds = true).contains(position)) return key
        }
        return null
    }

    fun startDrag(key: String, startY: Float): Boolean {
        if (draggedKey != null) return false
        val (listId, appId) = parseGameRowKey(key) ?: return false
        val card = cardsProvider().firstOrNull { it.list.id == listId } ?: return false
        if (card.items.size < 2) return false
        val ids = card.items.map { it.appId }
        if (appId !in ids) return false
        val layoutInfo = lazyListState.layoutInfo
        val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return false

        initialIds = ids
        workingIds = ids
        activeListId = listId
        draggedAppId = appId
        draggedKey = key
        draggedHeight = itemInfo.size
        val itemTopInContainer = itemInfo.offset - layoutInfo.viewportStartOffset
        grabOffset = startY - itemTopInContainer
        fingerY = startY
        return true
    }

    fun onDragMove(y: Float) {
        if (draggedKey == null) return
        fingerY = y
        checkSwap()
    }

    fun checkSwap() {
        val key = draggedKey ?: return
        val listId = activeListId ?: return
        if (workingIds.size < 2) return
        val layoutInfo = lazyListState.layoutInfo
        val visible = layoutInfo.visibleItemsInfo
        val currentInfo = visible.firstOrNull { it.key == key } ?: return
        val targetTop = clampedTargetOffset(layoutInfo)
        val targetBottom = targetTop + draggedHeight
        val prefix = gameRowPrefix(listId)

        val prevInfo = visible.firstOrNull { it.index == currentInfo.index - 1 }
        if (prevInfo != null && (prevInfo.key as? String)?.startsWith(prefix) == true) {
            if (targetTop < prevInfo.offset + prevInfo.size / 2f) {
                swapWith(currentInfo.index, prevInfo.index, prevInfo.key as String)
                return
            }
        }
        val nextInfo = visible.firstOrNull { it.index == currentInfo.index + 1 }
        if (nextInfo != null && (nextInfo.key as? String)?.startsWith(prefix) == true) {
            if (targetBottom > nextInfo.offset + nextInfo.size / 2f) {
                swapWith(currentInfo.index, nextInfo.index, nextInfo.key as String)
                return
            }
        }
    }

    private fun swapWith(fromLazyIndex: Int, toLazyIndex: Int, otherKey: String) {
        val activeAppId = draggedAppId ?: return
        val otherAppId = parseGameRowKey(otherKey)?.second ?: return
        val current = workingIds.toMutableList()
        val fromIdx = current.indexOf(activeAppId)
        val toIdx = current.indexOf(otherAppId)
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) return
        // Wait for layout to commit a prior swap before allowing the opposite direction on the same layout pass.
        if ((toLazyIndex < fromLazyIndex) != (toIdx < fromIdx)) return

        current.add(toIdx, current.removeAt(fromIdx))
        val firstIndex = lazyListState.firstVisibleItemIndex
        val firstOffset = lazyListState.firstVisibleItemScrollOffset
        workingIds = current
        if (fromLazyIndex == firstIndex || toLazyIndex == firstIndex) {
            lazyListState.requestScrollToItem(firstIndex, firstOffset)
        }
        onHapticSwap()
    }

    fun currentTranslationY(): Float {
        val key = draggedKey ?: return 0f
        val layoutInfo = lazyListState.layoutInfo
        val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
        return clampedTargetOffset(layoutInfo) - itemInfo.offset
    }

    fun canAutoScroll(direction: Float): Boolean {
        val listId = activeListId ?: return false
        val layoutInfo = lazyListState.layoutInfo
        return if (direction < 0f) {
            val header = layoutInfo.visibleItemsInfo.firstOrNull { it.key == headerKey(listId) }
            header == null || header.offset < layoutInfo.viewportStartOffset
        } else {
            val footer = layoutInfo.visibleItemsInfo.firstOrNull { it.key == footerKey(listId) }
            footer == null || footer.offset + footer.size > layoutInfo.viewportEndOffset
        }
    }

    fun cancelIfStale(cards: List<ListCardUi>) {
        val listId = activeListId ?: return
        val appId = draggedAppId ?: return
        val card = cards.firstOrNull { it.list.id == listId }
        if (card == null || card.items.none { it.appId == appId }) {
            endDrag(commit = false)
        }
    }

    fun endDrag(commit: Boolean) {
        val listId = activeListId
        val finalIds = workingIds
        val origIds = initialIds
        val wasActive = draggedKey != null
        draggedKey = null
        activeListId = null
        draggedAppId = null
        workingIds = emptyList()
        initialIds = emptyList()
        if (wasActive) {
            lastDragEndUptimeMs = SystemClock.uptimeMillis()
            if (commit && listId != null && finalIds != origIds) {
                onCommit(listId, finalIds)
            }
        }
    }

    private fun clampedTargetOffset(layoutInfo: LazyListLayoutInfo): Float {
        val listId = activeListId ?: return 0f
        val raw = fingerY - grabOffset + layoutInfo.viewportStartOffset
        val header = layoutInfo.visibleItemsInfo.firstOrNull { it.key == headerKey(listId) }
        val footer = layoutInfo.visibleItemsInfo.firstOrNull { it.key == footerKey(listId) }
        val minOff = header?.let { (it.offset + it.size - 12).toFloat() }
            ?: (layoutInfo.viewportStartOffset - draggedHeight / 2f)
        val maxOff = footer?.let { (it.offset - draggedHeight + 12).toFloat() }
            ?: (layoutInfo.viewportEndOffset - draggedHeight / 2f)
        return if (minOff <= maxOff) raw.coerceIn(minOff, maxOff) else raw
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReorderableListsContent(
    cards: List<ListCardUi>,
    pendingOrders: Map<String, List<Int>>,
    modifier: Modifier,
    onOpenGame: (Int) -> Unit,
    onAddGame: (String) -> Unit,
    onOpenInLibrary: (String) -> Unit,
    onRename: (String) -> Unit,
    onDelete: (String) -> Unit,
    onMove: (listId: String, appId: Int, delta: Int) -> Unit,
    onMoveToEdge: (listId: String, appId: Int, toTop: Boolean) -> Unit,
    onRemoveGame: (listId: String, appId: Int) -> Unit,
    onReorder: (listId: String, orderedIds: List<Int>) -> Unit,
) {
    val committedCards = cards.map { card ->
        val pendingIds = pendingOrders[card.list.id] ?: return@map card
        val byId = card.items.associateBy { it.appId }
        val ordered = pendingIds.mapNotNull(byId::get)
        val seen = ordered.mapTo(HashSet()) { it.appId }
        val extras = card.items.filter { it.appId !in seen }
        card.copy(items = ordered + extras)
    }

    val listState = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    val reorderState = remember(listState) {
        ListReorderState(
            lazyListState = listState,
            cardsProvider = { committedCards },
            onCommit = onReorder,
            onHapticSwap = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
        )
    }
    reorderState.cardsProvider = { committedCards }
    reorderState.onCommit = onReorder
    reorderState.onHapticSwap = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }

    LaunchedEffect(committedCards) {
        reorderState.cancelIfStale(committedCards)
    }

    val edgePx = with(LocalDensity.current) { 72.dp.toPx() }
    val maxSpeedPxPerSec = with(LocalDensity.current) { 720.dp.toPx() }
    val dragging = reorderState.draggedKey != null
    LaunchedEffect(dragging) {
        if (!dragging) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (reorderState.draggedKey != null) {
            val now = withFrameNanos { it }
            val dtSec = ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastFrameNanos = now
            val viewportHeight = listState.layoutInfo.viewportSize.height.toFloat()
            if (viewportHeight > 0f) {
                val y = reorderState.fingerY
                val factor = when {
                    y < edgePx -> -((edgePx - y) / edgePx).coerceIn(0f, 1f)
                    y > viewportHeight - edgePx -> ((y - (viewportHeight - edgePx)) / edgePx).coerceIn(0f, 1f)
                    else -> 0f
                }
                if (factor != 0f && reorderState.canAutoScroll(factor)) {
                    listState.scrollBy(factor * maxSpeedPxPerSec * dtSec)
                }
            }
            reorderState.checkSwap()
        }
    }

    val displayedCards = committedCards.map { card ->
        if (reorderState.activeListId == card.list.id) {
            val byId = card.items.associateBy { it.appId }
            val ordered = reorderState.workingIds.mapNotNull(byId::get)
            val seen = ordered.mapTo(HashSet()) { it.appId }
            val extras = card.items.filter { it.appId !in seen }
            card.copy(items = ordered + extras)
        } else {
            card
        }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { reorderState.containerCoords = it }
            .pointerInput(reorderState) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val hitKey = reorderState.findHandleAt(down.position) ?: return@awaitEachGesture
                    val pointerId = down.id
                    val touchSlop = viewConfiguration.touchSlop * 0.4f
                    var started = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!started && reorderState.draggedKey != null) break
                            if (!change.pressed) {
                                val wasCancelled = change.isConsumed
                                if (started) {
                                    change.consume()
                                    reorderState.endDrag(commit = !wasCancelled)
                                }
                                break
                            }
                            if (!started) {
                                if ((change.position - down.position).getDistance() >= touchSlop) {
                                    if (reorderState.startDrag(hitKey, down.position.y)) {
                                        started = true
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        change.consume()
                                        reorderState.onDragMove(change.position.y)
                                    } else {
                                        break
                                    }
                                }
                            } else {
                                change.consume()
                                reorderState.onDragMove(change.position.y)
                            }
                        }
                    } finally {
                        if (started && reorderState.draggedKey != null) {
                            reorderState.endDrag(commit = false)
                        }
                    }
                }
            }
            .pointerInput(reorderState) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { offset ->
                        if (reorderState.draggedKey != null) return@detectDragGesturesAfterLongPress
                        val key = reorderState.findRowAt(offset) ?: return@detectDragGesturesAfterLongPress
                        if (reorderState.startDrag(key, offset.y)) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    },
                    onDrag = { change, _ ->
                        if (reorderState.draggedKey != null) {
                            change.consume()
                            reorderState.onDragMove(change.position.y)
                        }
                    },
                    onDragEnd = { reorderState.endDrag(commit = true) },
                    onDragCancel = { reorderState.endDrag(commit = false) },
                )
            },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
        ) {
            displayedCards.forEachIndexed { cardIndex, card ->
                val listId = card.list.id
                item(key = headerKey(listId), contentType = "header") {
                    ListCardHeader(
                        card = card,
                        topSpacing = cardIndex > 0,
                        onRename = { onRename(listId) },
                        onDelete = { onDelete(listId) },
                    )
                }
                itemsIndexed(
                    items = card.items,
                    key = { _, item -> gameRowKey(listId, item.appId) },
                    contentType = { _, _ -> "game" },
                ) { index, item ->
                    val rowKey = gameRowKey(listId, item.appId)
                    val isDragged = reorderState.draggedKey == rowKey
                    val canReorder = card.items.size > 1
                    DisposableEffect(rowKey) {
                        onDispose {
                            reorderState.handleCoords.remove(rowKey)
                            reorderState.rowContentCoords.remove(rowKey)
                        }
                    }
                    Surface(
                        color = if (isDragged) {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        shape = if (isDragged) RoundedCornerShape(12.dp) else RectangleShape,
                        shadowElevation = if (isDragged) 8.dp else 0.dp,
                        border = if (isDragged) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = null,
                                fadeOutSpec = null,
                                placementSpec = if (isDragged) null else spring(stiffness = Spring.StiffnessMediumLow),
                            )
                            .zIndex(if (isDragged) 1f else 0f)
                            .graphicsLayer {
                                if (isDragged) {
                                    translationY = reorderState.currentTranslationY()
                                    scaleX = 1.015f
                                    scaleY = 1.015f
                                }
                            },
                    ) {
                        Column(Modifier.padding(start = 16.dp, end = 4.dp)) {
                            if (index > 0 && !isDragged) {
                                HorizontalDivider(
                                    Modifier.padding(end = 12.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                )
                            }
                            ListGameRow(
                                rank = index + 1,
                                item = item,
                                isFirst = index == 0,
                                isLast = index == card.items.lastIndex,
                                canReorder = canReorder,
                                isDragged = isDragged,
                                onRowContentPositioned = { reorderState.rowContentCoords[rowKey] = it },
                                onHandlePositioned = { reorderState.handleCoords[rowKey] = it },
                                onClick = { if (reorderState.canClick()) onOpenGame(item.appId) },
                                onMove = { delta -> onMove(listId, item.appId, delta) },
                                onMoveToEdge = { toTop -> onMoveToEdge(listId, item.appId, toTop) },
                                onRemove = { onRemoveGame(listId, item.appId) },
                            )
                        }
                    }
                }
                item(key = footerKey(listId), contentType = "footer") {
                    ListCardFooter(
                        hasItems = card.items.isNotEmpty(),
                        onAddGame = { onAddGame(listId) },
                        onOpenInLibrary = { onOpenInLibrary(listId) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListCardHeader(
    card: ListCardUi,
    topSpacing: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val res = LocalResources.current
    val number = remember { NumberFormat.getIntegerInstance() }
    var menuOpen by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (topSpacing) 12.dp else 0.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 8.dp)) {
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

            if (card.items.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.lists_card_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListCardFooter(
    hasItems: Boolean,
    onAddGame: () -> Unit,
    onOpenInLibrary: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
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
            if (hasItems) {
                TextButton(onClick = onOpenInLibrary) {
                    Text(stringResource(R.string.lists_open_in_library))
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

/** One ranked game: artwork with its position, name and badges, drag handle, and overflow menu. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListGameRow(
    rank: Int,
    item: GameItem,
    isFirst: Boolean,
    isLast: Boolean,
    canReorder: Boolean,
    isDragged: Boolean,
    onRowContentPositioned: (LayoutCoordinates) -> Unit,
    onHandlePositioned: (LayoutCoordinates) -> Unit,
    onClick: () -> Unit,
    onMove: (Int) -> Unit,
    onMoveToEdge: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val moveUpLabel = stringResource(R.string.lists_move_up)
    val moveDownLabel = stringResource(R.string.lists_move_down)
    val moveTopLabel = stringResource(R.string.lists_move_top)
    val moveBottomLabel = stringResource(R.string.lists_move_bottom)
    val removeLabel = stringResource(R.string.lists_remove_game)

    val actions = remember(isFirst, isLast, moveUpLabel, moveDownLabel, moveTopLabel, moveBottomLabel, removeLabel) {
        buildList {
            if (!isFirst) {
                add(CustomAccessibilityAction(moveUpLabel) { onMove(-1); true })
                add(CustomAccessibilityAction(moveTopLabel) { onMoveToEdge(true); true })
            }
            if (!isLast) {
                add(CustomAccessibilityAction(moveDownLabel) { onMove(1); true })
                add(CustomAccessibilityAction(moveBottomLabel) { onMoveToEdge(false); true })
            }
            add(CustomAccessibilityAction(removeLabel) { onRemove(); true })
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { customActions = actions }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .onGloballyPositioned(onRowContentPositioned)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick),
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
                    .padding(start = 12.dp, end = 4.dp),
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
                    RatingPill(item.rating)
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
        }
        if (canReorder) {
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(52.dp)
                    .onGloballyPositioned(onHandlePositioned),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.DragHandle,
                    contentDescription = stringResource(R.string.lists_drag_handle, item.name),
                    tint = if (isDragged) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.lists_game_actions, item.name))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (!isFirst) {
                    DropdownMenuItem(
                        text = { Text(moveUpLabel) },
                        leadingIcon = { Icon(Icons.Default.KeyboardArrowUp, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMove(-1)
                        },
                    )
                }
                if (!isLast) {
                    DropdownMenuItem(
                        text = { Text(moveDownLabel) },
                        leadingIcon = { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMove(1)
                        },
                    )
                }
                if (!isFirst) {
                    DropdownMenuItem(
                        text = { Text(moveTopLabel) },
                        leadingIcon = { Icon(Icons.Default.VerticalAlignTop, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMoveToEdge(true)
                        },
                    )
                }
                if (!isLast) {
                    DropdownMenuItem(
                        text = { Text(moveBottomLabel) },
                        leadingIcon = { Icon(Icons.Default.VerticalAlignBottom, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMoveToEdge(false)
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(removeLabel) },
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
