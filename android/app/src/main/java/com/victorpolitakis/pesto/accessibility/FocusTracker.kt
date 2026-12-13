package com.victorpolitakis.pesto.accessibility

import android.content.ComponentName
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.FieldState

/** What the service sees right now: the editable field with focus, and the keyboard. */
data class Snapshot(
    val field: FieldState?,
    val keyboardVisible: Boolean,
    val micAnchor: Bounds?,
    val imeBounds: Bounds? = null,
    val imePackage: String? = null,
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
    fun focusedField(): FieldState? = field(bridge.focusedNode())

    fun keyboardWindow(service: PestoAccessibilityService): KeyboardWindow? {
        val windows = try {
            service.windows
        } catch (_: IllegalStateException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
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
            val pkg = try {
                root?.packageName?.toString()
            } catch (_: IllegalStateException) {
                null
            } ?: defaultImePackage(service)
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

    private fun defaultImePackage(service: PestoAccessibilityService): String? {
        val raw = Settings.Secure.getString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return null
        return ComponentName.unflattenFromString(raw)?.packageName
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
}
