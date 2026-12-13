package com.victorpolitakis.pesto

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainViewModelTest {
    @Test
    fun `requestXiaomiSetup stays active until NavHost opens XiaomiSetup, then clears cleanly`() {
        val vm = MainViewModel(checkHost = {}, savedStateHandle = SavedStateHandle())
        assertFalse(vm.isXiaomiSetupActive)

        vm.requestXiaomiSetup()
        assertTrue(vm.isXiaomiSetupActive)

        // Initial Home composition before openXiaomiSetup navigates must not clear pending active state.
        assertFalse(vm.syncXiaomiSetupActive(false))
        assertTrue(vm.isXiaomiSetupActive)

        // NavHost enters XiaomiSetup, then pops back.
        assertFalse(vm.syncXiaomiSetupActive(true))
        assertTrue(vm.isXiaomiSetupActive)

        assertFalse(vm.syncXiaomiSetupActive(false))
        assertFalse(vm.isXiaomiSetupActive)
    }

    @Test
    fun `stale xiaomi_setup_active restored after process death is cleared when NavHost starts elsewhere`() {
        val vm = MainViewModel(checkHost = {}, savedStateHandle = SavedStateHandle(mapOf("xiaomi_setup_active" to true)))
        assertTrue(vm.isXiaomiSetupActive)

        val clearedStale = vm.syncXiaomiSetupActive(false)
        assertTrue(clearedStale)
        assertFalse(vm.isXiaomiSetupActive)
    }

    @Test
    fun `restored xiaomi_setup_active is preserved when NavHost actually restores XiaomiSetup`() {
        val vm = MainViewModel(checkHost = {}, savedStateHandle = SavedStateHandle(mapOf("xiaomi_setup_active" to true)))

        assertFalse(vm.syncXiaomiSetupActive(true))
        assertTrue(vm.isXiaomiSetupActive)

        // Closing afterwards is a normal close, not stale clearing.
        assertFalse(vm.syncXiaomiSetupActive(false))
        assertFalse(vm.isXiaomiSetupActive)
    }
}
