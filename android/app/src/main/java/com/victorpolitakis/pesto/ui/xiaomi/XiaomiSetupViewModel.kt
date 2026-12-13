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

/** UI state for the guided Xiaomi / HyperOS keep-alive onboarding steps. */
data class XiaomiSetupState(
    val stepIndex: Int = 0,
    val totalSteps: Int = HyperOsStep.entries.size,
    val step: HyperOsStep = HyperOsStep.LOCK_SCREEN_CLEAN,
    val settingsOpenedForStep: Boolean = false,
    val showFallbackDirections: Boolean = false,
    val canOpenAutostartList: Boolean = false,
    val killKind: HyperOsKillKind? = null,
    val loading: Boolean = true,
) {
    val isFirstStep: Boolean get() = stepIndex == 0
    val isLastStep: Boolean get() = stepIndex >= totalSteps - 1
}

/**
 * Coordinates the 3-step Xiaomi / HyperOS keep-alive flow.
 *
 * Progress (current step, opened-settings state, self-confirmed steps, and any active
 * kill-recovery banner) is persisted in [PermissionPrefs] DataStore and paired with
 * [SavedStateHandle] so neither rotation nor background process death while in HyperOS
 * Settings loses the user's place.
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

    /** Emits once when the user finishes, skips the last step, or closes the screen. */
    val finished: Flow<Unit> = doneChannel.receiveAsFlow()

    val state: StateFlow<XiaomiSetupState> = combine(
        prefs.xiaomiProgress,
        fallbackStepId,
    ) { progress, fallbackId ->
        val step = HyperOsStep.entries[progress.stepIndex]
        XiaomiSetupState(
            stepIndex = progress.stepIndex,
            totalSteps = HyperOsStep.entries.size,
            step = step,
            settingsOpenedForStep = step in progress.settingsOpenedSteps,
            showFallbackDirections = fallbackId == step.id,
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
        val current = state.value.step
        val outcome = opener.openStep(current)
        val fallback = outcome != OpenSettingsOutcome.OPENED_TARGET
        setFallbackStep(if (fallback) current.id else null)
        viewModelScope.launch { prefs.markXiaomiSettingsOpened(current) }
    }

    fun onOpenAutostartList() {
        val current = state.value.step
        val outcome = opener.openAutostartList()
        if (outcome != OpenSettingsOutcome.OPENED_TARGET) {
            setFallbackStep(current.id)
        }
        viewModelScope.launch { prefs.markXiaomiSettingsOpened(current) }
    }

    fun onConfirmStep() {
        val current = state.value
        val nextIndex = if (current.isLastStep) null else current.stepIndex + 1
        setFallbackStep(null)
        viewModelScope.launch {
            prefs.confirmXiaomiStep(current.step, nextIndex)
            if (nextIndex == null) doneChannel.trySend(Unit)
        }
    }

    fun onSkipStep() {
        val current = state.value
        val nextIndex = if (current.isLastStep) null else current.stepIndex + 1
        setFallbackStep(null)
        viewModelScope.launch {
            prefs.skipXiaomiStep(nextIndex)
            if (nextIndex == null) doneChannel.trySend(Unit)
        }
    }

    fun onPreviousStep() {
        val current = state.value
        if (current.isFirstStep) return
        setFallbackStep(null)
        viewModelScope.launch { prefs.setXiaomiStepIndex(current.stepIndex - 1) }
    }

    fun onClose() {
        setFallbackStep(null)
        viewModelScope.launch {
            prefs.dismissXiaomiSetup()
            doneChannel.trySend(Unit)
        }
    }

    private fun setFallbackStep(stepId: String?) {
        fallbackStepId.value = stepId
        savedStateHandle[KEY_FALLBACK_STEP] = stepId
    }

    private companion object {
        const val ARG_FROM_SETTINGS = "fromSettings"
        const val KEY_INITIALIZED = "xiaomi_setup_initialized"
        const val KEY_FALLBACK_STEP = "xiaomi_fallback_step"
    }
}
