package com.victorpolitakis.pesto.accessibility

import android.view.accessibility.AccessibilityEvent

/** How urgently an update should run. */
enum class UpdateUrgency {
    /** Window, IME or focus transitions: run on the leading edge and coalesce only within one frame. */
    IMMEDIATE,

    /** Content mutations while a keyboard or editor is active: leading + trailing throttle. */
    CONTENT,
}

/**
 * Leading-edge + trailing coalescing scheduler for accessibility updates.
 *
 * Unlike a trailing-edge debounce (which cancels and reposts on every event and starves
 * during keyboard slide-in animations or paste bursts), this runs immediately on the first
 * event and guarantees a bounded trailing run without ever pushing an existing deadline back.
 */
class UpdateScheduler(
    private val nowMs: () -> Long,
    private val scheduleDelayed: (delayMs: Long, task: () -> Unit) -> Unit,
    private val cancelDelayed: () -> Unit,
    private val onUpdate: () -> Unit,
    private val urgentMinIntervalMs: Long = 16L,
    private val contentMinIntervalMs: Long = 50L,
) {
    private var lastRunMs: Long = Long.MIN_VALUE
    private var scheduledAtMs: Long? = null
    private var running = false

    fun request(urgency: UpdateUrgency) {
        val now = nowMs()
        val minInterval = if (urgency == UpdateUrgency.IMMEDIATE) urgentMinIntervalMs else contentMinIntervalMs
        val earliest = if (lastRunMs == Long.MIN_VALUE) now else lastRunMs + minInterval
        if (now >= earliest && !running) {
            runNow(now)
            return
        }
        scheduleAt(maxOf(earliest, now), now)
    }

    /**
     * Runs immediately on the current turn without waiting for [urgentMinIntervalMs],
     * used for keyboard-appearance transitions so an earlier empty startInput check never
     * delays showing the mic button by a frame.
     */
    fun requestNow() {
        val now = nowMs()
        if (!running) {
            runNow(now)
            return
        }
        scheduleAt(now, now)
    }

    /** Schedules a verification pass after [delayMs], unless an earlier update is already pending. */
    fun scheduleFollowUp(delayMs: Long) {
        val now = nowMs()
        scheduleAt(now + delayMs.coerceAtLeast(1L), now)
    }

    fun cancel() {
        scheduledAtMs = null
        cancelDelayed()
    }

    private fun scheduleAt(targetMs: Long, now: Long) {
        val existing = scheduledAtMs
        if (existing != null && targetMs >= existing) return
        cancelDelayed()
        scheduledAtMs = targetMs
        scheduleDelayed((targetMs - now).coerceAtLeast(0L)) {
            scheduledAtMs = null
            runNow(nowMs())
        }
    }

    private fun runNow(now: Long) {
        if (scheduledAtMs != null) {
            scheduledAtMs = null
            cancelDelayed()
        }
        lastRunMs = now
        running = true
        try {
            onUpdate()
        } finally {
            running = false
        }
    }

    companion object {
        /**
         * Classifies an accessibility event. Returns null when idle so scrolling or animations
         * in other apps do not trigger window/node queries when no keyboard or editor is active.
         */
        fun classifyEvent(
            eventType: Int,
            keyboardVisible: Boolean,
            hasActiveEditor: Boolean,
            isImePackage: Boolean = false,
        ): UpdateUrgency? = when (eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            -> UpdateUrgency.IMMEDIATE

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> when {
                isImePackage -> UpdateUrgency.IMMEDIATE
                !keyboardVisible && !hasActiveEditor -> null
                else -> UpdateUrgency.CONTENT
            }

            else -> null
        }
    }
}
