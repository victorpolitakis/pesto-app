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
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.data.isUserUnlocked
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.ButtonDecision
import com.victorpolitakis.pesto.dictation.DictationController
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.FieldState
import com.victorpolitakis.pesto.dictation.Trigger
import com.victorpolitakis.pesto.local.OfflinePreload
import com.victorpolitakis.pesto.overlay.AttachedButtonGeometry
import com.victorpolitakis.pesto.overlay.AttachedButtonPlacement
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private val liveVerifyDispatcher = Dispatchers.IO.limitedParallelism(1)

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
        urgentMinIntervalMs = URGENT_MIN_INTERVAL_MS,
        contentMinIntervalMs = CONTENT_MIN_INTERVAL_MS,
    )
    private val attachment = WindowAttachmentState()
    private var earlyAttachPulse: Runnable? = null
    private var pendingNoMicHide: Runnable? = null
    private var foregroundRetry: Runnable? = null
    private var foregroundStarted = false

    private var liveVerifyGeneration = 0L
    private var liveVerifyRunning = false
    private var liveVerifyAgain = false
    private var settledLiveInSession = false

    private var overlay: OverlayController? = null
    private var tracker: FocusTracker? = null
    private var anchorEngine: AnchorDecisionEngine? = null
    private var snapshot: Snapshot? = null
    private var lastDecision: String? = null
    private var buttonShown = false

    override fun onServiceConnected() {
        bridge.service = this
        serviceScope.launch { permissionPrefs.setAccessibilityEverGranted() }
        val focusTracker = FocusTracker(bridge).also { tracker = it }
        anchorEngine = AnchorDecisionEngine(
            cache = anchorCacheStore.cache,
            cacheGraceMs = CACHE_GRACE_MS,
            followUpIntervalMs = FOLLOW_UP_INTERVAL_MS,
        )
        val orientation = resources.configuration.orientation
        val prewarmPlacement = restoreAndBuildPrewarmPlacement(orientation, focusTracker.defaultImePackage(this))
        overlay = OverlayController(
            context = this,
            methods = overlayMethod,
            controller = { controller.get() },
            log = log,
            onButtonTap = ::onButtonTap,
            onPanelClosed = { scheduler.requestNow() },
        ).also { it.prepareButton(prewarmPlacement) }

        foregroundStarted = KeepAliveNotification.start(this)
        if (!foregroundStarted) scheduleForegroundRetry()
        ReconnectJobService.schedule(this)
        log.event(
            "service connected foreground=$foregroundStarted restoredWin=${attachment.attachedWindowId} prewarmed=${overlay?.hasPreparedAttachedSurface == true}",
        )
        serviceScope.launch {
            focusTracker.awaitWindows(this@PestoAccessibilityService)
            withContext(Dispatchers.Main) {
                log.event("windows ready")
                scheduler.requestNow()
            }
        }
    }

    /** Retries promoting the service to foreground (e.g. called when MainActivity resumes). */
    fun ensureForeground() {
        if (foregroundStarted) return
        foregroundStarted = KeepAliveNotification.start(this)
        if (foregroundStarted) {
            cancelForegroundRetry()
            log.event("service promoted to foreground")
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ReconnectJobService.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onCreateInputMethod(): InputMethod =
        PestoInputMethod(this, bridge, ::onInputChanged)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (attachment.onConfigurationChanged(newConfig.orientation)) {
            liveVerifyGeneration++
            settledLiveInSession = false
            cancelEarlyReattachPulse()
            cancelPendingNoMicHide()
            overlay?.setAttachedButtonVisible(false)
            val prewarmPlacement = restoreAndBuildPrewarmPlacement(
                newConfig.orientation,
                tracker?.defaultImePackage(this),
            )
            if (prewarmPlacement != null) {
                overlay?.prepareButton(prewarmPlacement)
            }
        }
        scheduler.requestNow()
    }

    // Events from our own windows only trigger an update that changes nothing,
    // so they are not filtered: filtering our package would also hide the test screen.
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val isImeEvent = isEventFromIme(event)
        if (isImeEvent && attachment.lastAllowedStartInput && !attachment.keyboardVisible && event.windowId >= 0) {
            tryInstantPrewarmAttach(event.windowId, reason = "ime_event_${event.eventType}")
            scheduler.requestNow()
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            onViewClicked(event)
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            !attachment.keyboardVisible &&
            attachment.lastAllowedStartInput
        ) {
            scheduler.requestNow()
            return
        }
        val urgency = UpdateScheduler.classifyEvent(
            eventType = event.eventType,
            keyboardVisible = attachment.keyboardVisible,
            hasActiveEditor = bridge.editorInfo != null,
            // Urgent only until the button is in place: while typing, the keyboard sends these all the time.
            isImePackage = isImeEvent && !settledLiveInSession,
        ) ?: return
        scheduler.request(urgency)
    }

    override fun onInterrupt() = Unit

    private fun isEventFromIme(event: AccessibilityEvent): Boolean {
        val eventPkg = event.packageName?.toString() ?: return false
        val imePkg = tracker?.defaultImePackage(this) ?: return false
        return eventPkg == imePkg
    }

    private fun tryInstantPrewarmAttach(windowId: Int, reason: String) {
        val ov = overlay ?: return
        if (!ov.supportsWindowAttachment() || !ov.hasPreparedAttachedSurface || ov.panelVisible) return
        val orientation = resources.configuration.orientation
        if (orientation != attachment.attachedOrientation || attachment.attachedWindowBounds == null) return
        attachment.onEarlyWindowDiscovered(windowId, orientation)
        ov.reattachAttachedOverlay(windowId, visible = true, reason = reason)
    }

    private fun restoreAndBuildPrewarmPlacement(orientation: Int, imePkg: String?): AttachedButtonPlacement? {
        val restored = anchorCacheStore.restoreAttachedWindow(orientation)
        val hint = anchorCacheStore.cache.latestAttachmentHint(orientation, imePkg)
        val winBounds = restored?.windowBounds ?: hint?.windowBounds
        if (winBounds != null) {
            attachment.restorePersisted(
                windowId = restored?.windowId,
                orientation = orientation,
                windowBounds = winBounds,
                imeTop = restored?.imeTop,
            )
        }
        if (winBounds == null) return null
        val min = resources.getDimensionPixelSize(R.dimen.mic_button_min)
        val imeBounds = hint?.let { Bounds(0, 0, it.imeWidth, it.imeHeight) }
            ?: Bounds(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val screenAnchor = hint?.let {
            Bounds(
                it.relativeAnchor.offsetLeft,
                it.relativeAnchor.offsetTop,
                it.relativeAnchor.offsetLeft + it.relativeAnchor.width,
                it.relativeAnchor.offsetTop + it.relativeAnchor.height,
            )
        } ?: winBounds
        return AttachedButtonGeometry.compute(
            windowBounds = winBounds,
            screenAnchor = screenAnchor,
            imeBounds = imeBounds,
            minSize = min,
        )
    }

    private fun onViewClicked(event: AccessibilityEvent) {
        val overlay = overlay ?: return
        val source = try {
            event.source
        } catch (_: Throwable) {
            null
        }
        val sourceIsPassword = try {
            source?.isPassword == true
        } catch (_: Throwable) {
            false
        }
        if (event.isPassword || sourceIsPassword) return
        val isFocusedEditable = try {
            if (source != null) {
                source.isFocused && source.isEditable && !source.isPassword
            } else {
                // Compose / WebView / custom editors sometimes omit event.source on tap while
                // keeping an allowed EditorInfo for the same package.
                attachment.lastAllowedStartInput &&
                    event.packageName?.toString() == bridge.editorInfo?.packageName
            }
        } catch (_: Throwable) {
            false
        }
        val orientation = resources.configuration.orientation
        val supportsAttachment = overlay.supportsWindowAttachment()
        val overlayReady = overlay.isWindowAttached
        val surfacePrepared = overlay.hasPreparedAttachedSurface
        val winId = attachment.earlyReattachWindowForClick(
            eventIsPassword = event.isPassword,
            eventPackage = event.packageName?.toString(),
            editorPackage = bridge.editorInfo?.packageName,
            isFocusedEditableNonPassword = isFocusedEditable,
            orientation = orientation,
            panelVisible = overlay.panelVisible,
            supportsAttachment = supportsAttachment,
            overlayReady = overlayReady,
            surfacePrepared = surfacePrepared,
        )
        if (winId != null) {
            startEarlyAttachPulse(winId, reason = "same_field_click")
            return
        }
        if (attachment.shouldStartEarlyDiscoveryForClick(
                eventIsPassword = event.isPassword,
                eventPackage = event.packageName?.toString(),
                editorPackage = bridge.editorInfo?.packageName,
                isFocusedEditableNonPassword = isFocusedEditable,
                orientation = orientation,
                panelVisible = overlay.panelVisible,
                supportsAttachment = supportsAttachment,
                surfacePrepared = surfacePrepared,
            )
        ) {
            startEarlyAttachPulse(preferredWinId = null, reason = "same_field_click_discover")
        }
    }

    private fun onInputChanged(editorInfo: EditorInfo?) {
        if (!foregroundStarted) ensureForeground()
        val overlay = overlay
        val allowed = StartInputPolicy.isAllowedForPreShow(
            packageName = editorInfo?.packageName,
            inputType = editorInfo?.inputType ?: InputType.TYPE_NULL,
            imeOptions = editorInfo?.imeOptions ?: 0,
            hint = editorInfo?.hintText?.toString(),
        )
        if (!allowed) {
            liveVerifyGeneration++
        }
        val action = attachment.onStartInput(
            allowed = allowed,
            orientation = resources.configuration.orientation,
            panelVisible = overlay?.panelVisible == true,
            supportsAttachment = overlay?.supportsWindowAttachment() == true,
            overlayReady = overlay?.isWindowAttached == true,
            surfacePrepared = overlay?.hasPreparedAttachedSurface == true,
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
                startEarlyAttachPulse(action.windowId, reason = "start_input")
            }
            StartInputAction.StartEarlyDiscovery -> {
                cancelPendingNoMicHide()
                startEarlyAttachPulse(preferredWinId = null, reason = "start_input_discover")
            }
        }
        if (overlay?.supportsWindowAttachment() == true) {
            log.button(
                "start_input action=${action.javaClass.simpleName} allowed=$allowed package=${editorInfo?.packageName} inputType=${editorInfo?.inputType} attachedWin=${attachment.attachedWindowId} kbVis=${attachment.keyboardVisible}",
            )
        }
        // Only run an immediate update when disallowing or when an IME window is already present,
        // so an empty startInput before the keyboard opens never consumes the scheduler's cooldown.
        val imeAlreadyPresent = tracker?.findImeWindowIdFast(this) != null
        if (!allowed || imeAlreadyPresent || attachment.keyboardVisible) {
            scheduler.requestNow()
        }
    }

    /**
     * Reopening the keyboard in the same field sends no startInput, and the window event comes when
     * the keyboard is already up. So while the field keeps the focus with the keyboard closed, the
     * button is attached again every [EARLY_REATTACH_SLOW_STEP_MS], ready for the keyboard's new surface.
     */
    private fun ensureStandbyPulse(reason: String, field: FieldState?, orientation: Int, overlay: OverlayController) {
        val winId = attachment.attachedWindowId ?: return
        if (earlyAttachPulse != null || !overlay.isWindowAttached) return
        val fieldAllowed = field != null &&
            FieldRules.hiddenReason(field, keyboardVisible = true, dictating = false) == null
        val ready = attachment.shouldKeepEarlyPulseOnHidden(
            reason = reason,
            fieldAllowed = fieldAllowed,
            orientation = orientation,
            panelVisible = overlay.panelVisible,
            surfacePrepared = overlay.hasPreparedAttachedSurface,
        )
        if (ready) startStandbyPulse(winId)
    }

    private fun startStandbyPulse(winId: Int) {
        cancelEarlyReattachPulse()
        log.button("standby winId=$winId")
        val startedAt = SystemClock.uptimeMillis()
        val pulse = object : Runnable {
            override fun run() {
                val ov = overlay
                val stillReady = ov != null && attachment.lastAllowedStartInput && !ov.panelVisible &&
                    ov.isWindowAttached && !attachment.keyboardVisible &&
                    resources.configuration.orientation == attachment.attachedOrientation
                if (!stillReady || SystemClock.uptimeMillis() - startedAt > STANDBY_MAX_MS) {
                    earlyAttachPulse = null
                    return
                }
                ov.reattachAttachedOverlay(winId, visible = true, reason = "standby")
                main.postDelayed(this, EARLY_REATTACH_SLOW_STEP_MS)
            }
        }
        earlyAttachPulse = pulse
        pulse.run()
    }

    private fun startEarlyAttachPulse(preferredWinId: Int?, reason: String) {
        cancelEarlyReattachPulse()
        log.button("early_reattach_start winId=$preferredWinId reason=$reason")
        // Gboard destroys its ViewRootImpl SurfaceControl on hide and recreates it in
        // relayoutWindow() before the slide-in animation starts: 15-130ms when warm, up to
        // ~2-3s on cold boot after a restart (when windowId is also unknown until Gboard creates
        // its window). Checking service.windows (without window.root) discovers new or restarted
        // IME window IDs immediately and reparents the pre-drawn overlay before frame 1.
        val startedAt = SystemClock.uptimeMillis()
        val pulse = object : Runnable {
            override fun run() {
                val ov = overlay ?: return
                val orientation = resources.configuration.orientation
                if (!attachment.lastAllowedStartInput || ov.panelVisible || !ov.hasPreparedAttachedSurface) return
                if (attachment.keyboardVisible) return
                if (orientation != attachment.attachedOrientation) return
                val elapsed = SystemClock.uptimeMillis() - startedAt
                if (elapsed > EARLY_REATTACH_MAX_MS) {
                    earlyAttachPulse = null
                    val winId = attachment.attachedWindowId
                    if (winId != null && ov.isWindowAttached) startStandbyPulse(winId) else ov.setAttachedButtonVisible(false)
                    return
                }
                val liveWinId = tracker?.findImeWindowIdFast(this@PestoAccessibilityService)
                val targetWinId = liveWinId ?: preferredWinId ?: attachment.attachedWindowId
                if (liveWinId != null) {
                    val discovered = liveWinId != attachment.attachedWindowId
                    if (discovered) {
                        attachment.onEarlyWindowDiscovered(liveWinId, orientation)
                    }
                    ov.reattachAttachedOverlay(liveWinId, visible = true, reason = "${reason}_live_${elapsed}ms")
                    scheduler.requestNow()
                } else if (targetWinId != null) {
                    ov.reattachAttachedOverlay(targetWinId, visible = true, reason = "${reason}_${elapsed}ms")
                }
                val nextDelay = when {
                    elapsed < EARLY_REATTACH_FAST_MS -> EARLY_REATTACH_FAST_STEP_MS
                    elapsed < EARLY_REATTACH_MED_MS -> EARLY_REATTACH_MED_STEP_MS
                    else -> EARLY_REATTACH_SLOW_STEP_MS
                }
                main.postDelayed(this, nextDelay)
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

    private fun scheduleForegroundRetry() {
        if (foregroundRetry != null) return
        val r = Runnable {
            foregroundRetry = null
            ensureForeground()
        }
        foregroundRetry = r
        main.postDelayed(r, FOREGROUND_RETRY_DELAY_MS)
    }

    private fun cancelForegroundRetry() {
        foregroundRetry?.let(main::removeCallbacks)
        foregroundRetry = null
    }

    /**
     * Phase 1 (main thread, zero `window.root` / zero `findMic` IPC):
     * 1. Reads IME window metadata from `service.windows` (<0.5ms).
     * 2. Checks [FieldRules] and immediately attaches the pre-drawn button from cache (<1ms).
     * 3. Offloads `window.root` + `MicAnchor.find()` verification to a serialized IO thread.
     */
    private fun update() {
        val overlay = overlay ?: return
        val tracker = tracker ?: return
        val engine = anchorEngine ?: return
        if (!tracker.windowsReady) return // an update follows as soon as they are

        val keyboardMeta = tracker.keyboardWindowMeta(this)
        val keyboardVisible = keyboardMeta != null
        val wasKeyboardVisible = attachment.keyboardVisible
        attachment.onKeyboardVisibilityChanged(keyboardVisible)

        val orientation = resources.configuration.orientation
        val ownField = mayEditOwnField()

        if (!keyboardVisible) {
            settledLiveInSession = false
            liveVerifyGeneration++
            engine.reset()
            val field = if (ownField) tracker.editorInfoField() else tracker.focusedField()
            snapshot = Snapshot(field, false, null, null, null)
            maybeStartFocusGainPulse(field, orientation, overlay)
            val reason = FieldRules.hiddenReason(field, keyboardVisible = false, dictating = overlay.panelVisible)
                ?: "no_ime"
            applyHidden(reason, imeTop = null, keyboardVisible = false, field = field, orientation = orientation, overlay = overlay)
            ensureStandbyPulse(reason, field, orientation, overlay)
            return
        }

        if (!wasKeyboardVisible) {
            settledLiveInSession = false
        }

        val fastField = if (ownField) tracker.editorInfoField() else tracker.focusedField()
        val cacheKey = keyboardMeta.packageName?.let { pkg ->
            AnchorCacheKey(pkg, orientation, keyboardMeta.bounds.width, keyboardMeta.bounds.height)
        }
        val now = SystemClock.uptimeMillis()

        if (fastField != null) {
            when (
                val preview = engine.previewCached(
                    field = fastField,
                    keyboardVisible = true,
                    dictating = overlay.panelVisible,
                    imeBounds = keyboardMeta.bounds,
                    cacheKey = cacheKey,
                    nowMs = now,
                )
            ) {
                is CachedPreview.Hidden -> {
                    liveVerifyGeneration++
                    snapshot = Snapshot(fastField, true, null, keyboardMeta.bounds, keyboardMeta.packageName)
                    applyHidden(preview.reason, keyboardMeta.bounds.top, keyboardVisible = true, fastField, orientation, overlay)
                    return
                }
                is CachedPreview.Ready -> {
                    preview.cached?.let { cached ->
                        showImmediateCached(
                            keyboardMeta = keyboardMeta,
                            field = fastField,
                            cached = cached,
                            orientation = orientation,
                            overlay = overlay,
                        )
                    }
                }
            }
        } else if (!ownField) {
            liveVerifyGeneration++
            snapshot = Snapshot(null, true, null, keyboardMeta.bounds, keyboardMeta.packageName)
            val reason = FieldRules.hiddenReason(null, keyboardVisible = true, dictating = overlay.panelVisible)
                ?: "no_editable_focus"
            applyHidden(reason, keyboardMeta.bounds.top, keyboardVisible = true, field = null, orientation = orientation, overlay = overlay)
            return
        }

        scheduleLiveVerification(
            expectedGen = liveVerifyGeneration,
            readFieldOffThread = ownField,
            preReadField = fastField,
        )
    }

    private fun showImmediateCached(
        keyboardMeta: KeyboardWindowMeta,
        field: FieldState,
        cached: CachedAnchorMatch,
        orientation: Int,
        overlay: OverlayController,
    ) {
        cancelPendingNoMicHide()
        val a = cached.screenBounds
        val winBounds = cached.windowBounds
            ?: attachment.fallbackWindowBounds(keyboardMeta.windowId, orientation)
            ?: attachment.cachedWindowBoundsForOrientation(orientation)
        val canAttach = overlay.supportsWindowAttachment() && keyboardMeta.windowId >= 0
        val attached = if (canAttach && winBounds != null) {
            cancelEarlyReattachPulse()
            val plan = attachment.planAttach(
                windowId = keyboardMeta.windowId,
                orientation = orientation,
                overlayReady = overlay.isWindowAttached,
            )
            overlay.showAttachedButton(
                windowId = keyboardMeta.windowId,
                windowBounds = winBounds,
                screenAnchor = a,
                imeBounds = keyboardMeta.bounds,
                reason = "cached_${plan.reason}",
                forceReattach = plan.forceReattach,
            ).also { ok ->
                if (ok) {
                    attachment.onAttachSucceeded(
                        windowId = keyboardMeta.windowId,
                        orientation = orientation,
                        windowBounds = winBounds,
                        imeTop = keyboardMeta.bounds.top,
                    )
                    anchorCacheStore.recordAttachedWindow(
                        windowId = keyboardMeta.windowId,
                        orientation = orientation,
                        windowBounds = winBounds,
                        imeTop = keyboardMeta.bounds.top,
                    )
                } else {
                    attachment.onAttachFailed()
                }
            }
        } else {
            false
        }
        if (!attached && !canAttach) {
            overlay.showButton(a)
        }
        snapshot = Snapshot(field, true, a, keyboardMeta.bounds, keyboardMeta.packageName)
        if (!buttonShown) preload.buttonShown()
        buttonShown = true
    }

    /** With no editor it could still be our own field closing, and there is no button to hurry for. */
    private fun mayEditOwnField(): Boolean = bridge.editorInfo?.packageName.let { it == null || it == packageName }

    /**
     * Runs `window.root`, optional `focusedField()` (for Pesto's own screens to avoid deadlocking
     * with Gboard's InputConnection calls on our main thread), and `MicAnchor.find()` off the main
     * thread on a single-flight serialized dispatcher.
     */
    private fun scheduleLiveVerification(
        expectedGen: Long,
        readFieldOffThread: Boolean,
        preReadField: FieldState?,
    ) {
        val tracker = tracker ?: return
        if (liveVerifyRunning) {
            liveVerifyAgain = true
            return
        }
        liveVerifyRunning = true
        serviceScope.launch(liveVerifyDispatcher) {
            val startFind = SystemClock.uptimeMillis()
            val keyboard = tracker.keyboardWindow(this@PestoAccessibilityService)
            val field = if (readFieldOffThread) tracker.focusedField() else preReadField
            val match = findMic(keyboard)
            val findMs = SystemClock.uptimeMillis() - startFind
            withContext(Dispatchers.Main) {
                liveVerifyRunning = false
                val rerun = liveVerifyAgain
                liveVerifyAgain = false
                if (expectedGen == liveVerifyGeneration) {
                    applyLiveResult(keyboard, field, match, findMs)
                }
                if (rerun) scheduler.request(UpdateUrgency.IMMEDIATE)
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

    private fun applyLiveResult(
        keyboard: KeyboardWindow?,
        field: FieldState?,
        match: MicMatch?,
        findMs: Long,
    ) {
        val overlay = overlay ?: return
        val engine = anchorEngine ?: return

        val now = SystemClock.uptimeMillis()
        val keyboardVisible = keyboard != null
        attachment.onKeyboardVisibilityChanged(keyboardVisible)

        val orientation = resources.configuration.orientation
        val cacheKey = keyboard?.packageName?.let { pkg ->
            AnchorCacheKey(pkg, orientation, keyboard.bounds.width, keyboard.bounds.height)
        }

        val resolution = engine.completeLive(
            field = field,
            keyboardVisible = keyboardVisible,
            dictating = overlay.panelVisible,
            imeBounds = keyboard?.bounds,
            cacheKey = cacheKey,
            nowMs = now,
            live = match,
            onCacheUpdate = { key, ime, live, viewId, winBounds ->
                anchorCacheStore.record(key, ime, live, viewId, winBounds)
            },
        )

        val activeAnchor = (resolution.decision as? ButtonDecision.Show)?.anchor
        snapshot = Snapshot(field, keyboardVisible, activeAnchor, keyboard?.bounds, keyboard?.packageName)
        maybeStartFocusGainPulse(field, orientation, overlay)

        when (val d = resolution.decision) {
            is ButtonDecision.Show -> {
                cancelPendingNoMicHide()
                val a = d.anchor
                val canAttach = overlay.supportsWindowAttachment() && keyboard != null && keyboard.windowId >= 0
                val winBounds = match?.boundsInWindow
                    ?: cacheKey?.let(anchorCacheStore.cache::resolveWindowBounds)
                    ?: keyboard?.let { attachment.fallbackWindowBounds(it.windowId, orientation) }
                    ?: attachment.cachedWindowBoundsForOrientation(orientation)
                val attached = if (canAttach && winBounds != null) {
                    cancelEarlyReattachPulse()
                    val plan = attachment.planAttach(
                        windowId = keyboard.windowId,
                        orientation = orientation,
                        overlayReady = overlay.isWindowAttached,
                    )
                    // First live confirmation in a keyboard open forces one settle reparent so
                    // even if Gboard swapped its SurfaceControl right after our cached attach,
                    // the button is guaranteed pinned to the final live IME surface.
                    val settleReattach = match != null && !settledLiveInSession
                    val reason = if (settleReattach && !plan.forceReattach) "live_settle" else plan.reason
                    overlay.showAttachedButton(
                        windowId = keyboard.windowId,
                        windowBounds = winBounds,
                        screenAnchor = a,
                        imeBounds = keyboard.bounds,
                        reason = reason,
                        forceReattach = plan.forceReattach || settleReattach,
                    ).also { ok ->
                        if (ok) {
                            if (match != null) settledLiveInSession = true
                            attachment.onAttachSucceeded(
                                windowId = keyboard.windowId,
                                orientation = orientation,
                                windowBounds = winBounds,
                                imeTop = keyboard.bounds.top,
                            )
                            anchorCacheStore.recordAttachedWindow(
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
                    line = "$key find_ms=$findMs ime_ms=${resolution.imeOpenElapsedMs ?: 0}",
                )
                if (!buttonShown) preload.buttonShown()
                buttonShown = true
                resolution.followUpDelayMs?.let(scheduler::scheduleFollowUp)
            }
            is ButtonDecision.Hidden -> {
                applyHidden(d.reason, keyboard?.bounds?.top, keyboardVisible, field, orientation, overlay)
            }
        }
    }

    private fun maybeStartFocusGainPulse(field: FieldState?, orientation: Int, overlay: OverlayController) {
        val fieldAllowed = field != null &&
            FieldRules.hiddenReason(field, keyboardVisible = true, dictating = false) == null
        when (
            val action = attachment.onFocusChanged(
                fieldAllowed = fieldAllowed,
                orientation = orientation,
                panelVisible = overlay.panelVisible,
                supportsAttachment = overlay.supportsWindowAttachment(),
                overlayReady = overlay.isWindowAttached,
                surfacePrepared = overlay.hasPreparedAttachedSurface,
            )
        ) {
            is StartInputAction.StartEarlyReattach -> {
                if (earlyAttachPulse == null) {
                    startEarlyAttachPulse(action.windowId, reason = "editable_focus")
                }
            }
            StartInputAction.StartEarlyDiscovery -> {
                if (earlyAttachPulse == null) {
                    startEarlyAttachPulse(preferredWinId = null, reason = "editable_focus_discover")
                }
            }
            else -> Unit
        }
    }

    private fun applyHidden(
        reason: String,
        imeTop: Int?,
        keyboardVisible: Boolean,
        field: FieldState?,
        orientation: Int,
        overlay: OverlayController,
    ) {
        val fieldAllowed = field != null &&
            FieldRules.hiddenReason(field, keyboardVisible = true, dictating = false) == null
        val keepAttachedForImeClose = attachment.shouldKeepVisibleOnHidden(
            reason = reason,
            imeTop = imeTop,
            fieldAllowed = fieldAllowed,
            orientation = orientation,
            panelVisible = overlay.panelVisible,
            overlayReady = overlay.isWindowAttached,
        )
        val keepEarlyPulse = attachment.shouldKeepEarlyPulseOnHidden(
            reason = reason,
            fieldAllowed = fieldAllowed,
            orientation = orientation,
            panelVisible = overlay.panelVisible,
            surfacePrepared = overlay.hasPreparedAttachedSurface,
        )
        val deferHideMs = if (!keepAttachedForImeClose) {
            attachment.deferredHideDelayMs(
                reason = reason,
                keyboardVisible = keyboardVisible,
                fieldAllowed = fieldAllowed,
                orientation = orientation,
                panelVisible = overlay.panelVisible,
                overlayReady = overlay.isWindowAttached,
            )
        } else {
            null
        }
        if (!keepAttachedForImeClose && !keepEarlyPulse && deferHideMs == null) {
            cancelEarlyReattachPulse()
            cancelPendingNoMicHide()
        } else if (keepAttachedForImeClose) {
            cancelPendingNoMicHide()
        }
        val line = "hidden reason=$reason package=${field?.packageName} keyboard=$keyboardVisible attached=${overlay.isWindowAttached} keepAttached=$keepAttachedForImeClose deferMs=$deferHideMs"
        logDecision(key = line, line = line)
        if (deferHideMs != null) {
            overlay.hideButton(hideAttached = false)
            scheduleDeferredHide(deferHideMs)
        } else {
            overlay.hideButton(hideAttached = !keepAttachedForImeClose && !keepEarlyPulse)
            if (buttonShown) preload.buttonHidden()
            buttonShown = false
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
        if (!isUserUnlocked()) return // the token, the settings and the history are still encrypted
        if (s.field != null && FieldRules.isPassword(s.field)) return // C7, checked again at the start
        liveVerifyGeneration++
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
        liveVerifyGeneration++
        liveVerifyRunning = false
        liveVerifyAgain = false
        settledLiveInSession = false
        foregroundStarted = false
        cancelForegroundRetry()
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
        private const val URGENT_MIN_INTERVAL_MS = 8L
        private const val CONTENT_MIN_INTERVAL_MS = 32L
        private const val CACHE_GRACE_MS = 600L
        private const val FOLLOW_UP_INTERVAL_MS = 50L
        private const val EARLY_REATTACH_FAST_MS = 350L
        private const val EARLY_REATTACH_MED_MS = 1_200L
        private const val EARLY_REATTACH_MAX_MS = 3_500L
        private const val STANDBY_MAX_MS = 120_000L
        private const val EARLY_REATTACH_FAST_STEP_MS = 8L
        private const val EARLY_REATTACH_MED_STEP_MS = 16L
        private const val EARLY_REATTACH_SLOW_STEP_MS = 32L
        private const val FOREGROUND_RETRY_DELAY_MS = 2_000L
    }
}
