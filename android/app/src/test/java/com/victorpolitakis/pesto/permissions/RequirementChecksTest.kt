package com.victorpolitakis.pesto.permissions

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.accessibility.EditorBridge
import com.victorpolitakis.pesto.accessibility.PestoAccessibilityService
import com.victorpolitakis.pesto.overlay.OverlayMethod
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowBuild

/** The order of C3: the overlay permission only with method 2 (Δ12), the pairing last (Δ24), and accessibility status. */
@RunWith(AndroidJUnit4::class)
class RequirementChecksTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var method = OverlayMethod.ACCESSIBILITY
    private val bridge = EditorBridge()
    private val checks = RequirementChecks(context, bridge, { method })
    private val ours = ComponentName(context, PestoAccessibilityService::class.java)

    @Test
    fun `the pairing is asked last, after the permissions`() {
        assertEquals(Requirement.PAIRING, checks.order.last())
        assertFalse(Requirement.OVERLAY in checks.order)
    }

    @Test
    fun `method 2 adds the overlay permission, read again every time`() {
        method = OverlayMethod.APPLICATION
        assertEquals(listOf(Requirement.OVERLAY, Requirement.PAIRING), checks.order.takeLast(2))
        method = OverlayMethod.ACCESSIBILITY
        assertFalse(Requirement.OVERLAY in checks.order)
    }

    @Test
    fun `Settings ask the order of the method just chosen`() {
        assertEquals(checks.order, checks.order(OverlayMethod.ACCESSIBILITY))
        assertTrue(Requirement.OVERLAY in checks.order(OverlayMethod.APPLICATION))
        // The method in memory has not changed.
        assertFalse(Requirement.OVERLAY in checks.order)
    }

    @Test
    fun `without a token the pairing is missing`() {
        assertTrue(Requirement.PAIRING in checks.missing(xiaomiShown = false, paired = false))
        assertFalse(Requirement.PAIRING in checks.missing(xiaomiShown = false, paired = true))
    }

    @Test
    fun `accessibilityEnabledInSettings matches full and short component names and honors master off`() {
        val full = ours.flattenToString()
        val short = ours.flattenToShortString()
        assertTrue(RequirementChecks.accessibilityEnabledInSettings("other/pkg.Svc:$full", masterEnabled = 1, expected = ours))
        assertTrue(RequirementChecks.accessibilityEnabledInSettings(short, masterEnabled = 1, expected = ours))
        assertFalse(
            "master switch 0 must override stale ENABLED_ACCESSIBILITY_SERVICES entry",
            RequirementChecks.accessibilityEnabledInSettings(full, masterEnabled = 0, expected = ours),
        )
        assertFalse(RequirementChecks.accessibilityEnabledInSettings("com.other/.OtherService", masterEnabled = 1, expected = ours))
        assertFalse(RequirementChecks.accessibilityEnabledInSettings(null, masterEnabled = 1, expected = ours))
    }

    @Test
    fun `accessibilityStatus distinguishes disabled, enabled-not-connected, and connected`() {
        assertEquals(AccessibilityStatus.DISABLED, RequirementChecks.accessibilityStatus(enabledInSettings = false, isConnected = false))
        assertEquals(AccessibilityStatus.DISABLED, RequirementChecks.accessibilityStatus(enabledInSettings = false, isConnected = true))
        assertEquals(
            AccessibilityStatus.ENABLED_NOT_CONNECTED,
            RequirementChecks.accessibilityStatus(enabledInSettings = true, isConnected = false),
        )
        assertEquals(AccessibilityStatus.CONNECTED, RequirementChecks.accessibilityStatus(enabledInSettings = true, isConnected = true))
    }

    @Test
    fun `Settings Secure master switch off makes RequirementChecks report DISABLED`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, ours.flattenToString())
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertTrue(checks.accessibilityEnabled())
        assertEquals(AccessibilityStatus.ENABLED_NOT_CONNECTED, checks.accessibilityStatus())

        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        assertFalse(checks.accessibilityEnabled())
        assertEquals(AccessibilityStatus.DISABLED, checks.accessibilityStatus())
    }

    @Test
    fun `awaitRebind resolves to CONNECTED when service binds during startup grace window`() = runTest {
        val connected = MutableStateFlow(false)
        val status = { RequirementChecks.accessibilityStatus(enabledInSettings = true, isConnected = connected.value) }
        launch {
            delay(150)
            connected.value = true
        }
        val result = RequirementChecks.awaitRebind(status, connected, timeoutMs = 600L)
        assertEquals(AccessibilityStatus.CONNECTED, result)
    }

    @Test
    fun `awaitRebind stays ENABLED_NOT_CONNECTED if service never connects before timeout`() = runTest {
        val connected = MutableStateFlow(false)
        val status = { RequirementChecks.accessibilityStatus(enabledInSettings = true, isConnected = connected.value) }
        val result = RequirementChecks.awaitRebind(status, connected, timeoutMs = 300L)
        assertEquals(AccessibilityStatus.ENABLED_NOT_CONNECTED, result)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `awaitRebind returns immediately when disabled`() = runTest {
        val connected = MutableStateFlow(false)
        val status = { AccessibilityStatus.DISABLED }
        val result = RequirementChecks.awaitRebind(status, connected, timeoutMs = 600L)
        assertEquals(AccessibilityStatus.DISABLED, result)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `non-Xiaomi phones are unaffected and omit XIAOMI from the order`() {
        ShadowBuild.setManufacturer("Google")
        ShadowBuild.setBrand("google")
        assertFalse(checks.isXiaomi)
        assertEquals(
            listOf(Requirement.MICROPHONE, Requirement.ACCESSIBILITY, Requirement.BATTERY, Requirement.PAIRING),
            checks.order(OverlayMethod.ACCESSIBILITY),
        )
        assertFalse(Requirement.XIAOMI in checks.missing(xiaomiShown = false, paired = true))
    }

    @Test
    fun `Xiaomi-family phones place XIAOMI right before ACCESSIBILITY`() {
        ShadowBuild.setManufacturer("Xiaomi")
        ShadowBuild.setBrand("POCO")
        assertTrue(checks.isXiaomi)
        assertEquals(
            listOf(Requirement.MICROPHONE, Requirement.XIAOMI, Requirement.ACCESSIBILITY, Requirement.BATTERY, Requirement.PAIRING),
            checks.order(OverlayMethod.ACCESSIBILITY),
        )
        assertTrue(Requirement.XIAOMI in checks.missing(xiaomiShown = false, paired = true))
        assertFalse(Requirement.XIAOMI in checks.missing(xiaomiShown = true, paired = true))
    }
}
