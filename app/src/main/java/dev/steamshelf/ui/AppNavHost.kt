package dev.steamshelf.ui

import dev.steamshelf.ui.settings.HistoryImportViewModel
import dev.steamshelf.ui.settings.HistoryImportScreen
import dev.steamshelf.ui.settings.DataViewModel
import dev.steamshelf.ui.settings.DataSections
import dev.steamshelf.ui.personal.RecapScreen
import dev.steamshelf.ui.personal.StatsPersonalCard
import dev.steamshelf.ui.personal.personalHomeItems
import dev.steamshelf.ui.shelf.pendingSection
import dev.steamshelf.ui.shelf.homeSections
import dev.steamshelf.ui.shelf.HomeViewModel
import androidx.compose.ui.platform.LocalResources
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.steamshelf.AppContainer
import dev.steamshelf.R
import dev.steamshelf.media.Browse
import dev.steamshelf.media.Section
import dev.steamshelf.shelf.ShelfFilter
import dev.steamshelf.shelf.ShelfItem
import dev.steamshelf.ui.detail.GameDetailScreen
import dev.steamshelf.ui.detail.GameDetailViewModel
import dev.steamshelf.ui.login.LoginScreen
import dev.steamshelf.ui.login.LoginViewModel
import dev.steamshelf.ui.media.IntegrationScreen
import dev.steamshelf.ui.media.IntegrationViewModel
import dev.steamshelf.ui.media.MediaScreen
import dev.steamshelf.ui.media.MediaViewModel
import dev.steamshelf.ui.media.deviceMediaLocale
import dev.steamshelf.ui.recommendations.RecommendationsScreen
import dev.steamshelf.ui.recommendations.RecommendationsViewModel
import dev.steamshelf.ui.settings.SettingsScreen
import dev.steamshelf.ui.settings.SettingsViewModel
import dev.steamshelf.ui.shelf.ShelfScreen
import dev.steamshelf.ui.shelf.ShelfViewModel
import dev.steamshelf.ui.shelf.TonightViewModel
import dev.steamshelf.ui.shelf.tonightSection
import dev.steamshelf.ui.stats.StatsDashboard
import kotlinx.serialization.Serializable
import kotlin.reflect.KClass

@Serializable object LoginRoute

// Bottom navigation tabs.
@Serializable object HomeRoute
@Serializable object ShelfRoute
@Serializable object ExploreRoute
@Serializable object ListsRoute

// Pushed screens.
/** A saved or searched title that isn't an owned game (owned games open [GameRoute]). */
@Serializable data class MediaRoute(val key: String = "")
@Serializable data class GameRoute(val appId: Int)
@Serializable object RecommendationsRoute
@Serializable object StatsRoute
@Serializable object RecapRoute
@Serializable object SettingsRoute
@Serializable object IntegrationRoute
@Serializable object ImportRoute

private enum class Tab(val route: Any, val routeClass: KClass<*>, val icon: ImageVector, @param:StringRes val label: Int) {
    HOME(HomeRoute, HomeRoute::class, Icons.Default.Home, R.string.nav_home),
    LIBRARY(ShelfRoute, ShelfRoute::class, Icons.AutoMirrored.Filled.LibraryBooks, R.string.nav_library),
    EXPLORE(ExploreRoute, ExploreRoute::class, Icons.Default.Explore, R.string.nav_explore),
    LISTS(ListsRoute, ListsRoute::class, Icons.Default.Bookmarks, R.string.nav_lists),
}

private sealed interface SessionState {
    data object Loading : SessionState
    data class Ready(val signedIn: Boolean) : SessionState
}

@Composable
fun AppNavHost(container: AppContainer) {
    val session by produceState<SessionState>(SessionState.Loading) {
        container.settings.account.collect { value = SessionState.Ready(signedIn = it != null) }
    }
    when (val s = session) {
        SessionState.Loading -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        is SessionState.Ready -> NavGraph(container, s.signedIn)
    }
}

/** Owned games keep their own page; everything else opens the media title page. */
private fun NavHostController.openTitle(key: String) {
    val appId = key.takeIf { it.startsWith("owned-") }?.removePrefix("owned-")?.toIntOrNull()
    if (appId != null) navigate(GameRoute(appId)) else navigate(MediaRoute(key))
}

/** Switches tabs keeping each tab's own back stack, like the system bottom navigation pattern. */
private fun NavHostController.selectTab(tab: Tab) {
    navigate(tab.route) {
        popUpTo<HomeRoute> { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun NavGraph(container: AppContainer, signedIn: Boolean) {
    val nav = rememberNavController()
    val startSignedIn = remember { signedIn }
    var lastSignedIn by remember { mutableStateOf(signedIn) }

    // One Library for the whole app, so Home, Lists and title pages can open it with a filter.
    val rootOwner = checkNotNull(LocalViewModelStoreOwner.current)
    val shelf: ShelfViewModel = viewModel(rootOwner) {
        ShelfViewModel(container.repository, container.settings, container.shelfSource, container.shelfView)
    }
    fun openLibrary(apply: ShelfViewModel.() -> Unit) {
        shelf.apply()
        nav.selectTab(Tab.LIBRARY)
    }

    // Signing in or out swaps the whole back stack.
    LaunchedEffect(signedIn) {
        if (signedIn == lastSignedIn) return@LaunchedEffect
        lastSignedIn = signedIn
        nav.navigate(if (signedIn) HomeRoute else LoginRoute) {
            popUpTo(nav.graph.id) { inclusive = true }
        }
    }

    val backStackEntry by nav.currentBackStackEntryAsState()
    val currentTab = backStackEntry?.destination?.let { dest ->
        Tab.entries.firstOrNull { tab -> dest.hierarchy.any { it.hasRoute(tab.routeClass) } }
    }

    Scaffold(
        // Each screen handles its own insets; this Scaffold only adds the bottom bar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (currentTab != null) {
                NavigationBar {
                    Tab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = tab == currentTab,
                            onClick = { if (tab != currentTab) nav.selectTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(stringResource(tab.label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = if (startSignedIn) HomeRoute else LoginRoute,
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            composable<LoginRoute> {
                LoginScreen(
                    viewModel {
                        LoginViewModel(container.httpClient, container.steamApi, container.settings, container.repository)
                    },
                )
            }
            composable<HomeRoute> {
                val vm = viewModel { MediaViewModel(container, "", createSavedStateHandle(), Section.HOME) }
                val tonightVm = viewModel { TonightViewModel(container.shelfSource, createSavedStateHandle()) }
                val tonight by tonightVm.tonight.collectAsStateWithLifecycle()
                val tonightState by tonightVm.state.collectAsStateWithLifecycle()
                val homeVm = viewModel { HomeViewModel(container) }
                val home by homeVm.state.collectAsStateWithLifecycle()
                val pending by homeVm.pending.collectAsStateWithLifecycle()
                val message by homeVm.message.collectAsStateWithLifecycle()
                val snackbar = remember { SnackbarHostState() }
                val res = LocalResources.current
                LaunchedEffect(message?.id) {
                    val shown = message ?: return@LaunchedEffect
                    snackbar.currentSnackbarData?.dismiss()
                    val result = snackbar.showSnackbar(
                        shown.text.resolve(res),
                        actionLabel = if (shown.undo != null) res.getString(R.string.undo) else null,
                        withDismissAction = true,
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) homeVm.undo(shown)
                    homeVm.messageShown(shown.id)
                }
                MediaScreen(
                    vm = vm,
                    onBack = {},
                    onOpen = nav::openTitle,
                    onGames = null,
                    onGame = { nav.navigate(GameRoute(it)) },
                    onSettings = { nav.navigate(SettingsRoute) },
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    showSectionTabs = false,
                    extraActions = {
                        IconButton(onClick = { nav.navigate(RecommendationsRoute) }) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = stringResource(R.string.recommendations_title))
                        }
                        IconButton(onClick = { nav.navigate(StatsRoute) }) {
                            Icon(Icons.Default.BarChart, contentDescription = stringResource(R.string.nav_stats))
                        }
                    },
                    snackbar = snackbar,
                    lanes = {
                        homeSections(
                            home,
                            onOpenTitle = nav::openTitle,
                            onFind = { vm.show(Browse(Section.SEARCH, it.work.title, it.work.kind)) },
                            onSaveNext = homeVm::saveNext,
                            onDismissNext = homeVm::dismissNext,
                            onMoreGames = { nav.navigate(RecommendationsRoute) },
                        )
                    },
                    header = {
                        pendingSection(pending, homeVm::sendPending, homeVm::resolve)
                        personalHomeItems(homeVm, onOpenTitle = nav::openTitle)
                        tonightSection(
                            tonight = tonight,
                            state = tonightState,
                            onChange = tonightVm::set,
                            onOpenTitle = nav::openTitle,
                            onOpenInLibrary = { openLibrary { show(tonightVm.libraryFilter()) } },
                            onLog = homeVm::log,
                        )
                    },
                )
            }
            composable<ShelfRoute> {
                val tagNames by container.repository.tagNames.collectAsStateWithLifecycle()
                ShelfScreen(viewModel = shelf, tagNames = tagNames, onOpenTitle = nav::openTitle)
            }
            composable<ExploreRoute> {
                MediaScreen(
                    vm = viewModel { MediaViewModel(container, "", createSavedStateHandle(), Section.SEARCH) },
                    onBack = {},
                    onOpen = nav::openTitle,
                    onGames = null,
                    onGame = { nav.navigate(GameRoute(it)) },
                    onSettings = null,
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    title = stringResource(R.string.nav_explore),
                    showSectionTabs = false,
                )
            }
            composable<ListsRoute> {
                val index by container.shelfSource.index.collectAsStateWithLifecycle()
                MediaScreen(
                    vm = viewModel { MediaViewModel(container, "", createSavedStateHandle(), Section.LISTS) },
                    onBack = {},
                    onOpen = nav::openTitle,
                    onGames = null,
                    onGame = { nav.navigate(GameRoute(it)) },
                    onSettings = null,
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    title = stringResource(R.string.nav_lists),
                    showSectionTabs = false,
                    index = index,
                    onOpenListInLibrary = { id -> openLibrary { showList(id) } },
                )
            }
            composable<StatsRoute> {
                val vm = viewModel { MediaViewModel(container, "", createSavedStateHandle(), Section.STATS) }
                val index by container.shelfSource.index.collectAsStateWithLifecycle()
                MediaScreen(
                    vm = vm,
                    onBack = { nav.popBackStack() },
                    onOpen = nav::openTitle,
                    onGames = null,
                    onGame = { nav.navigate(GameRoute(it)) },
                    onSettings = null,
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    title = stringResource(R.string.nav_stats),
                    showBack = true,
                    showSectionTabs = false,
                    stats = { view ->
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            StatsPersonalCard(onOpenRecap = { nav.navigate(RecapRoute) })
                            StatsDashboard(
                                view = view,
                                index = index,
                                locale = deviceMediaLocale(),
                                onOpenTitle = { nav.openTitle(view.openKey(it)) },
                                onOpenKey = nav::openTitle,
                                onOpenKind = { kind -> openLibrary { show(ShelfFilter(kinds = setOf(kind))) } },
                                onOpenTheme = { vm.show(Browse(Section.SEARCH, it, topic = true)) },
                            )
                        }
                    },
                )
            }
            composable<MediaRoute> { entry ->
                val route = entry.toRoute<MediaRoute>()
                MediaScreen(
                    vm = viewModel { MediaViewModel(container, route.key, createSavedStateHandle()) },
                    onBack = { nav.popBackStack() },
                    onOpen = nav::openTitle,
                    onGames = null,
                    onGame = { id ->
                        // Opinions of an owned game come from its page: go back there instead of stacking another.
                        val previous = nav.previousBackStackEntry
                        if (previous?.destination?.hasRoute(GameRoute::class) == true && previous.toRoute<GameRoute>().appId == id) {
                            nav.popBackStack()
                        } else {
                            nav.navigate(GameRoute(id))
                        }
                    },
                    onSettings = null,
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    showSectionTabs = false,
                )
            }
            composable<GameRoute> { entry ->
                val appId = entry.toRoute<GameRoute>().appId
                GameDetailScreen(
                    viewModel = viewModel { GameDetailViewModel(appId, container.repository) },
                    onOpinions = { nav.navigate(MediaRoute(ShelfItem.ownedKey(appId))) },
                    onBack = { nav.popBackStack() },
                    onOpenTag = { tagId -> openLibrary { showTag(tagId) } },
                    onOpenRelated = { key -> nav.openTitle(key) },
                )
            }
            composable<RecommendationsRoute> {
                RecommendationsScreen(
                    viewModel = viewModel { RecommendationsViewModel(container.repository) },
                    onBack = { nav.popBackStack() },
                    onOpenGame = { nav.navigate(GameRoute(it)) },
                    onOpenTag = { tagId -> openLibrary { showTag(tagId) } },
                )
            }
            composable<IntegrationRoute> {
                IntegrationScreen(
                    vm = viewModel { IntegrationViewModel(container) },
                    onBack = { nav.popBackStack() },
                    onConnect = {
                        if (!nav.popBackStack(SettingsRoute, inclusive = false)) nav.navigate(SettingsRoute)
                    },
                )
            }
            composable<ImportRoute> {
                HistoryImportScreen(
                    vm = viewModel { HistoryImportViewModel(container) },
                    onBack = { nav.popBackStack() },
                    onLibrary = { openLibrary { show(ShelfFilter()) } },
                )
            }
            composable<RecapRoute> {
                RecapScreen(container = container, onBack = { nav.popBackStack() })
            }
            composable<SettingsRoute> {
                SettingsScreen(
                    data = { DataSections(viewModel { DataViewModel(container) }, onImport = { nav.navigate(ImportRoute) }) },
                    onIntegrations = { nav.navigate(IntegrationRoute) },
                    viewModel = viewModel { SettingsViewModel(container.settings, container.repository, container.steamApi, container.serverApi) },
                    onBack = { nav.popBackStack() },
                )
            }
        }
    }
}
