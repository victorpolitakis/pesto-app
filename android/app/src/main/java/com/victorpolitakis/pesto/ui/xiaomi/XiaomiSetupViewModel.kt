package com.victorpolitakis.pesto.ui.xiaomi

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.victorpolitakis.pesto.permissions.HyperOsKillKind
import com.victorpolitakis.pesto.permissions.HyperOsSettingsOpener
import com.victorpolitakis.pesto.permissions.HyperOsStep
import com.victorpolitakis.pesto.permissions.OpenSettingsOutcome
import com.victorpolitakis.pesto.permissions.PermissionPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** UI state for the single-screen Xiaomi / HyperOS keep-alive setup and kill recovery. */
data class XiaomiSetupState(
    val settingsOpened: Boolean = false,
    val showFallbackDirections: Boolean = false,
    val canOpenAutostartList: Boolean = false,
    val killKind: HyperOsKillKind? = null,
    val loading: Boolean = true,
)

/**
 * Coordinates the single-screen Xiaomi / HyperOS keep-alive setup and kill recovery.
 *
 * Opened-settings state and any active kill-recovery banner are persisted in [PermissionPrefs]
 * DataStore and paired with [SavedStateHandle] so neither rotation nor background process death
 * while in HyperOS Settings loses the user's place.
 */
@HiltViewModel
class XiaomiSetupViewModel @Inject constructor(
    private val prefs: PermissionPrefs,
    private val opener: HyperOsSettingsOpener,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val fromSettings: Boolean = savedStateHandle.get<Boolean>(ARG_FROM_SETTINGS) ?: false
    private val canOpenAutostartList: Boolean = opener.canOpenAutostartList()
    private val fallbackStepId = MutableStateFlow(savedStateHandle.get<String>(KEY_FALLBACK_STEP))
    private val doneChannel = Channel<Unit>(Channel.BUFFERED)

    /** Emits once when the user confirms, skips, or closes the screen. */
    val finished: Flow<Unit> = doneChannel.receiveAsFlow()

    val state: StateFlow<XiaomiSetupState> = combine(
        prefs.xiaomiProgress,
        fallbackStepId,
    ) { progress, fallbackId ->
        XiaomiSetupState(
            settingsOpened = progress.settingsOpened,
            showFallbackDirections = fallbackId == HyperOsStep.AUTOSTART_BATTERY.id,
            canOpenAutostartList = canOpenAutostartList,
            killKind = if (progress.recoveryActive) progress.recoveryKind else null,
            loading = false,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), XiaomiSetupState())

    init {
        if (fromSettings && savedStateHandle.get<Boolean>(KEY_INITIALIZED) != true) {
            savedStateHandle[KEY_INITIALIZED] = true
            viewModelScope.launch { prefs.prepareXiaomiFromSettings() }
        }
    }

    fun onOpenSettings() {
        val outcome = opener.openAutostartBattery()
        val fallback = outcome != OpenSettingsOutcome.OPENED_TARGET
        setFallback(if (fallback) HyperOsStep.AUTOSTART_BATTERY.id else null)
        viewModelScope.launch { prefs.markXiaomiSettingsOpened() }
    }

    fun onOpenAutostartList() {
        val outcome = opener.openAutostartList()
        if (outcome != OpenSettingsOutcome.OPENED_TARGET) {
            setFallback(HyperOsStep.AUTOSTART_BATTERY.id)
        }
        viewModelScope.launch { prefs.markXiaomiSettingsOpened() }
    }

    fun onConfirm() {
        setFallback(null)
        viewModelScope.launch {
            prefs.confirmXiaomiSetup()
            doneChannel.trySend(Unit)
        }
    }

    fun onSkip() {
        setFallback(null)
        viewModelScope.launch {
            prefs.skipXiaomiSetup()
            doneChannel.trySend(Unit)
        }
    }

    fun onClose() {
        setFallback(null)
        viewModelScope.launch {
            prefs.dismissXiaomiSetup()
            doneChannel.trySend(Unit)
        }
    }

    private fun setFallback(stepId: String?) {
        fallbackStepId.value = stepId
        savedStateHandle[KEY_FALLBACK_STEP] = stepId
    }

    private companion object {
        const val ARG_FROM_SETTINGS = "fromSettings"
        const val KEY_INITIALIZED = "xiaomi_setup_initialized"
        const val KEY_FALLBACK_STEP = "xiaomi_fallback_step"
    }
}
