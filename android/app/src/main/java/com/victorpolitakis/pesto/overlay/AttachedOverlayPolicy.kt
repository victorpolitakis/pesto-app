package com.victorpolitakis.pesto.overlay

import android.content.res.Configuration
import android.text.InputType
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.FieldState

/** Computed placement for the IME-attached visual surface and its screen-space touch target. */
data class AttachedButtonPlacement(
    val size: Int,
    val windowX: Int,
    val windowY: Int,
    val touchBounds: Bounds,
)

/** Pure geometry calculations for attaching the mic button to an IME window surface. */
object AttachedButtonGeometry {
    /**
     * Computes button size, clamped IME-window-relative position (preventing clipping at window
     * edges on portrait, landscape cutout, floating, and one-handed keyboards), and matching
     * screen-space bounds for the transparent touch target.
     */
    fun compute(
        windowBounds: Bounds,
        screenAnchor: Bounds,
        imeBounds: Bounds,
        minSize: Int,
    ): AttachedButtonPlacement {
        val size = maxOf(windowBounds.width, windowBounds.height, minSize).coerceAtLeast(1)
        val maxWindowWidth = maxOf(imeBounds.width, windowBounds.right)
        val maxWindowX = (maxWindowWidth - size).coerceAtLeast(0)
        val windowX = (windowBounds.centerX - size / 2).coerceIn(0, maxWindowX)
        val windowY = (windowBounds.centerY - size / 2).coerceAtLeast(0)

        val minScreenX = imeBounds.left.coerceAtLeast(0)
        val maxScreenX = (imeBounds.right - size).coerceAtLeast(minScreenX)
        val screenX = (screenAnchor.centerX - size / 2).coerceIn(minScreenX, maxScreenX)
        val screenY = (screenAnchor.centerY - size / 2).coerceAtLeast(0)

        return AttachedButtonPlacement(
            size = size,
            windowX = windowX,
            windowY = windowY,
            touchBounds = Bounds(screenX, screenY, screenX + size, screenY + size),
        )
    }
}

/**
 * Pure pre-show policy evaluated on [android.accessibilityservice.InputMethod.onStartInput]
 * before the keyboard slides in. Defaults to hidden whenever the editor is missing, unknown
 * (`TYPE_NULL`), or disallowed by [FieldRules] (passwords, PINs, OTPs, incognito, etc.).
 */
object StartInputPolicy {
    fun isAllowedForPreShow(
        packageName: String?,
        inputType: Int,
        imeOptions: Int,
        hint: String?,
    ): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (inputType == InputType.TYPE_NULL) return false
        val state = FieldState(
            packageName = packageName,
            inputType = inputType,
            imeOptions = imeOptions,
            hint = hint,
            isPassword = false,
            isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0,
        )
        return FieldRules.hiddenReason(state, keyboardVisible = true, dictating = false) == null
    }
}

sealed interface StartInputAction {
    data object None : StartInputAction
    data object HideAndCancel : StartInputAction
    data object ShowImmediate : StartInputAction
    data class StartEarlyReattach(val windowId: Int) : StartInputAction
    data object StartEarlyDiscovery : StartInputAction
}

data class AttachPlan(
    val forceReattach: Boolean,
    val reason: String,
)

/**
 * Pure state machine for IME window attachment lifecycle:
 * tracks the last attached IME window ID, orientation, cached window-relative anchor,
 * early re-attach & cold-start discovery eligibility across IME hide/show cycles, and
 * close-slide visibility retention.
 */
class WindowAttachmentState {
    var attachedWindowId: Int? = null
        private set
    var attachedOrientation: Int = Configuration.ORIENTATION_UNDEFINED
        private set
    var attachedWindowBounds: Bounds? = null
        private set
    var lastShownImeTop: Int? = null
        private set
    var lastAllowedStartInput: Boolean = false
        private set
    var keyboardVisible: Boolean = false
        private set
    var needsReattachOnShow: Boolean = true
        private set
    private var hadAllowedEditableFocus: Boolean = false

    /**
     * Restores persisted IME geometry on service startup so the very first keyboard open after
     * a reboot or process restart can pre-attach immediately. [windowId] is non-null only when
     * restored within the same device boot.
     */
    fun restorePersisted(windowId: Int?, orientation: Int, windowBounds: Bounds, imeTop: Int?) {
        attachedWindowId = windowId
        attachedOrientation = orientation
        attachedWindowBounds = windowBounds
        lastShownImeTop = imeTop
        needsReattachOnShow = true
    }

    /** Records an IME window ID discovered early before the full accessibility update pass. */
    fun onEarlyWindowDiscovered(windowId: Int, orientation: Int) {
        if (windowId < 0 || orientation != attachedOrientation) return
        attachedWindowId = windowId
        needsReattachOnShow = true
    }

    fun onConfigurationChanged(newOrientation: Int): Boolean {
        if (newOrientation == attachedOrientation) return false
        attachedWindowBounds = null
        lastShownImeTop = null
        needsReattachOnShow = true
        return true
    }

    fun onKeyboardVisibilityChanged(visible: Boolean) {
        val wasVisible = keyboardVisible
        keyboardVisible = visible
        if (!visible && wasVisible) {
            needsReattachOnShow = true
        }
    }

    fun onStartInput(
        allowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        overlayReady: Boolean,
        surfacePrepared: Boolean = overlayReady,
    ): StartInputAction {
        lastAllowedStartInput = allowed
        if (!allowed) return StartInputAction.HideAndCancel
        if (!supportsAttachment || (!overlayReady && !surfacePrepared)) return StartInputAction.None
        val readyForPreShow = !panelVisible &&
            orientation == attachedOrientation &&
            attachedWindowBounds != null
        if (!readyForPreShow) return if (overlayReady) StartInputAction.HideAndCancel else StartInputAction.None
        val winId = attachedWindowId
        if (winId == null) {
            return if (surfacePrepared) StartInputAction.StartEarlyDiscovery else StartInputAction.HideAndCancel
        }
        return if (keyboardVisible && overlayReady && !needsReattachOnShow) {
            StartInputAction.ShowImmediate
        } else {
            StartInputAction.StartEarlyReattach(winId)
        }
    }

    /**
     * Returns the window ID to early-reattach when the user re-taps the already-focused editable
     * field while the keyboard is closed, or null if pre-show is not safe/applicable.
     */
    fun earlyReattachWindowForClick(
        eventIsPassword: Boolean,
        eventPackage: String?,
        editorPackage: String?,
        isFocusedEditableNonPassword: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        overlayReady: Boolean,
        surfacePrepared: Boolean = overlayReady,
    ): Int? {
        if (!isClickEligibleForEarlyAttach(
                eventIsPassword = eventIsPassword,
                eventPackage = eventPackage,
                editorPackage = editorPackage,
                isFocusedEditableNonPassword = isFocusedEditableNonPassword,
                orientation = orientation,
                panelVisible = panelVisible,
                supportsAttachment = supportsAttachment,
                surfacePrepared = surfacePrepared,
            )
        ) {
            return null
        }
        return attachedWindowId
    }

    /** True when a same-field click should start cold-start early discovery (no windowId yet). */
    fun shouldStartEarlyDiscoveryForClick(
        eventIsPassword: Boolean,
        eventPackage: String?,
        editorPackage: String?,
        isFocusedEditableNonPassword: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        surfacePrepared: Boolean,
    ): Boolean = attachedWindowId == null && isClickEligibleForEarlyAttach(
        eventIsPassword = eventIsPassword,
        eventPackage = eventPackage,
        editorPackage = editorPackage,
        isFocusedEditableNonPassword = isFocusedEditableNonPassword,
        orientation = orientation,
        panelVisible = panelVisible,
        supportsAttachment = supportsAttachment,
        surfacePrepared = surfacePrepared,
    )

    private fun isClickEligibleForEarlyAttach(
        eventIsPassword: Boolean,
        eventPackage: String?,
        editorPackage: String?,
        isFocusedEditableNonPassword: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        surfacePrepared: Boolean,
    ): Boolean {
        if (keyboardVisible || !lastAllowedStartInput || panelVisible) return false
        if (!supportsAttachment || !surfacePrepared) return false
        if (eventIsPassword || !isFocusedEditableNonPassword) return false
        if (editorPackage == null) return false
        if (eventPackage != null && eventPackage != editorPackage) return false
        if (orientation != attachedOrientation || attachedWindowBounds == null) return false
        return true
    }

    /**
     * Evaluates editable focus gain while the keyboard is closed, returning either
     * [StartInputAction.StartEarlyReattach] (known windowId), [StartInputAction.StartEarlyDiscovery]
     * (cold start after reboot with pre-warmed surface), or [StartInputAction.None].
     */
    fun onFocusChanged(
        fieldAllowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        overlayReady: Boolean,
        surfacePrepared: Boolean = overlayReady,
    ): StartInputAction {
        val gained = fieldAllowed && !hadAllowedEditableFocus
        hadAllowedEditableFocus = fieldAllowed
        if (!gained || keyboardVisible || !lastAllowedStartInput || panelVisible) return StartInputAction.None
        if (!supportsAttachment || !surfacePrepared) return StartInputAction.None
        if (orientation != attachedOrientation || attachedWindowBounds == null) return StartInputAction.None
        return attachedWindowId?.let(StartInputAction::StartEarlyReattach)
            ?: StartInputAction.StartEarlyDiscovery
    }

    /**
     * Updates allowed editable-focus state and returns the attached window ID if focus just moved
     * into an allowed editable field while the keyboard is still closed (e.g., SearchView focus
     * that did not emit a new `onStartInput` or `TYPE_VIEW_CLICKED` on the EditText itself).
     */
    fun earlyReattachWindowForFocusGain(
        fieldAllowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        supportsAttachment: Boolean,
        overlayReady: Boolean,
        surfacePrepared: Boolean = overlayReady,
    ): Int? = (onFocusChanged(
        fieldAllowed = fieldAllowed,
        orientation = orientation,
        panelVisible = panelVisible,
        supportsAttachment = supportsAttachment,
        overlayReady = overlayReady,
        surfacePrepared = surfacePrepared,
    ) as? StartInputAction.StartEarlyReattach)?.windowId

    fun isAlreadyAttachedToSame(windowId: Int, orientation: Int, overlayReady: Boolean): Boolean =
        overlayReady &&
            attachedWindowId == windowId &&
            !needsReattachOnShow &&
            orientation == attachedOrientation &&
            attachedWindowBounds != null

    fun fallbackWindowBounds(windowId: Int, orientation: Int): Bounds? =
        attachedWindowBounds?.takeIf {
            orientation == attachedOrientation && attachedWindowId == windowId
        }

    /** Cached window-relative anchor for [orientation], even after IME restart changed windowId. */
    fun cachedWindowBoundsForOrientation(orientation: Int): Bounds? =
        attachedWindowBounds?.takeIf { orientation == attachedOrientation }

    fun planAttach(windowId: Int, orientation: Int, overlayReady: Boolean): AttachPlan {
        val reason = when {
            !overlayReady -> "initial"
            attachedWindowId != windowId -> "window_changed"
            orientation != attachedOrientation -> "orientation_changed"
            needsReattachOnShow -> "ime_reshown"
            else -> "update"
        }
        val force = !overlayReady ||
            attachedWindowId != windowId ||
            orientation != attachedOrientation ||
            needsReattachOnShow
        return AttachPlan(forceReattach = force, reason = reason)
    }

    fun onAttachSucceeded(windowId: Int, orientation: Int, windowBounds: Bounds, imeTop: Int) {
        attachedWindowId = windowId
        attachedOrientation = orientation
        attachedWindowBounds = windowBounds
        needsReattachOnShow = false
        lastShownImeTop = imeTop
    }

    fun onAttachFailed() {
        attachedWindowId = null
        attachedWindowBounds = null
        lastShownImeTop = null
        needsReattachOnShow = true
    }

    /**
     * Keeps the attached visual surface visible while the keyboard slides out (so SurfaceFlinger
     * animates and fades the button down with the IME), while hiding immediately on passwords,
     * emoji/clipboard views (settled IME with no mic key), dictation panel, or orientation change.
     */
    fun shouldKeepVisibleOnHidden(
        reason: String,
        imeTop: Int?,
        fieldAllowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        overlayReady: Boolean,
    ): Boolean {
        if (!overlayReady || !lastAllowedStartInput || panelVisible || !fieldAllowed) return false
        if (orientation != attachedOrientation) return false
        if (reason == "no_ime") return true
        val prevTop = lastShownImeTop
        return reason == "no_mic_anchor" &&
            imeTop != null &&
            prevTop != null &&
            imeTop > prevTop + CLOSE_SLIDE_DELTA_PX
    }

    /**
     * Keeps an active early-attach/discovery pulse running when a `no_ime` update arrives for an
     * allowed field before the keyboard window has appeared yet (e.g. cold start after reboot).
     */
    fun shouldKeepEarlyPulseOnHidden(
        reason: String,
        fieldAllowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        surfacePrepared: Boolean,
    ): Boolean =
        reason == "no_ime" &&
            fieldAllowed &&
            lastAllowedStartInput &&
            !panelVisible &&
            surfacePrepared &&
            orientation == attachedOrientation &&
            attachedWindowBounds != null

    /**
     * Returns a brief grace delay (ms) before hiding the attached visual surface when the keyboard
     * is still visible on an allowed input session:
     * - `no_mic_anchor` (50 ms): absorbs 5–10 ms Gboard node-tree rebuilds mid-slide or right before
     *   IME close while still hiding promptly on emoji/clipboard panels.
     * - `no_editable_focus` (350 ms): absorbs SearchView collapse clearing focus ~100 ms before the
     *   IME close animation completes (touch target still hides immediately; any password/disallowed
     *   `onStartInput` cancels and hides in 0 ms).
     * Returns null when the attached surface must hide immediately.
     */
    fun deferredHideDelayMs(
        reason: String,
        keyboardVisible: Boolean,
        fieldAllowed: Boolean,
        orientation: Int,
        panelVisible: Boolean,
        overlayReady: Boolean,
    ): Long? {
        if (!keyboardVisible || !lastAllowedStartInput || !overlayReady || panelVisible) return null
        if (orientation != attachedOrientation) return null
        return when (reason) {
            "no_mic_anchor" -> if (fieldAllowed) NO_MIC_HIDE_GRACE_MS else null
            "no_editable_focus" -> NO_FOCUS_CLOSE_GRACE_MS
            else -> null
        }
    }

    fun reset() {
        attachedWindowId = null
        attachedOrientation = Configuration.ORIENTATION_UNDEFINED
        attachedWindowBounds = null
        lastShownImeTop = null
        lastAllowedStartInput = false
        keyboardVisible = false
        needsReattachOnShow = true
        hadAllowedEditableFocus = false
    }

    companion object {
        const val CLOSE_SLIDE_DELTA_PX = 10
        const val NO_MIC_HIDE_GRACE_MS = 50L
        const val NO_FOCUS_CLOSE_GRACE_MS = 350L
    }
}
