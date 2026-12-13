package com.victorpolitakis.pesto.overlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Build
import android.view.Surface
import android.view.SurfaceControl
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.ui.AppIcons
import com.victorpolitakis.pesto.util.PestoLog

/**
 * Renders the mic button into a single reusable buffer-backed [SurfaceControl] attached directly
 * to the IME window's surface via [AccessibilityService.attachAccessibilityOverlayToWindow] (API 34+).
 *
 * Reusing one [SurfaceControl] (resizing it via [SurfaceControl.Transaction.setBufferSize] on
 * rotation/density changes) avoids accumulating orphaned layers in `system_server`'s overlay list.
 * Because this buffer surface has no [android.view.SurfaceControlViewHost] input channel, it never
 * steals window focus from the active field on API 34–36 (where `SurfaceControlViewHost.setView`
 * cannot set `FLAG_NOT_FOCUSABLE`); touch is handled by a transparent `FLAG_NOT_FOCUSABLE`
 * accessibility overlay in [OverlayController].
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class AttachedButtonOverlay(
    private val service: AccessibilityService,
    private val log: PestoLog,
) {
    private var surfaceControl: SurfaceControl? = null
    private var lastDrawnSize: Int = 0
    private var lastDrawnPrimaryColor: Int = 0
    private var lastDrawnOnPrimaryColor: Int = 0

    var attachedWindowId: Int? = null
        private set
    private var currentX: Int = Int.MIN_VALUE
    private var currentY: Int = Int.MIN_VALUE
    var isVisible: Boolean = false
        private set

    val hasPreparedSurface: Boolean get() = surfaceControl?.isValid == true

    val isReady: Boolean get() = hasPreparedSurface && attachedWindowId != null

    /**
     * Pre-creates and pre-draws the button's [SurfaceControl] (hidden) at service startup so the
     * very first keyboard open after a reboot or process restart needs zero surface allocation,
     * drawable inflation, or canvas drawing on the critical path.
     */
    fun prewarm(size: Int, x: Int? = null, y: Int? = null): Boolean {
        if (size <= 0) return false
        return try {
            val sc = ensureRenderedSurface(size)
            SurfaceControl.Transaction().use { tx ->
                if (x != null && y != null) {
                    tx.setPosition(sc, x.toFloat(), y.toFloat())
                    currentX = x
                    currentY = y
                }
                tx.setLayer(sc, 1)
                tx.setVisibility(sc, false)
                tx.apply()
            }
            isVisible = false
            true
        } catch (t: Throwable) {
            log.button("prewarm_failed size=$size error=${t.javaClass.simpleName}:${t.message}")
            release()
            false
        }
    }

    /**
     * Ensures the button buffer is rendered at [size], positioned at ([x], [y]) in IME-window
     * coordinates, and attached to [windowId]. Returns false if creation or attachment fails.
     */
    fun show(
        windowId: Int,
        x: Int,
        y: Int,
        size: Int,
        visible: Boolean,
        reason: String,
        forceReattach: Boolean = false,
    ): Boolean {
        if (windowId < 0 || size <= 0) return false
        return try {
            val needNewSurface = surfaceControl?.isValid != true
            val sizeChanged = !needNewSurface && size != lastDrawnSize
            val sc = ensureRenderedSurface(size)
            val windowChanged = attachedWindowId != windowId
            val prevWindow = attachedWindowId

            if (x != currentX || y != currentY || visible != isVisible || needNewSurface || sizeChanged || windowChanged || forceReattach) {
                SurfaceControl.Transaction().use { tx ->
                    tx.setPosition(sc, x.toFloat(), y.toFloat())
                    tx.setLayer(sc, 1)
                    tx.setVisibility(sc, visible)
                    tx.apply()
                }
                currentX = x
                currentY = y
                isVisible = visible
            }

            if (needNewSurface || windowChanged || forceReattach) {
                service.attachAccessibilityOverlayToWindow(windowId, sc)
                attachedWindowId = windowId
                log.button("attach mode=attached windowId=$windowId prevWindowId=$prevWindow pos=$x,$y size=$size visible=$visible reason=$reason")
            }
            true
        } catch (t: Throwable) {
            val cause = t.cause?.let { " cause=${it.javaClass.simpleName}:${it.message}" }.orEmpty()
            log.button("attach_failed windowId=$windowId error=${t.javaClass.simpleName}:${t.message}$cause")
            release()
            false
        }
    }

    /**
     * Attaches or re-attaches the existing pre-drawn surface to [windowId] during early start-input,
     * cold-start discovery, or tap pulses while the IME is creating its ViewRootImpl surface.
     */
    fun attachPrewarmed(
        windowId: Int,
        x: Int? = null,
        y: Int? = null,
        visible: Boolean,
        reason: String,
    ): Boolean {
        val sc = surfaceControl?.takeIf { it.isValid } ?: return false
        if (windowId < 0) return false
        return try {
            val posChanged = x != null && y != null && (x != currentX || y != currentY)
            if (posChanged || visible != isVisible) {
                SurfaceControl.Transaction().use { tx ->
                    if (x != null && y != null) {
                        tx.setPosition(sc, x.toFloat(), y.toFloat())
                        currentX = x
                        currentY = y
                    }
                    tx.setLayer(sc, 1)
                    tx.setVisibility(sc, visible)
                    tx.apply()
                }
                isVisible = visible
            }
            service.attachAccessibilityOverlayToWindow(windowId, sc)
            attachedWindowId = windowId
            true
        } catch (t: Throwable) {
            log.button("reattach_failed windowId=$windowId reason=$reason error=${t.javaClass.simpleName}")
            false
        }
    }

    /**
     * Re-attaches the existing pre-drawn surface to [windowId] during early start-input / tap
     * pulses while the IME is recreating its ViewRootImpl surface.
     */
    fun reattach(windowId: Int, visible: Boolean, reason: String): Boolean =
        attachPrewarmed(windowId = windowId, x = null, y = null, visible = visible, reason = reason)

    /**
     * Toggles visibility of the attached surface synchronously without detaching from the IME
     * window, so hiding on password/disallowed fields takes <1ms.
     */
    fun setVisible(visible: Boolean) {
        val sc = surfaceControl?.takeIf { it.isValid } ?: return
        if (visible == isVisible) return
        try {
            SurfaceControl.Transaction().use { tx ->
                tx.setVisibility(sc, visible)
                tx.apply()
            }
            isVisible = visible
        } catch (t: Throwable) {
            log.button("attach_visibility_failed visible=$visible error=${t.javaClass.simpleName}")
            release()
        }
    }

    /** Detaches and releases the surface cleanly. */
    fun release() {
        releaseSurfaceOnly()
        attachedWindowId = null
        lastDrawnSize = 0
        lastDrawnPrimaryColor = 0
        lastDrawnOnPrimaryColor = 0
        currentX = Int.MIN_VALUE
        currentY = Int.MIN_VALUE
        isVisible = false
    }

    private fun ensureRenderedSurface(size: Int): SurfaceControl {
        val primaryColor = ContextCompat.getColor(service, R.color.pesto_primary)
        val onPrimaryColor = ContextCompat.getColor(service, R.color.pesto_on_primary)
        val needNewSurface = surfaceControl?.isValid != true
        val sizeChanged = !needNewSurface && size != lastDrawnSize
        val needRedraw = needNewSurface ||
            sizeChanged ||
            primaryColor != lastDrawnPrimaryColor ||
            onPrimaryColor != lastDrawnOnPrimaryColor

        val sc: SurfaceControl = if (needNewSurface) {
            releaseSurfaceOnly()
            SurfaceControl.Builder()
                .setName("PestoMicButton")
                .setBufferSize(size, size)
                .setFormat(PixelFormat.RGBA_8888)
                .setOpaque(false)
                .build()
                .also {
                    surfaceControl = it
                    lastDrawnSize = size
                    currentX = Int.MIN_VALUE
                    currentY = Int.MIN_VALUE
                    isVisible = false
                }
        } else {
            surfaceControl!!.also { existing ->
                if (sizeChanged) {
                    SurfaceControl.Transaction().use { tx ->
                        tx.setBufferSize(existing, size, size)
                        tx.apply()
                    }
                    lastDrawnSize = size
                }
            }
        }

        if (needRedraw) {
            drawButton(sc, size, primaryColor, onPrimaryColor)
            lastDrawnPrimaryColor = primaryColor
            lastDrawnOnPrimaryColor = onPrimaryColor
        }
        return sc
    }

    private fun releaseSurfaceOnly() {
        val sc = surfaceControl ?: return
        surfaceControl = null
        try {
            if (sc.isValid) {
                SurfaceControl.Transaction().use { tx ->
                    tx.setVisibility(sc, false)
                    tx.reparent(sc, null)
                    tx.apply()
                }
            }
        } catch (_: Throwable) {
            // Best-effort detach on teardown.
        }
        try {
            sc.release()
        } catch (_: Throwable) {
        }
    }

    private fun drawButton(sc: SurfaceControl, size: Int, primaryColor: Int, onPrimaryColor: Int) {
        val surface = Surface(sc)
        try {
            // CPU software canvas renders a ~126px icon in <1ms without initializing a cold
            // GPU/EGL/RenderThread context (50-200ms latency + 20-50MB RAM in headless service).
            val canvas: Canvas = try {
                surface.lockCanvas(null)
            } catch (_: Throwable) {
                surface.lockHardwareCanvas()
            }
            try {
                canvas.drawColor(0, PorterDuff.Mode.CLEAR)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = primaryColor
                    style = Paint.Style.FILL
                }
                val radius = size / 2f
                canvas.drawCircle(radius, radius, radius, paint)

                val icon = ContextCompat.getDrawable(service, AppIcons.Mic)?.mutate()
                if (icon != null) {
                    icon.setTint(onPrimaryColor)
                    val iconSize = (size * 0.5f).toInt().coerceAtLeast(1)
                    val inset = (size - iconSize) / 2
                    icon.setBounds(inset, inset, inset + iconSize, inset + iconSize)
                    icon.draw(canvas)
                }
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        } finally {
            surface.release()
        }
    }
}
