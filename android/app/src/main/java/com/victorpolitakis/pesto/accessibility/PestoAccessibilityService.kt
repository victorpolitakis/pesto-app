package com.victorpolitakis.pesto.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.victorpolitakis.pesto.dictation.ButtonDecision
import com.victorpolitakis.pesto.dictation.DictationController
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.Trigger
import com.victorpolitakis.pesto.local.OfflinePreload
import com.victorpolitakis.pesto.overlay.OverlayController
import com.victorpolitakis.pesto.overlay.OverlayMethodProvider
import com.victorpolitakis.pesto.permissions.PermissionPrefs
import com.victorpolitakis.pesto.util.PestoLog
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private var overlay: OverlayController? = null
    private var tracker: FocusTracker? = null
    private var anchorEngine: AnchorDecisionEngine? = null
    private var snapshot: Snapshot? = null
    private var lastDecision: String? = null
    private var buttonShown = false
    private var lastKeyboardVisible = false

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
        PestoInputMethod(this, bridge) { scheduler.request(UpdateUrgency.IMMEDIATE) }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduler.request(UpdateUrgency.IMMEDIATE)
    }

    // Events from our own windows only trigger an update that changes nothing,
    // so they are not filtered: filtering our package would also hide the test screen.
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val urgency = UpdateScheduler.classifyEvent(
            eventType = event.eventType,
            keyboardVisible = lastKeyboardVisible,
            hasActiveEditor = bridge.editorInfo != null,
        ) ?: return
        scheduler.request(urgency)
    }

    override fun onInterrupt() = Unit

    private fun update() {
        val overlay = overlay ?: return
        val tracker = tracker ?: return
        val engine = anchorEngine ?: return

        val now = SystemClock.uptimeMillis()
        val keyboard = tracker.keyboardWindow(this)
        val keyboardVisible = keyboard != null
        lastKeyboardVisible = keyboardVisible
        val field = tracker.focusedField()

        val orientation = resources.configuration.orientation
        val cacheKey = keyboard?.packageName?.let { pkg ->
            AnchorCacheKey(pkg, orientation, keyboard.bounds.width, keyboard.bounds.height)
        }
        val preferredViewId = keyboard?.packageName?.let(anchorCacheStore.cache::viewIdFor)

        var findMs = 0L
        var immediateCachedShown = false
        val resolution = engine.resolve(
            field = field,
            keyboardVisible = keyboardVisible,
            dictating = overlay.panelVisible,
            imeBounds = keyboard?.bounds,
            cacheKey = cacheKey,
            nowMs = now,
            onImmediateCached = { cached ->
                overlay.showButton(cached)
                immediateCachedShown = true
                if (!buttonShown) preload.buttonShown()
                buttonShown = true
            },
            findLive = {
                val root = keyboard?.root ?: return@resolve null
                val startFind = SystemClock.uptimeMillis()
                val match = MicAnchor.find(
                    keyboardRoot = root,
                    imeBounds = keyboard.bounds,
                    preferredViewId = preferredViewId,
                    imePackage = keyboard.packageName,
                )
                findMs = SystemClock.uptimeMillis() - startFind
                match
            },
            onCacheUpdate = { key, ime, live, viewId ->
                anchorCacheStore.record(key, ime, live, viewId)
            },
        )

        val activeAnchor = (resolution.decision as? ButtonDecision.Show)?.anchor
        snapshot = Snapshot(field, keyboardVisible, activeAnchor, keyboard?.bounds, keyboard?.packageName)

        when (val d = resolution.decision) {
            is ButtonDecision.Show -> {
                val a = d.anchor
                val ime = keyboard?.bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "none"
                val key = "shown package=${field?.packageName} method=${overlayMethod.current()} source=${resolution.source.label} anchor=${a.left},${a.top},${a.right},${a.bottom} ime=$ime"
                logDecision(
                    key = key,
                    line = "$key cached_first=$immediateCachedShown find_ms=$findMs ime_ms=${resolution.imeOpenElapsedMs ?: 0}",
                )
                overlay.showButton(a)
                if (!buttonShown) preload.buttonShown()
                buttonShown = true
                resolution.followUpDelayMs?.let(scheduler::scheduleFollowUp)
            }
            is ButtonDecision.Hidden -> {
                val line = "hidden reason=${d.reason} package=${field?.packageName} keyboard=$keyboardVisible"
                logDecision(key = line, line = line)
                overlay.hideButton()
                if (buttonShown) preload.buttonHidden()
                buttonShown = false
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
        // Without the service there is no panel: never keep the microphone open unseen.
        if (overlay?.panelVisible == true) controller.get().cancel()
        if (buttonShown) preload.buttonHidden()
        buttonShown = false
        lastKeyboardVisible = false
        anchorEngine?.reset()
        bridge.service = null
        overlay?.destroy()
        overlay = null
        scheduler.cancel()
    }
}
