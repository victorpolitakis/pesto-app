package com.victorpolitakis.pesto.accessibility

import android.text.InputType
import com.victorpolitakis.pesto.dictation.Bounds
import com.victorpolitakis.pesto.dictation.ButtonDecision
import com.victorpolitakis.pesto.dictation.FieldState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnchorDecisionEngineTest {
    private val gboard = "com.google.android.inputmethod.latin"
    private val imeBounds = Bounds(0, 1500, 1080, 2400)
    private val cacheKey = AnchorCacheKey(gboard, orientation = 1, imeWidth = 1080, imeHeight = 900)
    private val cachedAnchor = Bounds(965, 1517, 1075, 1633)
    private val correctedAnchor = Bounds(955, 1525, 1065, 1641)

    private fun field(
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        isPassword: Boolean = false,
    ) = FieldState("com.whatsapp", inputType, imeOptions = 0, hint = "Message", isPassword = isPassword, isMultiLine = true)

    private fun warmCache(): AnchorCache = AnchorCache().apply {
        put(cacheKey, imeBounds, cachedAnchor, "$gboard:id/key_pos_header_power_key")
    }

    @Test
    fun `warm cache emits immediately before live lookup, then corrects and updates cache`() {
        val cache = warmCache()
        val engine = AnchorDecisionEngine(cache)
        val events = mutableListOf<String>()

        val result = engine.resolve(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1000L,
            onImmediateCached = { events += "cached:$it" },
            findLive = {
                events += "live"
                MicMatch(correctedAnchor, "$gboard:id/key_pos_header_power_key", viaViewId = true)
            },
        )

        assertEquals(listOf("cached:$cachedAnchor", "live"), events)
        assertEquals(ButtonDecision.Show(correctedAnchor), result.decision)
        assertEquals(AnchorSource.LIVE_ID, result.source)
        assertNull(result.followUpDelayMs)
        assertEquals(correctedAnchor, cache.resolve(cacheKey, imeBounds))
    }

    @Test
    fun `cached anchor bridges brief startup delay and hides if live mic key never appears`() {
        val engine = AnchorDecisionEngine(warmCache(), cacheGraceMs = 350L, followUpIntervalMs = 100L)

        // T=0: keyboard window just appeared, node tree not populated yet.
        val first = engine.resolve(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1000L,
            onImmediateCached = {},
            findLive = { null },
        )
        assertEquals(ButtonDecision.Show(cachedAnchor), first.decision)
        assertEquals(AnchorSource.CACHED, first.source)
        assertNotNull(first.followUpDelayMs)

        // T=400ms (past grace): still no mic key in keyboard tree -> must hide so it never covers other keys.
        val expired = engine.resolve(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1400L,
            onImmediateCached = {},
            findLive = { null },
        )
        assertEquals(ButtonDecision.Hidden("no_mic_anchor"), expired.decision)
        assertEquals(AnchorSource.NONE, expired.source)
    }

    @Test
    fun `once live mic key was seen, switching to emoji layout hides immediately without falling back to cache`() {
        val engine = AnchorDecisionEngine(warmCache(), cacheGraceMs = 350L)

        val live = engine.resolve(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1000L,
            onImmediateCached = {},
            findLive = { MicMatch(cachedAnchor, null, viaViewId = false) },
        )
        assertEquals(ButtonDecision.Show(cachedAnchor), live.decision)

        // 50ms later (still within grace!), user taps emoji key so live mic key disappears.
        var immediateCalled = false
        val emoji = engine.resolve(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1050L,
            onImmediateCached = { immediateCalled = true },
            findLive = { null },
        )
        assertFalse(immediateCalled)
        assertEquals(ButtonDecision.Hidden("no_mic_anchor"), emoji.decision)
    }

    @Test
    fun `cached anchor never shows on password, number, phone, unfocused, dictating, or closed keyboard`() {
        val cases = listOf(
            Triple(field(isPassword = true), true, false) to "password",
            Triple(field(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD), true, false) to "password",
            Triple(field(inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD), true, false) to "password",
            Triple(field(inputType = InputType.TYPE_CLASS_NUMBER), true, false) to "field_type=number",
            Triple(field(inputType = InputType.TYPE_CLASS_PHONE), true, false) to "field_type=phone",
            Triple(field(inputType = InputType.TYPE_CLASS_DATETIME), true, false) to "field_type=datetime",
            Triple(null, true, false) to "no_editable_focus",
            Triple(field(), true, true) to "dictating",
            Triple(field(), false, false) to "no_ime",
        )
        for ((input, expectedReason) in cases) {
            val engine = AnchorDecisionEngine(warmCache())
            var immediateCalled = false
            var liveCalled = false
            val res = engine.resolve(
                field = input.first,
                keyboardVisible = input.second,
                dictating = input.third,
                imeBounds = if (input.second) imeBounds else null,
                cacheKey = if (input.second) cacheKey else null,
                nowMs = 1000L,
                onImmediateCached = { immediateCalled = true },
                findLive = {
                    liveCalled = true
                    MicMatch(cachedAnchor, null, viaViewId = false)
                },
            )
            assertFalse("cached must not fire for $expectedReason", immediateCalled)
            assertFalse("live lookup must not run for $expectedReason", liveCalled)
            assertEquals(ButtonDecision.Hidden(expectedReason), res.decision)
        }
    }

    @Test
    fun `closing keyboard resets session so next keyboard open uses cache again`() {
        val engine = AnchorDecisionEngine(warmCache())
        // First open: live found.
        engine.resolve(field(), true, false, imeBounds, cacheKey, 1000L, {}, { MicMatch(cachedAnchor, null, true) })
        // Close keyboard.
        engine.resolve(field(), false, false, null, null, 2000L, {}, { null })
        // Reopen keyboard: cached immediate preview should fire again.
        var immediateCalled = false
        val reopened = engine.resolve(field(), true, false, imeBounds, cacheKey, 3000L, { immediateCalled = true }, { null })
        assertTrue(immediateCalled)
        assertEquals(ButtonDecision.Show(cachedAnchor), reopened.decision)
        assertEquals(AnchorSource.CACHED, reopened.source)
    }

    @Test
    fun `MicAnchor validates key geometry and rejects containers or off-keyboard rects`() {
        assertTrue(MicAnchor.isValidBounds(cachedAnchor, imeBounds))
        assertFalse("zero width", MicAnchor.isValidBounds(Bounds(965, 1517, 965, 1633), imeBounds))
        assertFalse("zero height", MicAnchor.isValidBounds(Bounds(965, 1517, 1075, 1517), imeBounds))
        assertFalse("full-width toolbar", MicAnchor.isValidBounds(Bounds(0, 1500, 1080, 1620), imeBounds))
        assertFalse("tall container", MicAnchor.isValidBounds(Bounds(900, 1500, 1080, 2300), imeBounds))
        assertFalse("above keyboard", MicAnchor.isValidBounds(Bounds(965, 200, 1075, 316), imeBounds))
    }

    @Test
    fun `two-phase previewCached emits cached windowBounds immediately and completeLive reconciles`() {
        val cachedWin = Bounds(965, 1381, 1075, 1497)
        val liveWin = Bounds(955, 1389, 1065, 1505)
        val cache = AnchorCache().apply {
            put(cacheKey, imeBounds, cachedAnchor, "$gboard:id/key_pos_header_power_key", cachedWin)
        }
        val engine = AnchorDecisionEngine(cache)

        val preview = engine.previewCached(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1000L,
        )
        assertTrue(preview is CachedPreview.Ready)
        assertEquals(
            CachedAnchorMatch(cachedAnchor, cachedWin, exactSizeMatch = true),
            (preview as CachedPreview.Ready).cached,
        )

        val liveRes = engine.completeLive(
            field = field(),
            keyboardVisible = true,
            dictating = false,
            imeBounds = imeBounds,
            cacheKey = cacheKey,
            nowMs = 1012L,
            live = MicMatch(correctedAnchor, "$gboard:id/key_pos_header_power_key", viaViewId = true, boundsInWindow = liveWin),
        )
        assertEquals(ButtonDecision.Show(correctedAnchor), liveRes.decision)
        assertEquals(AnchorSource.LIVE_ID, liveRes.source)
        assertEquals(liveWin, cache.resolveWindowBounds(cacheKey))

        // After live was seen, switching to emoji panel returns no cached preview and hides immediately.
        val emojiPreview = engine.previewCached(field(), true, false, imeBounds, cacheKey, nowMs = 1050L)
        assertTrue(emojiPreview is CachedPreview.Ready)
        assertNull((emojiPreview as CachedPreview.Ready).cached)
        val emojiLive = engine.completeLive(field(), true, false, imeBounds, cacheKey, nowMs = 1055L, live = null)
        assertEquals(ButtonDecision.Hidden("no_mic_anchor"), emojiLive.decision)
    }

    @Test
    fun `previewCached immediately blocks passwords and supports clipped slide-in height`() {
        val cachedWin = Bounds(965, 1381, 1075, 1497)
        val cache = AnchorCache().apply {
            put(cacheKey, imeBounds, cachedAnchor, "$gboard:id/mic", cachedWin)
        }
        val engine = AnchorDecisionEngine(cache)

        assertEquals(
            CachedPreview.Hidden("password"),
            engine.previewCached(field(isPassword = true), true, false, imeBounds, cacheKey, nowMs = 1000L),
        )

        val clippedIme = Bounds(0, 1900, 1080, 2400)
        val clippedKey = cacheKey.copy(imeHeight = 500)
        val clippedPreview = engine.previewCached(field(), true, false, clippedIme, clippedKey, nowMs = 1000L)
        assertTrue(clippedPreview is CachedPreview.Ready)
        assertEquals(
            CachedAnchorMatch(Bounds(965, 1917, 1075, 2033), cachedWin, exactSizeMatch = false),
            (clippedPreview as CachedPreview.Ready).cached,
        )
    }
}
