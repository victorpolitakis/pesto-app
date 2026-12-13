package com.victorpolitakis.pesto.nav

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.permissions.Requirement
import com.victorpolitakis.pesto.protocol.AssistantDestination
import com.victorpolitakis.pesto.protocol.NavigationTarget
import com.victorpolitakis.pesto.ui.AppIcons
import com.victorpolitakis.pesto.ui.analytics.AnalyticsRoute
import com.victorpolitakis.pesto.ui.analytics.AnalyticsViewModel
import com.victorpolitakis.pesto.ui.apps.AppsRoute
import com.victorpolitakis.pesto.ui.apps.AppsViewModel
import com.victorpolitakis.pesto.ui.assistant.AssistantRoute
import com.victorpolitakis.pesto.ui.dictionary.DictionaryRoute
import com.victorpolitakis.pesto.ui.dictionary.DictionaryViewModel
import com.victorpolitakis.pesto.ui.history.HistoryDetailRoute
import com.victorpolitakis.pesto.ui.history.HistoryRoute
import com.victorpolitakis.pesto.ui.history.HistoryViewModel
import com.victorpolitakis.pesto.ui.home.HomeRoute
import com.victorpolitakis.pesto.ui.profiles.ProfileDetailRoute
import com.victorpolitakis.pesto.ui.profiles.ProfilesRoute
import com.victorpolitakis.pesto.ui.profiles.ProfilesViewModel
import com.victorpolitakis.pesto.ui.search.SearchRoute
import com.victorpolitakis.pesto.ui.settings.SettingsRoute
import com.victorpolitakis.pesto.ui.xiaomi.XiaomiSetupRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The undo of a deletion, in the snackbar of the app (Δ15): it stays when the screen closes. */
fun interface UndoSnackbar {
    fun show(message: String, undo: suspend () -> Unit)
}

/** The four tabs of the bottom bar, in the order of the sketch (Δ20). */
enum class Tab(val route: Any, @param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    HOME(Routes.Home, R.string.tab_home, AppIcons.Home),
    PROFILES(Routes.Profiles, R.string.tab_profiles, AppIcons.Profiles),
    DICTIONARY(Routes.Dictionary, R.string.tab_dictionary, AppIcons.Dictionary),
    HISTORY(Routes.History, R.string.tab_history, AppIcons.History),
}

/**
 * The navigation of the app (Δ10, Δ20): the bottom bar only on the four tabs;
 * the other screens open without it, with «back». [openSettings]: C3 opens a
 * section of Settings (the pairing, Δ24). [destinations]: what each route
 * shows; the JVM tests give placeholders, since they have no Hilt.
 * TODO(X7): the fingerprint (BiometricPrompt, androidx.biometric) before History, HistoryDetail and Search.
 */
@Composable
fun PestoNavHost(
    openSettings: Flow<SettingsSection>,
    onRequest: (Requirement) -> Unit,
    modifier: Modifier = Modifier,
    openXiaomiSetup: Flow<Unit> = emptyFlow(),
    onXiaomiSetupActiveChanged: (Boolean) -> Unit = {},
    onXiaomiSetupFinished: () -> Unit = {},
    onHomeReady: () -> Unit = {},
    navController: NavHostController = rememberNavController(),
    destinations: NavGraphBuilder.(NavHostController, UndoSnackbar) -> Unit = { nav, undo ->
        pestoDestinations(nav, undo, onRequest, onXiaomiSetupActiveChanged, onXiaomiSetupFinished, onHomeReady)
    },
) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val undoLabel = stringResource(R.string.undo)
    val undo = remember(snackbar, scope, undoLabel) {
        UndoSnackbar { message, action ->
            scope.launch {
                val result = snackbar.showSnackbar(message, actionLabel = undoLabel, duration = SnackbarDuration.Short)
                if (result == SnackbarResult.ActionPerformed) action()
            }
        }
    }
    LaunchedEffect(openSettings, navController) {
        // The NavHost is in the content of the Scaffold, composed after this effect starts: wait for its graph.
        navController.currentBackStackEntryFlow.first()
        openSettings.collect { section ->
            navController.navigate(Routes.Settings(section.name)) { launchSingleTop = true }
        }
    }
    LaunchedEffect(openXiaomiSetup, navController) {
        navController.currentBackStackEntryFlow.first()
        openXiaomiSetup.collect {
            navController.navigate(Routes.XiaomiSetup(fromSettings = false)) { launchSingleTop = true }
        }
    }
    val entry by navController.currentBackStackEntryAsState()
    val xiaomiSetupActive = entry?.destination?.hasRoute<Routes.XiaomiSetup>() == true
    LaunchedEffect(entry) {
        if (entry != null) onXiaomiSetupActiveChanged(xiaomiSetupActive)
        // Restored on another screen: there is no Home to wait for.
        if (entry != null && entry?.destination?.hasRoute<Routes.Home>() != true) onHomeReady()
    }
    val current = entry?.destination?.tab()
    Scaffold(
        modifier = modifier,
        bottomBar = { if (current != null) BottomBar(current, onSelect = navController::openTab) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        NavHost(
            navController,
            startDestination = Routes.Home,
            // The keyboard shortens the screens; the window itself never moves (adjustResize).
            modifier = Modifier.padding(padding).consumeWindowInsets(padding).imePadding(),
            enterTransition = { slideIn(SlideDirection.Start) },
            exitTransition = { slideOut(SlideDirection.Start) },
            popEnterTransition = { slideIn(SlideDirection.End) },
            popExitTransition = { slideOut(SlideDirection.End) },
        ) {
            destinations(navController, undo)
        }
    }
}

private const val SLIDE_MS = 220

/** The screens have no background of their own, so both move by the full width and never overlap. */
private typealias ScreenChange = AnimatedContentTransitionScope<NavBackStackEntry>

private fun ScreenChange.slideIn(towards: SlideDirection): EnterTransition =
    if (betweenTabs()) EnterTransition.None else slideIntoContainer(towards, tween(SLIDE_MS))

private fun ScreenChange.slideOut(towards: SlideDirection): ExitTransition =
    if (betweenTabs()) ExitTransition.None else slideOutOfContainer(towards, tween(SLIDE_MS))

private fun ScreenChange.betweenTabs() =
    initialState.destination.tab() != null && targetState.destination.tab() != null

private fun NavDestination.tab(): Tab? =
    Tab.entries.firstOrNull { tab -> hierarchy.any { it.hasRoute(tab.route::class) } }

/** The ViewModel of the activity, shared by [PreloadScreens] and the screen that shows it. */
@Composable
private inline fun <reified VM : ViewModel> activityViewModel(): VM =
    hiltViewModel(LocalActivity.current as ComponentActivity)

/** Loads the lists of the other screens behind the intro, so their first opening is not blank. */
@Composable
fun PreloadScreens() {
    val profiles = activityViewModel<ProfilesViewModel>()
    val dictionary = activityViewModel<DictionaryViewModel>()
    val history = activityViewModel<HistoryViewModel>()
    val analytics = activityViewModel<AnalyticsViewModel>()
    val apps = activityViewModel<AppsViewModel>()
    LaunchedEffect(Unit) {
        launch { profiles.state.first { !it.loading } }
        launch { dictionary.state.first { !it.loading } }
        launch { history.state.first { !it.loading } }
        launch { analytics.state.first { !it.loading } }
        launch { apps.state.first { !it.loading } }
    }
}

/** The real screens, each with its own state. */
fun NavGraphBuilder.pestoDestinations(
    nav: NavHostController,
    undo: UndoSnackbar,
    onRequest: (Requirement) -> Unit,
    onXiaomiSetupActiveChanged: (Boolean) -> Unit = {},
    onXiaomiSetupFinished: () -> Unit = {},
    onHomeReady: () -> Unit = {},
) {
    composable<Routes.Home> {
        HomeRoute(
            onOpenSettings = { nav.navigate(Routes.Settings()) },
            onOpenSearch = { nav.navigate(Routes.Search) },
            onOpenAnalytics = { nav.navigate(Routes.Analytics) },
            onOpenAssistant = { nav.navigate(Routes.Assistant) },
            onOpenApps = { nav.navigate(Routes.Apps) },
            onOpenLanguages = { nav.navigate(Routes.Settings(SettingsSection.LANGUAGES.name)) },
            onOpenHistory = { nav.openTab(Tab.HISTORY) },
            onOpenDictation = { id -> nav.navigate(Routes.HistoryDetail(id)) },
            onReady = onHomeReady,
        )
    }
    composable<Routes.Assistant> {
        AssistantRoute(
            onBack = { nav.popBackStack() },
            onNavigate = { target -> nav.navigateFromAssistant(target) },
            onOpenDictation = { id -> nav.navigate(Routes.HistoryDetail(id)) },
            onOpenPairing = { nav.navigate(Routes.Settings(SettingsSection.BACKEND.name)) },
        )
    }
    composable<Routes.Profiles> {
        ProfilesRoute(
            onOpenProfile = { id -> nav.navigate(Routes.ProfileDetail(id)) },
            viewModel = activityViewModel(),
        )
    }
    composable<Routes.Dictionary> {
        val deleted = stringResource(R.string.term_deleted)
        DictionaryRoute(offerUndo = { restore -> undo.show(deleted, restore) }, viewModel = activityViewModel())
    }
    composable<Routes.History> {
        HistoryRoute(
            onOpenDictation = { id -> nav.navigate(Routes.HistoryDetail(id)) },
            viewModel = activityViewModel(),
        )
    }
    composable<Routes.Settings> { entry ->
        SettingsRoute(
            section = entry.toRoute<Routes.Settings>().section,
            onBack = { nav.popBackStack() },
            onRequest = { req ->
                if (req == Requirement.XIAOMI) {
                    nav.navigate(Routes.XiaomiSetup(fromSettings = true)) { launchSingleTop = true }
                } else {
                    onRequest(req)
                }
            },
        )
    }
    composable<Routes.XiaomiSetup> { entry ->
        val fromSettings = entry.toRoute<Routes.XiaomiSetup>().fromSettings
        XiaomiSetupRoute(
            onOpenAccessibility = { onRequest(Requirement.ACCESSIBILITY) },
            onFinished = {
                onXiaomiSetupActiveChanged(false)
                nav.popBackStack()
                if (!fromSettings) onXiaomiSetupFinished()
            },
        )
    }
    composable<Routes.Search> {
        SearchRoute(onBack = { nav.popBackStack() }, onOpenDictation = { id -> nav.navigate(Routes.HistoryDetail(id)) })
    }
    composable<Routes.Analytics> { AnalyticsRoute(onBack = { nav.popBackStack() }, viewModel = activityViewModel()) }
    composable<Routes.Apps> { AppsRoute(onBack = { nav.popBackStack() }, viewModel = activityViewModel()) }
    composable<Routes.ProfileDetail> { ProfileDetailRoute(onBack = { nav.popBackStack() }) }
    composable<Routes.HistoryDetail> {
        val deleted = stringResource(R.string.history_deleted)
        HistoryDetailRoute(onBack = { nav.popBackStack() }, offerUndo = { restore -> undo.show(deleted, restore) })
    }
}

/** A tab keeps its own back stack, and the start (Home) stays under the others. */
fun NavHostController.openTab(tab: Tab) = navigate(tab.route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

/** Opens a validated [NavigationTarget] enum from the Assistant. */
fun NavHostController.navigateFromAssistant(target: NavigationTarget) {
    when (target.destination) {
        AssistantDestination.HOME -> {
            popBackStack(Routes.Assistant, inclusive = true)
            openTab(Tab.HOME)
        }
        AssistantDestination.PROFILES -> {
            popBackStack(Routes.Assistant, inclusive = true)
            openTab(Tab.PROFILES)
        }
        AssistantDestination.DICTIONARY -> {
            popBackStack(Routes.Assistant, inclusive = true)
            openTab(Tab.DICTIONARY)
        }
        AssistantDestination.HISTORY -> {
            popBackStack(Routes.Assistant, inclusive = true)
            openTab(Tab.HISTORY)
        }
        AssistantDestination.SEARCH -> navigate(Routes.Search)
        AssistantDestination.ANALYTICS -> navigate(Routes.Analytics)
        AssistantDestination.APPS -> navigate(Routes.Apps)
        AssistantDestination.SETTINGS -> navigate(Routes.Settings())
        AssistantDestination.SETTINGS_LANGUAGES -> navigate(Routes.Settings(SettingsSection.LANGUAGES.name))
        AssistantDestination.SETTINGS_PROFILE -> navigate(Routes.Settings(SettingsSection.PROFILE.name))
        AssistantDestination.SETTINGS_OFFLINE -> navigate(Routes.Settings(SettingsSection.OFFLINE.name))
        AssistantDestination.SETTINGS_PERMISSIONS -> navigate(Routes.Settings(SettingsSection.PERMISSIONS.name))
        AssistantDestination.SETTINGS_OVERLAY -> navigate(Routes.Settings(SettingsSection.OVERLAY.name))
        AssistantDestination.SETTINGS_XIAOMI -> navigate(Routes.Settings(SettingsSection.XIAOMI.name))
        AssistantDestination.SETTINGS_BACKEND -> navigate(Routes.Settings(SettingsSection.BACKEND.name))
        AssistantDestination.SETTINGS_PRIVACY -> navigate(Routes.Settings(SettingsSection.PRIVACY.name))
        AssistantDestination.SETTINGS_ABOUT -> navigate(Routes.Settings(SettingsSection.ABOUT.name))
        AssistantDestination.PROFILE_DETAIL -> target.profileId?.let { navigate(Routes.ProfileDetail(it)) } ?: run {
            popBackStack(Routes.Assistant, inclusive = true)
            openTab(Tab.PROFILES)
        }
    }
}

@Composable
private fun BottomBar(current: Tab, onSelect: (Tab) -> Unit, modifier: Modifier = Modifier) {
    NavigationBar(modifier.testTag("bottom_bar")) {
        Tab.entries.forEach { tab ->
            NavigationBarItem(
                selected = tab == current,
                onClick = { onSelect(tab) },
                icon = { Icon(painterResource(tab.icon), contentDescription = null) },
                label = { Text(stringResource(tab.label)) },
                modifier = Modifier.testTag("tab_${tab.name.lowercase()}"),
            )
        }
    }
}
