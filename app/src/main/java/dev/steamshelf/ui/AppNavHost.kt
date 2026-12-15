package dev.steamshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.steamshelf.AppContainer
import dev.steamshelf.ui.media.IntegrationScreen
import dev.steamshelf.ui.media.IntegrationViewModel
import dev.steamshelf.ui.media.MediaScreen
import dev.steamshelf.ui.media.MediaViewModel
import dev.steamshelf.ui.detail.GameDetailScreen
import dev.steamshelf.ui.detail.GameDetailViewModel
import dev.steamshelf.ui.library.LibraryScreen
import dev.steamshelf.ui.library.LibraryViewModel
import dev.steamshelf.ui.lists.ListsScreen
import dev.steamshelf.ui.lists.ListsViewModel
import dev.steamshelf.ui.login.LoginScreen
import dev.steamshelf.ui.login.LoginViewModel
import dev.steamshelf.ui.recommendations.RecommendationsScreen
import dev.steamshelf.ui.recommendations.RecommendationsViewModel
import dev.steamshelf.ui.settings.SettingsScreen
import dev.steamshelf.ui.settings.SettingsViewModel
import kotlinx.serialization.Serializable

@Serializable object LoginRoute
@Serializable data class MediaRoute(val key: String = "")
@Serializable object LibraryRoute
@Serializable object RecommendationsRoute
@Serializable object ListsRoute
@Serializable data class GameRoute(val appId: Int)
@Serializable object SettingsRoute
@Serializable object IntegrationRoute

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

@Composable
private fun NavGraph(container: AppContainer, signedIn: Boolean) {
    val nav = rememberNavController()
    val startSignedIn = remember { signedIn }
    var lastSignedIn by remember { mutableStateOf(signedIn) }

    // Signing in or out swaps the whole back stack.
    LaunchedEffect(signedIn) {
        if (signedIn == lastSignedIn) return@LaunchedEffect
        lastSignedIn = signedIn
        nav.navigate(if (signedIn) MediaRoute() else LoginRoute) {
            popUpTo(nav.graph.id) { inclusive = true }
        }
    }

    NavHost(navController = nav, startDestination = if (startSignedIn) MediaRoute() else LoginRoute) {
        composable<LoginRoute> {
            LoginScreen(
                viewModel {
                    LoginViewModel(container.httpClient, container.steamApi, container.settings, container.repository)
                },
            )
        }
        composable<MediaRoute> { entry ->
            val route = entry.toRoute<MediaRoute>()
            MediaScreen(
                vm = viewModel { MediaViewModel(container, route.key, createSavedStateHandle()) },
                onBack = { nav.popBackStack() },
                onOpen = { nav.navigate(MediaRoute(it)) },
                onGames = { nav.navigate(LibraryRoute) },
                onGame = { id ->
                    if (!nav.popBackStack(LibraryRoute, inclusive = false)) nav.navigate(LibraryRoute)
                    nav.navigate(GameRoute(id))
                },
                onSettings = { nav.navigate(SettingsRoute) },
                onIntegrations = { nav.navigate(IntegrationRoute) },
            )
        }
        composable<LibraryRoute> { entry ->
            val vm: LibraryViewModel = viewModel { LibraryViewModel(container.repository, container.settings) }
            val pendingListId by entry.savedStateHandle.getStateFlow<String?>("open_list_id", null).collectAsStateWithLifecycle()
            LaunchedEffect(pendingListId) {
                pendingListId?.let { id ->
                    vm.selectList(id)
                    entry.savedStateHandle["open_list_id"] = null
                }
            }
            val pendingTagId by entry.savedStateHandle.getStateFlow<Int?>("open_tag_id", null).collectAsStateWithLifecycle()
            LaunchedEffect(pendingTagId) {
                pendingTagId?.let { id ->
                    vm.filterByTag(id)
                    entry.savedStateHandle["open_tag_id"] = null
                }
            }
            LibraryScreen(
                viewModel = vm,
                onOpenGame = { nav.navigate(GameRoute(it)) },
                onMedia = {
                    if (!nav.popBackStack(MediaRoute(), inclusive = false)) nav.navigate(MediaRoute())
                },
                onOpenRecommendations = { nav.navigate(RecommendationsRoute) },
                onOpenLists = { nav.navigate(ListsRoute) },
                onOpenSettings = { nav.navigate(SettingsRoute) },
            )
        }
        composable<RecommendationsRoute> {
            RecommendationsScreen(
                viewModel = viewModel { RecommendationsViewModel(container.repository) },
                onBack = { nav.popBackStack() },
                onOpenGame = { nav.navigate(GameRoute(it)) },
                onOpenTag = { tagId ->
                    runCatching { nav.getBackStackEntry<LibraryRoute>() }.getOrNull()
                        ?.savedStateHandle?.set("open_tag_id", tagId)
                    nav.popBackStack(LibraryRoute, inclusive = false)
                },
            )
        }
        composable<ListsRoute> {
            ListsScreen(
                viewModel = viewModel { ListsViewModel(container.repository) },
                onBack = { nav.popBackStack() },
                onOpenGame = { nav.navigate(GameRoute(it)) },
                onOpenListInLibrary = { listId ->
                    nav.previousBackStackEntry?.savedStateHandle?.set("open_list_id", listId)
                    nav.popBackStack()
                },
            )
        }
        composable<GameRoute> { entry ->
            val appId = entry.toRoute<GameRoute>().appId
            GameDetailScreen(
                viewModel = viewModel { GameDetailViewModel(appId, container.repository) },
                onOpinions = { nav.navigate(MediaRoute("owned-$appId")) },
                onBack = { nav.popBackStack() },
                onOpenTag = { tagId ->
                    runCatching { nav.getBackStackEntry<LibraryRoute>() }.getOrNull()
                        ?.savedStateHandle?.set("open_tag_id", tagId)
                    nav.popBackStack(LibraryRoute, inclusive = false)
                },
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
        composable<SettingsRoute> {
            SettingsScreen(
                onIntegrations = { nav.navigate(IntegrationRoute) },
                viewModel = viewModel { SettingsViewModel(container.settings, container.repository, container.steamApi) },
                onBack = { nav.popBackStack() },
            )
        }
    }
}
