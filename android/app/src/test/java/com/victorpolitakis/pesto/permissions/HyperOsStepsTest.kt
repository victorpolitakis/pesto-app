package com.victorpolitakis.pesto.permissions

import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HyperOsStepsTest {
    private val pkg = "com.victorpolitakis.pesto"

    @Test
    fun `isXiaomiFamily matches Xiaomi, Redmi and POCO only`() {
        assertTrue(isXiaomiFamily(manufacturer = "Xiaomi", brand = "POCO"))
        assertTrue(isXiaomiFamily(manufacturer = "Xiaomi", brand = "Redmi"))
        assertTrue(isXiaomiFamily(manufacturer = "xiaomi", brand = "xiaomi"))
        assertTrue(isXiaomiFamily(manufacturer = "unknown", brand = "Redmi"))
        assertTrue(isXiaomiFamily(manufacturer = "unknown", brand = "poco"))

        assertFalse(isXiaomiFamily(manufacturer = "Google", brand = "google"))
        assertFalse(isXiaomiFamily(manufacturer = "samsung", brand = "samsung"))
        assertFalse(isXiaomiFamily(manufacturer = "OnePlus", brand = "OnePlus"))
    }

    @Test
    fun `no HyperOS step claims public API detectability`() {
        assertEquals(
            listOf(HyperOsStep.LOCK_SCREEN_CLEAN, HyperOsStep.AUTOSTART_BATTERY, HyperOsStep.LOCK_IN_RECENTS),
            HyperOsStep.entries,
        )
        assertTrue(HyperOsStep.entries.none { it.isDetectable })
    }

    @Test
    fun `openCandidates launches first resolvable target`() {
        val launched = mutableListOf<String?>()
        val outcome = HyperOsSettingsIntents.openCandidates(
            candidates = HyperOsSettingsIntents.candidatesFor(HyperOsStep.LOCK_SCREEN_CLEAN, pkg),
            isResolvable = { it.action == HyperOsSettingsIntents.ACTION_POWER_SETTINGS },
            launch = { launched += it.action },
        )
        assertEquals(OpenSettingsOutcome.OPENED_TARGET, outcome)
        assertEquals(listOf(HyperOsSettingsIntents.ACTION_POWER_SETTINGS), launched)
    }

    @Test
    fun `openCandidates falls back to App info when MIUI actions are missing or throw`() {
        val attempts = mutableListOf<String?>()
        val errors = mutableListOf<String?>()
        val outcome = HyperOsSettingsIntents.openCandidates(
            candidates = HyperOsSettingsIntents.candidatesFor(HyperOsStep.LOCK_SCREEN_CLEAN, pkg),
            isResolvable = { intent ->
                // POWER_SETTINGS missing, POWER_BATTERY throws SecurityException, POWER_USAGE_SUMMARY throws ActivityNotFoundException,
                // SECURITY_CENTER missing, App info succeeds.
                intent.action != HyperOsSettingsIntents.ACTION_POWER_SETTINGS &&
                    intent.action != HyperOsSettingsIntents.ACTION_SECURITY_CENTER
            },
            launch = { intent ->
                attempts += intent.action
                when (intent.action) {
                    HyperOsSettingsIntents.ACTION_POWER_BATTERY -> throw SecurityException("not exported")
                    Intent.ACTION_POWER_USAGE_SUMMARY -> throw ActivityNotFoundException("gone")
                }
            },
            onAttemptFailed = { action, _ -> errors += action },
        )
        assertEquals(OpenSettingsOutcome.OPENED_FALLBACK_APP_INFO, outcome)
        assertEquals(
            listOf(
                HyperOsSettingsIntents.ACTION_POWER_BATTERY,
                Intent.ACTION_POWER_USAGE_SUMMARY,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            attempts,
        )
        assertEquals(
            listOf(HyperOsSettingsIntents.ACTION_POWER_BATTERY, Intent.ACTION_POWER_USAGE_SUMMARY),
            errors,
        )
    }

    @Test
    fun `openCandidates never crashes when every candidate including fallback fails`() {
        val outcome = HyperOsSettingsIntents.openCandidates(
            candidates = HyperOsSettingsIntents.candidatesFor(HyperOsStep.LOCK_IN_RECENTS, pkg),
            isResolvable = { true },
            launch = { throw ActivityNotFoundException("no settings") },
        )
        assertEquals(OpenSettingsOutcome.FAILED, outcome)
    }

    @Test
    fun `AUTOSTART_BATTERY opens App info directly as its target`() {
        val launched = mutableListOf<Intent>()
        val outcome = HyperOsSettingsIntents.openCandidates(
            candidates = HyperOsSettingsIntents.candidatesFor(HyperOsStep.AUTOSTART_BATTERY, pkg),
            isResolvable = { true },
            launch = { launched += it },
        )
        assertEquals(OpenSettingsOutcome.OPENED_TARGET, outcome)
        assertEquals(1, launched.size)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched.single().action)
        assertEquals("package:$pkg", launched.single().dataString)
    }

    @Test
    fun `classifyHyperOsKill recognizes real HyperOS LockScreenClean, SwipeUpClean and force-stop exits`() {
        val lockForceStop = classifyHyperOsKill(
            processName = pkg,
            expectedPackageName = pkg,
            reason = ApplicationExitInfo.REASON_USER_REQUESTED,
            description = "stop $pkg due to LockScreenClean",
            timestamp = 1_000L,
        )
        assertNotNull(lockForceStop)
        assertEquals(HyperOsKillKind.LOCK_SCREEN_CLEAN, lockForceStop!!.kind)

        val lockClean = classifyHyperOsKill(
            processName = pkg,
            expectedPackageName = pkg,
            reason = ApplicationExitInfo.REASON_USER_REQUESTED,
            description = "LockScreenClean",
            timestamp = 2_000L,
        )
        assertEquals(HyperOsKillKind.LOCK_SCREEN_CLEAN, lockClean?.kind)

        val swipeClean = classifyHyperOsKill(
            processName = pkg,
            expectedPackageName = pkg,
            reason = ApplicationExitInfo.REASON_OTHER,
            description = "SwipeUpClean",
            timestamp = 3_000L,
        )
        assertEquals(HyperOsKillKind.SWIPE_UP_CLEAN, swipeClean?.kind)

        val genericForceStop = classifyHyperOsKill(
            processName = pkg,
            expectedPackageName = pkg,
            reason = ApplicationExitInfo.REASON_USER_REQUESTED,
            description = "stop $pkg due to from pid 4242",
            timestamp = 4_000L,
        )
        assertEquals(HyperOsKillKind.FORCE_STOP, genericForceStop?.kind)

        val nullDescForceStop = classifyHyperOsKill(
            processName = pkg,
            expectedPackageName = pkg,
            reason = ApplicationExitInfo.REASON_USER_REQUESTED,
            description = null,
            timestamp = 5_000L,
        )
        assertEquals(HyperOsKillKind.FORCE_STOP, nullDescForceStop?.kind)
    }

    @Test
    fun `classifyHyperOsKill ignores app updates, crashes, memory pressure, task removal and secondary processes`() {
        // Real HyperOS app update record contains "stop <pkg> due to installPackageLI".
        assertNull(
            classifyHyperOsKill(
                processName = pkg,
                expectedPackageName = pkg,
                reason = ApplicationExitInfo.REASON_PACKAGE_UPDATED,
                description = "stop $pkg due to installPackageLI",
                timestamp = 1_000L,
            ),
        )
        assertNull(
            classifyHyperOsKill(
                processName = pkg,
                expectedPackageName = pkg,
                reason = ApplicationExitInfo.REASON_CRASH,
                description = "crash",
                timestamp = 2_000L,
            ),
        )
        assertNull(
            classifyHyperOsKill(
                processName = pkg,
                expectedPackageName = pkg,
                reason = ApplicationExitInfo.REASON_OTHER,
                description = "normal_mem_pressure",
                timestamp = 3_000L,
            ),
        )
        assertNull(
            classifyHyperOsKill(
                processName = pkg,
                expectedPackageName = pkg,
                reason = ApplicationExitInfo.REASON_USER_REQUESTED,
                description = "remove task",
                timestamp = 4_000L,
            ),
        )
        assertNull(
            classifyHyperOsKill(
                processName = "$pkg:asr",
                expectedPackageName = pkg,
                reason = ApplicationExitInfo.REASON_USER_REQUESTED,
                description = "LockScreenClean",
                timestamp = 5_000L,
            ),
        )
    }

    @Test
    fun `shouldTriggerKillRecovery fires only on Xiaomi when previously granted access is now off, once per event`() {
        val kill1 = HyperOsKillEvent(HyperOsKillKind.LOCK_SCREEN_CLEAN, timestamp = 10_000L, reason = 10, description = "LockScreenClean")
        val kill2 = HyperOsKillEvent(HyperOsKillKind.SWIPE_UP_CLEAN, timestamp = 20_000L, reason = 13, description = "SwipeUpClean")

        assertEquals(
            kill1,
            shouldTriggerKillRecovery(
                isXiaomi = true,
                accessibilityEverGranted = true,
                accessibilityStatus = AccessibilityStatus.DISABLED,
                lastKill = kill1,
                lastHandledKillTimestamp = 0L,
            ),
        )
        // Same timestamp never triggers again.
        assertNull(
            shouldTriggerKillRecovery(
                isXiaomi = true,
                accessibilityEverGranted = true,
                accessibilityStatus = AccessibilityStatus.DISABLED,
                lastKill = kill1,
                lastHandledKillTimestamp = 10_000L,
            ),
        )
        // Newer event triggers once.
        assertEquals(
            kill2,
            shouldTriggerKillRecovery(
                isXiaomi = true,
                accessibilityEverGranted = true,
                accessibilityStatus = AccessibilityStatus.DISABLED,
                lastKill = kill2,
                lastHandledKillTimestamp = 10_000L,
            ),
        )
        // Non-Xiaomi, never-granted, or still-enabled never trigger.
        assertNull(shouldTriggerKillRecovery(false, true, AccessibilityStatus.DISABLED, kill1, 0L))
        assertNull(shouldTriggerKillRecovery(true, false, AccessibilityStatus.DISABLED, kill1, 0L))
        assertNull(shouldTriggerKillRecovery(true, true, AccessibilityStatus.CONNECTED, kill1, 0L))
        assertNull(shouldTriggerKillRecovery(true, true, AccessibilityStatus.ENABLED_NOT_CONNECTED, kill1, 0L))
    }
}
