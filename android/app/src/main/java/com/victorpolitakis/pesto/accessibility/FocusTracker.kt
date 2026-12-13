package com.victorpolitakis.pesto.accessibility

import android.content.ComponentName
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.FieldState
import kotlinx.coroutines.delay

/** What the service sees right now: the editable field with focus, and the keyboard. */
data class Snapshot(
    val field: FieldState?,
    val keyboardVisible: Boolean,
    val micAnchor: Bounds?,
    val imeBounds: Bounds? = null,
    val imePackage: String? = null,
)

/** Fast IME window metadata read from `service.windows` without IPCing into the IME's view tree. */
data class KeyboardWindowMeta(
    val packageName: String?,
    val bounds: Bounds,
    val windowId: Int = -1,
    val displayId: Int = 0,
)

/** Live IME window info read before walking the keyboard node tree. */
data class KeyboardWindow(
    val packageName: String?,
    val bounds: Bounds,
    val root: AccessibilityNodeInfo?,
    val windowId: Int = -1,
    val displayId: Int = 0,
)

/** Reads the focused field and the keyboard from the service. Only the field with focus, never other text. */
class FocusTracker(private val bridge: EditorBridge) {
    /** False until [awaitWindows] has the first window list: until then the main thread must not ask for it. */
    @Volatile var windowsReady = false
        private set

    @Volatile private var cachedImePackage: String? = null
    @Volatile private var cachedImePackageAtMs: Long = Long.MIN_VALUE

    /**
     * Reads the focused field, preferring the live AccessibilityNodeInfo (and always surfacing
     * `node.isPassword == true` for C7). When `findFocus(FOCUS_INPUT)` lags or returns null
     * (WebViews, Compose/Flutter apps, cold boot), falls back to the authoritative `EditorInfo`
     * delivered by `AccessibilityService.InputMethod.onStartInput`.
     */
    fun focusedField(): FieldState? {
        val raw = bridge.rawFocusedNode()
        if (raw != null) {
            val isPassword = try {
                raw.isPassword
            } catch (_: IllegalStateException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (isPassword) return field(raw)
            val isEditable = try {
                raw.isEditable
            } catch (_: IllegalStateException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (isEditable) return field(raw)
        }
        bridge.focusedNode()?.let { node ->
            field(node)?.let { return it }
        }
        return editorInfoField()
    }

    /** Zero-IPC field state built solely from the active [android.view.inputmethod.EditorInfo]. */
    fun editorInfoField(): FieldState? {
        val editor = bridge.editorInfo ?: return null
        return fieldFromEditorInfo(
            packageName = editor.packageName,
            inputType = editor.inputType,
            imeOptions = editor.imeOptions,
            hint = editor.hintText?.toString(),
        )
    }

    /**
     * Reads IME window bounds and windowId directly from `system_server`'s window list without
     * calling `window.root` (which would block on the IME app's main thread during cold start).
     */
    fun keyboardWindowMeta(service: PestoAccessibilityService): KeyboardWindowMeta? {
        val windows = safeWindows(service) ?: return null
        val defaultPkg = defaultImePackage(service)
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val rect = Rect()
            val windowId: Int
            val displayId: Int
            try {
                window.getBoundsInScreen(rect)
                windowId = window.id
                displayId = window.displayId
            } catch (_: IllegalStateException) {
                continue
            }
            val bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom)
            if (bounds.width <= 0 || bounds.height <= 0) continue
            return KeyboardWindowMeta(
                packageName = defaultPkg,
                bounds = bounds,
                windowId = windowId,
                displayId = displayId,
            )
        }
        return null
    }

    /**
     * Ultra-cheap check for the active IME `windowId` during early attach/discovery pulses.
     * Does not call `window.root` or `Settings.Secure`.
     */
    fun findImeWindowIdFast(service: PestoAccessibilityService): Int? {
        val windows = safeWindows(service) ?: return null
        var fallbackId: Int? = null
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val id = try {
                window.id
            } catch (_: IllegalStateException) {
                continue
            }
            if (id < 0) continue
            val rect = Rect()
            val hasArea = try {
                window.getBoundsInScreen(rect)
                rect.width() > 0 && rect.height() > 0
            } catch (_: IllegalStateException) {
                false
            }
            if (hasArea) return id
            if (fallbackId == null) fallbackId = id
        }
        return fallbackId
    }

    fun keyboardWindow(service: PestoAccessibilityService): KeyboardWindow? {
        val windows = safeWindows(service) ?: return null
        val imeWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (imeWindows.isEmpty()) return null
        var fallback: KeyboardWindow? = null
        for (window in imeWindows) {
            val rect = Rect()
            val windowId: Int
            val displayId: Int
            try {
                window.getBoundsInScreen(rect)
                windowId = window.id
                displayId = window.displayId
            } catch (_: IllegalStateException) {
                continue
            }
            val bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom)
            if (bounds.width <= 0 || bounds.height <= 0) continue
            val root = try {
                window.root
            } catch (_: IllegalStateException) {
                null
            } catch (_: SecurityException) {
                null
            }
            val rootPkg = try {
                root?.packageName?.toString()
            } catch (_: IllegalStateException) {
                null
            }
            if (!rootPkg.isNullOrBlank()) {
                cachedImePackage = rootPkg
                cachedImePackageAtMs = SystemClock.uptimeMillis()
            }
            val pkg = rootPkg ?: defaultImePackage(service)
            val info = KeyboardWindow(pkg, bounds, root, windowId = windowId, displayId = displayId)
            if (root != null) return info
            if (fallback == null) fallback = info
        }
        return fallback
    }

    fun snapshot(service: PestoAccessibilityService): Snapshot {
        val keyboard = keyboardWindow(service)
        val anchor = keyboard?.root?.let { MicAnchor.find(it, keyboard.bounds, imePackage = keyboard.packageName)?.bounds }
        return Snapshot(focusedField(), keyboard != null, anchor, keyboard?.bounds, keyboard?.packageName)
    }

    fun defaultImePackage(service: PestoAccessibilityService): String? {
        val now = SystemClock.uptimeMillis()
        val cached = cachedImePackage
        if (cached != null && now - cachedImePackageAtMs < IME_PKG_CACHE_TTL_MS) {
            return cached
        }
        val raw = try {
            Settings.Secure.getString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        } catch (_: Throwable) {
            null
        } ?: return cached
        val pkg = ComponentName.unflattenFromString(raw)?.packageName
        if (!pkg.isNullOrBlank()) {
            cachedImePackage = pkg
            cachedImePackageAtMs = now
        }
        return pkg ?: cached
    }

    /**
     * Off the main thread. Just after the service connects, Android holds `service.windows` for up
     * to 5 s until it has a window list. On the main thread that froze Pesto (ANR).
     */
    suspend fun awaitWindows(service: PestoAccessibilityService) {
        while (readWindows(service).isNullOrEmpty()) delay(WINDOWS_RETRY_MS)
        windowsReady = true
    }

    private fun safeWindows(service: PestoAccessibilityService): List<AccessibilityWindowInfo>? =
        if (windowsReady) readWindows(service) else null

    private fun readWindows(service: PestoAccessibilityService): List<AccessibilityWindowInfo>? = try {
        service.windows
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun field(node: AccessibilityNodeInfo?): FieldState? {
        node ?: return null
        return try {
            val packageName = node.packageName?.toString() ?: return null
            // The EditorInfo is more complete (imeOptions, incognito), but only if it is the same field's app.
            val editor = bridge.editorInfo?.takeIf { it.packageName == packageName }
            FieldState(
                packageName = packageName,
                inputType = editor?.inputType ?: node.inputType,
                imeOptions = editor?.imeOptions ?: 0,
                hint = (editor?.hintText ?: node.hintText)?.toString(),
                isPassword = node.isPassword,
                isMultiLine = node.isMultiLine,
            )
        } catch (_: IllegalStateException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    companion object {
        private const val IME_PKG_CACHE_TTL_MS = 10_000L
        private const val WINDOWS_RETRY_MS = 30L

        /** Pure: converts an active [android.view.inputmethod.EditorInfo] into a [FieldState], or null when non-editable. */
        fun fieldFromEditorInfo(
            packageName: String?,
            inputType: Int,
            imeOptions: Int,
            hint: String?,
        ): FieldState? {
            if (packageName.isNullOrBlank() || inputType == InputType.TYPE_NULL) return null
            return FieldState(
                packageName = packageName,
                inputType = inputType,
                imeOptions = imeOptions,
                hint = hint,
                isPassword = FieldRules.inputTypeName(inputType) == "password",
                isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0,
            )
        }
    }
}
