package com.victorpolitakis.pesto.notifdismiss

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.nav.SettingsSection
import com.victorpolitakis.pesto.permissions.Requirement
import com.victorpolitakis.pesto.ui.assertAccessible
import com.victorpolitakis.pesto.ui.assertLayout
import com.victorpolitakis.pesto.ui.settings.RequirementStatus
import com.victorpolitakis.pesto.ui.settings.SettingsActions
import com.victorpolitakis.pesto.ui.settings.SettingsScreen
import com.victorpolitakis.pesto.ui.settings.SettingsState
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationSettingsRowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val baseState = SettingsState(
        permissions = listOf(
            RequirementStatus(Requirement.MICROPHONE, granted = true),
            RequirementStatus(Requirement.ACCESSIBILITY, granted = true),
            RequirementStatus(Requirement.BATTERY, granted = true),
        ),
        loading = false,
    )

    @Test
    fun `row is off by default, explains notification access plainly, and opens settings on tap`() {
        var opens = 0
        rule.setContent {
            PestoTheme {
                SettingsScreen(
                    state = baseState,
                    section = SettingsSection.PERMISSIONS,
                    code = "",
                    onCodeChange = {},
                    actions = SettingsActions(onOpenNotificationAccess = { opens++ }),
                    onBack = {},
                )
            }
        }
        rule.onNodeWithTag("notification_access")
            .assertIsDisplayed()
            .assertTextContains("Κλειστό από προεπιλογή", substring = true)
            .assertTextContains("πρόσβαση ειδοποιήσεων", substring = true)
        rule.onNodeWithTag("open_notification_access").performClick()
        assertEquals(1, opens)
        rule.assertLayout()
        rule.assertAccessible()
    }

    @Test
    fun `row shows enabled status and keeps Open button so the user can turn it off`() {
        var opens = 0
        rule.setContent {
            PestoTheme {
                SettingsScreen(
                    state = baseState.copy(notificationAccessEnabled = true),
                    section = SettingsSection.PERMISSIONS,
                    code = "",
                    onCodeChange = {},
                    actions = SettingsActions(onOpenNotificationAccess = { opens++ }),
                    onBack = {},
                )
            }
        }
        rule.onNodeWithTag("notification_access")
            .assertIsDisplayed()
            .assertTextContains("Ενεργό", substring = true)
        rule.onNodeWithTag("open_notification_access").performClick()
        assertEquals(1, opens)
    }
}
