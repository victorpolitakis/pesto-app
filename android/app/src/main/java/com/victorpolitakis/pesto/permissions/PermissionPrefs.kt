package com.victorpolitakis.pesto.permissions

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.permissionStore by preferencesDataStore("permissions")

/** Snapshot of persisted HyperOS keep-alive onboarding state (survives rotation & process death). */
data class XiaomiSetupProgress(
    val setupVersion: Int = 0,
    val stepIndex: Int = 0,
    val confirmedSteps: Set<HyperOsStep> = emptySet(),
    val settingsOpenedSteps: Set<HyperOsStep> = emptySet(),
    val recoveryActive: Boolean = false,
    val recoveryKind: HyperOsKillKind? = null,
) {
    /**
     * True once the user finished or skipped the v2 HyperOS steps and no kill-recovery prompt
     * is pending. Users who only passed the legacy `xiaomi_shown` flag have `setupVersion == 0`,
     * so they see the new steps once.
     */
    val isOnboardingDone: Boolean
        get() = setupVersion >= PermissionPrefs.CURRENT_XIAOMI_SETUP_VERSION && !recoveryActive
}

/**
 * What C3 remembers: whether the user has already answered "Deny" for the
 * microphone, HyperOS keep-alive progress (versioned so v1 users see the new
 * lock-screen step once), and whether accessibility was previously granted
 * (for one-shot recovery after a HyperOS force-stop / LockScreenClean / SwipeUpClean kill).
 *
 * For the microphone: only an actual deny counts: a dialog closed without an
 * answer does not, so the second request still shows the system dialog
 * (found on the POCO, 28/10). After a deny, "no rationale" means the system
 * dialog no longer appears, and only App info is left.
 */
@Singleton
class PermissionPrefs internal constructor(private val store: DataStore<Preferences>) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.permissionStore)

    private val micDenied = booleanPreferencesKey("mic_denied")
    private val legacyXiaomiShown = booleanPreferencesKey("xiaomi_shown")
    private val xiaomiSetupVersion = intPreferencesKey("xiaomi_setup_version")
    private val xiaomiStepIndex = intPreferencesKey("xiaomi_step_index")
    private val xiaomiConfirmedSteps = stringSetPreferencesKey("xiaomi_confirmed_steps")
    private val xiaomiSettingsOpenedSteps = stringSetPreferencesKey("xiaomi_settings_opened_steps")
    private val accessibilityEverGranted = booleanPreferencesKey("accessibility_ever_granted")
    private val lastHandledKillTimestamp = longPreferencesKey("last_handled_kill_timestamp")
    private val xiaomiRecoveryActive = booleanPreferencesKey("xiaomi_recovery_active")
    private val xiaomiRecoveryKind = stringPreferencesKey("xiaomi_recovery_kind")

    val xiaomiProgress: Flow<XiaomiSetupProgress> = store.data.map { prefs ->
        val rawIndex = prefs[xiaomiStepIndex] ?: 0
        val clampedIndex = rawIndex.coerceIn(0, HyperOsStep.entries.lastIndex)
        XiaomiSetupProgress(
            setupVersion = prefs[xiaomiSetupVersion] ?: 0,
            stepIndex = clampedIndex,
            confirmedSteps = prefs[xiaomiConfirmedSteps].orEmpty().mapNotNull(HyperOsStep::fromId).toSet(),
            settingsOpenedSteps = prefs[xiaomiSettingsOpenedSteps].orEmpty().mapNotNull(HyperOsStep::fromId).toSet(),
            recoveryActive = prefs[xiaomiRecoveryActive] == true,
            recoveryKind = HyperOsKillKind.fromName(prefs[xiaomiRecoveryKind]),
        )
    }

    suspend fun wasMicDenied(): Boolean = store.data.map { it[micDenied] == true }.first()

    suspend fun setMicDenied() {
        store.edit { it[micDenied] = true }
    }

    suspend fun isXiaomiSetupDone(): Boolean = xiaomiProgress.first().isOnboardingDone

    suspend fun setXiaomiStepIndex(index: Int) {
        val clamped = index.coerceIn(0, HyperOsStep.entries.lastIndex)
        store.edit { it[xiaomiStepIndex] = clamped }
    }

    suspend fun markXiaomiSettingsOpened(step: HyperOsStep) {
        store.edit { prefs ->
            prefs[xiaomiSettingsOpenedSteps] = prefs[xiaomiSettingsOpenedSteps].orEmpty() + step.id
        }
    }

    /** Records user self-confirmation for [step] and either advances to [nextIndex] or finishes setup. */
    suspend fun confirmXiaomiStep(step: HyperOsStep, nextIndex: Int?) {
        store.edit { prefs ->
            prefs[xiaomiConfirmedSteps] = prefs[xiaomiConfirmedSteps].orEmpty() + step.id
            advanceOrFinish(prefs, nextIndex)
        }
    }

    /** Skips the current step and either advances to [nextIndex] or finishes setup. */
    suspend fun skipXiaomiStep(nextIndex: Int?) {
        store.edit { prefs ->
            advanceOrFinish(prefs, nextIndex)
        }
    }

    /**
     * Dismisses the screen without blocking the app. Any active kill-recovery prompt is cleared
     * so the same exit event never nags again; during initial onboarding, the current step index
     * is preserved so resuming continues where the user left off.
     */
    suspend fun dismissXiaomiSetup() {
        store.edit { prefs ->
            if (prefs[xiaomiRecoveryActive] == true) {
                prefs[xiaomiRecoveryActive] = false
                prefs.remove(xiaomiRecoveryKind)
                prefs[xiaomiStepIndex] = 0
                prefs.remove(xiaomiSettingsOpenedSteps)
            }
        }
    }

    /** Reopening from Settings after completion starts cleanly at step 0 without undoing completion. */
    suspend fun prepareXiaomiFromSettings() {
        store.edit { prefs ->
            val version = prefs[xiaomiSetupVersion] ?: 0
            val recovery = prefs[xiaomiRecoveryActive] == true
            if (version >= CURRENT_XIAOMI_SETUP_VERSION && !recovery) {
                prefs[xiaomiStepIndex] = 0
                prefs.remove(xiaomiSettingsOpenedSteps)
            }
        }
    }

    suspend fun wasAccessibilityEverGranted(): Boolean =
        store.data.map { it[accessibilityEverGranted] == true }.first()

    suspend fun setAccessibilityEverGranted() {
        store.edit { it[accessibilityEverGranted] = true }
    }

    suspend fun lastHandledKillTimestamp(): Long =
        store.data.map { it[lastHandledKillTimestamp] ?: 0L }.first()

    /**
     * Atomically records [event]'s timestamp as handled (so it can never trigger twice) and
     * activates the recovery pass from step 0 with the one-sentence explanation.
     */
    suspend fun beginKillRecovery(event: HyperOsKillEvent) {
        store.edit { prefs ->
            prefs[lastHandledKillTimestamp] = event.timestamp
            prefs[xiaomiRecoveryActive] = true
            prefs[xiaomiRecoveryKind] = event.kind.name
            prefs[xiaomiStepIndex] = 0
            prefs.remove(xiaomiSettingsOpenedSteps)
        }
    }

    private fun advanceOrFinish(prefs: androidx.datastore.preferences.core.MutablePreferences, nextIndex: Int?) {
        if (nextIndex != null && nextIndex in HyperOsStep.entries.indices) {
            prefs[xiaomiStepIndex] = nextIndex
        } else {
            prefs[xiaomiSetupVersion] = CURRENT_XIAOMI_SETUP_VERSION
            prefs[legacyXiaomiShown] = true
            prefs[xiaomiRecoveryActive] = false
            prefs.remove(xiaomiRecoveryKind)
            prefs[xiaomiStepIndex] = 0
            prefs.remove(xiaomiSettingsOpenedSteps)
        }
    }

    companion object {
        /**
         * Version 1 was the legacy single `xiaomi_shown` boolean (without the lock-screen setting).
         * Version 2 adds the 3-step HyperOS flow including "Clear memory when device is locked".
         */
        const val CURRENT_XIAOMI_SETUP_VERSION = 2
    }
}
