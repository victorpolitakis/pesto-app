package com.victorpolitakis.pesto.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.SurroundingText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The system creates the accessibility service, so Hilt cannot hand it to
 * other classes. The service and its input method register here while they
 * are connected, and everyone else reads the field through this bridge.
 */
@Singleton
class EditorBridge @Inject constructor() {
    private val _connected = MutableStateFlow(false)

    /** Reactive connection state so startup checks and Settings react immediately on bind/unbind. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    @Volatile var service: PestoAccessibilityService? = null
        internal set(value) {
            field = value
            _connected.value = value != null
        }

    /** The EditorInfo of the last onStartInput, or null after onFinishInput. */
    @Volatile var editorInfo: EditorInfo? = null
        internal set

    val isConnected get() = service != null

    fun focusedNode(): AccessibilityNodeInfo? = try {
        service?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /** Text around the cursor from the field itself, the reliable source (spike S4). */
    fun surroundingText(before: Int, after: Int): SurroundingText? = try {
        service?.inputMethod?.currentInputConnection?.getSurroundingText(before, after, 0)
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /** Inserts at the cursor like a keyboard. False when there is no input connection. */
    fun commitText(text: String): Boolean = try {
        val connection = service?.inputMethod?.currentInputConnection
        if (connection == null) {
            false
        } else {
            connection.commitText(text, 1, null)
            true
        }
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
