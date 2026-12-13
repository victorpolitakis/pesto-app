package com.victorpolitakis.pesto

import com.victorpolitakis.pesto.nav.SettingsSection
import com.victorpolitakis.pesto.permissions.PermissionFlow
import com.victorpolitakis.pesto.permissions.Requirement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * The startup intro (MainActivity calls [MainViewModel.startIntroIfNeeded] in onCreate): it is
 * shown for at least MIN_INTRO_MS, never for more than MAX_INTRO_MS, and never blocks the app
 * whatever the host does (fast, down, slow, hung). It is shown once, so a rotation does not
 * bring it back, and the permission flow survives the rotation with it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelStartupTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.viewModel(
        checkHost: suspend () -> Unit,
        minIntroMs: Long = MainViewModel.MIN_INTRO_MS,
        maxIntroMs: Long = MainViewModel.MAX_INTRO_MS,
        waitForHost: Boolean = true,
    ) = MainViewModel(
        checkHost = checkHost,
        minIntroMs = minIntroMs,
        maxIntroMs = maxIntroMs,
        clock = { testScheduler.currentTime },
        wait = { delay(it) },
        waitForHost = { waitForHost },
    )

    /** Virtual time, with the tasks that fall exactly on the new moment also run. */
    private fun TestScope.advance(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    @Test
    fun `the intro sits for the whole minimum, then hides - a fast host does not shorten it`() = runTest(mainDispatcher.scheduler) {
        var checks = 0
        val vm = viewModel({
            checks++
            delay(50)
        })

        vm.startIntroIfNeeded()
        assertTrue("the intro is on at cold start", vm.introVisible.value)

        advance(299)
        assertTrue("the intro is still on at 299ms", vm.introVisible.value)
        assertEquals("the host check is done already", 1, checks)

        advance(1)
        assertFalse("the intro hides exactly at the minimum", vm.introVisible.value)
        assertEquals(MainViewModel.MIN_INTRO_MS, testScheduler.currentTime)
    }

    @Test
    fun `a host that is down at once still keeps the intro for the minimum, and never blocks`() = runTest(mainDispatcher.scheduler) {
        val vm = viewModel({
            delay(10)
            throw IOException("connection refused")
        })

        vm.startIntroIfNeeded()
        assertTrue(vm.introVisible.value)

        advance(299)
        assertTrue("a failed check is not a reason to hide early", vm.introVisible.value)

        advance(1)
        assertFalse(vm.introVisible.value)
        assertEquals(MainViewModel.MIN_INTRO_MS, testScheduler.currentTime)
    }

    @Test
    fun `a slow host hides the intro when the check ends, without waiting extra`() = runTest(mainDispatcher.scheduler) {
        val vm = viewModel({ delay(1_200) })

        vm.startIntroIfNeeded()
        advance(1_199)
        assertTrue("still checking at 1199ms", vm.introVisible.value)

        advance(1)
        assertFalse("hidden as soon as the check ends", vm.introVisible.value)
        assertEquals(1_200, testScheduler.currentTime)
    }

    @Test
    fun `after the first launch a slow host does not hold the intro, and its check still finishes`() = runTest(mainDispatcher.scheduler) {
        var checked = false
        val vm = viewModel(
            checkHost = {
                delay(1_200)
                checked = true
            },
            waitForHost = false,
        )

        vm.startIntroIfNeeded()
        advance(MainViewModel.MIN_INTRO_MS)
        assertFalse(vm.introVisible.value)
        assertFalse(checked)

        advance(1_200)
        assertTrue("the check goes on behind the app", checked)
    }

    @Test
    fun `a hung host is capped at the maximum - the intro hides at 2000ms, never blocks`() = runTest(mainDispatcher.scheduler) {
        var cancelled = false
        val vm = viewModel({
            try {
                delay(10_000)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        })

        vm.startIntroIfNeeded()
        advance(1_999)
        assertTrue("still on at 1999ms with a hung host", vm.introVisible.value)

        advance(1)
        assertFalse("the cap hides the intro", vm.introVisible.value)
        assertEquals("capped, not 10s", MainViewModel.MAX_INTRO_MS, testScheduler.currentTime)
        assertTrue("the hung check was cancelled", cancelled)

        // And it stays hidden: the cancelled check never comes back to hide it twice or crash.
        advance(10_000)
        assertFalse(vm.introVisible.value)
    }

    @Test
    fun `the intro is shown once - a rotation or a return from a dialog does not re-run the check`() = runTest(mainDispatcher.scheduler) {
        var checks = 0
        val vm = viewModel({
            checks++
            delay(50)
        })

        vm.startIntroIfNeeded()
        advance(MainViewModel.MIN_INTRO_MS)
        assertFalse(vm.introVisible.value)
        assertEquals(1, checks)

        // Rotation: the ViewModel survives, onCreate calls it again.
        vm.startIntroIfNeeded()
        assertFalse("the intro does not come back", vm.introVisible.value)
        advance(10_000)
        assertFalse(vm.introVisible.value)
        assertEquals("the host was checked once", 1, checks)
    }

    @Test
    fun `the permission flow survives a rotation, and a changed order starts over`() = runTest(mainDispatcher.scheduler) {
        val vm = viewModel({ delay(50) })
        val order = listOf(Requirement.MICROPHONE, Requirement.ACCESSIBILITY, Requirement.BATTERY)

        val flow = vm.flow(order)
        assertEquals(Requirement.MICROPHONE, flow.next(setOf(Requirement.MICROPHONE, Requirement.ACCESSIBILITY)))

        // Rotation: the same ViewModel gives the same flow, so what was asked is remembered.
        assertSame(flow, vm.flow(order))
        assertEquals(Requirement.ACCESSIBILITY, vm.flow(order).next(setOf(Requirement.ACCESSIBILITY)))

        // A different order (the overlay method changed) is a new visit: it starts over.
        val changed: PermissionFlow = vm.flow(listOf(Requirement.ACCESSIBILITY))
        assertNotSame(flow, changed)
        assertEquals(Requirement.ACCESSIBILITY, changed.next(setOf(Requirement.ACCESSIBILITY)))
    }

    @Test
    fun `the intro minimum and maximum are the documented ones`() {
        assertEquals(300L, MainViewModel.MIN_INTRO_MS)
        assertEquals(2_000L, MainViewModel.MAX_INTRO_MS)
    }

    @Test
    fun `requests for Settings reach the navigation`() = runTest(mainDispatcher.scheduler) {
        val vm = viewModel({ delay(50) })
        val requested = mutableListOf<SettingsSection>()
        val job = launch { vm.openSettings.collect { requested += it } }
        advance(0)

        vm.requestSettings(SettingsSection.BACKEND)
        vm.requestSettings(SettingsSection.PERMISSIONS)
        advance(0)

        assertEquals(listOf(SettingsSection.BACKEND, SettingsSection.PERMISSIONS), requested)
        job.cancel()
    }
}