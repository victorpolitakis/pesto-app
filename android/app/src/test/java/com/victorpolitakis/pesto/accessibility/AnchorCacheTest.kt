package com.victorpolitakis.pesto.accessibility

import com.victorpolitakis.pesto.dictation.Bounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnchorCacheTest {
    private val gboard = "com.google.android.inputmethod.latin"
    private val swiftkey = "com.touchtype.swiftkey"
    private val imePortrait = Bounds(0, 1500, 1080, 2400)
    private val micPortrait = Bounds(965, 1517, 1075, 1633)
    private val portraitKey = AnchorCacheKey(gboard, orientation = 1, imeWidth = 1080, imeHeight = 900)

    @Test
    fun `resolves anchor relative to shifted keyboard window during slide-in`() {
        val cache = AnchorCache()
        assertTrue(cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/key_pos_header_power_key"))
        assertFalse("identical entry does not trigger redundant persist", cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/key_pos_header_power_key"))

        // Keyboard shifted down by 200px while sliding in: cached anchor follows it cleanly.
        val slidingIme = Bounds(0, 1700, 1080, 2600)
        assertEquals(Bounds(965, 1717, 1075, 1833), cache.resolve(portraitKey, slidingIme))
    }

    @Test
    fun `keys are isolated by keyboard package, orientation, and keyboard size`() {
        val cache = AnchorCache()
        cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/key_pos_header_power_key")

        assertNull(cache.resolve(portraitKey.copy(imePackage = swiftkey), imePortrait))
        assertNull(cache.resolve(portraitKey.copy(orientation = 2), imePortrait))
        assertNull(cache.resolve(portraitKey.copy(imeHeight = 980), Bounds(0, 1420, 1080, 2400)))
        assertNull(cache.resolve(portraitKey.copy(imeWidth = 900), Bounds(90, 1500, 990, 2400)))
    }

    @Test
    fun `rejects resolution when runtime imeBounds dimensions do not match cache key`() {
        val cache = AnchorCache()
        cache.put(portraitKey, imePortrait, micPortrait, null)
        assertNull(cache.resolve(portraitKey, Bounds(0, 1800, 1080, 2400)))
    }

    @Test
    fun `remembers viewId per package and invalidates cleanly`() {
        val cache = AnchorCache()
        val id = "$gboard:id/key_pos_header_power_key"
        cache.put(portraitKey, imePortrait, micPortrait, id)
        assertEquals(id, cache.viewIdFor(gboard))
        assertNull(cache.viewIdFor(swiftkey))

        assertTrue(cache.invalidatePackage(gboard))
        assertNull(cache.resolve(portraitKey, imePortrait))
        assertNull(cache.viewIdFor(gboard))
    }

    @Test
    fun `evicts oldest entries beyond maxEntries`() {
        val cache = AnchorCache(maxEntries = 2)
        val k1 = portraitKey.copy(imeHeight = 800)
        val k2 = portraitKey.copy(imeHeight = 900)
        val k3 = portraitKey.copy(imeHeight = 1000)
        cache.put(k1, Bounds(0, 1600, 1080, 2400), Bounds(965, 1617, 1075, 1733), null)
        cache.put(k2, Bounds(0, 1500, 1080, 2400), Bounds(965, 1517, 1075, 1633), null)
        cache.put(k3, Bounds(0, 1400, 1080, 2400), Bounds(965, 1417, 1075, 1533), null)

        assertEquals(2, cache.size())
        assertNull(cache.resolve(k1, Bounds(0, 1600, 1080, 2400)))
        assertEquals(Bounds(965, 1517, 1075, 1633), cache.resolve(k2, Bounds(0, 1500, 1080, 2400)))
        assertEquals(Bounds(965, 1417, 1075, 1533), cache.resolve(k3, Bounds(0, 1400, 1080, 2400)))
    }

    @Test
    fun `encode and load round-trip and skip malformed lines`() {
        val original = AnchorCache()
        original.put(portraitKey, imePortrait, micPortrait, "$gboard:id/key_pos_header_power_key")
        val encoded = original.encode() + "\ncorrupt|line\n$gboard|1|1080|900|2000|10|100|100|bad"

        val restored = AnchorCache()
        restored.load(encoded)
        assertEquals(1, restored.size())
        assertEquals(micPortrait, restored.resolve(portraitKey, imePortrait))
        assertEquals("$gboard:id/key_pos_header_power_key", restored.viewIdFor(gboard))
    }

    @Test
    fun `rejects invalid or oversized bounds from entering cache`() {
        val cache = AnchorCache()
        assertFalse(cache.put(portraitKey, imePortrait, Bounds(0, 1500, 1080, 1620), null)) // full-width toolbar
        assertFalse(cache.put(portraitKey, imePortrait, Bounds(100, 100, 200, 200), null)) // outside keyboard
        assertFalse(cache.put(portraitKey, imePortrait, Bounds(500, 1600, 500, 1700), null)) // zero width
        assertEquals(0, cache.size())
    }

    @Test
    fun `persists windowBounds in encode-load round-trip and stays compatible with legacy 9-field lines`() {
        val windowBounds = Bounds(965, 1381, 1075, 1497)
        val original = AnchorCache()
        assertTrue(original.put(portraitKey, imePortrait, micPortrait, "$gboard:id/mic", windowBounds))

        val restored = AnchorCache()
        restored.load(original.encode())
        assertEquals(windowBounds, restored.resolveWindowBounds(portraitKey))
        val match = restored.resolveBest(portraitKey, imePortrait)
        assertEquals(CachedAnchorMatch(micPortrait, windowBounds, exactSizeMatch = true), match)

        // Legacy 9-field format (no windowBounds) still loads cleanly with null windowBounds.
        val legacyLine = "$gboard|1|1080|900|965|17|110|116|$gboard:id/mic"
        val legacyRestored = AnchorCache()
        legacyRestored.load(legacyLine)
        assertEquals(micPortrait, legacyRestored.resolve(portraitKey, imePortrait))
        assertNull(legacyRestored.resolveWindowBounds(portraitKey))
    }

    @Test
    fun `resolveBest falls back to MRU same-width entry during clipped slide-in frames`() {
        val cache = AnchorCache()
        val windowBounds = Bounds(965, 1381, 1075, 1497)
        cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/mic", windowBounds)

        // Keyboard mid-slide: clipped to bottom 500px of screen (height 500 != cached 900).
        val clippedIme = Bounds(0, 1900, 1080, 2400)
        val clippedKey = portraitKey.copy(imeHeight = 500)
        assertNull(cache.resolve(clippedKey, clippedIme))

        val best = cache.resolveBest(clippedKey, clippedIme)
        assertEquals(
            CachedAnchorMatch(
                screenBounds = Bounds(965, 1917, 1075, 2033),
                windowBounds = windowBounds,
                exactSizeMatch = false,
            ),
            best,
        )

        // Different package, orientation, or width must NOT match the fallback.
        assertNull(cache.resolveBest(clippedKey.copy(imePackage = swiftkey), clippedIme))
        assertNull(cache.resolveBest(clippedKey.copy(orientation = 2), clippedIme))
        assertNull(cache.resolveBest(clippedKey.copy(imeWidth = 900), Bounds(90, 1900, 990, 2400)))
    }

    @Test
    fun `latestAttachmentHint prefers active IME package and filters by orientation`() {
        val cache = AnchorCache()
        val gboardWin = Bounds(965, 1381, 1075, 1497)
        val swiftWin = Bounds(940, 1400, 1060, 1510)
        cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/mic", gboardWin)
        cache.put(portraitKey.copy(imePackage = swiftkey), imePortrait, micPortrait, null, swiftWin)

        assertEquals(gboardWin, cache.latestAttachmentHint(orientation = 1, preferredPackage = gboard)?.windowBounds)
        assertEquals(swiftWin, cache.latestAttachmentHint(orientation = 1, preferredPackage = swiftkey)?.windowBounds)
        // Without a preferred package, returns most recently used (swiftkey).
        assertEquals(swiftkey, cache.latestAttachmentHint(orientation = 1, preferredPackage = null)?.imePackage)
        assertNull(cache.latestAttachmentHint(orientation = 2, preferredPackage = gboard))
    }

    @Test
    fun `put preserves existing windowBounds when follow-up update omits windowBounds for same anchor`() {
        val cache = AnchorCache()
        val windowBounds = Bounds(965, 1381, 1075, 1497)
        assertTrue(cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/mic", windowBounds))
        assertFalse(cache.put(portraitKey, imePortrait, micPortrait, "$gboard:id/mic", windowBounds = null))
        assertEquals(windowBounds, cache.resolveWindowBounds(portraitKey))
    }
}
