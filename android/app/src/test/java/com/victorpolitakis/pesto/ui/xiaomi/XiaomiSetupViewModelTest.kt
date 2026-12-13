package com.victorpolitakis.pesto.ui.xiaomi

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.FakeLog
import com.victorpolitakis.pesto.permissions.HyperOsKillEvent
import com.victorpolitakis.pesto.permissions.HyperOsKillKind
import com.victorpolitakis.pesto.permissions.HyperOsSettingsOpener
import com.victorpolitakis.pesto.permissions.PermissionPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class XiaomiSetupViewModelTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var storeScope: CoroutineScope
    private lateinit var prefs: PermissionPrefs
    private lateinit var opener: HyperOsSettingsOpener

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(tempFolder.root, "vm_prefs.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        prefs = PermissionPrefs(store)
        opener = HyperOsSettingsOpener(ApplicationProvider.getApplicationContext<Context>(), FakeLog())
    }

    @After
    fun tearDown() {
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun `confirming single screen marks setup done and emits finished`() = runBlocking {
        val vm = XiaomiSetupViewModel(prefs, opener, SavedStateHandle())
        val initial = withTimeout(5_000) { vm.state.first { !it.loading } }
        assertFalse(initial.settingsOpened)
        assertNull(initial.killKind)

        vm.onConfirm()
        withTimeout(5_000) { vm.finished.first() }

        assertTrue(prefs.isXiaomiSetupDone())
    }

    @Test
    fun `skipping single screen marks setup done and emits finished`() = runBlocking {
        val vm = XiaomiSetupViewModel(prefs, opener, SavedStateHandle())
        withTimeout(5_000) { vm.state.first { !it.loading } }

        vm.onSkip()
        withTimeout(5_000) { vm.finished.first() }

        assertTrue(prefs.isXiaomiSetupDone())
    }

    @Test
    fun `stale fallback step id from removed step is ignored safely`() = runBlocking {
        val file = File(tempFolder.root, "midflow_vm.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        store.edit {
            it[intPreferencesKey("xiaomi_step_index")] = 2
            it[stringSetPreferencesKey("xiaomi_confirmed_steps")] = setOf("lock_screen_clean")
            it[stringSetPreferencesKey("xiaomi_settings_opened_steps")] = setOf("lock_in_recents")
        }
        val migratedPrefs = PermissionPrefs(store)
        val savedState = SavedStateHandle(mapOf("xiaomi_fallback_step" to "lock_screen_clean"))

        val vm = XiaomiSetupViewModel(migratedPrefs, opener, savedState)
        val state = withTimeout(5_000) { vm.state.first { !it.loading } }

        assertFalse(state.showFallbackDirections)
        assertFalse(state.settingsOpened)
    }

    @Test
    fun `reopening from Settings preserves completion and clears opened-settings state`() = runBlocking {
        val file = File(tempFolder.root, "settings_reopen.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        store.edit {
            it[intPreferencesKey("xiaomi_setup_version")] = 2
            it[booleanPreferencesKey("xiaomi_shown")] = true
            it[stringSetPreferencesKey("xiaomi_settings_opened_steps")] = setOf("autostart_battery")
        }
        val completedPrefs = PermissionPrefs(store)
        val vm = XiaomiSetupViewModel(completedPrefs, opener, SavedStateHandle(mapOf("fromSettings" to true)))
        val state = withTimeout(5_000) { vm.state.first { !it.loading && !it.settingsOpened } }

        assertTrue(completedPrefs.isXiaomiSetupDone())
        assertFalse(state.settingsOpened)
    }

    @Test
    fun `recovery mode exposes killKind and closing clears recovery without re-asking`() = runBlocking {
        prefs.confirmXiaomiSetup()
        prefs.setAccessibilityEverGranted()
        prefs.beginKillRecovery(
            HyperOsKillEvent(HyperOsKillKind.SWIPE_UP_CLEAN, timestamp = 12_345L, reason = 13, description = "SwipeUpClean"),
        )

        val vm = XiaomiSetupViewModel(prefs, opener, SavedStateHandle())
        val state = withTimeout(5_000) { vm.state.first { !it.loading } }
        assertEquals(HyperOsKillKind.SWIPE_UP_CLEAN, state.killKind)

        vm.onClose()
        withTimeout(5_000) { vm.finished.first() }

        assertTrue(prefs.isXiaomiSetupDone())
        assertFalse(prefs.xiaomiProgress.first().recoveryActive)
    }
}
