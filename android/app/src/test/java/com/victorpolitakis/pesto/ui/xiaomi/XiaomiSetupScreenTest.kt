package com.victorpolitakis.pesto.ui.xiaomi

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.permissions.HyperOsKillKind
import com.victorpolitakis.pesto.ui.assertAccessible
import com.victorpolitakis.pesto.ui.assertLayout
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class XiaomiSetupScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val calls = mutableListOf<String>()

    private val actions = XiaomiSetupActions(
        onOpenAccessibility = { calls += "accessibility" },
        onOpenSettings = { calls += "open" },
        onOpenAutostartList = { calls += "autostart_list" },
        onConfirm = { calls += "confirm" },
        onSkip = { calls += "skip" },
        onClose = { calls += "close" },
    )

    private fun show(state: XiaomiSetupState, fontScale: Float = 1f) {
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale)) {
                PestoTheme {
                    XiaomiSetupScreen(state = state, actions = actions)
                }
            }
        }
    }

    @Test
    fun `normal onboarding shows single Autostart and battery screen without step counter or recents tip`() {
        show(XiaomiSetupState(canOpenAutostartList = true, loading = false))

        rule.onNodeWithTag("xiaomi_step_counter").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_step_progress").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_previous").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_kill_banner").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_open_accessibility").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_recents_tip").assertDoesNotExist()

        rule.onNodeWithTag("xiaomi_step_title").assertTextContains("Αυτόματη εκκίνηση και μπαταρία")
        rule.onNodeWithTag("xiaomi_step_what").assertTextContains("Χωρίς περιορισμούς", substring = true)
        rule.onNodeWithTag("xiaomi_self_confirm_note").assertTextContains("δεν μπορεί να ελέγξει", substring = true)

        rule.onNodeWithTag("xiaomi_open_settings").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_open_autostart_list").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_confirm").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_skip").performScrollTo().performClick()
        rule.onNodeWithTag("back").performClick()

        assertEquals(listOf("open", "autostart_list", "confirm", "skip", "close"), calls)
    }

    @Test
    fun `opened settings state promotes confirm button and shows reopen label`() {
        show(XiaomiSetupState(settingsOpened = true, loading = false))

        rule.onNodeWithTag("xiaomi_confirm").assertTextContains("Έγινε")
        rule.onNodeWithTag("xiaomi_open_settings").assertTextContains("Άνοιγμα ρυθμίσεων ξανά")
        rule.onNodeWithTag("xiaomi_open_autostart_list").assertDoesNotExist()
    }

    @Test
    fun `recovery mode shows kill banner, direct accessibility button, Autostart check, and optional tip`() {
        show(
            XiaomiSetupState(
                showFallbackDirections = true,
                killKind = HyperOsKillKind.LOCK_SCREEN_CLEAN,
                loading = false,
            ),
        )

        rule.onNodeWithTag("xiaomi_kill_banner").assertIsDisplayed().assertTextContains("κλείδωσε η οθόνη", substring = true)
        rule.onNodeWithTag("xiaomi_open_accessibility").assertIsDisplayed().performClick()
        rule.onNodeWithTag("xiaomi_step_card_autostart_battery").assertExists()
        rule.onNodeWithTag("xiaomi_fallback_note").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("xiaomi_recents_tip")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("Αν αυτό συνεχίζει να συμβαίνει", substring = true)

        assertEquals(listOf("accessibility"), calls)
    }

    @Test
    fun `levels 2 and 3 - layout and accessibility pass in normal mode in Greek`() {
        show(XiaomiSetupState(canOpenAutostartList = true, loading = false))
        rule.assertLayout()
        rule.assertAccessible()
    }

    @Test
    fun `levels 2 and 3 - layout and accessibility pass in recovery mode in Greek`() {
        show(
            XiaomiSetupState(
                showFallbackDirections = true,
                killKind = HyperOsKillKind.SWIPE_UP_CLEAN,
                loading = false,
            ),
        )
        rule.assertLayout()
        rule.assertAccessible()
    }

    @Test
    fun `large font size scrolls cleanly to every control and passes layout and accessibility`() {
        show(
            XiaomiSetupState(
                settingsOpened = true,
                showFallbackDirections = true,
                canOpenAutostartList = true,
                killKind = HyperOsKillKind.FORCE_STOP,
                loading = false,
            ),
            fontScale = 1.8f,
        )
        rule.assertLayout()
        rule.assertAccessible()
        rule.onNodeWithTag("xiaomi_recents_tip").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("xiaomi_skip").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("skip"), calls)
    }
}
