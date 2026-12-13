package com.victorpolitakis.pesto.ui.xiaomi

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.permissions.HyperOsKillKind
import com.victorpolitakis.pesto.permissions.HyperOsStep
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
        onOpenSettings = { calls += "open" },
        onOpenAutostartList = { calls += "autostart_list" },
        onConfirmStep = { calls += "confirm" },
        onSkipStep = { calls += "skip" },
        onPreviousStep = { calls += "previous" },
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
    fun `step 1 shows lock-screen memory instructions, self-confirm honesty note, and fires actions`() {
        show(XiaomiSetupState(stepIndex = 0, step = HyperOsStep.LOCK_SCREEN_CLEAN, loading = false))

        rule.onNodeWithTag("xiaomi_step_counter").assertTextContains("Βήμα 1 από 3")
        rule.onNodeWithTag("xiaomi_step_progress").assertContentDescriptionEquals("Βήμα 1 από 3")
        rule.onNodeWithTag("xiaomi_step_title").assertTextContains("Μην καθαρίζεις τη μνήμη στο κλείδωμα")
        rule.onNodeWithTag("xiaomi_self_confirm_note").assertTextContains("δεν μπορεί να ελέγξει", substring = true)
        rule.onNodeWithTag("xiaomi_kill_banner").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_previous").assertDoesNotExist()
        rule.onNodeWithTag("xiaomi_open_autostart_list").assertDoesNotExist()

        rule.onNodeWithTag("xiaomi_open_settings").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_confirm").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_skip").performScrollTo().performClick()
        rule.onNodeWithTag("back").performClick()

        assertEquals(listOf("open", "confirm", "skip", "close"), calls)
    }

    @Test
    fun `step 2 shows optional Autostart list button when resolvable and previous step button`() {
        show(
            XiaomiSetupState(
                stepIndex = 1,
                step = HyperOsStep.AUTOSTART_BATTERY,
                settingsOpenedForStep = true,
                canOpenAutostartList = true,
                loading = false,
            ),
        )

        rule.onNodeWithTag("xiaomi_step_counter").assertTextContains("Βήμα 2 από 3")
        rule.onNodeWithTag("xiaomi_open_settings").assertTextContains("Άνοιγμα ρυθμίσεων ξανά")
        rule.onNodeWithTag("xiaomi_open_autostart_list").performScrollTo().performClick()
        rule.onNodeWithTag("xiaomi_previous").performScrollTo().performClick()

        assertEquals(listOf("autostart_list", "previous"), calls)
    }

    @Test
    fun `step 3 shows finish wording, kill recovery banner and fallback note when active`() {
        show(
            XiaomiSetupState(
                stepIndex = 2,
                step = HyperOsStep.LOCK_IN_RECENTS,
                showFallbackDirections = true,
                killKind = HyperOsKillKind.LOCK_SCREEN_CLEAN,
                loading = false,
            ),
        )

        rule.onNodeWithTag("xiaomi_kill_banner").assertIsDisplayed().assertTextContains("κλείδωσε η οθόνη", substring = true)
        rule.onNodeWithTag("xiaomi_fallback_note").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("xiaomi_confirm").performScrollTo().assertTextContains("Έγινε — Τέλος")
    }

    @Test
    fun `levels 2 and 3 - layout and accessibility pass across steps in Greek`() {
        show(
            XiaomiSetupState(
                stepIndex = 0,
                step = HyperOsStep.LOCK_SCREEN_CLEAN,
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
                stepIndex = 1,
                step = HyperOsStep.AUTOSTART_BATTERY,
                settingsOpenedForStep = true,
                showFallbackDirections = true,
                canOpenAutostartList = true,
                killKind = HyperOsKillKind.FORCE_STOP,
                loading = false,
            ),
            fontScale = 1.8f,
        )
        rule.assertLayout()
        rule.assertAccessible()
        rule.onNodeWithTag("xiaomi_skip").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("skip"), calls)
    }
}
