package com.victorpolitakis.pesto.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.victorpolitakis.pesto.dictation.Bounds

/** Matched live mic key along with how it was found. */
data class MicMatch(
    val bounds: Bounds,
    val viewId: String?,
    val viaViewId: Boolean,
    val boundsInWindow: Bounds? = null,
)

/**
 * Finds the keyboard's own mic key, which the Pesto button covers (C4).
 * On Gboard (spike, 28/10): id `key_pos_header_power_key`, description
 * "Use voice typing".
 */
object MicAnchor {
    private val descriptions = listOf("voice typing", "voice input", "φωνητικ", "μικρόφων", "microphone")
    private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
    private const val GBOARD_HEADER_MIC_ID = "$GBOARD_PACKAGE:id/key_pos_header_power_key"
    private const val MAX_ASPECT_RATIO = 3

    /** Pure: does this node look like a mic key? */
    fun isMicKey(description: String?, viewId: String?): Boolean {
        val d = description.orEmpty().lowercase()
        val id = viewId.orEmpty().lowercase()
        return descriptions.any { it in d } || "voice" in id
    }

    /**
     * Pure: rejects empty/degenerate rects, oversized toolbar containers, and off-keyboard nodes
     * so a stale or container node never places the button in the wrong spot.
     */
    fun isValidBounds(bounds: Bounds, imeBounds: Bounds?): Boolean {
        val w = bounds.width
        val h = bounds.height
        if (w <= 0 || h <= 0) return false
        if (w > h * MAX_ASPECT_RATIO || h > w * MAX_ASPECT_RATIO) return false
        if (imeBounds != null && imeBounds.width > 0 && imeBounds.height > 0) {
            if (w > imeBounds.width / 2 || h > imeBounds.height / 2) return false
            if (bounds.centerX !in imeBounds.left..imeBounds.right) return false
            if (bounds.centerY !in imeBounds.top..imeBounds.bottom) return false
        }
        return true
    }

    /** Bounds of the first valid visible mic key in the keyboard window, or null. */
    fun find(keyboardRoot: AccessibilityNodeInfo): Bounds? = find(keyboardRoot, imeBounds = null)?.bounds

    /**
     * Finds the mic key, trying [preferredViewId] (and Gboard's header slot) in a single IPC call
     * before falling back to a bounded BFS over the keyboard tree.
     */
    fun find(
        keyboardRoot: AccessibilityNodeInfo,
        imeBounds: Bounds?,
        preferredViewId: String? = null,
        imePackage: String? = null,
    ): MicMatch? {
        val idCandidates = buildList {
            if (!preferredViewId.isNullOrBlank()) add(preferredViewId)
            if (imePackage == GBOARD_PACKAGE && GBOARD_HEADER_MIC_ID !in this) add(GBOARD_HEADER_MIC_ID)
        }
        for (id in idCandidates) {
            val matches = try {
                keyboardRoot.findAccessibilityNodeInfosByViewId(id)
            } catch (_: IllegalStateException) {
                emptyList()
            } catch (_: SecurityException) {
                emptyList()
            }
            for (node in matches) {
                val match = matchNode(node, imeBounds, viaViewId = true)
                if (match != null) return match
            }
        }

        val queue = ArrayDeque(listOf(keyboardRoot))
        var visited = 0
        var fallback: MicMatch? = null
        while (queue.isNotEmpty() && visited++ < 400) {
            val node = queue.removeFirst()
            val match = matchNode(node, imeBounds, viaViewId = false)
            if (match != null) {
                val clickableOrLeaf = try {
                    node.isClickable || node.childCount == 0
                } catch (_: IllegalStateException) {
                    true
                }
                if (clickableOrLeaf) return match
                if (fallback == null) fallback = match
            }
            val count = try {
                node.childCount
            } catch (_: IllegalStateException) {
                0
            }
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: IllegalStateException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
                if (child != null) queue.addLast(child)
            }
        }
        return fallback
    }

    private fun matchNode(node: AccessibilityNodeInfo, imeBounds: Bounds?, viaViewId: Boolean): MicMatch? = try {
        val viewId = node.viewIdResourceName
        if (!node.isVisibleToUser || !isMicKey(node.contentDescription?.toString(), viewId)) {
            null
        } else {
            val r = Rect().also(node::getBoundsInScreen)
            val bounds = Bounds(r.left, r.top, r.right, r.bottom)
            if (!isValidBounds(bounds, imeBounds)) {
                null
            } else {
                val windowBounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val wr = Rect().also(node::getBoundsInWindow)
                    Bounds(wr.left, wr.top, wr.right, wr.bottom).takeIf { it.width > 0 && it.height > 0 }
                } else {
                    null
                }
                MicMatch(bounds, viewId, viaViewId, boundsInWindow = windowBounds)
            }
        }
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
