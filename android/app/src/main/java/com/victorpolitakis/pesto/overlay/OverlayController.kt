package com.victorpolitakis.pesto.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.backend.Incoming
import com.victorpolitakis.pesto.data.ProfilesCatalog
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.DictationController
import com.victorpolitakis.pesto.dictation.DictationUi
import com.victorpolitakis.pesto.dictation.Outcome
import com.victorpolitakis.pesto.dictation.Phase
import com.victorpolitakis.pesto.local.LocalBackendClient
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import com.victorpolitakis.pesto.util.PestoLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** What the panel shows, already turned into what Compose draws. [profile]: the name of the profile asked for (C9). */
private data class PanelState(
    @param:StringRes val status: Int = R.string.status_connecting,
    val text: String = "",
    val levels: List<Float> = emptyList(),
    val paused: Boolean = false,
    @param:StringRes val profile: Int? = null,
)

/**
 * Adds and removes the two overlay surfaces: the mic button over the keyboard's
 * mic key (attached to the IME window on API 34+ when using [OverlayMethod.ACCESSIBILITY],
 * or a separate overlay window as fallback), and the listening panel over the keyboard.
 */
class OverlayController(
    private val context: Context,
    private val methods: OverlayMethodProvider,
    private val controller: () -> DictationController,
    private val log: PestoLog,
    private val onButtonTap: () -> Unit,
    private val onPanelClosed: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val owners = OverlayOwners()
    private val scope = MainScope()

    private val attachedOverlay: AttachedButtonOverlay? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && context is AccessibilityService) {
            AttachedButtonOverlay(context, log)
        } else {
            null
        }

    private var touchTarget: View? = null
    private var touchParams: WindowManager.LayoutParams? = null
    private var touchAttached = false
    private var touchActive = false
    private var touchAnchor: Bounds? = null

    private var button: View? = null
    private var buttonParams: WindowManager.LayoutParams? = null
    private var buttonMethod: OverlayMethod? = null
    private var buttonAttached = false
    private var buttonVisible = false
    private var buttonAnchor: Bounds? = null
    private var panel: View? = null
    private var panelJob: Job? = null
    private val panelState = MutableStateFlow(PanelState())

    val panelVisible get() = panel != null

    val isWindowAttached: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && attachedOverlay?.isReady == true

    val hasPreparedAttachedSurface: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && attachedOverlay?.hasPreparedSurface == true

    val attachedWindowId: Int?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) attachedOverlay?.attachedWindowId else null

    fun supportsWindowAttachment(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            attachedOverlay != null &&
            methods.current() == OverlayMethod.ACCESSIBILITY

    /**
     * Pre-warms the overlay at service startup: on API 34+ with [OverlayMethod.ACCESSIBILITY],
     * pre-creates and pre-draws the attached [SurfaceControl] (hidden) at [prewarmPlacement] or
     * default mic button size alongside the hidden touch target so the very first keyboard open
     * after a restart has zero drawing or surface-allocation cost. On API 33, attaches the
     * fallback button hidden.
     */
    fun prepareButton(prewarmPlacement: AttachedButtonPlacement? = null) {
        if (supportsWindowAttachment()) {
            ensureTouchTargetAttachedHidden()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val min = context.resources.getDimensionPixelSize(R.dimen.mic_button_min)
                val size = prewarmPlacement?.size ?: min
                val ok = attachedOverlay?.prewarm(
                    size = size,
                    x = prewarmPlacement?.windowX,
                    y = prewarmPlacement?.windowY,
                ) == true
                log.button("prewarm ok=$ok size=$size pos=${prewarmPlacement?.windowX},${prewarmPlacement?.windowY}")
            }
            return
        }
        val view = ensureButtonView()
        if (methods.current() != OverlayMethod.ACCESSIBILITY || buttonAttached) return
        val params = buildParams(OverlayMethod.ACCESSIBILITY, 0, 0, 0, 0, touchable = false)
        view.visibility = View.GONE
        if (addWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
            buttonParams = params
            buttonMethod = OverlayMethod.ACCESSIBILITY
            buttonAttached = true
            buttonVisible = false
            buttonAnchor = null
        }
    }

    /**
     * Attaches or updates the mic button directly on the IME window surface (API 34+), paired
     * with a transparent `FLAG_NOT_FOCUSABLE` touch target over [screenAnchor] so tapping the
     * button never steals focus from the active text field.
     * Returns true if attached; returns false so the caller can fall back to [showButton].
     */
    fun showAttachedButton(
        windowId: Int,
        windowBounds: Bounds,
        screenAnchor: Bounds,
        imeBounds: Bounds,
        reason: String,
        forceReattach: Boolean = false,
    ): Boolean {
        if (!supportsWindowAttachment()) {
            releaseAttachedOverlay()
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val overlay = attachedOverlay ?: return false
        val min = context.resources.getDimensionPixelSize(R.dimen.mic_button_min)
        val placement = AttachedButtonGeometry.compute(
            windowBounds = windowBounds,
            screenAnchor = screenAnchor,
            imeBounds = imeBounds,
            minSize = min,
        )
        hideFallbackButton()
        val ok = overlay.show(
            windowId = windowId,
            x = placement.windowX,
            y = placement.windowY,
            size = placement.size,
            visible = true,
            reason = reason,
            forceReattach = forceReattach,
        )
        if (ok) {
            showTouchTarget(placement.touchBounds)
        } else {
            hideTouchTarget()
        }
        return ok
    }

    /** Attaches or re-attaches the pre-drawn overlay to [windowId] when the IME creates its surface. */
    fun reattachAttachedOverlay(
        windowId: Int,
        visible: Boolean,
        reason: String,
        x: Int? = null,
        y: Int? = null,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return attachedOverlay?.attachPrewarmed(
            windowId = windowId,
            x = x,
            y = y,
            visible = visible,
            reason = reason,
        ) == true
    }

    /** Toggles visibility of an already-attached IME window button without detaching it. */
    fun setAttachedButtonVisible(visible: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        attachedOverlay?.setVisible(visible)
        if (!visible) hideTouchTarget()
    }

    fun releaseAttachedOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            attachedOverlay?.release()
        }
        detachTouchTarget()
    }

    fun showButton(anchor: Bounds) {
        // Fallback path: ensure attached surface is hidden/released if switching methods or falling back.
        if (!supportsWindowAttachment()) {
            releaseAttachedOverlay()
        } else {
            setAttachedButtonVisible(false)
        }
        val method = methods.current()
        if (buttonAttached && buttonVisible && buttonMethod == method && buttonAnchor == anchor) return
        val min = context.resources.getDimensionPixelSize(R.dimen.mic_button_min)
        val size = maxOf(anchor.width, anchor.height, min)
        val x = anchor.centerX - size / 2
        val y = anchor.centerY - size / 2

        val view = ensureButtonView()
        if (buttonAttached && buttonMethod != method) {
            detachButton(dispose = false)
        }
        val params = buttonParams?.takeIf { buttonAttached && buttonMethod == method }
            ?.apply {
                this.x = x
                this.y = y
                this.width = size
                this.height = size
                flags = flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            ?: buildParams(method, x, y, size, size, touchable = true)

        view.visibility = View.VISIBLE
        if (buttonAttached) {
            if (updateWindow(view, params, method)) {
                buttonParams = params
                buttonVisible = true
                buttonAnchor = anchor
                return
            }
            // The system detached the window underneath us; fall back to re-adding cleanly.
            buttonAttached = false
        }
        if (addWindow(view, params, method)) {
            buttonParams = params
            buttonMethod = method
            buttonAttached = true
            buttonVisible = true
            buttonAnchor = anchor
        }
    }

    fun hideButton(hideAttached: Boolean = true) {
        hideTouchTarget()
        if (hideAttached) {
            setAttachedButtonVisible(false)
        }
        hideFallbackButton()
    }

    private fun ensureTouchTargetView(): View = touchTarget ?: View(context).apply {
        contentDescription = context.getString(R.string.cd_mic)
        isClickable = true
        isFocusable = false
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onButtonTap()
        }
    }.also { touchTarget = it }

    private fun ensureTouchTargetAttachedHidden() {
        if (touchAttached) return
        val view = ensureTouchTargetView()
        val params = buildParams(OverlayMethod.ACCESSIBILITY, 0, 0, 0, 0, touchable = false)
        view.visibility = View.GONE
        if (addWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
            touchParams = params
            touchAttached = true
            touchActive = false
            touchAnchor = null
        }
    }

    private fun showTouchTarget(bounds: Bounds) {
        if (touchAttached && touchActive && touchAnchor == bounds) return
        val view = ensureTouchTargetView()
        val params = touchParams?.takeIf { touchAttached }
            ?.apply {
                x = bounds.left
                y = bounds.top
                width = bounds.width
                height = bounds.height
                flags = flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            ?: buildParams(
                OverlayMethod.ACCESSIBILITY,
                bounds.left,
                bounds.top,
                bounds.width,
                bounds.height,
                touchable = true,
            )
        view.visibility = View.VISIBLE
        if (touchAttached) {
            if (updateWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
                touchParams = params
                touchActive = true
                touchAnchor = bounds
                return
            }
            touchAttached = false
        }
        if (addWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
            touchParams = params
            touchAttached = true
            touchActive = true
            touchAnchor = bounds
        }
    }

    private fun hideTouchTarget() {
        touchAnchor = null
        if (!touchAttached || !touchActive) {
            touchActive = false
            return
        }
        val view = touchTarget ?: return
        val params = touchParams ?: return
        view.visibility = View.GONE
        params.width = 0
        params.height = 0
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (!updateWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
            touchAttached = false
        }
        touchActive = false
    }

    private fun detachTouchTarget() {
        val view = touchTarget
        if (view != null && touchAttached) {
            removeWindow(view)
        }
        touchAttached = false
        touchActive = false
        touchAnchor = null
        touchParams = null
        touchTarget = null
    }

    private fun hideFallbackButton() {
        buttonAnchor = null
        if (!buttonAttached) {
            buttonVisible = false
            return
        }
        if (buttonMethod == OverlayMethod.ACCESSIBILITY) {
            if (!buttonVisible) return
            val view = button ?: return
            val params = buttonParams ?: return
            view.visibility = View.GONE
            params.width = 0
            params.height = 0
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (!updateWindow(view, params, OverlayMethod.ACCESSIBILITY)) {
                buttonAttached = false
            }
            buttonVisible = false
        } else {
            // Method 2 shows Android's "displaying over other apps" banner while attached: detach on hide.
            detachButton(dispose = false)
        }
    }

    /** Covers the keyboard, from the top of its mic key row to the bottom of the screen. */
    fun showPanel(anchor: Bounds) {
        hideButton(hideAttached = true)
        if (panel != null) return
        val screen = wm.currentWindowMetrics.bounds
        val levels = ArrayDeque<Float>()
        panelState.value = PanelState()
        val view = owners.composeView(context) {
            PestoTheme {
                val state by panelState.collectAsState()
                val c = controller()
                ListeningPanel(
                    status = stringResource(state.status),
                    profile = state.profile?.let { stringResource(it) },
                    text = state.text,
                    levels = state.levels,
                    paused = state.paused,
                    onCancel = c::cancel,
                    onPauseResume = { if (state.paused) c.resume() else c.pause() },
                    onFinish = c::finish,
                )
            }
        }
        val method = methods.current()
        val params = buildParams(method, 0, anchor.top, screen.width(), (screen.height() - anchor.top).coerceAtLeast(1), touchable = true)
        if (!addWindow(view, params, method)) {
            view.disposeOverlay()
            controller().cancel()
            return
        }
        panel = view
        panelJob = scope.launch {
            controller().ui.collect { ui ->
                when (ui) {
                    DictationUi.Idle -> Unit
                    is DictationUi.Active -> {
                        levels.addLast(ui.live.level)
                        while (levels.size > 32) levels.removeFirst()
                        panelState.value = PanelState(
                            statusOf(ui.live.phase),
                            ui.live.text,
                            levels.toList(),
                            ui.live.phase == Phase.PAUSED,
                            ProfilesCatalog.find(ui.live.profile)?.name,
                        )
                    }
                    is DictationUi.Ended -> {
                        val error = errorOf(ui.outcome)
                        if (error != null) {
                            panelState.value = panelState.value.copy(status = error)
                            delay(2000)
                        }
                        closePanel()
                    }
                }
            }
        }
    }

    private fun closePanel() {
        panel?.let(::remove)
        panel = null
        controller().clear()
        panelJob?.cancel()
        onPanelClosed()
    }

    fun destroy() {
        releaseAttachedOverlay()
        detachButton(dispose = true)
        panel?.let(::remove)
        panel = null
        panelJob?.cancel()
        owners.destroy()
        scope.cancel()
    }

    private fun ensureButtonView(): View = button ?: owners.composeView(context) {
        PestoTheme { MicButton(onTap = onButtonTap) }
    }.also { button = it }

    private fun detachButton(dispose: Boolean) {
        val view = button
        if (view != null && buttonAttached) {
            removeWindow(view)
        }
        buttonAttached = false
        buttonVisible = false
        buttonAnchor = null
        buttonParams = null
        buttonMethod = null
        if (dispose) {
            view?.disposeOverlay()
            button = null
        }
    }

    private fun statusOf(phase: Phase) = when (phase) {
        Phase.CONNECTING -> R.string.status_connecting
        Phase.LISTENING -> R.string.status_listening
        Phase.PAUSED -> R.string.status_paused
        Phase.FINISHING -> R.string.status_finishing
    }

    private fun errorOf(outcome: Outcome): Int? = when {
        outcome !is Outcome.Failed -> null
        outcome.reason == "no_server" -> R.string.error_no_server
        outcome.reason == Incoming.UNAUTHORIZED -> R.string.error_unpaired
        outcome.reason.startsWith("mic_") -> R.string.error_mic_blocked
        outcome.reason == LocalBackendClient.MODEL_MISSING -> R.string.error_model_missing
        else -> R.string.error_generic
    }

    @android.annotation.SuppressLint("RtlHardcoded")
    private fun buildParams(
        method: OverlayMethod,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        touchable: Boolean,
    ): WindowManager.LayoutParams {
        val type = when (method) {
            OverlayMethod.ACCESSIBILITY -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            OverlayMethod.APPLICATION -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val flags = if (touchable) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(width, height, type, flags, PixelFormat.TRANSLUCENT).apply {
            // Physical left matches getBoundsInScreen() even under RTL locales.
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Do not let WindowManager shift raw screen coordinates by status/nav/cutout insets.
            fitInsetsTypes = 0
            fitInsetsSides = 0
        }
    }

    private fun addWindow(view: View, params: WindowManager.LayoutParams, method: OverlayMethod): Boolean = try {
        wm.addView(view, params)
        true
    } catch (e: WindowManager.BadTokenException) {
        log.button("addView failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: WindowManager.InvalidDisplayException) {
        log.button("addView failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: SecurityException) {
        log.button("addView failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: IllegalArgumentException) {
        log.button("addView failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: IllegalStateException) {
        log.button("addView failed method=$method error=${e.javaClass.simpleName}")
        false
    }

    private fun updateWindow(view: View, params: WindowManager.LayoutParams, method: OverlayMethod): Boolean = try {
        wm.updateViewLayout(view, params)
        true
    } catch (e: IllegalArgumentException) {
        log.button("updateViewLayout failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: WindowManager.BadTokenException) {
        log.button("updateViewLayout failed method=$method error=${e.javaClass.simpleName}")
        false
    } catch (e: IllegalStateException) {
        log.button("updateViewLayout failed method=$method error=${e.javaClass.simpleName}")
        false
    }

    private fun removeWindow(view: View) {
        try {
            wm.removeView(view)
        } catch (_: IllegalArgumentException) {
            // Already detached by WindowManager.
        } catch (_: IllegalStateException) {
            // Window session already torn down.
        }
    }

    private fun remove(view: View) {
        view.disposeOverlay()
        removeWindow(view)
    }
}
