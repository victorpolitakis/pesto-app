package com.victorpolitakis.pesto.permissions

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import com.victorpolitakis.pesto.util.PestoLog
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * The three Xiaomi / HyperOS keep-alive steps that stop HyperOS from force-stopping
 * Pesto and stripping its accessibility grant.
 *
 * None of the three can be verified through public, permitted Android APIs:
 * - Lock-screen memory cleaning is stored in an undocumented OEM setting.
 * - HyperOS Autostart and per-app battery mode ("No restrictions") have no public API
 *   (Android's Doze whitelist is checked separately by [Requirement.BATTERY] and does not
 *   prevent HyperOS kills on its own).
 * - Recents task lock is private to the HyperOS launcher / Security app.
 *
 * Therefore every step has [isDetectable] == false and is self-confirmed by the user.
 */
enum class HyperOsStep(val id: String, val isDetectable: Boolean = false) {
    LOCK_SCREEN_CLEAN("lock_screen_clean"),
    AUTOSTART_BATTERY("autostart_battery"),
    LOCK_IN_RECENTS("lock_in_recents"),
    ;

    companion object {
        fun fromId(id: String): HyperOsStep? = entries.firstOrNull { it.id == id }
    }
}

/** Why the previous Pesto process was killed in a way that can strip accessibility access. */
enum class HyperOsKillKind {
    LOCK_SCREEN_CLEAN,
    SWIPE_UP_CLEAN,
    FORCE_STOP,
    ;

    companion object {
        fun fromName(name: String?): HyperOsKillKind? = entries.firstOrNull { it.name == name }
    }
}

/** A historical main-process exit that indicates HyperOS killed or force-stopped Pesto. */
data class HyperOsKillEvent(
    val kind: HyperOsKillKind,
    val timestamp: Long,
    val reason: Int,
    val description: String?,
)

private val XIAOMI_BRANDS = setOf("Xiaomi", "Redmi", "POCO")

/** True on Xiaomi, Redmi, and POCO devices (checks both manufacturer and brand). */
fun isXiaomiFamily(
    manufacturer: String = Build.MANUFACTURER,
    brand: String = Build.BRAND,
): Boolean = XIAOMI_BRANDS.any { manufacturer.equals(it, ignoreCase = true) || brand.equals(it, ignoreCase = true) }

/**
 * Pure: classifies a single [ApplicationExitInfo] record using only public API fields
 * ([ApplicationExitInfo.getProcessName], [ApplicationExitInfo.getReason],
 * [ApplicationExitInfo.getDescription], [ApplicationExitInfo.getTimestamp]).
 *
 * Ignores secondary processes (e.g. `:asr`), normal crashes, app updates (`REASON_PACKAGE_UPDATED`),
 * normal OOM kills, and plain task removals (`"remove task"`).
 */
fun classifyHyperOsKill(
    processName: String?,
    expectedPackageName: String,
    reason: Int,
    description: String?,
    timestamp: Long,
): HyperOsKillEvent? {
    if (processName != expectedPackageName || timestamp <= 0L) return null
    val desc = description.orEmpty()
    val kind = when {
        desc.contains("LockScreenClean", ignoreCase = true) -> HyperOsKillKind.LOCK_SCREEN_CLEAN
        desc.contains("SwipeUpClean", ignoreCase = true) -> HyperOsKillKind.SWIPE_UP_CLEAN
        reason == ApplicationExitInfo.REASON_USER_REQUESTED && isForceStopDescription(description) ->
            HyperOsKillKind.FORCE_STOP
        else -> return null
    }
    return HyperOsKillEvent(kind = kind, timestamp = timestamp, reason = reason, description = description)
}

private fun isForceStopDescription(description: String?): Boolean {
    if (description.isNullOrBlank()) return true
    if (description.equals("remove task", ignoreCase = true)) return false
    return description.contains("stop", ignoreCase = true) ||
        description.contains("force", ignoreCase = true) ||
        description.contains("clean", ignoreCase = true) ||
        description.contains("kill", ignoreCase = true)
}

/**
 * Pure: decides whether to bring the user back to the HyperOS keep-alive steps after
 * accessibility was lost. Triggers at most once per exit timestamp.
 */
fun shouldTriggerKillRecovery(
    isXiaomi: Boolean,
    accessibilityEverGranted: Boolean,
    accessibilityStatus: AccessibilityStatus,
    lastKill: HyperOsKillEvent?,
    lastHandledKillTimestamp: Long,
): HyperOsKillEvent? {
    if (!isXiaomi || !accessibilityEverGranted) return null
    if (accessibilityStatus != AccessibilityStatus.DISABLED) return null
    if (lastKill == null || lastKill.timestamp <= lastHandledKillTimestamp) return null
    return lastKill
}

/**
 * Reads the most recent historical exit of the main process (`context.packageName`) and
 * classifies it if it was a force-stop or HyperOS `LockScreenClean` / `SwipeUpClean` kill.
 */
fun readLatestHyperOsKill(context: Context): HyperOsKillEvent? {
    val am = context.getSystemService(ActivityManager::class.java) ?: return null
    val exits = try {
        am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_RECORDS)
    } catch (_: SecurityException) {
        return null
    }
    val latestMainExit = exits.firstOrNull { it.processName == context.packageName } ?: return null
    return classifyHyperOsKill(
        processName = latestMainExit.processName,
        expectedPackageName = context.packageName,
        reason = latestMainExit.reason,
        description = latestMainExit.description,
        timestamp = latestMainExit.timestamp,
    )
}

private const val MAX_EXIT_RECORDS = 10

/** Result of attempting to open the settings page for a [HyperOsStep]. */
enum class OpenSettingsOutcome {
    OPENED_TARGET,
    OPENED_FALLBACK_APP_INFO,
    FAILED,
}

/**
 * Candidate settings intents for each [HyperOsStep] plus safe resolve-before-launch
 * handling with guaranteed fallback to the app's details page.
 */
object HyperOsSettingsIntents {
    const val ACTION_POWER_SETTINGS = "com.miui.securitycenter.action.POWER_SETTINGS"
    const val ACTION_POWER_BATTERY = "miui.intent.action.POWER_BATTERY"
    const val ACTION_OP_AUTO_START = "miui.intent.action.OP_AUTO_START"
    const val ACTION_SECURITYCENTER_SETTINGS = "com.miui.securitycenter.action.SECURITYCENTER_SETTINGS"
    const val ACTION_OPTIMIZE_MANAGE = "miui.intent.action.OPTIMIZE_MANAGE"
    const val ACTION_SECURITY_CENTER = "miui.intent.action.SECURITY_CENTER"

    data class Candidate(val intent: Intent, val isFallback: Boolean = false)

    fun appDetailsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())

    /**
     * Ordered candidates for [step]. Undocumented HyperOS/MIUI actions come first and
     * fall back to Android's standard App Info page.
     *
     * For [HyperOsStep.AUTOSTART_BATTERY], App Info is itself the target because on
     * HyperOS it opens Pesto directly with both Autostart and Battery ("No restrictions").
     */
    fun candidatesFor(step: HyperOsStep, packageName: String): List<Candidate> = when (step) {
        HyperOsStep.LOCK_SCREEN_CLEAN -> listOf(
            Candidate(Intent(ACTION_POWER_SETTINGS)),
            Candidate(Intent(ACTION_POWER_BATTERY)),
            Candidate(Intent(Intent.ACTION_POWER_USAGE_SUMMARY)),
            Candidate(Intent(ACTION_SECURITY_CENTER)),
            Candidate(appDetailsIntent(packageName), isFallback = true),
        )
        HyperOsStep.AUTOSTART_BATTERY -> listOf(
            Candidate(appDetailsIntent(packageName), isFallback = false),
        )
        HyperOsStep.LOCK_IN_RECENTS -> listOf(
            Candidate(Intent(ACTION_SECURITYCENTER_SETTINGS)),
            Candidate(Intent(ACTION_OPTIMIZE_MANAGE)),
            Candidate(Intent(ACTION_SECURITY_CENTER)),
            Candidate(appDetailsIntent(packageName), isFallback = true),
        )
    }

    /** Secondary shortcut for Step 2 when a HyperOS build keeps Autostart in its own list. */
    fun autostartListCandidates(packageName: String): List<Candidate> = listOf(
        Candidate(Intent(ACTION_OP_AUTO_START)),
        Candidate(appDetailsIntent(packageName), isFallback = true),
    )

    /**
     * Pure launcher: checks [isResolvable] before calling [launch], catches
     * [ActivityNotFoundException] and [SecurityException], and advances through fallbacks.
     */
    fun openCandidates(
        candidates: List<Candidate>,
        isResolvable: (Intent) -> Boolean,
        launch: (Intent) -> Unit,
        onAttemptFailed: (action: String?, error: Throwable) -> Unit = { _, _ -> },
    ): OpenSettingsOutcome {
        for (candidate in candidates) {
            if (!isResolvable(candidate.intent)) continue
            try {
                launch(candidate.intent)
                return if (candidate.isFallback) {
                    OpenSettingsOutcome.OPENED_FALLBACK_APP_INFO
                } else {
                    OpenSettingsOutcome.OPENED_TARGET
                }
            } catch (e: ActivityNotFoundException) {
                onAttemptFailed(candidate.intent.action, e)
            } catch (e: SecurityException) {
                onAttemptFailed(candidate.intent.action, e)
            }
        }
        return OpenSettingsOutcome.FAILED
    }
}

/** Opens the closest available HyperOS/Android settings page for each [HyperOsStep]. */
class HyperOsSettingsOpener @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val log: PestoLog,
) {
    fun canOpenAutostartList(): Boolean = isResolvable(Intent(HyperOsSettingsIntents.ACTION_OP_AUTO_START))

    fun openStep(step: HyperOsStep): OpenSettingsOutcome =
        open(HyperOsSettingsIntents.candidatesFor(step, context.packageName))

    fun openAutostartList(): OpenSettingsOutcome =
        open(HyperOsSettingsIntents.autostartListCandidates(context.packageName))

    private fun open(candidates: List<HyperOsSettingsIntents.Candidate>): OpenSettingsOutcome =
        HyperOsSettingsIntents.openCandidates(
            candidates = candidates,
            isResolvable = ::isResolvable,
            launch = { intent ->
                context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
            onAttemptFailed = { action, e ->
                log.event("hyperos open failed action=$action error=${e.javaClass.simpleName}")
            },
        )

    private fun isResolvable(intent: Intent): Boolean {
        val info = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?: context.packageManager.resolveActivity(intent, 0)
            ?: return false
        return info.activityInfo?.exported == true
    }
}

/**
 * Tracks whether accessibility was ever granted and activates HyperOS keep-alive recovery
 * at most once per qualifying exit event when accessibility is later found disabled.
 */
class HyperOsRecoveryCheck @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val checks: RequirementChecks,
    private val prefs: PermissionPrefs,
    private val log: PestoLog,
) {
    suspend fun evaluate(status: AccessibilityStatus) {
        if (status == AccessibilityStatus.CONNECTED || checks.accessibilityEnabled()) {
            prefs.setAccessibilityEverGranted()
            return
        }
        if (!checks.isXiaomi) return
        val trigger = shouldTriggerKillRecovery(
            isXiaomi = true,
            accessibilityEverGranted = prefs.wasAccessibilityEverGranted(),
            accessibilityStatus = status,
            lastKill = readLatestHyperOsKill(context),
            lastHandledKillTimestamp = prefs.lastHandledKillTimestamp(),
        ) ?: return
        log.event("hyperos kill recovery kind=${trigger.kind} ts=${trigger.timestamp} reason=${trigger.reason}")
        prefs.beginKillRecovery(trigger)
    }
}
