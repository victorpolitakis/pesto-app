package com.victorpolitakis.pesto.permissions

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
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
    fun `single step is shown once for fresh and legacy xiaomi_shown users, then not asked again`() = runTest {
        val file = File(tempFolder.root, "legacy.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            store.edit { it[booleanPreferencesKey("xiaomi_shown")] = true }
            val prefs = PermissionPrefs(store)

            assertFalse("legacy xiaomi_shown must show guided Autostart step once", prefs.isXiaomiSetupDone())

            prefs.confirmXiaomiSetup()
            assertTrue(prefs.isXiaomiSetupDone())
            assertEquals(setOf(HyperOsStep.AUTOSTART_BATTERY), prefs.xiaomiProgress.first().confirmedSteps)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `users who already completed or skipped the three-step version are not asked again`() = runTest {
        val completedFile = File(tempFolder.root, "v2_completed.preferences_pb")
        val skippedFile = File(tempFolder.root, "v2_skipped.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val completedStore = PreferenceDataStoreFactory.create(scope = scope1) { completedFile }
            completedStore.edit {
                it[intPreferencesKey("xiaomi_setup_version")] = 2
                it[booleanPreferencesKey("xiaomi_shown")] = true
                it[stringSetPreferencesKey("xiaomi_confirmed_steps")] =
                    setOf("lock_screen_clean", "autostart_battery", "lock_in_recents")
            }
            val completedPrefs = PermissionPrefs(completedStore)
            assertTrue(completedPrefs.isXiaomiSetupDone())
            val completedProgress = completedPrefs.xiaomiProgress.first()
            assertTrue(completedProgress.isOnboardingDone)
            assertEquals(setOf(HyperOsStep.AUTOSTART_BATTERY), completedProgress.confirmedSteps)

            val skippedStore = PreferenceDataStoreFactory.create(scope = scope2) { skippedFile }
            skippedStore.edit {
                it[intPreferencesKey("xiaomi_setup_version")] = 2
                it[booleanPreferencesKey("xiaomi_shown")] = true
            }
            val skippedPrefs = PermissionPrefs(skippedStore)
            assertTrue(skippedPrefs.isXiaomiSetupDone())
            assertTrue(skippedPrefs.xiaomiProgress.first().isOnboardingDone)
        } finally {
            scope1.cancel()
            scope2.cancel()
        }
    }

    @Test
    fun `mid-flow users from each old step migrate to valid state and ignore removed step ids`() = runTest {
        val cases = listOf(
            // Old step 0 (lock_screen_clean): opened settings on step 0, not confirmed yet.
            Triple(0, emptySet<String>(), setOf("lock_screen_clean")) to false,
            // Old step 1 (autostart_battery): confirmed step 0, opened settings on step 1.
            Triple(1, setOf("lock_screen_clean"), setOf("lock_screen_clean", "autostart_battery")) to true,
            // Old step 2 (lock_in_recents): confirmed steps 0 & 1, opened settings on step 2.
            Triple(2, setOf("lock_screen_clean", "autostart_battery"), setOf("lock_in_recents")) to false,
        )

        cases.forEachIndexed { idx, (seed, expectAutostartOpened) ->
            val (oldIndex, oldConfirmed, oldOpened) = seed
            val file = File(tempFolder.root, "midflow_$idx.preferences_pb")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            try {
                store.edit {
                    it[intPreferencesKey("xiaomi_step_index")] = oldIndex
                    it[stringSetPreferencesKey("xiaomi_confirmed_steps")] = oldConfirmed
                    it[stringSetPreferencesKey("xiaomi_settings_opened_steps")] = oldOpened
                }
                val prefs = PermissionPrefs(store)
                val progress = prefs.xiaomiProgress.first()

                assertFalse("mid-flow user at old index $oldIndex still finishes onboarding", progress.isOnboardingDone)
                assertEquals(expectAutostartOpened, progress.settingsOpened)
                // Removed step ids ("lock_screen_clean", "lock_in_recents") are ignored safely.
                assertTrue(progress.confirmedSteps.all { it == HyperOsStep.AUTOSTART_BATTERY })
                assertTrue(progress.settingsOpenedSteps.all { it == HyperOsStep.AUTOSTART_BATTERY })

                prefs.confirmXiaomiSetup()
                assertTrue(prefs.isXiaomiSetupDone())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `opened-settings state survives simulated process death`() = runTest {
        val file = File(tempFolder.root, "process_death.preferences_pb")

        // Process 1: user opens App info, then process dies before confirming.
        val (prefs1, scope1) = openPrefs(file)
        prefs1.markXiaomiSettingsOpened()
        assertTrue(prefs1.xiaomiProgress.first().settingsOpened)
        scope1.cancel()

        // Process 2: fresh DataStore reading the same file preserves opened-settings state.
        val (prefs2, scope2) = openPrefs(file)
        try {
            val restored = prefs2.xiaomiProgress.first()
            assertFalse(restored.isOnboardingDone)
            assertTrue(restored.settingsOpened)
            assertEquals(setOf(HyperOsStep.AUTOSTART_BATTERY), restored.settingsOpenedSteps)
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun `skip completes setup, dismiss keeps onboarding pending, and Settings reopen stays clean`() = runTest {
        val file = File(tempFolder.root, "skip_resume.preferences_pb")
        val (prefs, scope) = openPrefs(file)
        try {
            // Dismissing without finishing leaves onboarding pending.
            prefs.markXiaomiSettingsOpened()
            prefs.dismissXiaomiSetup()
            assertFalse(prefs.isXiaomiSetupDone())
            assertTrue(prefs.xiaomiProgress.first().settingsOpened)

            // Skipping finishes single-step onboarding.
            prefs.skipXiaomiSetup()
            assertTrue(prefs.isXiaomiSetupDone())

            // Reopening from Settings after completion resets opened-settings state while keeping onboarding done.
            prefs.markXiaomiSettingsOpened()
            prefs.prepareXiaomiFromSettings()
            val afterSettingsOpen = prefs.xiaomiProgress.first()
            assertFalse(afterSettingsOpen.settingsOpened)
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
        prefs1.confirmXiaomiSetup()
        assertTrue(prefs1.isXiaomiSetupDone())
        prefs1.setAccessibilityEverGranted()
        prefs1.beginKillRecovery(event1)
        scope1.cancel()

        // After process death, recovery banner is still active.
        val (prefs2, scope2) = openPrefs(file)
        try {
            val restored = prefs2.xiaomiProgress.first()
            assertFalse(restored.isOnboardingDone)
            assertTrue(restored.recoveryActive)
            assertEquals(HyperOsKillKind.LOCK_SCREEN_CLEAN, restored.recoveryKind)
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
