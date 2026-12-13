package com.victorpolitakis.pesto

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.victorpolitakis.pesto.nav.SettingsSection
import com.victorpolitakis.pesto.permissions.PermissionFlow
import com.victorpolitakis.pesto.permissions.Requirement
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Keeps the permission flow across rotations, so "asked in this visit" is not
 * forgotten, and passes C3's requests to the navigation (Activity → NavHost).
 */
class MainViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {
    private var flow: PermissionFlow? = null
    private val settingsRequests = Channel<SettingsSection>(Channel.BUFFERED)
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

    fun requestSettings(section: SettingsSection) {
        settingsRequests.trySend(section)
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

    private companion object {
        const val KEY_XIAOMI_ACTIVE = "xiaomi_setup_active"
    }
}
