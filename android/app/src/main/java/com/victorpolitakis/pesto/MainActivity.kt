package com.victorpolitakis.pesto

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.victorpolitakis.pesto.accessibility.EditorBridge
import com.victorpolitakis.pesto.accessibility.ReconnectJobService
import com.victorpolitakis.pesto.data.PairingRepository
import com.victorpolitakis.pesto.data.SettingsRepository
import com.victorpolitakis.pesto.nav.PestoNavHost
import com.victorpolitakis.pesto.nav.PreloadScreens
import com.victorpolitakis.pesto.nav.SettingsSection
import com.victorpolitakis.pesto.permissions.AccessibilityStatus
import com.victorpolitakis.pesto.permissions.HyperOsRecoveryCheck
import com.victorpolitakis.pesto.permissions.PermissionPrefs
import com.victorpolitakis.pesto.permissions.RequirementActions
import com.victorpolitakis.pesto.permissions.RequirementChecks
import com.victorpolitakis.pesto.ui.intro.IntroScreen
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import com.victorpolitakis.pesto.util.PestoLog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * C3: on every open, asks only for what is missing, one at a time, with
 * Android's own dialogs and settings pages, and the pairing last (Δ24). No
 * onboarding screens and no warnings in the UI. Then the app: PestoNavHost.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var checks: RequirementChecks
    @Inject lateinit var prefs: PermissionPrefs
    @Inject lateinit var hyperOsRecovery: HyperOsRecoveryCheck
    @Inject lateinit var pairing: PairingRepository
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var bridge: EditorBridge
    @Inject lateinit var log: PestoLog

    private val vm: MainViewModel by viewModels()
    private lateinit var actions: RequirementActions
    private var askJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        logStartupDiagnosticsOnce()
        vm.startIntroIfNeeded()
        actions = RequirementActions(
            this,
            prefs,
            checks,
            log,
            openPairing = { vm.requestSettings(SettingsSection.BACKEND) },
            openXiaomi = { vm.requestXiaomiSetup() },
        )
        // Gate C3 prompts on intro completion and RESUMED state; also react immediately to overlay method changes (Δ12).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    vm.introVisible.filter { !it }.first()
                    if (pairing.isShowcase) {
                        launch { pairing.retryShowcaseEnrolmentIfNeeded() }
                    }
                    launchAskNext()
                }
                launch {
                    settings.settings.map { it.overlayMethod }.distinctUntilChanged().drop(1).collect {
                        if (!vm.introVisible.value) launchAskNext()
                    }
                }
            }
        }
        setContent {
            PestoTheme {
                val showIntro by vm.introVisible.collectAsStateWithLifecycle()
                // The app is composed and loads behind the intro, one frame later so the intro is not held back.
                var introDrawn by remember { mutableStateOf(!showIntro) }
                LaunchedEffect(Unit) {
                    withFrameNanos {}
                    introDrawn = true
                }
                Box {
                    if (introDrawn) {
                        PreloadScreens()
                        PestoNavHost(
                            openSettings = vm.openSettings,
                            onRequest = actions::request,
                            openXiaomiSetup = vm.openXiaomiSetup,
                            onXiaomiSetupActiveChanged = { active ->
                                if (vm.syncXiaomiSetupActive(active) && !vm.introVisible.value) launchAskNext()
                            },
                            onXiaomiSetupFinished = ::launchAskNext,
                            onHomeReady = vm::onHomeReady,
                        )
                    }
                    if (showIntro) IntroScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        bridge.service?.ensureForeground()
    }

    override fun onStop() {
        super.onStop()
        ReconnectJobService.schedule(this)
        askJob?.cancel()
        askJob = null
        vm.onStop()
    }

    private fun launchAskNext() {
        askJob?.cancel()
        askJob = lifecycleScope.launch { askNext() }
    }

    /** The first missing requirement, never one already asked in this visit. The order is read every time. */
    private suspend fun askNext() {
        if (vm.isXiaomiSetupActive) return
        val status = if (checks.accessibilityStatus() == AccessibilityStatus.ENABLED_NOT_CONNECTED) {
            checks.awaitAccessibilityRebind().also { resolved ->
                log.event("accessibility rebind wait status=$resolved manager=${checks.isAccessibilityListedByManager()}")
            }
        } else {
            checks.accessibilityStatus()
        }
        hyperOsRecovery.evaluate(status)
        val order = checks.order
        val missing = checks.missing(
            xiaomiShown = prefs.isXiaomiSetupDone(),
            paired = pairing.isPaired() || pairing.isShowcase,
        )
        val next = vm.flow(order).next(missing) ?: return
        log.event(
            "permission request=$next missing=$missing a11y=${checks.accessibilityStatus()} manager=${checks.isAccessibilityListedByManager()}",
        )
        actions.request(next)
    }

    /** Logs why the previous process ended (force-stop, swipe, crash, OOM) once per process start. */
    private fun logStartupDiagnosticsOnce() {
        if (startupLogged) return
        startupLogged = true
        val am = getSystemService(ActivityManager::class.java)
        val lastExit = try {
            am?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()
        } catch (_: SecurityException) {
            null
        }
        val exitInfo = if (lastExit != null) {
            "last_exit=${exitReasonName(lastExit.reason)} importance=${lastExit.importance} status=${lastExit.status}"
        } else {
            "last_exit=none"
        }
        log.event(
            "startup $exitInfo a11y=${checks.accessibilityStatus()} manager=${checks.isAccessibilityListedByManager()}",
        )
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "UNKNOWN($reason)"
    }

    private companion object {
        var startupLogged = false
    }
}
