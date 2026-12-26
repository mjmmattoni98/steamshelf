package dev.steamshelf.ui.media

import dev.steamshelf.ui.common.timesText
import dev.steamshelf.ui.common.stepLabel
import dev.steamshelf.ui.common.airsText
import dev.steamshelf.ui.common.DateField
import dev.steamshelf.shelf.logged
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.shelf.DEFAULT_PAGES_PER_HOUR
import dev.steamshelf.shelf.LogStep
import dev.steamshelf.shelf.LogAction
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.SteamShelfApp
import dev.steamshelf.media.*
import dev.steamshelf.model.GameRating
import dev.steamshelf.model.SyncStatus
import dev.steamshelf.ui.common.ArtworkImage
import dev.steamshelf.ui.common.labelRes
import dev.steamshelf.ui.common.message
import kotlinx.coroutines.launch

private val gap = Arrangement.spacedBy(10.dp)
private const val INITIAL_REVIEWS_CAP = 20
private const val DESCRIPTION_PREVIEW_CHARS = 390

@StringRes
private fun Section.tabLabelRes(): Int = when (this) {
    Section.HOME -> R.string.media_tab_home
    Section.SEARCH -> R.string.media_tab_search
    Section.SHELF -> R.string.media_tab_shelf
    Section.LISTS -> R.string.media_tab_lists
    Section.STATS -> R.string.media_tab_stats
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaScreen(
    vm: MediaViewModel,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onGames: (() -> Unit)?,
    onGame: (Int) -> Unit,
    onSettings: (() -> Unit)?,
    onIntegrations: () -> Unit,
    title: String? = null,
    showBack: Boolean = vm.initialKey.isNotEmpty(),
    /** Its own tab bar; off when the app's bottom navigation hosts the screen. */
    showSectionTabs: Boolean = true,
    onOpenListInLibrary: ((String) -> Unit)? = null,
    extraActions: @Composable RowScope.() -> Unit = {},
    /** Rows shown above the base section's content (Home's Tonight picker). */
    header: LazyListScope.() -> Unit = {},
    /** Replaces the base section's own groups while nothing is searched (Home's lanes). */
    lanes: (LazyListScope.() -> Unit)? = null,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    /** The Stats section's content. */
    stats: @Composable (View) -> Unit = {},
) {
    val v = vm.view
    val b = vm.browse
    val sync by vm.syncStatus.collectAsStateWithLifecycle()
    val persistenceWarning by vm.persistenceWarning.collectAsStateWithLifecycle()
    val res = LocalResources.current
    val locale = deviceMediaLocale()
    val sectionListStates = remember { mutableStateMapOf<Section, LazyListState>() }
    val detailListState = remember(b.key) { LazyListState() }
    val listState = if (b.key.isNotEmpty()) detailListState else sectionListStates.getOrPut(b.section) { LazyListState() }

    var reviewFilters by remember(b.key) { mutableStateOf(Filters()) }
    var showAllReviews by remember(b.key) { mutableStateOf(false) }

    val awayFromBase = b.key.isEmpty() && b.section != vm.baseSection
    BackHandler(enabled = awayFromBase) {
        vm.show(Browse(vm.baseSection))
    }

    LaunchedEffect(sync.errorId) {
        val syncErr = sync.error
        if (syncErr != null && vm.consumeSyncError(sync.errorId)) {
            snackbar.showSnackbar(syncErr.message(res))
        }
    }

    LifecycleResumeEffect(vm) {
        vm.onResume()
        onPauseOrDispose { }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            v?.detail?.work?.title
                                ?: title?.let { if (awayFromBase) stringResource(b.section.tabLabelRes()) else it }
                                ?: stringResource(R.string.app_name),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        if (showBack) {
                            IconButton(onClick = { if (awayFromBase) vm.show(Browse(vm.baseSection)) else onBack() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                            }
                        }
                    },
                    actions = {
                        if (onGames != null) {
                            TextButton(onClick = onGames) { Text(stringResource(R.string.media_games_action)) }
                        }
                        extraActions()
                        IconButton(
                            onClick = { vm.show(refresh = true, forceRefresh = true) },
                            enabled = !vm.busy,
                        ) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.media_refresh))
                        }
                        if (onSettings != null) {
                            IconButton(onClick = onSettings) {
                                Icon(Icons.Default.Settings, stringResource(R.string.settings_title))
                            }
                        }
                    },
                )
                if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                MediaSyncBar(sync = sync, onCancel = vm::cancelSync)
                persistenceWarning?.let { warning ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Row(
                            Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            IconButton(onClick = vm::dismissPersistenceWarning) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.persistence_warning_dismiss))
                            }
                        }
                    }
                }
                vm.error?.let { err ->
                    Text(
                        err.resolve(res),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        },
        bottomBar = {
            if (b.key.isEmpty() && showSectionTabs) {
                NavigationBar {
                    Section.entries.forEach { tab ->
                        val icon = when (tab) {
                            Section.HOME -> Icons.Default.Home
                            Section.SEARCH -> Icons.Default.Search
                            Section.SHELF -> Icons.AutoMirrored.Filled.LibraryBooks
                            Section.LISTS -> Icons.Default.Bookmarks
                            Section.STATS -> Icons.Default.BarChart
                        }
                        NavigationBarItem(
                            selected = b.section == tab,
                            onClick = { if (b.section != tab) vm.show(Browse(tab)) },
                            icon = { Icon(icon, null) },
                            label = {
                                Text(
                                    stringResource(tab.tabLabelRes()),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }
        },
    ) { insets ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(insets),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = gap,
        ) {
            if (b.key.isEmpty() && b.section == vm.baseSection) header()
            if (v == null) {
                items(3, key = { "skeleton-$it" }) { SkeletonCard() }
                return@LazyColumn
            }
            items(v.results.warnings) { Text(it, color = MaterialTheme.colorScheme.error) }
            if (v.detail != null) {
                item(key = "detail-${v.detail!!.work.key}") { Details(v, vm, locale, onGame, onBack) }
                vm.related?.takeIf { it.browse == b }?.let { related(it, v.library.entries, locale, onOpen) }
                opinions(
                    v = v,
                    vm = vm,
                    locale = locale,
                    filters = reviewFilters,
                    onFiltersChange = {
                        reviewFilters = it
                        showAllReviews = false
                    },
                    showAll = showAllReviews,
                    onShowAll = { showAllReviews = true },
                    onIntegrations = onIntegrations,
                )
            } else {
                when (b.section) {
                    Section.HOME, Section.SEARCH, Section.SHELF -> {
                        item(key = "search-${b.section.name}") { Search(v, vm, locale, onOpen, onIntegrations) }
                        vm.related?.takeIf { it.browse == b }?.let { related(it, v.library.entries, locale, onOpen) }
                        if (lanes != null && b.section == vm.baseSection && b.query.isBlank() && b.kind == null) {
                            lanes()
                            return@LazyColumn
                        }
                        if (v.groups.all { it.picks.isEmpty() }) {
                            item(key = "empty-${b.section.name}") {
                                Column(verticalArrangement = gap) {
                                    Text(
                                        stringResource(
                                            if (b.section == Section.SEARCH && b.query.isBlank()) R.string.media_search_empty_prompt
                                            else R.string.media_no_results,
                                        ),
                                    )
                                    if (b.section != Section.SEARCH) {
                                        Button({ vm.show(Browse(Section.SEARCH)) }) {
                                            Text(stringResource(R.string.media_explore))
                                        }
                                    }
                                }
                            }
                        }
                        v.groups.filter { it.picks.isNotEmpty() }.forEachIndexed { groupIdx, group ->
                            item(key = "group-heading-$groupIdx-${group.title}") { Heading(group.title) }
                            if (b.section == Section.SHELF) {
                                items(group.picks, key = { "shelf-${it.work.key}" }) { pick ->
                                    Card(
                                        onClick = { onOpen(v.openKey(pick.work)) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(Modifier.padding(10.dp), horizontalArrangement = gap) {
                                            Cover(pick.work, Modifier.width(72.dp))
                                            Column(
                                                Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                WorkLabel(pick, v.library.entries[pick.work.key], locale)
                                            }
                                        }
                                    }
                                }
                            } else {
                                item(key = "group-row-$groupIdx-${group.title}") {
                                    WorkRow(group, v, v.library.entries, locale, onOpen)
                                }
                            }
                        }
                        if (b.page > 0 || v.more) {
                            item(key = "pager-${b.section.name}-${b.page}") {
                                Row(horizontalArrangement = gap) {
                                    if (b.page > 0) {
                                        TextButton({ vm.show(b.copy(page = b.page - 1)) }) {
                                            Text(stringResource(R.string.media_previous))
                                        }
                                    }
                                    if (v.more) {
                                        TextButton({ vm.show(b.copy(page = b.page + 1)) }) {
                                            Text(stringResource(R.string.media_next))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Section.LISTS -> mixed(v, vm, onOpen, onOpenListInLibrary)
                    Section.STATS -> item(key = "stats") { stats(v) }
                }
            }
            item(key = "footer") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (v.results.providers.isNotEmpty()) {
                        Caption(stringResource(R.string.media_sources_footer, v.results.providers.joinToString()))
                    }
                    if ("TMDB" in v.results.providers) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
                            androidx.compose.foundation.Image(
                                painterResource(R.drawable.tmdb),
                                "TMDB",
                                Modifier.size(36.dp),
                            )
                            Caption(stringResource(R.string.media_tmdb_attribution))
                        }
                    }
                    Caption(stringResource(R.string.media_cc_attribution))
                }
            }
        }
    }
}

@Composable
private fun MediaSyncBar(sync: SyncStatus, onCancel: () -> Unit) {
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
        IconButton(onClick = onCancel) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.sync_stop_description))
        }
    }
}

@Composable
private fun SkeletonCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = gap) {
            Box(
                Modifier
                    .width(72.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth(0.45f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.85f)
                        .height(20.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.65f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                )
            }
        }
    }
}

@Composable
internal fun Heading(label: String) =
    Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

@Composable
internal fun Caption(label: String) =
    Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Strip(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun Cover(work: Work, modifier: Modifier) {
    Surface(
        modifier
            .aspectRatio(2f / 3)
            .clip(RoundedCornerShape(12.dp)),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(work.title.take(1), style = MaterialTheme.typography.displayMedium)
            work.image?.let { ArtworkImage(it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
        }
    }
}

@Composable
internal fun WorkLabel(pick: Pick, entry: Entry?, locale: MediaLocale, position: String? = null) {
    val work = pick.work
    Caption(listOfNotNull(work.kind.label(locale), work.year).joinToString(" · "))
    Text(position?.let { "$it. " }.orEmpty() + work.title, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
    if (work.by.isNotEmpty()) Caption(work.by.take(60))
    entry?.let { Caption(it.summary(locale)) }
    work.score?.let { Caption("${it.source} · ${it.label(locale)}") }
    work.criticScore?.let {
        Caption(stringResource(R.string.media_critic_score, it.source, it.label(locale)))
    }
    if (pick.reason.isNotBlank()) {
        Text(
            "${pick.fit}% · ${pick.reason}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun <T> Choice(value: T, options: List<Pair<T, String>>, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }) { Text(options.find { it.first == value }?.second.orEmpty() + " ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { open = false; select(id) })
            }
        }
    }
}

@Composable
private fun Field(label: String, text: String, multiline: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(text, change, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = !multiline)
}

@Composable
private fun Search(
    v: View,
    vm: MediaViewModel,
    locale: MediaLocale,
    onOpen: (String) -> Unit,
    onIntegrations: () -> Unit,
) {
    val b = v.browse
    val kinds = remember(locale) { Kind.entries.map { it to it.label(locale) } }
    val stages = remember(locale) { Stage.entries.map { it to it.label(locale) } }
    var q by rememberSaveable(b.section, b.query) { mutableStateOf(b.query) }
    var kind by rememberSaveable(b.section, b.kind) { mutableStateOf(b.kind) }
    var stage by rememberSaveable(b.section, b.stage) { mutableStateOf(b.stage) }
    var add by rememberSaveable(b.section) { mutableStateOf(false) }
    val home = b.section == Section.HOME
    val listsText = pluralStringResource(R.plurals.media_mixed_list_count, v.shelf.lists.size, v.shelf.lists.size)
    Column(verticalArrangement = gap) {
        Heading(if (home) stringResource(R.string.media_home_heading) else stringResource(b.section.tabLabelRes()))
        Caption(
            stringResource(
                R.string.media_summary_counts,
                v.library.savedCount,
                v.library.ownedGameCount,
                listsText,
            ),
        )
        Field(
            stringResource(if (home) R.string.media_home_placeholder else R.string.media_search_placeholder),
            q,
        ) { q = it.take(160) }
        Strip {
            Choice(kind, listOf(null to stringResource(R.string.media_all_kinds)) + kinds) { kind = it }
            if (b.section == Section.SHELF) {
                Choice(stage, listOf(null to stringResource(R.string.media_all_stages)) + stages) { stage = it }
            }
            Button({ vm.show(b.copy(query = q.trim(), kind = kind, stage = stage, page = 0, topic = false)) }) {
                Text(stringResource(if (home) R.string.media_recommend else R.string.media_search))
            }
        }
        if (home) {
            if (v.results.modelAvailable) {
                Caption(stringResource(R.string.media_ai_privacy_home, v.results.aiProvider))
                OutlinedButton(
                    onClick = { vm.show(b.copy(query = q.trim(), kind = kind), analyze = true) },
                    enabled = !vm.busy,
                ) { Text(stringResource(R.string.media_ai_ask)) }
                v.results.analysis?.let { Text(it) }
            } else if (!vm.busy) {
                TextButton(onClick = onIntegrations) { Text(stringResource(R.string.media_ai_enable_free)) }
            }
            Strip {
                v.library.suggestions.forEach { topic ->
                    val displayTopic = themeLabel(topic, locale)
                    AssistChip(
                        onClick = { vm.show(Browse(Section.SEARCH, topic, topic = true)) },
                        label = { Text(stringResource(R.string.media_discover_topic, displayTopic)) },
                    )
                }
            }
        }
        if (b.section == Section.SEARCH) {
            TextButton({ add = !add }) {
                Text(stringResource(if (add) R.string.cancel else R.string.media_add_manual))
            }
            if (add) {
                var title by rememberSaveable { mutableStateOf(q) }
                var year by rememberSaveable { mutableStateOf("") }
                var genres by rememberSaveable { mutableStateOf("") }
                var selected by rememberSaveable { mutableStateOf(kind ?: Kind.BOOK) }
                Choice(selected, kinds) { selected = it }
                Field(stringResource(R.string.media_manual_title), title) { title = it }
                Field(stringResource(R.string.media_manual_year), year) { year = it }
                Field(stringResource(R.string.media_manual_genres), genres) { genres = it }
                Button(
                    onClick = {
                        var key = ""
                        vm.change({
                            val work = manual(selected, title, year, genres)
                            key = work.key
                            Change(Operation.SAVE, key, Entry(work), revision = v.shelf.revision)
                        }) { add = false; onOpen(key) }
                    },
                    enabled = title.isNotBlank() && !vm.busy,
                ) { Text(stringResource(R.string.media_save_work)) }
            }
        }
    }
}

@Composable
private fun Details(
    v: View,
    vm: MediaViewModel,
    locale: MediaLocale,
    onGame: (Int) -> Unit,
    onBack: () -> Unit,
) {
    val pick = requireNotNull(v.detail)
    val work = pick.work
    val current = v.current
    val links = LocalUriHandler.current
    val stages = remember(locale) { Stage.entries.map { it to it.label(locale) } }
    var expandDescription by rememberSaveable(work.key) { mutableStateOf(false) }
    var confirmRemove by rememberSaveable(work.key) { mutableStateOf(false) }

    Column(verticalArrangement = gap) {
        Row(horizontalArrangement = gap) {
            Cover(work, Modifier.width(116.dp))
            Column(Modifier.weight(1f), verticalArrangement = gap) {
                Heading(work.title)
                Caption(work.subtitle(locale))
                if (work.genres.isNotEmpty()) Caption(work.genres.joinToString(" · "))
                if (pick.reason.isNotEmpty()) {
                    Text("${pick.fit}% · ${pick.reason}", color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (work.description.isNotBlank()) {
            val isLong = work.description.length > DESCRIPTION_PREVIEW_CHARS
            Text(
                text = work.description,
                maxLines = if (!isLong || expandDescription) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis,
            )
            if (isLong) {
                TextButton({ expandDescription = !expandDescription }) {
                    Text(stringResource(if (expandDescription) R.string.media_show_less else R.string.media_read_more))
                }
            }
        }
        Strip {
            work.links().forEach { (label, url) ->
                TextButton({ runCatching { links.openUri(url) } }) { Text(label) }
            }
        }
        if (work.gameId != null) {
            Caption(current?.summary(locale).orEmpty())
            Button({ onGame(requireNotNull(work.gameId)) }) {
                Text(stringResource(R.string.media_manage_game))
            }
        } else {
            var show by rememberSaveable(work.key) { mutableStateOf(current == null) }
            val res = LocalResources.current
            if (current != null) {
                val pace = v.shelf.pagesPerHour ?: DEFAULT_PAGES_PER_HOUR
                val item = remember(current, pace) { ShelfItem.of(current, pace) }
                timesText(res, current.started, current.finished, current.runs)?.let { Caption(it) }
                work.next?.takeIf { it.airs >= System.currentTimeMillis() }?.let { Caption(stringResource(R.string.episode_next, airsText(res, it, work.kind))) }
                val steps = when {
                    current.canAdvance -> listOf(LogStep(LogAction.EPISODES))
                    current.stage == Stage.DONE -> listOf(LogStep(LogAction.AGAIN))
                    current.stage == Stage.DROPPED -> emptyList()
                    else -> listOf(LogStep(LogAction.FINISH))
                }
                steps.forEach { step ->
                    Button(
                        onClick = { vm.change({ Change(Operation.SAVE, work.key, current.logged(step, System.currentTimeMillis()), revision = v.shelf.revision) }) },
                        enabled = !vm.busy,
                    ) { Text(stepLabel(res, item, step)) }
                }
                WorkDetailsButton(current, busy = vm.busy) { edited ->
                    vm.change({ Change(Operation.SAVE, work.key, edited(), revision = v.shelf.revision) })
                }
            }
            OutlinedButton({ show = !show }) {
                Text(
                    current?.summary(locale)?.let { stringResource(R.string.media_edit_tracking, it) }
                        ?: stringResource(R.string.media_save_to_library),
                )
            }
            if (show) {
                key(current?.changed) {
                    var stage by rememberSaveable { mutableStateOf(current?.stage ?: Stage.PENDING) }
                    var percent by rememberSaveable { mutableStateOf(current?.percent == true) }
                    var progress by rememberSaveable { mutableStateOf(current?.progress?.toString().orEmpty()) }
                    var season by rememberSaveable { mutableStateOf(current?.season?.toString() ?: "1") }
                    var rating by rememberSaveable { mutableStateOf(current?.rating?.toString().orEmpty()) }
                    var notes by rememberSaveable { mutableStateOf(current?.notes.orEmpty()) }
                    var started by rememberSaveable { mutableStateOf(current?.started) }
                    var finished by rememberSaveable { mutableStateOf(current?.finished) }
                    Strip {
                        Choice(stage, stages) { stage = it }
                        Choice(
                            rating,
                            listOf("" to stringResource(R.string.media_no_rating)) +
                                GameRating.VALUES.map { it.toString() to "★ ${GameRating.format(it)}" },
                        ) { rating = it }
                    }
                    if (work.kind == Kind.SERIES) {
                        Field(stringResource(R.string.media_season), season) { season = it }
                    }
                    if (work.kind == Kind.BOOK) {
                        Choice(
                            percent,
                            listOf(
                                false to stringResource(R.string.media_book_page),
                                true to stringResource(R.string.media_book_percent),
                            ),
                        ) { percent = it }
                    }
                    work.kind.progressLabel(locale)?.let { label ->
                        Field(if (percent) stringResource(R.string.media_percent_read) else label, progress) {
                            progress = it
                        }
                    }
                    Strip {
                        if (work.kind != Kind.MOVIE) DateField(stringResource(R.string.date_started), started) { started = it }
                        DateField(stringResource(if (work.kind == Kind.MOVIE) R.string.date_watched else R.string.date_finished), finished) { finished = it }
                    }
                    Field(stringResource(R.string.media_private_notes), notes, true) { notes = it.take(2000) }
                    Row(horizontalArrangement = gap) {
                        Button(
                            onClick = {
                                vm.change({
                                    Change(
                                        Operation.SAVE,
                                        work.key,
                                        // The form doesn't edit visibility: keep a hidden title hidden.
                                        tracking(work, stage, progress, season, rating, notes, percent)
                                            .copy(hidden = current?.hidden == true, started = started, finished = finished, runs = current?.runs.orEmpty()),
                                        revision = v.shelf.revision,
                                    )
                                }) { show = false }
                            },
                            enabled = !vm.busy,
                        ) { Text(stringResource(R.string.save)) }
                        if (current != null) {
                            TextButton(onClick = { confirmRemove = true }, enabled = !vm.busy) {
                                Text(stringResource(R.string.media_remove), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
        if (current != null) {
            Strip {
                v.shelf.lists.forEach { list ->
                    val selected = work.key in list.keys
                    FilterChip(
                        selected,
                        {
                            vm.change({
                                Change(
                                    if (selected) Operation.UNLINK else Operation.ADD,
                                    work.key,
                                    list = list.id,
                                    revision = v.shelf.revision,
                                )
                            })
                        },
                        { Text(list.name) },
                    )
                }
            }
        }
        listOf(false, true).forEach { critic ->
            val scores = v.results.scores.filter { it.critic == critic }
            if (scores.isNotEmpty()) {
                Heading(
                    stringResource(if (critic) R.string.media_critics_heading else R.string.media_community_heading),
                )
                scores.forEach { score ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = gap) {
                            Caption(score.source)
                            Text(score.label(locale), style = MaterialTheme.typography.titleLarge)
                            LinearProgressIndicator(
                                progress = { (score.value / score.scale).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        if ("MDBList" in v.results.providers) {
            TextButton({ runCatching { links.openUri("https://mdblist.com/") } }) {
                Text(stringResource(R.string.media_data_via_mdblist))
            }
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.media_remove_title)) },
            text = { Text(stringResource(R.string.media_remove_message, work.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        vm.change({ Change(Operation.REMOVE, work.key, revision = v.shelf.revision) }, onBack)
                    },
                ) { Text(stringResource(R.string.media_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton({ confirmRemove = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private fun LazyListScope.opinions(
    v: View,
    vm: MediaViewModel,
    locale: MediaLocale,
    filters: Filters,
    onFiltersChange: (Filters) -> Unit,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onIntegrations: () -> Unit,
) {
    val reviews = v.results.reviews
    if (v.loadingOpinions) {
        item(key = "opinions-loading") {
            Caption(stringResource(R.string.media_opinions_loading))
        }
        return
    }
    item(key = "opinions-heading") {
        Heading(stringResource(R.string.media_opinions_heading, reviews.size))
    }
    if (reviews.isEmpty()) {
        item(key = "opinions-empty") {
            val links = LocalUriHandler.current
            val work = requireNotNull(v.detail).work
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = gap) {
                    Text(v.results.noReviews(work, locale))
                    if (v.results.needsComments(work)) {
                        Button(onIntegrations) { Text(stringResource(R.string.media_connect_tmdb_trakt)) }
                    } else if (v.results.needsBookReviews(work)) {
                        Button(onIntegrations) { Text(stringResource(R.string.media_connect_hardcover)) }
                    } else if (work.kind in listOf(Kind.MOVIE, Kind.SERIES) && !work.key.startsWith("manual-")) {
                        TextButton(onIntegrations) { Text(stringResource(R.string.media_check_connections)) }
                    }
                    work.imdbReviews?.let { url ->
                        TextButton({ runCatching { links.openUri(url) } }) {
                            Text(stringResource(R.string.media_read_imdb))
                        }
                    }
                }
            }
        }
        return
    }
    item(key = "opinions-controls") {
        Column(verticalArrangement = gap) {
            if (v.results.canAnalyze) {
                Caption(stringResource(R.string.media_ai_privacy_reviews, v.results.aiProvider))
                Button({ vm.show(analyze = true) }, enabled = !vm.busy) {
                    Text(stringResource(R.string.media_ai_analyze))
                }
            } else {
                TextButton(onIntegrations) {
                    Text(
                        stringResource(
                            if (v.results.modelAvailable) R.string.media_ai_check_permissions
                            else R.string.media_ai_configure,
                        ),
                    )
                }
            }
            v.results.analysis?.let { Text(it) }
            Strip {
                Choice(
                    filters.source,
                    listOf("" to stringResource(R.string.media_filter_sources)) +
                        reviews.map { it.source }.distinct().map { it to it },
                ) { onFiltersChange(filters.copy(source = it)) }
                Choice(
                    filters.language,
                    listOf("" to stringResource(R.string.media_filter_languages)) +
                        reviewLanguages(reviews, locale),
                ) { onFiltersChange(filters.copy(language = it)) }
                Choice(
                    filters.opinion,
                    listOf(
                        "" to stringResource(R.string.media_filter_sentiment),
                        "good" to stringResource(R.string.media_sentiment_good),
                        "mixed" to stringResource(R.string.media_sentiment_mixed),
                        "bad" to stringResource(R.string.media_sentiment_bad),
                    ),
                ) { onFiltersChange(filters.copy(opinion = it)) }
                Choice(
                    filters.sort,
                    listOf(
                        "" to stringResource(R.string.media_sort_featured),
                        "helpful" to stringResource(R.string.media_sort_helpful),
                        "date" to stringResource(R.string.media_sort_recent),
                        "rating" to stringResource(R.string.media_sort_rating),
                    ),
                ) { onFiltersChange(filters.copy(sort = it)) }
                FilterChip(
                    filters.spoilers,
                    { onFiltersChange(filters.copy(spoilers = !filters.spoilers)) },
                    { Text(stringResource(R.string.media_show_spoilers)) },
                )
            }
        }
    }
    val visible = filters.filter(reviews)
    item(key = "opinions-summary") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Caption(stringResource(R.string.media_reviews_shown, visible.size, reviews.size))
            if (visible.isEmpty()) {
                TextButton({ onFiltersChange(Filters()) }) {
                    Text(stringResource(R.string.media_clear_filters))
                }
            }
        }
    }
    val displayed = if (showAll) visible else visible.take(INITIAL_REVIEWS_CAP)
    itemsIndexed(
        items = displayed,
        key = { idx, r -> "rev-$idx-${r.source}-${r.author}-${r.date}-${r.text.hashCode()}" },
    ) { _, r ->
        val links = LocalUriHandler.current
        val context = LocalContext.current
        val container = (context.applicationContext as? SteamShelfApp)?.container
        val scope = rememberCoroutineScope()
        var expanded by remember { mutableStateOf(false) }
        var translating by remember(r.stableReviewId()) { mutableStateOf(false) }
        var translation by remember(r.stableReviewId()) { mutableStateOf<String?>(null) }
        var showingTranslation by remember(r.stableReviewId()) { mutableStateOf(false) }
        var translateError by remember(r.stableReviewId()) { mutableStateOf<String?>(null) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = gap) {
                val spoilerSuffix = if (r.spoiler) " · ${stringResource(R.string.media_spoiler_tag)}" else ""
                Caption(r.label(locale) + spoilerSuffix)
                val shownText = if (showingTranslation && !translation.isNullOrBlank()) translation!! else r.text
                Text(
                    shownText,
                    maxLines = if (expanded) Int.MAX_VALUE else 7,
                    overflow = TextOverflow.Ellipsis,
                )
                translateError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row {
                    if (shownText.length > 200 || shownText.count { it == '\n' } >= 6) {
                        TextButton({ expanded = !expanded }) {
                            Text(stringResource(if (expanded) R.string.media_show_less else R.string.media_read_more))
                        }
                    }
                    TextButton({ runCatching { links.openUri(r.link) } }) {
                        Text(stringResource(R.string.media_original))
                    }
                    if (container != null) {
                        TextButton(
                            enabled = !translating,
                            onClick = {
                                if (translation != null) {
                                    showingTranslation = !showingTranslation
                                    return@TextButton
                                }
                                translating = true
                                translateError = null
                                scope.launch {
                                    try {
                                        val result = container.translateReviewFor(v.detail?.work?.key ?: v.browse.key, r, locale)
                                        if (result.status == ReviewTranslateStatus.OK && result.text.isNotBlank()) {
                                            translation = result.text
                                            showingTranslation = true
                                        } else {
                                            translateError = result.error ?: result.status.name
                                        }
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        translateError = e.message
                                    } finally {
                                        translating = false
                                    }
                                }
                            },
                        ) {
                            Text(
                                stringResource(
                                    when {
                                        translating -> R.string.pf_translating
                                        showingTranslation -> R.string.pf_show_original
                                        translation != null -> R.string.pf_show_translation
                                        else -> R.string.pf_translate
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
    if (!showAll && visible.size > INITIAL_REVIEWS_CAP) {
        item(key = "opinions-show-all") {
            OutlinedButton(onClick = onShowAll, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.media_show_all_reviews, visible.size))
            }
        }
    }
}

private fun LazyListScope.mixed(v: View, vm: MediaViewModel, onOpen: (String) -> Unit, onOpenInLibrary: ((String) -> Unit)?) {
    val list = v.selectedList
    val rev = v.shelf.revision
    item(key = "mixed-header") {
        Column(verticalArrangement = gap) {
            Heading(stringResource(R.string.media_lists_heading))
            Caption(stringResource(R.string.media_lists_caption))
            var name by rememberSaveable { mutableStateOf("") }
            Field(stringResource(R.string.media_list_name_label), name) { name = it.take(60) }
            Button(
                onClick = { vm.change({ Change(Operation.CREATE, name = name, revision = rev) }) { name = "" } },
                enabled = name.isNotBlank() && !vm.busy,
            ) { Text(stringResource(R.string.media_create_list)) }
            Strip {
                v.shelf.lists.forEach { item ->
                    FilterChip(
                        list == item,
                        { vm.show(v.browse.copy(list = item.id)) },
                        { Text("${item.name} · ${item.keys.size}") },
                    )
                }
            }
        }
    }
    if (list == null) return
    item(key = "mixed-edit-${list.id}") {
        var name by rememberSaveable(list.id, list.name) { mutableStateOf(list.name) }
        var confirmDelete by rememberSaveable(list.id) { mutableStateOf(false) }
        Column(verticalArrangement = gap) {
            Field(stringResource(R.string.media_name_label), name) { name = it.take(60) }
            Row(horizontalArrangement = gap) {
                TextButton(
                    onClick = { vm.change({ Change(Operation.RENAME, list = list.id, name = name, revision = rev) }) },
                    enabled = name.isNotBlank() && !vm.busy,
                ) { Text(stringResource(R.string.media_rename)) }
                TextButton(onClick = { confirmDelete = true }, enabled = !vm.busy) {
                    Text(stringResource(R.string.media_delete_list), color = MaterialTheme.colorScheme.error)
                }
                if (onOpenInLibrary != null) {
                    TextButton(onClick = { onOpenInLibrary(list.id) }) {
                        Text(stringResource(R.string.tonight_open_in_library))
                    }
                }
            }
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(stringResource(R.string.media_delete_list_title)) },
                text = { Text(stringResource(R.string.media_delete_list_message, list.name)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDelete = false
                            vm.change({ Change(Operation.DELETE, list = list.id, revision = rev) })
                        },
                    ) { Text(stringResource(R.string.lists_delete), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton({ confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
    }
    items(list.keys.size, key = { i -> "mixed-item-${list.id}-${list.keys[i]}" }) { i ->
        val key = list.keys[i]
        val entry = v.library.entries[key]
        fun move(op: Operation) = vm.change({ Change(op, key, list = list.id, revision = rev) })
        Card(Modifier.fillMaxWidth()) {
            TextButton({ onOpen(key) }, enabled = entry != null) {
                Text("${i + 1}. ${entry?.work?.title ?: stringResource(R.string.media_unavailable_work)}")
            }
            Row {
                TextButton({ move(Operation.UP) }, enabled = i > 0 && !vm.busy) {
                    Text(stringResource(R.string.media_move_up))
                }
                TextButton({ move(Operation.DOWN) }, enabled = i < list.keys.lastIndex && !vm.busy) {
                    Text(stringResource(R.string.media_move_down))
                }
                TextButton({ move(Operation.UNLINK) }, enabled = !vm.busy) {
                    Text(stringResource(R.string.media_remove))
                }
            }
        }
    }
}
