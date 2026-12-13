package com.victorpolitakis.pesto.permissions

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.victorpolitakis.pesto.accessibility.EditorBridge
import com.victorpolitakis.pesto.accessibility.PestoAccessibilityService
import com.victorpolitakis.pesto.overlay.OverlayMethod
import com.victorpolitakis.pesto.overlay.OverlayMethodProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** What C3 asks for, in this order (PLAN_phase-2.md, section 4). The pairing last, after the permissions (Δ24). */
enum class Requirement { MICROPHONE, ACCESSIBILITY, BATTERY, XIAOMI, OVERLAY, PAIRING }

/** Distinguishes a disabled toggle from a service that is enabled in Android settings but not yet bound. */
enum class AccessibilityStatus { CONNECTED, ENABLED_NOT_CONNECTED, DISABLED }

/**
 * Pure: which requirement to ask for now. Only the first missing one, never
 * one already asked in this visit (no loop when the user comes back without
 * granting it); a new visit (the user left the app) asks again.
 */
class PermissionFlow(val order: List<Requirement>) {
    private val asked = mutableSetOf<Requirement>()
    private var awaitingReturn = false

    /** Called on every resume with what is missing. Returns what to ask for, or null. */
    fun next(missing: Set<Requirement>): Requirement? {
        awaitingReturn = false
        val next = order.firstOrNull { it in missing && it !in asked } ?: return null
        asked += next
        awaitingReturn = true
        return next
    }

    /** The app went to the background on its own (not to a page we opened): the visit is over. */
    fun onStop() {
        if (!awaitingReturn) asked.clear()
    }
}

/** The Android checks. Everything granted is detected here, so it is never asked again. C3 and Settings use them. */
class RequirementChecks @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val bridge: EditorBridge,
    private val overlayMethod: OverlayMethodProvider,
) {
    /** Emits whenever the accessibility service connects or disconnects in this process. */
    val accessibilityConnected: StateFlow<Boolean> get() = bridge.connected

    /**
     * The order of C3. The overlay permission only with the experimental method 2
     * (Δ12), read every time, so a change in Settings changes what is asked.
     */
    val order: List<Requirement> get() = order(overlayMethod.current())

    /** The order with [method]: Settings show the list of the method just chosen. */
    fun order(method: OverlayMethod): List<Requirement> =
        listOf(Requirement.MICROPHONE) +
            // Before ACCESSIBILITY on Xiaomi-family phones so HyperOS LockScreenClean / SwipeUpClean
            // protections are in place before the accessibility grant is enabled (and on recovery,
            // the user fixes the cause before re-enabling accessibility).
            (if (isXiaomi) listOf(Requirement.XIAOMI) else emptyList()) +
            listOf(Requirement.ACCESSIBILITY, Requirement.BATTERY) +
            (if (method == OverlayMethod.APPLICATION) listOf(Requirement.OVERLAY) else emptyList()) +
            Requirement.PAIRING

    /**
     * [xiaomiShown]: whether the HyperOS keep-alive steps were completed/skipped (and no kill
     * recovery prompt is pending); these settings cannot be verified via public Android APIs.
     * [paired]: whether this phone has its token. A parameter, so this package knows nothing of the backend.
     */
    fun missing(xiaomiShown: Boolean, paired: Boolean): Set<Requirement> =
        order.filterNot { isGranted(it, xiaomiShown, paired) }.toSet()

    fun isGranted(r: Requirement, xiaomiShown: Boolean, paired: Boolean): Boolean = when (r) {
        Requirement.MICROPHONE ->
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // Enabled AND connected: on Xiaomi the toggle can say "On" while the service is frozen.
        Requirement.ACCESSIBILITY -> accessibilityStatus() == AccessibilityStatus.CONNECTED
        Requirement.BATTERY ->
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
        Requirement.XIAOMI -> xiaomiShown
        Requirement.OVERLAY -> Settings.canDrawOverlays(context)
        Requirement.PAIRING -> paired
    }

    /**
     * HyperOS force-stops Pesto on lock-screen clean and swipe-up clean, which strips the
     * accessibility grant: Xiaomi, Redmi and POCO devices need the keep-alive steps.
     */
    val isXiaomi: Boolean get() = isXiaomiFamily()

    fun accessibilityEnabled(): Boolean {
        val ours = ComponentName(context, PestoAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val master = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, -1)
        return accessibilityEnabledInSettings(enabled, master, ours)
    }

    fun accessibilityStatus(): AccessibilityStatus = accessibilityStatus(accessibilityEnabled(), bridge.isConnected)

    /** Diagnostic cross-check against AccessibilityManager's currently bound service list. */
    fun isAccessibilityListedByManager(): Boolean {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val ours = ComponentName(context, PestoAccessibilityService::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
            ComponentName(serviceInfo.packageName, serviceInfo.name) == ours
        }
    }

    /**
     * After a cold start or process restart, Android may still be binding the enabled
     * accessibility service when Activity.onResume runs. Waiting briefly avoids throwing
     * the user into Accessibility Settings during a normal rebind.
     */
    suspend fun awaitAccessibilityRebind(timeoutMs: Long = REBIND_GRACE_MS): AccessibilityStatus =
        awaitRebind(
            currentStatus = ::accessibilityStatus,
            connected = bridge.connected,
            timeoutMs = timeoutMs,
        )

    companion object {
        const val REBIND_GRACE_MS = 600L

        /** Pure: parses ENABLED_ACCESSIBILITY_SERVICES while honoring an explicit master switch OFF (0). */
        fun accessibilityEnabledInSettings(
            enabledServices: String?,
            masterEnabled: Int,
            expected: ComponentName,
        ): Boolean {
            if (masterEnabled == 0) return false
            return enabledServices.orEmpty()
                .split(':')
                .any { ComponentName.unflattenFromString(it) == expected }
        }

        /** Pure: maps system setting + live process binding into a 3-state status. */
        fun accessibilityStatus(enabledInSettings: Boolean, isConnected: Boolean): AccessibilityStatus = when {
            !enabledInSettings -> AccessibilityStatus.DISABLED
            isConnected -> AccessibilityStatus.CONNECTED
            else -> AccessibilityStatus.ENABLED_NOT_CONNECTED
        }

        /** Pure: waits up to [timeoutMs] only when enabled in settings but not yet connected. */
        suspend fun awaitRebind(
            currentStatus: () -> AccessibilityStatus,
            connected: Flow<Boolean>,
            timeoutMs: Long = REBIND_GRACE_MS,
        ): AccessibilityStatus {
            val initial = currentStatus()
            if (initial != AccessibilityStatus.ENABLED_NOT_CONNECTED) return initial
            withTimeoutOrNull(timeoutMs) { connected.first { it } }
            return currentStatus()
        }
    }
}
