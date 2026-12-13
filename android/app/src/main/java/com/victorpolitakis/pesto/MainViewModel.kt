package com.victorpolitakis.pesto

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.victorpolitakis.pesto.data.PairingRepository
import com.victorpolitakis.pesto.nav.SettingsSection
import com.victorpolitakis.pesto.permissions.PermissionFlow
import com.victorpolitakis.pesto.permissions.Requirement
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Keeps the permission flow and startup intro state across rotations, so "asked in this visit"
 * and "intro already shown" are not forgotten, and passes C3's requests to navigation.
 */
@HiltViewModel
class MainViewModel internal constructor(
    private val checkHost: suspend () -> Unit,
    private val minIntroMs: Long = MIN_INTRO_MS,
    private val maxIntroMs: Long = MAX_INTRO_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val wait: suspend (Long) -> Unit = ::delay,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val waitForHost: suspend () -> Boolean = { true },
    private val homeReady: CompletableDeferred<Unit> = CompletableDeferred(Unit),
) : ViewModel() {
    @Inject
    constructor(pairing: PairingRepository, savedStateHandle: SavedStateHandle) : this(
        checkHost = {
            if (pairing.isShowcase) pairing.ensureEnrolled() else pairing.backendAnswers()
        },
        savedStateHandle = savedStateHandle,
        waitForHost = { pairing.isShowcase && !pairing.isPaired() },
        homeReady = CompletableDeferred(),
    )

    private var flow: PermissionFlow? = null
    private val settingsRequests = Channel<SettingsSection>(Channel.BUFFERED)
    private val _introVisible = MutableStateFlow(true)
    private var introStarted = false
    private val xiaomiSetupRequests = Channel<Unit>(Channel.BUFFERED)

    private var pendingXiaomiOpen = false
    private var restoredActiveFlag = savedStateHandle.get<Boolean>(KEY_XIAOMI_ACTIVE) == true

    /** True while the guided HyperOS setup screen is open so settings round-trips and process death don't interrupt it. */
    val isXiaomiSetupActive: Boolean
        get() = savedStateHandle.get<Boolean>(KEY_XIAOMI_ACTIVE) ?: false

    /** The sections of Settings that C3 opens: the pairing (Δ24). */
    val openSettings: Flow<SettingsSection> = settingsRequests.receiveAsFlow()

    /** C3 opens the HyperOS keep-alive / recovery screen on Xiaomi-family phones. */
    val openXiaomiSetup: Flow<Unit> = xiaomiSetupRequests.receiveAsFlow()

    /** True while the startup intro screen covers the app on cold launch. */
    val introVisible: StateFlow<Boolean> = _introVisible.asStateFlow()

    fun startIntroIfNeeded() {
        if (introStarted) return
        introStarted = true
        viewModelScope.launch {
            val startedAt = clock()
            val check = launch {
                try {
                    checkHost()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort host check / enrolment: never block or crash startup.
                }
            }
            // Only a first launch has something to wait for; later the host is checked behind the app.
            if (waitForHost()) withTimeoutOrNull(maxIntroMs) { check.join() } ?: check.cancel()
            // Home loads behind the intro, so it appears complete.
            withTimeoutOrNull(maxIntroMs - (clock() - startedAt)) { homeReady.await() }
            val remaining = minIntroMs - (clock() - startedAt)
            if (remaining > 0L) wait(remaining)
            _introVisible.value = false
        }
    }

    fun requestSettings(section: SettingsSection) {
        settingsRequests.trySend(section)
    }

    /** Home has its numbers and lists: the intro may go. */
    fun onHomeReady() {
        homeReady.complete(Unit)
    }

    fun requestXiaomiSetup() {
        pendingXiaomiOpen = true
        restoredActiveFlag = false
        savedStateHandle[KEY_XIAOMI_ACTIVE] = true
        xiaomiSetupRequests.trySend(Unit)
    }

    fun setXiaomiSetupActive(active: Boolean) {
        restoredActiveFlag = false
        if (active) pendingXiaomiOpen = false
        savedStateHandle[KEY_XIAOMI_ACTIVE] = active
    }

    /**
     * Syncs [isXiaomiSetupActive] from NavHost's current destination. Returns true only when
     * clearing a stale restored flag after process death so C3 can resume.
     */
    fun syncXiaomiSetupActive(active: Boolean): Boolean {
        if (active) {
            setXiaomiSetupActive(true)
            return false
        }
        if (pendingXiaomiOpen) return false
        val clearedStale = restoredActiveFlag && isXiaomiSetupActive
        setXiaomiSetupActive(false)
        return clearedStale
    }

    /** A new flow when the order changed (the overlay method, Δ12): what was asked starts over. */
    fun flow(order: List<Requirement>): PermissionFlow =
        flow?.takeIf { it.order == order } ?: PermissionFlow(order).also { flow = it }

    fun onStop() {
        flow?.onStop()
    }

    companion object {
        const val MIN_INTRO_MS = 300L
        const val MAX_INTRO_MS = 2_000L
        private const val KEY_XIAOMI_ACTIVE = "xiaomi_setup_active"
    }
}
