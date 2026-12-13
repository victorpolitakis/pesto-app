package com.victorpolitakis.pesto.accessibility

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSchedulerTest {
    private var now = 1000L
    private var pendingAt: Long? = null
    private var pendingTask: (() -> Unit)? = null
    private val runs = mutableListOf<Long>()

    private val scheduler = UpdateScheduler(
        nowMs = { now },
        scheduleDelayed = { delayMs, task ->
            pendingAt = now + delayMs
            pendingTask = task
        },
        cancelDelayed = {
            pendingAt = null
            pendingTask = null
        },
        onUpdate = { runs += now },
        urgentMinIntervalMs = 16L,
        contentMinIntervalMs = 50L,
    )

    private fun advanceTo(targetMs: Long) {
        while (pendingAt != null && pendingAt!! <= targetMs) {
            now = pendingAt!!
            val task = pendingTask!!
            pendingAt = null
            pendingTask = null
            task()
        }
        now = targetMs
    }

    @Test
    fun `first immediate event runs synchronously with zero delay`() {
        scheduler.request(UpdateUrgency.IMMEDIATE)
        assertEquals(listOf(1000L), runs)
        assertNull(pendingAt)
    }

    @Test
    fun `burst of events during keyboard animation does not starve updates`() {
        // 12 events spaced 5ms apart (55ms total): a trailing 80ms debounce would run 0 times until t=1135.
        for (i in 0 until 12) {
            advanceTo(1000L + i * 5L)
            scheduler.request(UpdateUrgency.IMMEDIATE)
        }
        advanceTo(1100L)
        assertEquals("first run must be immediate", 1000L, runs.first())
        assertTrue("burst must fire repeatedly instead of starving, got $runs", runs.size >= 4)
        for (i in 1 until runs.size) {
            assertTrue("runs should stay throttled >= 16ms apart: $runs", runs[i] - runs[i - 1] >= 16L)
        }
        assertTrue("final trailing run must land promptly after last event: $runs", runs.last() <= 1075L)
    }

    @Test
    fun `multiple events inside one frame coalesce into a single trailing run`() {
        scheduler.request(UpdateUrgency.IMMEDIATE)
        now = 1002L
        scheduler.request(UpdateUrgency.IMMEDIATE)
        now = 1005L
        scheduler.request(UpdateUrgency.IMMEDIATE)
        now = 1010L
        scheduler.request(UpdateUrgency.IMMEDIATE)
        assertEquals(listOf(1000L), runs)
        assertEquals(1016L, pendingAt)
        advanceTo(1016L)
        assertEquals(listOf(1000L, 1016L), runs)
    }

    @Test
    fun `immediate event promotes a slower pending content timer`() {
        scheduler.request(UpdateUrgency.CONTENT) // runs at 1000
        now = 1005L
        scheduler.request(UpdateUrgency.CONTENT) // schedules at 1050
        assertEquals(1050L, pendingAt)

        now = 1010L
        scheduler.request(UpdateUrgency.IMMEDIATE) // promotes to 1016
        assertEquals(1016L, pendingAt)
        advanceTo(1016L)
        assertEquals(listOf(1000L, 1016L), runs)
    }

    @Test
    fun `content event never pushes back an earlier pending timer`() {
        scheduler.request(UpdateUrgency.IMMEDIATE) // runs at 1000
        now = 1005L
        scheduler.request(UpdateUrgency.IMMEDIATE) // schedules at 1016
        now = 1010L
        scheduler.request(UpdateUrgency.CONTENT) // would want 1050, must keep 1016
        assertEquals(1016L, pendingAt)
    }

    @Test
    fun `content burst is throttled at 50ms without starving`() {
        for (i in 0 until 12) {
            advanceTo(1000L + i * 10L)
            scheduler.request(UpdateUrgency.CONTENT)
        }
        advanceTo(1200L)
        assertEquals(listOf(1000L, 1050L, 1100L, 1150L), runs)
    }

    @Test
    fun `follow-up schedules verification and cancel clears it`() {
        scheduler.scheduleFollowUp(100L)
        assertEquals(1100L, pendingAt)
        scheduler.scheduleFollowUp(200L) // later follow-up does not push 1100 back
        assertEquals(1100L, pendingAt)
        scheduler.cancel()
        assertNull(pendingAt)
    }

    @Test
    fun `idle content events are ignored when no keyboard or editor is active`() {
        assertNull(
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                keyboardVisible = false,
                hasActiveEditor = false,
            ),
        )
        assertEquals(
            UpdateUrgency.CONTENT,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                keyboardVisible = true,
                hasActiveEditor = false,
            ),
        )
        assertEquals(
            UpdateUrgency.CONTENT,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                keyboardVisible = false,
                hasActiveEditor = true,
            ),
        )
        assertEquals(
            UpdateUrgency.IMMEDIATE,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                keyboardVisible = false,
                hasActiveEditor = false,
            ),
        )
        assertEquals(
            UpdateUrgency.IMMEDIATE,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                keyboardVisible = false,
                hasActiveEditor = false,
            ),
        )
        assertEquals(
            UpdateUrgency.IMMEDIATE,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                keyboardVisible = false,
                hasActiveEditor = false,
            ),
        )
    }

    @Test
    fun `requestNow bypasses active cooldown and cancels pending delayed run`() {
        scheduler.request(UpdateUrgency.IMMEDIATE) // runs at 1000
        now = 1004L
        scheduler.request(UpdateUrgency.IMMEDIATE) // scheduled for 1016
        assertEquals(1016L, pendingAt)

        now = 1006L
        scheduler.requestNow() // must run immediately at 1006 despite 16ms cooldown
        assertEquals(listOf(1000L, 1006L), runs)
        assertNull(pendingAt)
    }

    @Test
    fun `IME package content events are promoted to IMMEDIATE even before keyboardVisible flips`() {
        assertEquals(
            UpdateUrgency.IMMEDIATE,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                keyboardVisible = false,
                hasActiveEditor = false,
                isImePackage = true,
            ),
        )
        assertEquals(
            UpdateUrgency.IMMEDIATE,
            UpdateScheduler.classifyEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                keyboardVisible = true,
                hasActiveEditor = true,
                isImePackage = true,
            ),
        )
    }
}
