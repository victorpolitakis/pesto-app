package com.victorpolitakis.pesto.nav

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.protocol.AssistantDestination
import com.victorpolitakis.pesto.protocol.NavigationTarget
import com.victorpolitakis.pesto.ui.assertAccessible
import com.victorpolitakis.pesto.ui.assertLayout
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** The bottom bar, the routes (Δ20) and the undo snackbar (Δ15), with placeholders in place of the screens (no Hilt here). */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NavigationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController
    private var restored = 0

    private fun show(openSettings: Flow<SettingsSection> = emptyFlow()) {
        rule.setContent {
            PestoTheme {
                nav = rememberNavController()
                PestoNavHost(openSettings, onRequest = {}, navController = nav) { controller, undo -> placeholders(controller, undo) }
            }
        }
    }

    /** A screen in a line, as big as a finger, so the bar can be checked at levels 2 and 3. */
    @Composable
    private fun Placeholder(tag: String, onClick: () -> Unit = {}) {
        Text(tag, Modifier.testTag(tag).clickable(onClick = onClick).sizeIn(minWidth = 48.dp, minHeight = 48.dp))
    }

    private fun NavGraphBuilder.placeholders(controller: NavHostController, undo: UndoSnackbar) {
        composable<Routes.Home> { Placeholder("route_home") { controller.navigate(Routes.Analytics) } }
        composable<Routes.Profiles> { Placeholder("route_profiles") { controller.navigate(Routes.ProfileDetail("mail")) } }
        composable<Routes.Dictionary> { Placeholder("route_dictionary") }
        composable<Routes.History> { Placeholder("route_history") { controller.navigate(Routes.HistoryDetail(7)) } }
        composable<Routes.Settings> { Placeholder("route_settings") }
        composable<Routes.Search> { Placeholder("route_search") }
        composable<Routes.Analytics> { Placeholder("route_analytics") }
        composable<Routes.Apps> { Placeholder("route_apps") }
        composable<Routes.Assistant> { Placeholder("route_assistant") }
        composable<Routes.ProfileDetail> { Placeholder("route_profile_detail") }
        composable<Routes.HistoryDetail> {
            // As the real screen: it closes, and the snackbar of the app offers the undo.
            Placeholder("route_history_detail") {
                controller.popBackStack()
                undo.show("deleted") { restored++ }
            }
        }
        composable<Routes.XiaomiSetup> { Placeholder("route_xiaomi_setup") }
    }

    @Test
    fun `the app starts on Home, with the bottom bar`() {
        show()
        rule.onNodeWithTag("route_home").assertIsDisplayed()
        rule.onNodeWithTag("bottom_bar").assertIsDisplayed()
        rule.onNodeWithTag("tab_home").assertIsSelected()
    }

    @Test
    fun `the four tabs open their screens`() {
        show()
        for (tab in listOf("profiles", "dictionary", "history", "home")) {
            rule.onNodeWithTag("tab_$tab").performClick()
            rule.onNodeWithTag("route_$tab").assertIsDisplayed()
            rule.onNodeWithTag("tab_$tab").assertIsSelected()
        }
    }

    @Test
    fun `the screens off the tabs have no bottom bar, and back returns`() {
        show()
        rule.onNodeWithTag("route_home").performClick()
        rule.onNodeWithTag("route_analytics").assertIsDisplayed()
        rule.onNodeWithTag("bottom_bar").assertDoesNotExist()

        rule.runOnUiThread { nav.popBackStack() }
        rule.onNodeWithTag("route_home").assertIsDisplayed()
        rule.onNodeWithTag("bottom_bar").assertIsDisplayed()
    }

    @Test
    fun `a detail opens from its tab, with its argument`() {
        show()
        rule.onNodeWithTag("tab_history").performClick()
        rule.onNodeWithTag("route_history").performClick()
        rule.onNodeWithTag("route_history_detail").assertIsDisplayed()
        rule.runOnIdle { assertEquals(7L, nav.currentBackStackEntry!!.toRoute<Routes.HistoryDetail>().id) }
        rule.onNodeWithTag("bottom_bar").assertDoesNotExist()
    }

    @Test
    fun `a deletion is undone from the snackbar, after its screen closed`() {
        show()
        rule.onNodeWithTag("tab_history").performClick()
        rule.onNodeWithTag("route_history").performClick()
        rule.onNodeWithTag("route_history_detail").performClick()
        rule.onNodeWithTag("route_history").assertIsDisplayed()
        rule.onNodeWithText("deleted").assertIsDisplayed()
        rule.onNodeWithText("Αναίρεση").performClick()
        rule.runOnIdle { assertEquals(1, restored) }
        rule.onNodeWithText("deleted").assertDoesNotExist()
    }

    @Test
    fun `without the undo, the deletion stays`() {
        show()
        rule.onNodeWithTag("tab_history").performClick()
        rule.onNodeWithTag("route_history").performClick()
        rule.onNodeWithTag("route_history_detail").performClick()
        rule.mainClock.advanceTimeBy(10_000)
        rule.onNodeWithText("deleted").assertDoesNotExist()
        rule.runOnIdle { assertEquals(0, restored) }
    }

    @Test
    fun `levels 2 and 3 - the bottom bar`() {
        show()
        rule.assertLayout()
        rule.assertAccessible()
    }

    @Test
    fun `C3 opens the backend section of Settings for the pairing`() {
        show(openSettings = flowOf(SettingsSection.BACKEND))
        rule.onNodeWithTag("route_settings").assertIsDisplayed()
        rule.runOnIdle {
            assertTrue(nav.currentDestination!!.hasRoute<Routes.Settings>())
            assertEquals("BACKEND", nav.currentBackStackEntry!!.toRoute<Routes.Settings>().section)
        }
    }

    @Test
    fun `Assistant opens without the bottom bar, and navigateFromAssistant routes every destination`() {
        show()
        rule.runOnUiThread { nav.navigate(Routes.Assistant) }
        rule.onNodeWithTag("route_assistant").assertIsDisplayed()
        rule.onNodeWithTag("bottom_bar").assertDoesNotExist()

        val expectedTags = mapOf(
            AssistantDestination.HOME to "route_home",
            AssistantDestination.PROFILES to "route_profiles",
            AssistantDestination.DICTIONARY to "route_dictionary",
            AssistantDestination.HISTORY to "route_history",
            AssistantDestination.SEARCH to "route_search",
            AssistantDestination.ANALYTICS to "route_analytics",
            AssistantDestination.APPS to "route_apps",
            AssistantDestination.SETTINGS to "route_settings",
            AssistantDestination.SETTINGS_LANGUAGES to "route_settings",
            AssistantDestination.SETTINGS_PROFILE to "route_settings",
            AssistantDestination.SETTINGS_OFFLINE to "route_settings",
            AssistantDestination.SETTINGS_PERMISSIONS to "route_settings",
            AssistantDestination.SETTINGS_OVERLAY to "route_settings",
            AssistantDestination.SETTINGS_XIAOMI to "route_settings",
            AssistantDestination.SETTINGS_BACKEND to "route_settings",
            AssistantDestination.SETTINGS_PRIVACY to "route_settings",
            AssistantDestination.SETTINGS_ABOUT to "route_settings",
            AssistantDestination.PROFILE_DETAIL to "route_profile_detail",
        )
        assertEquals(AssistantDestination.entries.toSet(), expectedTags.keys)

        for ((dest, routeTag) in expectedTags) {
            val target = if (dest == AssistantDestination.PROFILE_DETAIL) {
                NavigationTarget(dest, profileId = "mail")
            } else {
                NavigationTarget(dest)
            }
            rule.runOnUiThread { nav.navigateFromAssistant(target) }
            rule.onNodeWithTag(routeTag).assertIsDisplayed()
        }

        // PROFILE_DETAIL without profileId falls back cleanly to PROFILES tab.
        rule.runOnUiThread { nav.navigateFromAssistant(NavigationTarget(AssistantDestination.PROFILE_DETAIL)) }
        rule.onNodeWithTag("route_profiles").assertIsDisplayed()
    }

    @Test
    fun `C3 opens XiaomiSetup without the bottom bar and reports active state`() {
        val activeStates = mutableListOf<Boolean>()
        rule.setContent {
            PestoTheme {
                nav = rememberNavController()
                PestoNavHost(
                    openSettings = emptyFlow(),
                    onRequest = {},
                    openXiaomiSetup = flowOf(Unit),
                    onXiaomiSetupActiveChanged = { activeStates += it },
                    navController = nav,
                ) { controller, undo -> placeholders(controller, undo) }
            }
        }
        rule.onNodeWithTag("route_xiaomi_setup").assertIsDisplayed()
        rule.onNodeWithTag("bottom_bar").assertDoesNotExist()
        rule.runOnIdle { assertTrue(activeStates.last()) }

        rule.runOnUiThread { nav.popBackStack() }
        rule.onNodeWithTag("route_home").assertIsDisplayed()
        rule.runOnIdle { assertTrue(!activeStates.last()) }
    }
}
