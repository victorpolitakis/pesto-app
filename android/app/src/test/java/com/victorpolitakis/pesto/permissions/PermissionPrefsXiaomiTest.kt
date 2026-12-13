package com.victorpolitakis.pesto.permissions

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PermissionPrefsXiaomiTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private fun openPrefs(file: File): Pair<PermissionPrefs, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        return PermissionPrefs(store) to scope
    }

    @Test
    fun `users who passed the legacy xiaomi_shown flag still see the new v2 steps once`() = runTest {
        val file = File(tempFolder.root, "legacy.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            store.edit { it[booleanPreferencesKey("xiaomi_shown")] = true }
            val prefs = PermissionPrefs(store)

            assertFalse("legacy xiaomi_shown must not satisfy v2 onboarding", prefs.isXiaomiSetupDone())

            prefs.confirmXiaomiStep(HyperOsStep.LOCK_SCREEN_CLEAN, nextIndex = 1)
            assertFalse(prefs.isXiaomiSetupDone())
            prefs.confirmXiaomiStep(HyperOsStep.AUTOSTART_BATTERY, nextIndex = 2)
            assertFalse(prefs.isXiaomiSetupDone())
            prefs.confirmXiaomiStep(HyperOsStep.LOCK_IN_RECENTS, nextIndex = null)

            assertTrue(prefs.isXiaomiSetupDone())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `step progress and opened-settings state survive simulated process death`() = runTest {
        val file = File(tempFolder.root, "process_death.preferences_pb")

        // Process 1: user completes step 1 and opens settings on step 2, then process dies.
        val (prefs1, scope1) = openPrefs(file)
        prefs1.confirmXiaomiStep(HyperOsStep.LOCK_SCREEN_CLEAN, nextIndex = 1)
        prefs1.markXiaomiSettingsOpened(HyperOsStep.AUTOSTART_BATTERY)
        assertEquals(1, prefs1.xiaomiProgress.first().stepIndex)
        scope1.cancel()

        // Process 2: fresh DataStore reading the same file resumes at step 2 with settings-opened preserved.
        val (prefs2, scope2) = openPrefs(file)
        try {
            val restored = prefs2.xiaomiProgress.first()
            assertFalse(restored.isOnboardingDone)
            assertEquals(1, restored.stepIndex)
            assertEquals(setOf(HyperOsStep.LOCK_SCREEN_CLEAN), restored.confirmedSteps)
            assertEquals(setOf(HyperOsStep.AUTOSTART_BATTERY), restored.settingsOpenedSteps)
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun `skip advances through steps, dismiss resumes where left off, and Settings reopen starts at step 1`() = runTest {
        val file = File(tempFolder.root, "skip_resume.preferences_pb")
        val (prefs, scope) = openPrefs(file)
        try {
            // Skip step 1 -> step 2, then dismiss without finishing.
            prefs.skipXiaomiStep(nextIndex = 1)
            prefs.dismissXiaomiSetup()
            assertEquals(1, prefs.xiaomiProgress.first().stepIndex)
            assertFalse(prefs.isXiaomiSetupDone())

            // Resume at step 2, skip step 2 and step 3 -> onboarding done.
            prefs.skipXiaomiStep(nextIndex = 2)
            prefs.skipXiaomiStep(nextIndex = null)
            assertTrue(prefs.isXiaomiSetupDone())

            // Reopening from Settings after completion resets to step 0 while keeping onboarding done.
            prefs.setXiaomiStepIndex(2)
            prefs.prepareXiaomiFromSettings()
            val afterSettingsOpen = prefs.xiaomiProgress.first()
            assertEquals(0, afterSettingsOpen.stepIndex)
            assertTrue(afterSettingsOpen.isOnboardingDone)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `kill recovery triggers once per exit event, survives process death, and does not nag after dismiss`() = runTest {
        val file = File(tempFolder.root, "kill_recovery.preferences_pb")
        val event1 = HyperOsKillEvent(HyperOsKillKind.LOCK_SCREEN_CLEAN, timestamp = 50_000L, reason = 10, description = "LockScreenClean")

        val (prefs1, scope1) = openPrefs(file)
        prefs1.confirmXiaomiStep(HyperOsStep.LOCK_IN_RECENTS, nextIndex = null)
        assertTrue(prefs1.isXiaomiSetupDone())
        prefs1.setAccessibilityEverGranted()
        prefs1.beginKillRecovery(event1)
        prefs1.setXiaomiStepIndex(1)
        scope1.cancel()

        // After process death, recovery banner and step index are still active.
        val (prefs2, scope2) = openPrefs(file)
        try {
            val restored = prefs2.xiaomiProgress.first()
            assertFalse(restored.isOnboardingDone)
            assertTrue(restored.recoveryActive)
            assertEquals(HyperOsKillKind.LOCK_SCREEN_CLEAN, restored.recoveryKind)
            assertEquals(1, restored.stepIndex)
            assertEquals(50_000L, prefs2.lastHandledKillTimestamp())

            // Same exit event cannot trigger a second recovery.
            assertNull(
                shouldTriggerKillRecovery(
                    isXiaomi = true,
                    accessibilityEverGranted = prefs2.wasAccessibilityEverGranted(),
                    accessibilityStatus = AccessibilityStatus.DISABLED,
                    lastKill = event1,
                    lastHandledKillTimestamp = prefs2.lastHandledKillTimestamp(),
                ),
            )

            // Dismissing clears the recovery prompt so onboarding is done again.
            prefs2.dismissXiaomiSetup()
            val dismissed = prefs2.xiaomiProgress.first()
            assertTrue(dismissed.isOnboardingDone)
            assertFalse(dismissed.recoveryActive)
            assertNull(dismissed.recoveryKind)
            assertEquals(50_000L, prefs2.lastHandledKillTimestamp())
        } finally {
            scope2.cancel()
        }
    }
}
