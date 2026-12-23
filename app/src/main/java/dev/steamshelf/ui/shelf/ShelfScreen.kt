package dev.steamshelf.ui.shelf

import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Add
import dev.steamshelf.shelf.open
import dev.steamshelf.media.SavedView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.media.Kind
import dev.steamshelf.media.Stage
import dev.steamshelf.model.DeckFilter
import dev.steamshelf.model.ProtonFilter
import dev.steamshelf.model.SyncPhase
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.shelf.GamePack
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.ShelfSortField
import dev.steamshelf.shelf.TimeBucket
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.common.message
import dev.steamshelf.ui.common.toggle
import dev.steamshelf.ui.library.NotificationPermissionRequest
import kotlinx.coroutines.launch
import java.text.NumberFormat

private val LINUX_READY = setOf(ProtonFilter.NATIVE, ProtonFilter.PLATINUM, ProtonFilter.GOLD)
private val UNDER_15H = setOf(TimeBucket.SHORT, TimeBucket.MEDIUM)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShelfScreen(
    viewModel: ShelfViewModel,
    tagNames: Map<Int, String>,
    onOpenTitle: (String) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val prefs = viewModel.prefs.collectAsStateWithLifecycle().value ?: ShelfPrefs()
    val content = state.content
    val filter = prefs.filter
    val grouped = ShelfViewModel.grouped(prefs)
    var showFilters by rememberSaveable { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val number = remember { NumberFormat.getIntegerInstance() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val res = LocalResources.current
    val showScrollToTop by remember(prefs.grid) {
        derivedStateOf { if (prefs.grid) gridState.firstVisibleItemIndex >= 6 else listState.firstVisibleItemIndex >= 5 }
    }

    // A new filter, sort or search starts at the top.
    val scrollKey = content.applied
    var lastScrollKey by remember { mutableStateOf(scrollKey) }
    LaunchedEffect(scrollKey) {
        if (scrollKey != null && lastScrollKey != null && scrollKey != lastScrollKey) {
            listState.requestScrollToItem(0)
            gridState.requestScrollToItem(0)
        }
        if (scrollKey != null) lastScrollKey = scrollKey
    }

    val feedback by viewModel.feedback.collectAsStateWithLifecycle()
    LaunchedEffect(state.sync.errorId) {
        val error = state.sync.error
        if (error != null && viewModel.consumeError(state.sync.errorId)) snackbar.showSnackbar(error.message(res))
    }
    LaunchedEffect(feedback?.id) {
        val event = feedback ?: return@LaunchedEffect
        snackbar.currentSnackbarData?.dismiss()
        when (event) {
            is ShelfFeedback.VisibilityChanged -> {
                val result = snackbar.showSnackbar(
                    message = res.getString(
                        if (event.hidden) R.string.library_game_hidden else R.string.library_game_unhidden,
                        event.item.title,
                    ),
                    actionLabel = res.getString(R.string.undo),
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) viewModel.undo(event)
            }
            is ShelfFeedback.Error -> snackbar.showSnackbar(event.message.resolve(res))
        }
        viewModel.feedbackShown(event.id)
    }
    NotificationPermissionRequest(syncRunning = state.sync.running && !state.connectedToServer)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            AnimatedVisibility(
                visible = showScrollToTop && content.items.isNotEmpty(),
                enter = fadeIn() + scaleIn(initialScale = 0.85f),
                exit = fadeOut() + scaleOut(targetScale = 0.85f),
            ) {
                SmallFloatingActionButton(
                    onClick = {
                        scope.launch { if (prefs.grid) gridState.animateScrollToItem(0) else listState.animateScrollToItem(0) }
                    },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.primary,
                ) {
                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.scroll_to_top))
                }
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.library_title), fontWeight = FontWeight.Bold)
                        if (content.loaded && content.totalCount > 0) {
                            Text(
                                countLine(content, number),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.randomPick()?.let(onOpenTitle) },
                        enabled = content.items.isNotEmpty(),
                    ) { Icon(Icons.Default.Casino, contentDescription = stringResource(R.string.shelf_random_pick)) }
                    Box {
                        IconButton(onClick = { showSortMenu = true }) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.sort))
                        }
                        SortMenu(
                            expanded = showSortMenu,
                            prefs = prefs,
                            onDismiss = { showSortMenu = false },
                            onPick = {
                                viewModel.setSort(it)
                                showSortMenu = false
                            },
                        )
                    }
                    IconButton(onClick = viewModel::toggleGrid) {
                        Icon(
                            if (prefs.grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                            contentDescription = stringResource(R.string.switch_layout),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            state.persistenceWarning?.let { warning ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = viewModel::dismissPersistenceWarning) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.persistence_warning_dismiss))
                        }
                    }
                }
            }
            SearchField(query, viewModel::setQuery)
            CategoryChips(filter, content.kindCounts, viewModel::selectKind)
            QuickChips(
                filter = filter,
                reviewCount = content.reviewCount,
                onOpenAll = { showFilters = true },
                onUpdate = viewModel::updateFilter,
                onClear = viewModel::clearFilters,
            )
            ActiveChips(filter, content, tagNames, viewModel::updateFilter)
            val views by viewModel.views.collectAsStateWithLifecycle()
            SavedViewChips(views, prefs, query, viewModel::openView, viewModel::saveView, viewModel::deleteView)
            SyncBar(state.sync, onCancel = viewModel::cancelSync)

            PullToRefreshBox(
                // Only the library download blocks the list; enrichment progress lives in the SyncBar.
                isRefreshing = state.sync.running && state.sync.phase == SyncPhase.LIBRARY,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    !content.loaded || content.applied == null -> CenteredLoading()
                    content.totalCount == 0 && state.sync.running -> CenteredLoading(stringResource(R.string.library_loading))
                    content.totalCount == 0 -> EmptyState(
                        stringResource(R.string.shelf_empty_title),
                        stringResource(R.string.shelf_empty_message),
                        stringResource(R.string.library_empty_action),
                        viewModel::refresh,
                    )
                    content.items.isEmpty() -> EmptyState(
                        stringResource(R.string.shelf_no_match_title),
                        stringResource(R.string.library_no_match_message),
                        stringResource(R.string.library_no_match_action),
                    ) {
                        viewModel.clearFilters()
                        viewModel.selectKind(null)
                        viewModel.setQuery("")
                    }
                    prefs.grid -> LazyVerticalGrid(
                        columns = GridCells.Adaptive(112.dp),
                        state = gridState,
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (grouped) {
                            content.sections.forEach { section ->
                                item(key = "h-${section.stage}", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                                    SectionHeader(section.stage, section.items.size)
                                }
                                gridCells(section.items, viewModel, onOpenTitle)
                            }
                        } else {
                            gridCells(content.items, viewModel, onOpenTitle)
                        }
                    }
                    else -> LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (grouped) {
                            content.sections.forEach { section ->
                                item(key = "h-${section.stage}", contentType = "header") { SectionHeader(section.stage, section.items.size) }
                                listRows(section.items, viewModel, onOpenTitle, query)
                            }
                        } else {
                            listRows(content.items, viewModel, onOpenTitle, query)
                        }
                    }
                }
            }
        }
    }

    if (showFilters) {
        ShelfFilterSheet(
            filter = prefs.filter,
            lists = content.lists,
            genres = content.genres,
            tagNames = tagNames,
            reviewCount = content.reviewCount,
            resultCount = content.items.size,
            onUpdate = viewModel::updateFilter,
            onClear = viewModel::clearFilters,
            onDismiss = { showFilters = false },
        )
    }
}

private fun LazyGridScope.gridCells(items: List<ShelfItem>, viewModel: ShelfViewModel, onOpenTitle: (String) -> Unit) {
    items(items, key = { it.key }, contentType = { "card" }) { item ->
        ShelfCard(
            item = item,
            onClick = { onOpenTitle(item.key) },
            onToggleHidden = { viewModel.toggleHidden(item) },
            modifier = Modifier.animateItem(),
        )
    }
}

private fun LazyListScope.listRows(items: List<ShelfItem>, viewModel: ShelfViewModel, onOpenTitle: (String) -> Unit, query: String) {
    items(items, key = { it.key }, contentType = { "row" }) { item ->
        ShelfRow(
            query = query,
            item = item,
            onClick = { onOpenTitle(item.key) },
            onToggleHidden = { viewModel.toggleHidden(item) },
            modifier = Modifier.animateItem(),
        )
    }
}

/** Views the owner keeps, and the way to keep the one on screen. */
@Composable
private fun SavedViewChips(
    views: List<SavedView>, prefs: ShelfPrefs, query: String,
    onOpen: (SavedView) -> Unit, onSave: (String) -> Unit, onDelete: (SavedView) -> Unit,
) {
    var saving by rememberSaveable { mutableStateOf(false) }
    val states = remember(views) { views.map { it to it.open() } }
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(states, key = { it.first.id }) { (view, state) ->
            FilterChip(
                selected = state != null && state.filter == prefs.filter && state.sort == prefs.sort && state.query == query.trim(),
                enabled = state != null,
                onClick = { onOpen(view) },
                label = { Text(view.name) },
                leadingIcon = { Icon(Icons.Default.Bookmarks, contentDescription = null, modifier = Modifier.size(16.dp)) },
            )
        }
        item(key = "save-view") {
            AssistChip(
                onClick = { saving = true },
                label = { Text(stringResource(R.string.views_save)) },
                leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) },
            )
        }
    }
    if (saving) {
        var name by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { saving = false },
            title = { Text(stringResource(R.string.views_save)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it.take(60) }, label = { Text(stringResource(R.string.views_name)) }, singleLine = true)
                    Text(stringResource(R.string.views_hint), style = MaterialTheme.typography.bodySmall)
                    views.forEach { view ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(view.name, Modifier.weight(1f))
                            IconButton(onClick = { onDelete(view) }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.views_delete, view.name))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { saving = false; onSave(name) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { saving = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** “12 of 340 titles · ≈ 85 h left”. */
@Composable
private fun countLine(content: ShelfContent, number: NumberFormat): String {
    val n = content.items.size
    val total = content.shownTotal
    val count = if (n == total) pluralStringResource(R.plurals.shelf_count, total, number.format(total))
    else pluralStringResource(R.plurals.shelf_count_filtered, total, number.format(n), number.format(total))
    if (content.stats.withTime == 0) return count
    val res = LocalResources.current
    return stringResource(R.string.shelf_count_left, count, formatDuration(res, content.stats.minutesLeft))
}

@Composable
private fun SectionHeader(stage: Stage, count: Int) {
    Column(Modifier.padding(top = 8.dp)) {
        Text(
            stringResource(R.string.filter_tag_with_count, stringResource(stage.labelRes()), count),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun SortMenu(expanded: Boolean, prefs: ShelfPrefs, onDismiss: () -> Unit, onPick: (ShelfSortField?) -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        val byStatus = prefs.sort == null
        DropdownMenuItem(
            text = {
                Text(
                    stringResource(R.string.shelf_sort_by_status),
                    color = if (byStatus) MaterialTheme.colorScheme.primary else Color.Unspecified,
                )
            },
            onClick = { onPick(null) },
        )
        HorizontalDivider()
        ShelfSortField.entries.forEach { field ->
            val sort = prefs.sort
            val active = sort?.field == field
            DropdownMenuItem(
                text = { Text(stringResource(field.labelRes()), color = if (active) MaterialTheme.colorScheme.primary else Color.Unspecified) },
                trailingIcon = if (active) {
                    {
                        Icon(
                            if (sort.descending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                            contentDescription = stringResource(if (sort.descending) R.string.sort_descending else R.string.sort_ascending),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    null
                },
                onClick = { onPick(field) },
            )
        }
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    val focusManager = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(stringResource(R.string.shelf_search_hint)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onChange("") }) { Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.search_clear)) }
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun CategoryChips(filter: ShelfFilter, counts: Map<Kind, Int>, onSelect: (Kind?) -> Unit) {
    val number = remember { NumberFormat.getIntegerInstance() }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all") {
            FilterChip(
                selected = filter.kinds.isEmpty(),
                onClick = { onSelect(null) },
                label = { Text(stringResource(R.string.filter_tag_with_count, stringResource(R.string.shelf_category_all), counts.values.sum())) },
            )
        }
        items(Kind.entries, key = { it.name }) { kind ->
            val colors = kind.colors()
            FilterChip(
                selected = kind in filter.kinds,
                onClick = { onSelect(kind) },
                label = { Text(stringResource(R.string.joined_with_dot, stringResource(kind.pluralRes()), number.format(counts[kind] ?: 0))) },
                leadingIcon = {
                    Box(
                        Modifier
                            .size(10.dp)
                            .padding(1.dp),
                    ) {
                        Canvas(Modifier.matchParentSize()) { drawCircle(colors.accent) }
                    }
                },
            )
        }
    }
}

@Composable
private fun QuickChips(
    filter: ShelfFilter,
    reviewCount: Int,
    onOpenAll: () -> Unit,
    onUpdate: ((ShelfFilter) -> ShelfFilter) -> Unit,
    onClear: () -> Unit,
) {
    data class Quick(val key: String, val label: String, val selected: Boolean, val toggle: (ShelfFilter) -> ShelfFilter)

    val gamesTag = stringResource(R.string.shelf_games_block)
    val quick = listOf(
        Quick("active", stringResource(R.string.quick_in_progress), Stage.ACTIVE in filter.stages) {
            it.copy(stages = it.stages.toggle(Stage.ACTIVE))
        },
        Quick("pending", stringResource(R.string.shelf_quick_pending), Stage.PENDING in filter.stages) {
            it.copy(stages = it.stages.toggle(Stage.PENDING))
        },
        Quick("2h", stringResource(R.string.time_under_2h), TimeBucket.UNDER_2H in filter.time) {
            it.copy(time = it.time.toggle(TimeBucket.UNDER_2H))
        },
        Quick("15h", stringResource(R.string.quick_under_15h), filter.time == UNDER_15H) {
            it.copy(time = if (it.time == UNDER_15H) emptySet() else UNDER_15H)
        },
        Quick("linux", stringResource(R.string.joined_with_dot, gamesTag, stringResource(R.string.shelf_quick_linux)), filter.games.proton.containsAll(LINUX_READY)) {
            it.copy(games = it.games.copy(proton = if (it.games.proton.containsAll(LINUX_READY)) it.games.proton - LINUX_READY else it.games.proton + LINUX_READY))
        },
        Quick("deck", stringResource(R.string.joined_with_dot, gamesTag, stringResource(R.string.quick_deck_verified)), DeckFilter.VERIFIED in filter.games.deck) {
            it.copy(games = it.games.copy(deck = it.games.deck.toggle(DeckFilter.VERIFIED)))
        },
    )

    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all-filters") {
            FilterChip(
                selected = filter.activeCount > 0,
                onClick = onOpenAll,
                label = {
                    Text(
                        if (filter.activeCount > 0) stringResource(R.string.filters_count, filter.activeCount)
                        else stringResource(R.string.shelf_all_filters),
                    )
                },
                leadingIcon = { Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(18.dp)) },
            )
        }
        // Only offered when there's something to check (or the filter is on, so it can be turned off). It switches to games.
        if (reviewCount > 0 || filter.games.hltbNeedsReview) {
            item(key = "hltb-review") {
                FilterChip(
                    selected = filter.games.hltbNeedsReview,
                    onClick = {
                        onUpdate {
                            val on = !it.games.hltbNeedsReview
                            it.copy(
                                kinds = if (on) setOf(Kind.GAME) else it.kinds,
                                games = it.games.copy(hltbNeedsReview = on),
                            )
                        }
                    },
                    label = {
                        Text(
                            if (reviewCount > 0) stringResource(R.string.quick_check_hltb, reviewCount)
                            else stringResource(R.string.quick_check_hltb_none),
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
        items(quick, key = { it.key }) { q ->
            FilterChip(selected = q.selected, onClick = { onUpdate(q.toggle) }, label = { Text(q.label) })
        }
        if (filter.activeCount > 0) {
            item(key = "clear") {
                FilterChip(
                    selected = false,
                    onClick = onClear,
                    label = { Text(stringResource(R.string.shelf_clear_all)) },
                    leadingIcon = { Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
    }
}

private class ActiveChip(val key: String, val label: String, val pack: Boolean, val remove: (ShelfFilter) -> ShelfFilter)

/** Every filter that is on, each removable on its own; Games ones are marked and say when they are paused. */
@Composable
private fun ActiveChips(
    filter: ShelfFilter,
    content: ShelfContent,
    tagNames: Map<Int, String>,
    onUpdate: ((ShelfFilter) -> ShelfFilter) -> Unit,
) {
    if (filter.activeCount == 0) return
    val res = LocalResources.current
    val chips = buildList {
        filter.stages.forEach { s -> add(ActiveChip("stage-$s", res.getString(s.labelRes()), false) { it.copy(stages = it.stages - s) }) }
        if (filter.showHidden) add(ActiveChip("hidden", res.getString(R.string.shelf_chip_hidden), false) { it.copy(showHidden = false) })
        filter.time.forEach { t -> add(ActiveChip("time-$t", res.getString(t.labelRes()), false) { it.copy(time = it.time - t) }) }
        filter.userRating?.let { r ->
            add(ActiveChip("rating", res.getString(R.string.shelf_chip_rating, res.getString(r.labelRes())), false) { it.copy(userRating = null) })
        }
        if (filter.minCommunity > 0) {
            add(ActiveChip("community", res.getString(R.string.shelf_chip_community, filter.minCommunity), false) { it.copy(minCommunity = 0) })
        }
        if (filter.wellReviewed) add(ActiveChip("critics", res.getString(R.string.shelf_filter_critics_75), false) { it.copy(wellReviewed = false) })
        filter.listId?.let { id ->
            content.lists.firstOrNull { it.id == id }?.let { list ->
                add(ActiveChip("list", res.getString(R.string.shelf_chip_list, list.name), false) { it.copy(listId = null) })
            }
        }
        val genreLabels = content.genres.associate { it.key to it.label }
        filter.genres.forEach { g -> add(ActiveChip("genre-$g", genreLabels[g] ?: g, false) { it.copy(genres = it.genres - g) }) }

        val p = filter.games
        fun pack(key: String, label: String, remove: (GamePack) -> GamePack) =
            add(ActiveChip(key, label, true) { it.copy(games = remove(it.games)) })
        if (p.proton.containsAll(LINUX_READY)) {
            pack("proton-linux", res.getString(R.string.shelf_quick_linux)) { it.copy(proton = it.proton - LINUX_READY) }
        }
        (if (p.proton.containsAll(LINUX_READY)) p.proton - LINUX_READY else p.proton).forEach { o ->
            pack("proton-$o", res.getString(o.labelRes())) { it.copy(proton = it.proton - o) }
        }
        p.deck.forEach { o -> pack("deck-$o", res.getString(R.string.deck_pill, res.getString(o.labelRes()))) { it.copy(deck = it.deck - o) } }
        p.playStates.forEach { o -> pack("play-$o", res.getString(o.labelRes())) { it.copy(playStates = it.playStates - o) } }
        p.playerModes.forEach { o -> pack("players-$o", res.getString(o.labelRes())) { it.copy(playerModes = it.playerModes - o) } }
        if (p.fullControllerSupport) pack("controller", res.getString(R.string.filter_full_controller)) { it.copy(fullControllerSupport = false) }
        p.sources.forEach { o -> pack("source-$o", o.label) { it.copy(sources = it.sources - o) } }
        if (p.minReviewPercent > 0) {
            pack("reviews", res.getString(R.string.shelf_chip_steam_reviews, p.minReviewPercent)) { it.copy(minReviewPercent = 0) }
        }
        if (p.hltbNeedsReview) pack("hltb", res.getString(R.string.quick_check_hltb_none)) { it.copy(hltbNeedsReview = false) }
        p.tags.forEach { id -> pack("tag-$id", tagNames[id] ?: "#$id") { it.copy(tags = it.tags - id) } }
    }
    val gamesTag = stringResource(R.string.shelf_games_block)
    val pausedSuffix = stringResource(R.string.shelf_chip_paused)
    val paused = filter.gamesPaused
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(chips, key = { it.key }) { chip ->
            val label = if (chip.pack) {
                stringResource(R.string.joined_with_dot, gamesTag, chip.label) + if (paused) pausedSuffix else ""
            } else {
                chip.label
            }
            InputChip(
                selected = !(chip.pack && paused),
                onClick = { onUpdate(chip.remove) },
                label = { Text(label) },
                trailingIcon = {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.shelf_remove_filter, label),
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
    }
}

@Composable
private fun SyncBar(sync: SyncStatus, onCancel: () -> Unit) {
    if (!sync.running) return
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            val phase = stringResource(sync.phase?.labelRes() ?: R.string.sync_starting)
            val label = if (sync.total > 0) stringResource(R.string.sync_bar_progress, phase, sync.done, sync.total) else phase
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (sync.total > 0) {
                LinearProgressIndicator(
                    progress = { (sync.done.toFloat() / sync.total).coerceIn(0f, 1f) },
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
            } else {
                LinearProgressIndicator(
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
            }
        }
        IconButton(onClick = onCancel) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.sync_stop_description)) }
    }
}

@Composable
private fun CenteredLoading(message: String? = null) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        if (message != null) {
            Text(message, modifier = Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EmptyState(title: String, message: String, action: String, onAction: () -> Unit) {
    // A LazyColumn so pull-to-refresh still works on the empty screen.
    LazyColumn(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        item {
            Column(
                Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                OutlinedButton(onClick = onAction, modifier = Modifier.padding(top = 8.dp)) { Text(action) }
            }
        }
    }
}
