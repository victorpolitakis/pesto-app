package com.victorpolitakis.pesto.accessibility

import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.ButtonDecision
import com.victorpolitakis.pesto.dictation.FieldRules
import com.victorpolitakis.pesto.dictation.FieldState

/** Where the active mic anchor came from, logged to `Pesto/Button`. */
enum class AnchorSource(val label: String) {
    NONE("none"),
    CACHED("cached"),
    LIVE_ID("live_id"),
    LIVE_BFS("live_bfs"),
}

/** Result of one update pass, including whether a follow-up verification pass is needed. */
data class AnchorResolution(
    val decision: ButtonDecision,
    val source: AnchorSource,
    val followUpDelayMs: Long? = null,
    val imeOpenElapsedMs: Long? = null,
)

/**
 * Pure policy combining [FieldRules], [AnchorCache], and live mic-key lookup.
 *
 * Invariants:
 * 1. [FieldRules.hiddenReason] runs FIRST: a cached anchor is never shown on password fields,
 *    number/phone/datetime fields, unfocused fields, while dictating, or without an IME window.
 * 2. When the keyboard opens, a valid cached position inside [imeBounds] is emitted immediately
 *    via [onImmediateCached] before walking the accessibility node tree.
 * 3. Live bounds immediately correct and update the cache. If the live tree has no mic key,
 *    a cached position only bridges a brief startup grace window ([cacheGraceMs]) and is then
 *    hidden so it never stays over emoji/clipboard/other keyboard views.
 */
class AnchorDecisionEngine(
    private val cache: AnchorCache,
    private val cacheGraceMs: Long = 350L,
    private val followUpIntervalMs: Long = 100L,
) {
    private var keyboardOpenSinceMs: Long? = null
    private var liveAnchorSeenInSession = false

    fun reset() {
        keyboardOpenSinceMs = null
        liveAnchorSeenInSession = false
    }

    fun resolve(
        field: FieldState?,
        keyboardVisible: Boolean,
        dictating: Boolean,
        imeBounds: Bounds?,
        cacheKey: AnchorCacheKey?,
        nowMs: Long,
        onImmediateCached: (Bounds) -> Unit,
        findLive: () -> MicMatch?,
        onCacheUpdate: (AnchorCacheKey, Bounds, Bounds, String?) -> Unit = { k, ime, live, id ->
            cache.put(k, ime, live, id)
        },
    ): AnchorResolution {
        if (!keyboardVisible) {
            reset()
        } else if (keyboardOpenSinceMs == null) {
            keyboardOpenSinceMs = nowMs
            liveAnchorSeenInSession = false
        }

        FieldRules.hiddenReason(field, keyboardVisible, dictating)?.let { reason ->
            return AnchorResolution(ButtonDecision.Hidden(reason), AnchorSource.NONE)
        }

        val elapsedMs = nowMs - (keyboardOpenSinceMs ?: nowMs)
        val withinGrace = !liveAnchorSeenInSession && elapsedMs <= cacheGraceMs
        val cached = if (withinGrace && cacheKey != null && imeBounds != null) {
            cache.resolve(cacheKey, imeBounds)
        } else {
            null
        }
        if (cached != null) {
            onImmediateCached(cached)
        }

        val live = findLive()
        if (live != null) {
            liveAnchorSeenInSession = true
            if (cacheKey != null && imeBounds != null) {
                onCacheUpdate(cacheKey, imeBounds, live.bounds, live.viewId)
            }
            val source = if (live.viaViewId) AnchorSource.LIVE_ID else AnchorSource.LIVE_BFS
            return AnchorResolution(
                decision = ButtonDecision.Show(live.bounds),
                source = source,
                imeOpenElapsedMs = elapsedMs,
            )
        }

        if (cached != null && withinGrace) {
            val remaining = (cacheGraceMs - elapsedMs).coerceAtLeast(0L)
            val followUp = minOf(followUpIntervalMs, remaining + 16L)
            return AnchorResolution(
                decision = ButtonDecision.Show(cached),
                source = AnchorSource.CACHED,
                followUpDelayMs = followUp,
                imeOpenElapsedMs = elapsedMs,
            )
        }

        return AnchorResolution(
            decision = ButtonDecision.Hidden("no_mic_anchor"),
            source = AnchorSource.NONE,
            imeOpenElapsedMs = elapsedMs,
        )
    }
}
