package com.victorpolitakis.pesto.accessibility

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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

/** Mic key geometry stored relative to the keyboard window's top-left corner. */
data class RelativeAnchor(
    val offsetLeft: Int,
    val offsetTop: Int,
    val width: Int,
    val height: Int,
    val viewId: String? = null,
) {
    fun isValid(): Boolean = offsetLeft >= 0 && offsetTop >= 0 && width > 0 && height > 0
}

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
    fun put(key: AnchorCacheKey, imeBounds: Bounds, liveAnchor: Bounds, viewId: String?): Boolean {
        if (!key.isValid() || imeBounds.width != key.imeWidth || imeBounds.height != key.imeHeight) return false
        if (!MicAnchor.isValidBounds(liveAnchor, imeBounds)) return false
        val rel = RelativeAnchor(
            offsetLeft = liveAnchor.left - imeBounds.left,
            offsetTop = liveAnchor.top - imeBounds.top,
            width = liveAnchor.width,
            height = liveAnchor.height,
            viewId = viewId?.takeIf { it.isNotBlank() && '|' !in it && '\n' !in it },
        )
        if (!rel.isValid()) return false
        if (entries[key] == rel) return false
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
        listOf(
            k.imePackage,
            k.orientation.toString(),
            k.imeWidth.toString(),
            k.imeHeight.toString(),
            v.offsetLeft.toString(),
            v.offsetTop.toString(),
            v.width.toString(),
            v.height.toString(),
            v.viewId.orEmpty(),
        ).joinToString("|")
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
            val key = AnchorCacheKey(pkg, orientation, imeW, imeH)
            val rel = RelativeAnchor(offL, offT, w, h, viewId)
            if (key.isValid() && rel.isValid() && offL + w <= imeW && offT + h <= imeH) {
                entries[key] = rel
            }
        }
        while (entries.size > maxEntries) {
            val oldest = entries.entries.iterator().next().key
            entries.remove(oldest)
        }
    }
}

/** Persists [AnchorCache] in DataStore while keeping reads synchronous in memory. */
@Singleton
class AnchorCacheStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:AppScope private val scope: CoroutineScope,
) {
    val cache = AnchorCache()

    init {
        scope.launch {
            val prefs = context.anchorCacheDataStore.data
                .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
                .first()
            prefs[ENTRIES]?.let(cache::load)
        }
    }

    fun record(key: AnchorCacheKey, imeBounds: Bounds, liveAnchor: Bounds, viewId: String?) {
        if (cache.put(key, imeBounds, liveAnchor, viewId)) {
            persist()
        }
    }

    fun invalidate(key: AnchorCacheKey) {
        if (cache.invalidate(key)) {
            persist()
        }
    }

    private fun persist() {
        val encoded = cache.encode()
        scope.launch {
            runCatching {
                context.anchorCacheDataStore.edit { it[ENTRIES] = encoded }
            }
        }
    }

    private companion object {
        val ENTRIES = stringPreferencesKey("entries_v1")
    }
}
