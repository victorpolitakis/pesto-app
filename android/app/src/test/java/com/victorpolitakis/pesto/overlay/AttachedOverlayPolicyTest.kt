package com.victorpolitakis.pesto.overlay

import android.content.res.Configuration
import android.text.InputType
import com.victorpolitakis.pesto.dictation.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachedOverlayPolicyTest {
    private val portrait = Configuration.ORIENTATION_PORTRAIT
    private val landscape = Configuration.ORIENTATION_LANDSCAPE
    private val portraitWindowAnchor = Bounds(965, 1381, 1075, 1497)
    private val portraitScreenAnchor = Bounds(965, 1517, 1075, 1633)
    private val portraitImeBounds = Bounds(0, 1517, 1080, 2400)

    @Test
    fun `geometry clamps right edge in portrait without clipping`() {
        val placement = AttachedButtonGeometry.compute(
            windowBounds = portraitWindowAnchor,
            screenAnchor = portraitScreenAnchor,
            imeBounds = portraitImeBounds,
            minSize = 126,
        )

        assertEquals(126, placement.size)
        assertEquals(954, placement.windowX)
        assertEquals(1376, placement.windowY)
        assertEquals(Bounds(954, 1512, 1080, 1638), placement.touchBounds)
    }

    @Test
    fun `geometry handles landscape display cutout and larger mic key`() {
        val placement = AttachedButtonGeometry.compute(
            windowBounds = Bounds(2122, 320, 2264, 428),
            screenAnchor = Bounds(2258, 394, 2400, 502),
            imeBounds = Bounds(136, 394, 2400, 1080),
            minSize = 126,
        )

        assertEquals(142, placement.size)
        assertEquals(2122, placement.windowX)
        assertEquals(303, placement.windowY)
        assertEquals(Bounds(2258, 377, 2400, 519), placement.touchBounds)
    }

    @Test
    fun `geometry handles floating or one-handed keyboard inset from screen edges`() {
        val placement = AttachedButtonGeometry.compute(
            windowBounds = Bounds(680, 12, 780, 108),
            screenAnchor = Bounds(900, 1412, 1000, 1508),
            imeBounds = Bounds(220, 1400, 1020, 2200),
            minSize = 126,
        )

        assertEquals(126, placement.size)
        assertEquals(667, placement.windowX)
        assertEquals(0, placement.windowY)
        assertEquals(Bounds(887, 1397, 1013, 1523), placement.touchBounds)
    }

    @Test
    fun `start input policy defaults hidden on null package, TYPE_NULL, passwords, and disallowed fields`() {
        assertTrue(
            StartInputPolicy.isAllowedForPreShow(
                packageName = "com.example.chat",
                inputType = InputType.TYPE_CLASS_TEXT,
                imeOptions = 0,
                hint = "Message",
            ),
        )
        assertFalse(StartInputPolicy.isAllowedForPreShow(null, InputType.TYPE_CLASS_TEXT, 0, null))
        assertFalse(StartInputPolicy.isAllowedForPreShow("", InputType.TYPE_CLASS_TEXT, 0, null))
        assertFalse(StartInputPolicy.isAllowedForPreShow("com.example.chat", InputType.TYPE_NULL, 0, null))

        val passwordTypes = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        for (type in passwordTypes) {
            assertFalse(
                "Expected password inputType=$type to be blocked before IME shows",
                StartInputPolicy.isAllowedForPreShow("com.example.login", type, 0, null),
            )
        }

        val disallowedClasses = listOf(
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME,
        )
        for (type in disallowedClasses) {
            assertFalse(
                "Expected inputType=$type to be blocked before IME shows",
                StartInputPolicy.isAllowedForPreShow("com.example.form", type, 0, null),
            )
        }
    }

    @Test
    fun `attach lifecycle plans initial, steady update, ime_reshown, window_changed, and orientation_changed`() {
        val state = WindowAttachmentState()

        assertEquals(AttachPlan(forceReattach = true, reason = "initial"), state.planAttach(38, portrait, overlayReady = false))

        state.onKeyboardVisibilityChanged(true)
        state.onAttachSucceeded(38, portrait, portraitWindowAnchor, imeTop = 1517)
        assertTrue(state.isAlreadyAttachedToSame(38, portrait, overlayReady = true))
        assertEquals(AttachPlan(forceReattach = false, reason = "update"), state.planAttach(38, portrait, overlayReady = true))

        // Keyboard closes -> surface recreated on next show, so reattach is required.
        state.onKeyboardVisibilityChanged(false)
        assertFalse(state.isAlreadyAttachedToSame(38, portrait, overlayReady = true))
        assertEquals(AttachPlan(forceReattach = true, reason = "ime_reshown"), state.planAttach(38, portrait, overlayReady = true))

        // IME process restarted with a new window ID.
        state.onAttachSucceeded(38, portrait, portraitWindowAnchor, imeTop = 1517)
        assertEquals(AttachPlan(forceReattach = true, reason = "window_changed"), state.planAttach(80, portrait, overlayReady = true))

        // Rotation invalidates cached bounds and forces reattach.
        state.onAttachSucceeded(80, portrait, portraitWindowAnchor, imeTop = 1517)
        assertTrue(state.onConfigurationChanged(landscape))
        assertNull(state.fallbackWindowBounds(80, landscape))
        assertEquals(AttachPlan(forceReattach = true, reason = "orientation_changed"), state.planAttach(80, landscape, overlayReady = true))
    }

    @Test
    fun `fast text to password switch hides immediately and never triggers early reattach`() {
        val state = WindowAttachmentState()
        state.onKeyboardVisibilityChanged(true)
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)

        // Allowed text field while keyboard open -> immediate show.
        assertEquals(
            StartInputAction.ShowImmediate,
            state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )

        // Fast switch to password field while keyboard stays open -> immediate hide & cancel.
        assertEquals(
            StartInputAction.HideAndCancel,
            state.onStartInput(allowed = false, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )
        assertFalse(state.lastAllowedStartInput)

        // Keyboard closes, then user focuses allowed field -> early reattach pulse starts.
        state.onKeyboardVisibilityChanged(false)
        assertEquals(
            StartInputAction.StartEarlyReattach(59),
            state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )

        // User instead taps a password field -> HideAndCancel immediately.
        assertEquals(
            StartInputAction.HideAndCancel,
            state.onStartInput(allowed = false, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )
    }

    @Test
    fun `same-field click only pulses for focused non-password editable in matching package`() {
        val state = WindowAttachmentState()
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)
        state.onKeyboardVisibilityChanged(false)
        state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)

        assertEquals(
            59,
            state.earlyReattachWindowForClick(
                eventIsPassword = false,
                eventPackage = "com.example.app",
                editorPackage = "com.example.app",
                isFocusedEditableNonPassword = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = true,
            ),
        )

        // Password event is always rejected.
        assertNull(
            state.earlyReattachWindowForClick(
                eventIsPassword = true,
                eventPackage = "com.example.app",
                editorPackage = "com.example.app",
                isFocusedEditableNonPassword = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = true,
            ),
        )

        // Different package or unfocused view is rejected.
        assertNull(
            state.earlyReattachWindowForClick(
                eventIsPassword = false,
                eventPackage = "com.other.app",
                editorPackage = "com.example.app",
                isFocusedEditableNonPassword = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = true,
            ),
        )
        assertNull(
            state.earlyReattachWindowForClick(
                eventIsPassword = false,
                eventPackage = "com.example.app",
                editorPackage = "com.example.app",
                isFocusedEditableNonPassword = false,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = true,
            ),
        )
    }

    @Test
    fun `close slide retains visibility while emoji panel, password, and panel open hide immediately`() {
        val state = WindowAttachmentState()
        state.onKeyboardVisibilityChanged(true)
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)
        state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)

        // Normal IME close (no_ime) keeps visual attached so close animation slides cleanly.
        assertTrue(
            state.shouldKeepVisibleOnHidden(
                reason = "no_ime",
                imeTop = null,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )

        // Mid-close no_mic_anchor (keyboard sliding down from 1517 -> 1660) keeps visual attached.
        assertTrue(
            state.shouldKeepVisibleOnHidden(
                reason = "no_mic_anchor",
                imeTop = 1660,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )

        // Emoji / clipboard panel (settled keyboard at 1517 or taller at 1192) hides immediately!
        assertFalse(
            state.shouldKeepVisibleOnHidden(
                reason = "no_mic_anchor",
                imeTop = 1517,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertFalse(
            state.shouldKeepVisibleOnHidden(
                reason = "no_mic_anchor",
                imeTop = 1192,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )

        // Password field or dictating panel always hides immediately.
        assertFalse(
            state.shouldKeepVisibleOnHidden(
                reason = "password",
                imeTop = 1517,
                fieldAllowed = false,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertFalse(
            state.shouldKeepVisibleOnHidden(
                reason = "dictating",
                imeTop = 1517,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = true,
                overlayReady = true,
            ),
        )
    }

    @Test
    fun `attach failure and fallback cleanly clear state`() {
        val state = WindowAttachmentState()
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)
        state.onAttachFailed()

        assertNull(state.attachedWindowId)
        assertNull(state.attachedWindowBounds)
        assertTrue(state.needsReattachOnShow)
        assertEquals(
            StartInputAction.None,
            state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = false, overlayReady = false),
        )
    }

    @Test
    fun `focus gain while keyboard closed triggers early reattach once for allowed field only`() {
        val state = WindowAttachmentState()
        state.onKeyboardVisibilityChanged(true)
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)
        state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)
        state.earlyReattachWindowForFocusGain(fieldAllowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)

        // Keyboard closes and focus leaves editable field.
        state.onKeyboardVisibilityChanged(false)
        assertNull(
            state.earlyReattachWindowForFocusGain(fieldAllowed = false, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )

        // Focus returns to an allowed editable field while keyboard is still closed -> pulse once.
        assertEquals(
            59,
            state.earlyReattachWindowForFocusGain(fieldAllowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )
        // Repeated updates while focus stays on the same field do not restart the pulse.
        assertNull(
            state.earlyReattachWindowForFocusGain(fieldAllowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )

        // Disallowed start_input blocks focus-gain pre-show completely.
        state.onStartInput(allowed = false, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)
        state.earlyReattachWindowForFocusGain(fieldAllowed = false, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)
        assertNull(
            state.earlyReattachWindowForFocusGain(fieldAllowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true),
        )
    }

    @Test
    fun `deferredHideDelayMs grants brief grace for transient no_mic_anchor and closing focus drop, never password`() {
        val state = WindowAttachmentState()
        state.onKeyboardVisibilityChanged(true)
        state.onAttachSucceeded(59, portrait, portraitWindowAnchor, imeTop = 1517)
        state.onStartInput(allowed = true, orientation = portrait, panelVisible = false, supportsAttachment = true, overlayReady = true)

        assertEquals(
            WindowAttachmentState.NO_MIC_HIDE_GRACE_MS,
            state.deferredHideDelayMs(
                reason = "no_mic_anchor",
                keyboardVisible = true,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertEquals(
            WindowAttachmentState.NO_FOCUS_CLOSE_GRACE_MS,
            state.deferredHideDelayMs(
                reason = "no_editable_focus",
                keyboardVisible = true,
                fieldAllowed = false,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertNull(
            state.deferredHideDelayMs(
                reason = "password",
                keyboardVisible = true,
                fieldAllowed = false,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertNull(
            state.deferredHideDelayMs(
                reason = "no_mic_anchor",
                keyboardVisible = true,
                fieldAllowed = false,
                orientation = portrait,
                panelVisible = false,
                overlayReady = true,
            ),
        )
        assertNull(
            state.deferredHideDelayMs(
                reason = "no_mic_anchor",
                keyboardVisible = true,
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = true,
                overlayReady = true,
            ),
        )
    }

    @Test
    fun `restorePersisted after reboot triggers StartEarlyDiscovery and discovers live windowId`() {
        val state = WindowAttachmentState()
        // Reboot: windowId is null, persisted windowBounds + prewarmed surface are available.
        state.restorePersisted(windowId = null, orientation = portrait, windowBounds = portraitWindowAnchor, imeTop = 1517)

        assertEquals(portraitWindowAnchor, state.cachedWindowBoundsForOrientation(portrait))
        assertNull(state.cachedWindowBoundsForOrientation(landscape))

        assertEquals(
            StartInputAction.StartEarlyDiscovery,
            state.onStartInput(
                allowed = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = false,
                surfacePrepared = true,
            ),
        )

        // Same-field click on cold start also opts into early discovery (never on password).
        assertTrue(
            state.shouldStartEarlyDiscoveryForClick(
                eventIsPassword = false,
                eventPackage = "com.example.chat",
                editorPackage = "com.example.chat",
                isFocusedEditableNonPassword = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                surfacePrepared = true,
            ),
        )
        assertFalse(
            state.shouldStartEarlyDiscoveryForClick(
                eventIsPassword = true,
                eventPackage = "com.example.chat",
                editorPackage = "com.example.chat",
                isFocusedEditableNonPassword = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                surfacePrepared = true,
            ),
        )

        // Focus gain on cold start returns StartEarlyDiscovery once.
        assertEquals(
            StartInputAction.StartEarlyDiscovery,
            state.onFocusChanged(
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = false,
                surfacePrepared = true,
            ),
        )

        // Intermediate no_ime update on an allowed field must keep the cold-start pulse alive.
        assertTrue(
            state.shouldKeepEarlyPulseOnHidden(
                reason = "no_ime",
                fieldAllowed = true,
                orientation = portrait,
                panelVisible = false,
                surfacePrepared = true,
            ),
        )
        // Password / unfocused / dictating / orientation mismatch must cancel the pulse.
        assertFalse(state.shouldKeepEarlyPulseOnHidden("password", fieldAllowed = false, portrait, panelVisible = false, surfacePrepared = true))
        assertFalse(state.shouldKeepEarlyPulseOnHidden("no_ime", fieldAllowed = false, portrait, panelVisible = false, surfacePrepared = true))
        assertFalse(state.shouldKeepEarlyPulseOnHidden("no_ime", fieldAllowed = true, portrait, panelVisible = true, surfacePrepared = true))
        assertFalse(state.shouldKeepEarlyPulseOnHidden("no_ime", fieldAllowed = true, landscape, panelVisible = false, surfacePrepared = true))

        // Once Gboard creates its window, early discovery records windowId cleanly.
        state.onEarlyWindowDiscovered(windowId = 142, orientation = landscape) // wrong orientation ignored
        assertNull(state.attachedWindowId)
        state.onEarlyWindowDiscovered(windowId = 142, orientation = portrait)
        assertEquals(142, state.attachedWindowId)
        assertEquals(
            StartInputAction.StartEarlyReattach(142),
            state.onStartInput(
                allowed = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = false,
                surfacePrepared = true,
            ),
        )
    }

    @Test
    fun `restorePersisted within same boot triggers StartEarlyReattach immediately with prewarmed surface`() {
        val state = WindowAttachmentState()
        state.restorePersisted(windowId = 73, orientation = portrait, windowBounds = portraitWindowAnchor, imeTop = 1517)

        assertEquals(
            StartInputAction.StartEarlyReattach(73),
            state.onStartInput(
                allowed = true,
                orientation = portrait,
                panelVisible = false,
                supportsAttachment = true,
                overlayReady = false,
                surfacePrepared = true,
            ),
        )
    }
}
