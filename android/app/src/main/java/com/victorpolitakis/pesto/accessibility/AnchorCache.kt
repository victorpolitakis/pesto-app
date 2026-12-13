package com.victorpolitakis.pesto.accessibility

import android.content.Context
import android.provider.Settings
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.victorpolitakis.pesto.data.awaitUserUnlocked
import com.victorpolitakis.pesto.di.AppScope
import com.victorpolitakis.pesto.dictation.Bounds
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.anchorCacheDataStore by preferencesDataStore("mic_anchor_cache")

/** Cache key per keyboard package, orientation, and keyboard window dimensions. */
data class AnchorCacheKey(
    val imePackage: String,
    val orientation: Int,
    val imeWidth: Int,
    val imeHeight: Int,
) {
    fun isValid(): Boolean = imePackage.isNotBlank() && imeWidth > 0 && imeHeight > 0
}

/** Mic key geometry stored relative to the keyboard window's top-left corner, plus IME-window coords (API 34+). */
data class RelativeAnchor(
    val offsetLeft: Int,
    val offsetTop: Int,
    val width: Int,
    val height: Int,
    val viewId: String? = null,
    val windowBounds: Bounds? = null,
) {
    fun isValid(): Boolean = offsetLeft >= 0 && offsetTop >= 0 && width > 0 && height > 0
}

/** Cached anchor resolved for the current keyboard window, including optional IME-window bounds. */
data class CachedAnchorMatch(
    val screenBounds: Bounds,
    val windowBounds: Bounds?,
    val exactSizeMatch: Boolean,
)

/** Most recently verified IME attachment geometry for an orientation, used to pre-warm on service connect. */
data class AttachmentHint(
    val imePackage: String,
    val orientation: Int,
    val imeWidth: Int,
    val imeHeight: Int,
    val windowBounds: Bounds,
    val relativeAnchor: RelativeAnchor,
)

/** Persisted attachment state restored across process restarts (windowId kept only within the same boot). */
data class RestoredAttachment(
    val windowId: Int?,
    val orientation: Int,
    val windowBounds: Bounds,
    val imeTop: Int?,
)

/**
 * Pure, in-memory LRU cache of mic-key positions relative to the IME window.
 * Kept synchronous so keyboard-open lookup costs microseconds on the main thread.
 */
class AnchorCache(private val maxEntries: Int = 16) {
    private val entries = LinkedHashMap<AnchorCacheKey, RelativeAnchor>(maxEntries, 0.75f, true)

    @Synchronized
    fun resolve(key: AnchorCacheKey, imeBounds: Bounds): Bounds? {
        if (!key.isValid() || imeBounds.width != key.imeWidth || imeBounds.height != key.imeHeight) return null
        val rel = entries[key] ?: return null
        return resolveRelative(rel, imeBounds)
    }

    /**
     * Resolves an exact `(imePackage, orientation, imeWidth, imeHeight)` match first, and falls
     * back to the most recently used entry with the same `(imePackage, orientation, imeWidth)` when
     * the keyboard height is transiently clipped during slide-in animation.
     */
    @Synchronized
    fun resolveBest(key: AnchorCacheKey, imeBounds: Bounds): CachedAnchorMatch? {
        if (!key.isValid() || imeBounds.width != key.imeWidth || imeBounds.height != key.imeHeight) return null
        entries[key]?.let { rel ->
            val screen = resolveRelative(rel, imeBounds)
            if (screen != null) {
                return CachedAnchorMatch(screen, rel.windowBounds, exactSizeMatch = true)
            }
        }
        // LinkedHashMap in access-order puts the most recently used entries at the end.
        var fallback: CachedAnchorMatch? = null
        for ((k, rel) in entries) {
            if (k.imePackage != key.imePackage || k.orientation != key.orientation || k.imeWidth != key.imeWidth) {
                continue
            }
            val screen = resolveRelative(rel, imeBounds) ?: continue
            fallback = CachedAnchorMatch(screen, rel.windowBounds, exactSizeMatch = false)
        }
        return fallback
    }

    @Synchronized
    fun resolveWindowBounds(key: AnchorCacheKey): Bounds? = entries[key]?.windowBounds

    /** Most recently used entry with valid IME-window bounds for [orientation], preferring [preferredPackage]. */
    @Synchronized
    fun latestAttachmentHint(orientation: Int, preferredPackage: String? = null): AttachmentHint? {
        var preferredMatch: AttachmentHint? = null
        var anyMatch: AttachmentHint? = null
        for ((k, rel) in entries) {
            if (k.orientation != orientation) continue
            val wb = rel.windowBounds ?: continue
            val hint = AttachmentHint(k.imePackage, k.orientation, k.imeWidth, k.imeHeight, wb, rel)
            anyMatch = hint
            if (preferredPackage != null && k.imePackage == preferredPackage) {
                preferredMatch = hint
            }
        }
        return preferredMatch ?: anyMatch
    }

    @Synchronized
    fun viewIdFor(imePackage: String): String? {
        var found: String? = null
        for ((key, value) in entries) {
            if (key.imePackage == imePackage && !value.viewId.isNullOrBlank()) {
                found = value.viewId
            }
        }
        return found
    }

    /** Records a verified live anchor. Returns true if the cache changed and should be persisted. */
    @Synchronized
    fun put(
        key: AnchorCacheKey,
        imeBounds: Bounds,
        liveAnchor: Bounds,
        viewId: String?,
        windowBounds: Bounds? = null,
    ): Boolean {
        if (!key.isValid() || imeBounds.width != key.imeWidth || imeBounds.height != key.imeHeight) return false
        if (!MicAnchor.isValidBounds(liveAnchor, imeBounds)) return false
        val validWindowBounds = windowBounds?.takeIf(::isValidWindowBounds)
        val existing = entries[key]
        val offsetLeft = liveAnchor.left - imeBounds.left
        val offsetTop = liveAnchor.top - imeBounds.top
        val preservedWindowBounds = validWindowBounds
            ?: existing?.takeIf {
                it.offsetLeft == offsetLeft &&
                    it.offsetTop == offsetTop &&
                    it.width == liveAnchor.width &&
                    it.height == liveAnchor.height
            }?.windowBounds
        val rel = RelativeAnchor(
            offsetLeft = offsetLeft,
            offsetTop = offsetTop,
            width = liveAnchor.width,
            height = liveAnchor.height,
            viewId = viewId?.takeIf { it.isNotBlank() && '|' !in it && '\n' !in it },
            windowBounds = preservedWindowBounds,
        )
        if (!rel.isValid()) return false
        if (existing == rel) return false
        entries[key] = rel
        while (entries.size > maxEntries) {
            val oldest = entries.entries.iterator().next().key
            entries.remove(oldest)
        }
        return true
    }

    @Synchronized
    fun invalidate(key: AnchorCacheKey): Boolean = entries.remove(key) != null

    @Synchronized
    fun invalidatePackage(imePackage: String): Boolean {
        val before = entries.size
        entries.entries.removeIf { it.key.imePackage == imePackage }
        return entries.size != before
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun encode(): String = entries.entries.joinToString("\n") { (k, v) ->
        buildList {
            add(k.imePackage)
            add(k.orientation.toString())
            add(k.imeWidth.toString())
            add(k.imeHeight.toString())
            add(v.offsetLeft.toString())
            add(v.offsetTop.toString())
            add(v.width.toString())
            add(v.height.toString())
            add(v.viewId.orEmpty())
            v.windowBounds?.let { wb ->
                add(wb.left.toString())
                add(wb.top.toString())
                add(wb.right.toString())
                add(wb.bottom.toString())
            }
        }.joinToString("|")
    }

    @Synchronized
    fun load(encoded: String) {
        entries.clear()
        if (encoded.isBlank()) return
        for (line in encoded.lineSequence()) {
            val parts = line.split('|')
            if (parts.size < 8) continue
            val pkg = parts[0]
            val orientation = parts[1].toIntOrNull() ?: continue
            val imeW = parts[2].toIntOrNull() ?: continue
            val imeH = parts[3].toIntOrNull() ?: continue
            val offL = parts[4].toIntOrNull() ?: continue
            val offT = parts[5].toIntOrNull() ?: continue
            val w = parts[6].toIntOrNull() ?: continue
            val h = parts[7].toIntOrNull() ?: continue
            val viewId = parts.getOrNull(8)?.takeIf { it.isNotBlank() }
            val windowBounds = if (parts.size >= 13) {
                val wl = parts[9].toIntOrNull()
                val wt = parts[10].toIntOrNull()
                val wr = parts[11].toIntOrNull()
                val wb = parts[12].toIntOrNull()
                if (wl != null && wt != null && wr != null && wb != null) {
                    Bounds(wl, wt, wr, wb).takeIf(::isValidWindowBounds)
                } else {
                    null
                }
            } else {
                null
            }
            val key = AnchorCacheKey(pkg, orientation, imeW, imeH)
            val rel = RelativeAnchor(offL, offT, w, h, viewId, windowBounds)
            if (key.isValid() && rel.isValid() && offL + w <= imeW && offT + h <= imeH) {
                entries[key] = rel
            }
        }
        while (entries.size > maxEntries) {
            val oldest = entries.entries.iterator().next().key
            entries.remove(oldest)
        }
    }

    private fun resolveRelative(rel: RelativeAnchor, imeBounds: Bounds): Bounds? {
        val left = imeBounds.left + rel.offsetLeft
        val top = imeBounds.top + rel.offsetTop
        val resolved = Bounds(left, top, left + rel.width, top + rel.height)
        if (!MicAnchor.isValidBounds(resolved, imeBounds)) return null
        if (resolved.left < imeBounds.left || resolved.top < imeBounds.top ||
            resolved.right > imeBounds.right || resolved.bottom > imeBounds.bottom
        ) {
            return null
        }
        return resolved
    }

    private fun isValidWindowBounds(bounds: Bounds): Boolean =
        bounds.left >= 0 && bounds.top >= 0 && bounds.width > 0 && bounds.height > 0
}

/**
 * Persists [AnchorCache] and last-attached IME placement synchronously via SharedPreferences so
 * the very first keyboard open after a phone restart or process kill has zero async-load race.
 * Migrates any pre-existing DataStore entries once if SharedPreferences is empty.
 */
@Singleton
class AnchorCacheStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:AppScope private val scope: CoroutineScope,
) {
    val cache = AnchorCache()

    // Readable before the first unlock after a reboot. It holds only where the keyboard's mic key is.
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        val fast = prefs.getString(KEY_ENTRIES, null)
        if (!fast.isNullOrBlank()) {
            cache.load(fast)
        } else {
            scope.launch {
                context.awaitUserUnlocked()
                val legacy = context.anchorCacheDataStore.data
                    .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
                    .first()[LEGACY_ENTRIES]
                if (!legacy.isNullOrBlank() && cache.size() == 0) {
                    cache.load(legacy)
                    prefs.edit().putString(KEY_ENTRIES, cache.encode()).apply()
                }
            }
        }
    }

    fun record(
        key: AnchorCacheKey,
        imeBounds: Bounds,
        liveAnchor: Bounds,
        viewId: String?,
        windowBounds: Bounds? = null,
    ) {
        if (cache.put(key, imeBounds, liveAnchor, viewId, windowBounds)) {
            persist()
        }
    }

    fun invalidate(key: AnchorCacheKey) {
        if (cache.invalidate(key)) {
            persist()
        }
    }

    /** Saves the last attached IME window geometry (and boot-scoped windowId) for instant restart recovery. */
    fun recordAttachedWindow(windowId: Int, orientation: Int, windowBounds: Bounds, imeTop: Int) {
        if (windowBounds.width <= 0 || windowBounds.height <= 0) return
        val bootCount = currentBootCount()
        val encoded = listOf(
            bootCount,
            windowId,
            windowBounds.left,
            windowBounds.top,
            windowBounds.right,
            windowBounds.bottom,
            imeTop,
        ).joinToString("|")
        prefs.edit().putString(attachedKey(orientation), encoded).apply()
    }

    /**
     * Restores the last attached window geometry for [orientation]. Keeps `windowId` only when the
     * device has not rebooted since it was saved (window IDs reset on reboot).
     */
    fun restoreAttachedWindow(orientation: Int): RestoredAttachment? {
        val raw = prefs.getString(attachedKey(orientation), null) ?: return null
        val parts = raw.split('|')
        if (parts.size < 7) return null
        val savedBoot = parts[0].toIntOrNull() ?: return null
        val savedWinId = parts[1].toIntOrNull() ?: return null
        val wl = parts[2].toIntOrNull() ?: return null
        val wt = parts[3].toIntOrNull() ?: return null
        val wr = parts[4].toIntOrNull() ?: return null
        val wb = parts[5].toIntOrNull() ?: return null
        val imeTop = parts[6].toIntOrNull()
        val bounds = Bounds(wl, wt, wr, wb)
        if (bounds.left < 0 || bounds.top < 0 || bounds.width <= 0 || bounds.height <= 0) return null
        val curBoot = currentBootCount()
        val validWinId = savedWinId.takeIf { it >= 0 && curBoot > 0 && savedBoot == curBoot }
        return RestoredAttachment(
            windowId = validWinId,
            orientation = orientation,
            windowBounds = bounds,
            imeTop = imeTop,
        )
    }

    private fun currentBootCount(): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: Throwable) {
        -1
    }

    private fun attachedKey(orientation: Int): String = "${KEY_ATTACHED_PREFIX}$orientation"

    private fun persist() {
        val encoded = cache.encode()
        prefs.edit().putString(KEY_ENTRIES, encoded).apply()
    }

    private companion object {
        const val PREFS_NAME = "mic_anchor_cache_fast"
        const val KEY_ENTRIES = "entries_v2"
        const val KEY_ATTACHED_PREFIX = "attached_v1_"
        val LEGACY_ENTRIES = stringPreferencesKey("entries_v1")
    }
}
