package com.victorpolitakis.pesto.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.ButtonDecision
import com.victorpolitakis.pesto.dictation.DictationController
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.FieldState
import com.victorpolitakis.pesto.dictation.Trigger
import com.victorpolitakis.pesto.local.OfflinePreload
import com.victorpolitakis.pesto.overlay.OverlayController
import com.victorpolitakis.pesto.overlay.OverlayMethodProvider
import com.victorpolitakis.pesto.overlay.StartInputAction
import com.victorpolitakis.pesto.overlay.StartInputPolicy
import com.victorpolitakis.pesto.overlay.WindowAttachmentState
import com.victorpolitakis.pesto.permissions.PermissionPrefs
import com.victorpolitakis.pesto.util.PestoLog
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Watches which field has focus in any app and shows the mic button over the
 * keyboard's mic key. Light while idle: the dictation pieces are [Lazy] and
 * created on the first tap. Reads only the focused field, never other text.
 */
@AndroidEntryPoint
class PestoAccessibilityService : AccessibilityService() {
    @Inject lateinit var bridge: EditorBridge
    @Inject lateinit var controller: Lazy<DictationController>
    @Inject lateinit var overlayMethod: OverlayMethodProvider
    @Inject lateinit var log: PestoLog
    @Inject lateinit var preload: OfflinePreload
    @Inject lateinit var anchorCacheStore: AnchorCacheStore
    @Inject lateinit var permissionPrefs: PermissionPrefs

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var scheduledTask: Runnable? = null
    private val scheduler = UpdateScheduler(
        nowMs = SystemClock::uptimeMillis,
        scheduleDelayed = { delayMs, task ->
            val runnable = Runnable { task() }
            scheduledTask = runnable
            main.postDelayed(runnable, delayMs)
        },
        cancelDelayed = {
            scheduledTask?.let(main::removeCallbacks)
            scheduledTask = null
        },
        onUpdate = ::update,
    )
    private val attachment = WindowAttachmentState()
    private var earlyAttachPulse: Runnable? = null
    private var pendingNoMicHide: Runnable? = null
    private var ownReadRunning = false
    private var ownReadAgain = false

    private var overlay: OverlayController? = null
    private var tracker: FocusTracker? = null
    private var anchorEngine: AnchorDecisionEngine? = null
    private var snapshot: Snapshot? = null
    private var lastDecision: String? = null
    private var buttonShown = false

    override fun onServiceConnected() {
        bridge.service = this
        serviceScope.launch { permissionPrefs.setAccessibilityEverGranted() }
        tracker = FocusTracker(bridge)
        anchorEngine = AnchorDecisionEngine(anchorCacheStore.cache)
        overlay = OverlayController(
            context = this,
            methods = overlayMethod,
            controller = { controller.get() },
            log = log,
            onButtonTap = ::onButtonTap,
            onPanelClosed = { scheduler.request(UpdateUrgency.IMMEDIATE) },
        ).also { it.prepareButton() }
        log.event("service connected")
        scheduler.request(UpdateUrgency.IMMEDIATE)
    }

    override fun onCreateInputMethod(): InputMethod =
        PestoInputMethod(this, bridge, ::onInputChanged)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (attachment.onConfigurationChanged(newConfig.orientation)) {
            cancelEarlyReattachPulse()
            cancelPendingNoMicHide()
            overlay?.setAttachedButtonVisible(false)
        }
        scheduler.request(UpdateUrgency.IMMEDIATE)
    }

    // Events from our own windows only trigger an update that changes nothing,
    // so they are not filtered: filtering our package would also hide the test screen.
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // First opening after a process start: shows whether the keyboard's own events reveal its
        // window id before the batched window update does.
        if (attachment.lastAllowedStartInput && attachment.attachedWindowId == null) {
            log.button("first_open_event type=${event.eventType} package=${event.packageName} winId=${event.windowId}")
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            onViewClicked(event)
            return
        }
        val urgency = UpdateScheduler.classifyEvent(
            eventType = event.eventType,
            keyboardVisible = attachment.keyboardVisible,
            hasActiveEditor = bridge.editorInfo != null,
        ) ?: return
        scheduler.request(urgency)
    }

    override fun onInterrupt() = Unit

    private fun onViewClicked(event: AccessibilityEvent) {
        val overlay = overlay ?: return
        val source = try {
            event.source
        } catch (_: Throwable) {
            null
        }
        val isFocusedEditable = try {
            source != null && source.isFocused && source.isEditable && !source.isPassword
        } catch (_: Throwable) {
            false
        }
        val winId = attachment.earlyReattachWindowForClick(
            eventIsPassword = event.isPassword,
            eventPackage = event.packageName?.toString(),
            editorPackage = bridge.editorInfo?.packageName,
            isFocusedEditableNonPassword = isFocusedEditable,
            orientation = resources.configuration.orientation,
            panelVisible = overlay.panelVisible,
            supportsAttachment = overlay.supportsWindowAttachment(),
            overlayReady = overlay.isWindowAttached,
        ) ?: return
        startEarlyReattachPulse(winId, reason = "same_field_click")
    }

    private fun onInputChanged(editorInfo: EditorInfo?) {
        val overlay = overlay
        val allowed = StartInputPolicy.isAllowedForPreShow(
            packageName = editorInfo?.packageName,
            inputType = editorInfo?.inputType ?: InputType.TYPE_NULL,
            imeOptions = editorInfo?.imeOptions ?: 0,
            hint = editorInfo?.hintText?.toString(),
        )
        val action = attachment.onStartInput(
            allowed = allowed,
            orientation = resources.configuration.orientation,
            panelVisible = overlay?.panelVisible == true,
            supportsAttachment = overlay?.supportsWindowAttachment() == true,
            overlayReady = overlay?.isWindowAttached == true,
        )
        when (action) {
            StartInputAction.None -> Unit
            StartInputAction.HideAndCancel -> {
                cancelEarlyReattachPulse()
                cancelPendingNoMicHide()
                overlay?.setAttachedButtonVisible(false)
            }
            StartInputAction.ShowImmediate -> {
                cancelPendingNoMicHide()
                overlay?.setAttachedButtonVisible(true)
            }
            is StartInputAction.StartEarlyReattach -> {
                cancelPendingNoMicHide()
                startEarlyReattachPulse(action.windowId, reason = "start_input")
            }
        }
        if (overlay?.supportsWindowAttachment() == true) {
            log.button("start_input action=${action.javaClass.simpleName} allowed=$allowed package=${editorInfo?.packageName} inputType=${editorInfo?.inputType} attachedWin=${attachment.attachedWindowId} kbVis=${attachment.keyboardVisible}")
        }
        scheduler.request(UpdateUrgency.IMMEDIATE)
    }

    private fun startEarlyReattachPulse(winId: Int, reason: String) {
        cancelEarlyReattachPulse()
        log.button("early_reattach_start winId=$winId reason=$reason")
        // Gboard destroys its ViewRootImpl SurfaceControl on hide and recreates it in
        // relayoutWindow() before the slide-in animation starts: 15-130ms after startInput / tap
        // when warm, over 500ms after a long idle. Re-attaching across that window reparents the
        // overlay onto the new IME surface before frame 1 is composited. Stops once the keyboard
        // window appears or input changes, and hides if no keyboard came.
        val startedAt = SystemClock.uptimeMillis()
        val pulse = object : Runnable {
            override fun run() {
                val ov = overlay ?: return
                if (!attachment.lastAllowedStartInput || ov.panelVisible || !ov.isWindowAttached) return
                if (attachment.keyboardVisible) return
                if (resources.configuration.orientation != attachment.attachedOrientation) return
                val elapsed = SystemClock.uptimeMillis() - startedAt
                if (elapsed > EARLY_REATTACH_MAX_MS) {
                    ov.setAttachedButtonVisible(false)
                    earlyAttachPulse = null
                    return
                }
                ov.reattachAttachedOverlay(winId, visible = true, reason = "${reason}_${elapsed}ms")
                main.postDelayed(this, if (elapsed < EARLY_REATTACH_FAST_MS) 12L else 32L)
            }
        }
        earlyAttachPulse = pulse
        pulse.run()
    }

    private fun cancelEarlyReattachPulse() {
        earlyAttachPulse?.let(main::removeCallbacks)
        earlyAttachPulse = null
    }

    private fun scheduleDeferredHide(delayMs: Long) {
        if (pendingNoMicHide != null) return
        val runnable = Runnable {
            pendingNoMicHide = null
            overlay?.hideButton(hideAttached = true)
            if (buttonShown) preload.buttonHidden()
            buttonShown = false
        }
        pendingNoMicHide = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingNoMicHide() {
        val r = pendingNoMicHide ?: return
        main.removeCallbacks(r)
        pendingNoMicHide = null
    }

    private fun update() {
        val tracker = tracker ?: return
        if (mayEditOwnField()) {
            updateOffMainThread(tracker)
            return
        }
        val keyboard = tracker.keyboardWindow(this)
        val field = tracker.focusedField()
        applyUpdate(keyboard, field) { findMic(keyboard) }
    }

    /** With no editor it could still be our own field closing, and there is no button to hurry for. */
    private fun mayEditOwnField(): Boolean = bridge.editorInfo?.packageName.let { it == null || it == packageName }

    /**
     * In Pesto's own fields the keyboard waits for our main thread (its InputConnection calls).
     * Reading the keyboard's nodes from that same thread made each wait for the other until the
     * timeouts, freezing the Assistant for seconds. Here the reads run on another thread.
     */
    private fun updateOffMainThread(tracker: FocusTracker) {
        if (ownReadRunning) {
            ownReadAgain = true
            return
        }
        ownReadRunning = true
        serviceScope.launch {
            val keyboard = tracker.keyboardWindow(this@PestoAccessibilityService)
            val field = tracker.focusedField()
            val match = findMic(keyboard)
            withContext(Dispatchers.Main) {
                ownReadRunning = false
                val again = ownReadAgain || !mayEditOwnField()
                ownReadAgain = false
                if (mayEditOwnField()) applyUpdate(keyboard, field) { match }
                if (again) scheduler.request(UpdateUrgency.CONTENT)
            }
        }
    }

    private fun findMic(keyboard: KeyboardWindow?): MicMatch? {
        val root = keyboard?.root ?: return null
        return MicAnchor.find(
            keyboardRoot = root,
            imeBounds = keyboard.bounds,
            preferredViewId = keyboard.packageName?.let(anchorCacheStore.cache::viewIdFor),
            imePackage = keyboard.packageName,
        )
    }

    private fun applyUpdate(keyboard: KeyboardWindow?, field: FieldState?, findLive: () -> MicMatch?) {
        val overlay = overlay ?: return
        val engine = anchorEngine ?: return

        val now = SystemClock.uptimeMillis()
        val keyboardVisible = keyboard != null
        attachment.onKeyboardVisibilityChanged(keyboardVisible)

        val orientation = resources.configuration.orientation
        val cacheKey = keyboard?.packageName?.let { pkg ->
            AnchorCacheKey(pkg, orientation, keyboard.bounds.width, keyboard.bounds.height)
        }

        var findMs = 0L
        var liveWindowBounds: Bounds? = null
        var immediateCachedShown = false
        val canAttach = overlay.supportsWindowAttachment() && keyboard != null && keyboard.windowId >= 0
        val alreadyAttachedToSame = canAttach && attachment.isAlreadyAttachedToSame(
            windowId = keyboard.windowId,
            orientation = orientation,
            overlayReady = overlay.isWindowAttached,
        )

        val resolution = engine.resolve(
            field = field,
            keyboardVisible = keyboardVisible,
            dictating = overlay.panelVisible,
            imeBounds = keyboard?.bounds,
            cacheKey = cacheKey,
            nowMs = now,
            onImmediateCached = { cached ->
                if (alreadyAttachedToSame) {
                    overlay.setAttachedButtonVisible(true)
                } else if (!canAttach) {
                    overlay.showButton(cached)
                    immediateCachedShown = true
                }
                if (!buttonShown) preload.buttonShown()
                buttonShown = true
            },
            findLive = {
                val startFind = SystemClock.uptimeMillis()
                val match = findLive()
                findMs = SystemClock.uptimeMillis() - startFind
                liveWindowBounds = match?.boundsInWindow
                match
            },
            onCacheUpdate = { key, ime, live, viewId ->
                anchorCacheStore.record(key, ime, live, viewId)
            },
        )

        val activeAnchor = (resolution.decision as? ButtonDecision.Show)?.anchor
        snapshot = Snapshot(field, keyboardVisible, activeAnchor, keyboard?.bounds, keyboard?.packageName)

        val fieldAllowed = field != null &&
            FieldRules.hiddenReason(field, keyboardVisible = true, dictating = false) == null
        val focusGainWinId = attachment.earlyReattachWindowForFocusGain(
            fieldAllowed = fieldAllowed,
            orientation = orientation,
            panelVisible = overlay.panelVisible,
            supportsAttachment = overlay.supportsWindowAttachment(),
            overlayReady = overlay.isWindowAttached,
        )
        if (focusGainWinId != null && earlyAttachPulse == null) {
            startEarlyReattachPulse(focusGainWinId, reason = "editable_focus")
        }

        when (val d = resolution.decision) {
            is ButtonDecision.Show -> {
                cancelPendingNoMicHide()
                val a = d.anchor
                val winBounds = liveWindowBounds ?: keyboard?.let {
                    attachment.fallbackWindowBounds(it.windowId, orientation)
                }
                val attached = if (canAttach && winBounds != null) {
                    cancelEarlyReattachPulse()
                    val plan = attachment.planAttach(
                        windowId = keyboard.windowId,
                        orientation = orientation,
                        overlayReady = overlay.isWindowAttached,
                    )
                    overlay.showAttachedButton(
                        windowId = keyboard.windowId,
                        windowBounds = winBounds,
                        screenAnchor = a,
                        imeBounds = keyboard.bounds,
                        reason = plan.reason,
                        forceReattach = plan.forceReattach,
                    ).also { ok ->
                        if (ok) {
                            attachment.onAttachSucceeded(
                                windowId = keyboard.windowId,
                                orientation = orientation,
                                windowBounds = winBounds,
                                imeTop = keyboard.bounds.top,
                            )
                        } else {
                            attachment.onAttachFailed()
                        }
                    }
                } else {
                    if (!overlay.supportsWindowAttachment() && overlay.isWindowAttached) {
                        cancelEarlyReattachPulse()
                        overlay.releaseAttachedOverlay()
                        attachment.onAttachFailed()
                    }
                    false
                }
                if (!attached) {
                    overlay.showButton(a)
                }
                val mode = if (attached) "attached" else "fallback"
                val ime = keyboard?.bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "none"
                val winLog = winBounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "none"
                val key = "shown mode=$mode winId=${keyboard?.windowId} package=${field?.packageName} method=${overlayMethod.current()} source=${resolution.source.label} anchor=${a.left},${a.top},${a.right},${a.bottom} winAnchor=$winLog ime=$ime"
                logDecision(
                    key = key,
                    line = "$key cached_first=$immediateCachedShown find_ms=$findMs ime_ms=${resolution.imeOpenElapsedMs ?: 0}",
                )
                if (!buttonShown) preload.buttonShown()
                buttonShown = true
                resolution.followUpDelayMs?.let(scheduler::scheduleFollowUp)
            }
            is ButtonDecision.Hidden -> {
                val keepAttachedForImeClose = attachment.shouldKeepVisibleOnHidden(
                    reason = d.reason,
                    imeTop = keyboard?.bounds?.top,
                    fieldAllowed = fieldAllowed,
                    orientation = orientation,
                    panelVisible = overlay.panelVisible,
                    overlayReady = overlay.isWindowAttached,
                )
                val deferHideMs = if (!keepAttachedForImeClose) {
                    attachment.deferredHideDelayMs(
                        reason = d.reason,
                        keyboardVisible = keyboardVisible,
                        fieldAllowed = fieldAllowed,
                        orientation = orientation,
                        panelVisible = overlay.panelVisible,
                        overlayReady = overlay.isWindowAttached,
                    )
                } else {
                    null
                }
                if (!keepAttachedForImeClose && deferHideMs == null) {
                    cancelEarlyReattachPulse()
                    cancelPendingNoMicHide()
                } else if (keepAttachedForImeClose) {
                    cancelPendingNoMicHide()
                }
                val line = "hidden reason=${d.reason} package=${field?.packageName} keyboard=$keyboardVisible attached=${overlay.isWindowAttached} keepAttached=$keepAttachedForImeClose deferMs=$deferHideMs"
                logDecision(key = line, line = line)
                if (deferHideMs != null) {
                    overlay.hideButton(hideAttached = false)
                    scheduleDeferredHide(deferHideMs)
                } else {
                    overlay.hideButton(hideAttached = !keepAttachedForImeClose)
                    if (buttonShown) preload.buttonHidden()
                    buttonShown = false
                }
            }
        }
    }

    /** One line per state change, so `adb logcat -s Pesto/Button` stays readable. */
    private fun logDecision(key: String, line: String) {
        if (key != lastDecision) log.button(line)
        lastDecision = key
    }

    private fun onButtonTap() {
        val s = snapshot ?: return
        val anchor = s.micAnchor ?: return
        if (s.field != null && FieldRules.isPassword(s.field)) return // C7, checked again at the start
        cancelEarlyReattachPulse()
        cancelPendingNoMicHide()
        if (controller.get().start(Trigger.BUTTON, s.field)) overlay?.showPanel(anchor)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        log.event("service unbound")
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        log.event("service destroyed")
        teardown()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun teardown() {
        cancelEarlyReattachPulse()
        cancelPendingNoMicHide()
        // Without the service there is no panel: never keep the microphone open unseen.
        if (overlay?.panelVisible == true) controller.get().cancel()
        if (buttonShown) preload.buttonHidden()
        buttonShown = false
        attachment.reset()
        anchorEngine?.reset()
        bridge.service = null
        overlay?.destroy()
        overlay = null
        scheduler.cancel()
    }

    companion object {
        private const val EARLY_REATTACH_FAST_MS = 230L
        private const val EARLY_REATTACH_MAX_MS = 1_800L
    }
}
