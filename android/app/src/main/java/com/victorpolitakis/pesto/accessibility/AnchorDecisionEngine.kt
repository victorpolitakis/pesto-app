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

/** Result of the synchronous pre-live check on the main thread. */
sealed interface CachedPreview {
    data class Hidden(val reason: String) : CachedPreview
    data class Ready(
        val cached: CachedAnchorMatch?,
        val withinGrace: Boolean,
        val imeOpenElapsedMs: Long,
    ) : CachedPreview
}

/**
 * Pure policy combining [FieldRules], [AnchorCache], and live mic-key lookup.
 *
 * Invariants:
 * 1. [FieldRules.hiddenReason] runs FIRST: a cached anchor is never shown on password fields,
 *    number/phone/datetime fields, unfocused fields, while dictating, or without an IME window.
 * 2. When the keyboard opens, a valid cached position inside [imeBounds] is emitted immediately
 *    via [onImmediateCached] / [previewCached] before walking the accessibility node tree.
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

    val hasSeenLiveInSession: Boolean get() = liveAnchorSeenInSession

    fun reset() {
        keyboardOpenSinceMs = null
        liveAnchorSeenInSession = false
    }

    /**
     * Phase 1 (main thread, microseconds, zero IPC): enforces [FieldRules] and returns any valid
     * cached anchor (including `windowBounds`) that can be attached before live node lookup runs.
     */
    fun previewCached(
        field: FieldState?,
        keyboardVisible: Boolean,
        dictating: Boolean,
        imeBounds: Bounds?,
        cacheKey: AnchorCacheKey?,
        nowMs: Long,
    ): CachedPreview {
        if (!keyboardVisible) {
            reset()
        } else if (keyboardOpenSinceMs == null) {
            keyboardOpenSinceMs = nowMs
            liveAnchorSeenInSession = false
        }

        FieldRules.hiddenReason(field, keyboardVisible, dictating)?.let { reason ->
            return CachedPreview.Hidden(reason)
        }

        val elapsedMs = nowMs - (keyboardOpenSinceMs ?: nowMs)
        val withinGrace = !liveAnchorSeenInSession && elapsedMs <= cacheGraceMs
        val cached = if (withinGrace && cacheKey != null && imeBounds != null) {
            cache.resolveBest(cacheKey, imeBounds)
        } else {
            null
        }
        return CachedPreview.Ready(cached = cached, withinGrace = withinGrace, imeOpenElapsedMs = elapsedMs)
    }

    /**
     * Phase 2 (after live node lookup finishes on or off the main thread): reconciles live result
     * against [FieldRules], updates [AnchorCache], and returns the final decision.
     */
    fun completeLive(
        field: FieldState?,
        keyboardVisible: Boolean,
        dictating: Boolean,
        imeBounds: Bounds?,
        cacheKey: AnchorCacheKey?,
        nowMs: Long,
        live: MicMatch?,
        onCacheUpdate: (AnchorCacheKey, Bounds, Bounds, String?, Bounds?) -> Unit = { k, ime, anchor, id, win ->
            cache.put(k, ime, anchor, id, win)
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
        if (live != null) {
            liveAnchorSeenInSession = true
            if (cacheKey != null && imeBounds != null) {
                onCacheUpdate(cacheKey, imeBounds, live.bounds, live.viewId, live.boundsInWindow)
            }
            val source = if (live.viaViewId) AnchorSource.LIVE_ID else AnchorSource.LIVE_BFS
            return AnchorResolution(
                decision = ButtonDecision.Show(live.bounds),
                source = source,
                imeOpenElapsedMs = elapsedMs,
            )
        }

        val withinGrace = !liveAnchorSeenInSession && elapsedMs <= cacheGraceMs
        val cached = if (withinGrace && cacheKey != null && imeBounds != null) {
            cache.resolveBest(cacheKey, imeBounds)
        } else {
            null
        }
        if (cached != null) {
            val remaining = (cacheGraceMs - elapsedMs).coerceAtLeast(0L)
            val followUp = minOf(followUpIntervalMs, remaining + 16L)
            return AnchorResolution(
                decision = ButtonDecision.Show(cached.screenBounds),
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
        when (val preview = previewCached(field, keyboardVisible, dictating, imeBounds, cacheKey, nowMs)) {
            is CachedPreview.Hidden -> return AnchorResolution(ButtonDecision.Hidden(preview.reason), AnchorSource.NONE)
            is CachedPreview.Ready -> preview.cached?.let { onImmediateCached(it.screenBounds) }
        }
        val live = findLive()
        return completeLive(
            field = field,
            keyboardVisible = keyboardVisible,
            dictating = dictating,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = nowMs,
            live = live,
            onCacheUpdate = { k, ime, anchor, id, _ -> onCacheUpdate(k, ime, anchor, id) },
        )
    }
}
