package com.victorpolitakis.pesto.accessibility

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.dictation.Bounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AnchorCacheStoreTest {
    private lateinit var context: Context
    private lateinit var scope: CoroutineScope

    private val gboard = "com.google.android.inputmethod.latin"
    private val key = AnchorCacheKey(gboard, Configuration.ORIENTATION_PORTRAIT, 1080, 900)
    private val imeBounds = Bounds(0, 1500, 1080, 2400)
    private val screenAnchor = Bounds(965, 1517, 1075, 1633)
    private val windowBounds = Bounds(965, 1381, 1075, 1497)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("mic_anchor_cache_fast", Context.MODE_PRIVATE).edit().clear().commit()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `fresh store loads cached anchor and windowBounds synchronously with zero async race`() {
        val first = AnchorCacheStore(context, scope)
        first.record(key, imeBounds, screenAnchor, "$gboard:id/mic", windowBounds)

        // New instance simulates process restart: cache must already be populated right after init.
        val restarted = AnchorCacheStore(context, scope)
        assertEquals(screenAnchor, restarted.cache.resolve(key, imeBounds))
        assertEquals(windowBounds, restarted.cache.resolveWindowBounds(key))
        assertEquals(windowBounds, restarted.cache.latestAttachmentHint(Configuration.ORIENTATION_PORTRAIT, gboard)?.windowBounds)
    }

    @Test
    fun `restoreAttachedWindow keeps windowId within same boot and discards stale windowId after reboot`() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val store = AnchorCacheStore(context, scope)
        store.recordAttachedWindow(
            windowId = 59,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            windowBounds = windowBounds,
            imeTop = 1517,
        )

        // Same boot (e.g. HyperOS kill / process restart): keep windowId + geometry.
        val sameBoot = AnchorCacheStore(context, scope).restoreAttachedWindow(Configuration.ORIENTATION_PORTRAIT)
        assertNotNull(sameBoot)
        assertEquals(59, sameBoot!!.windowId)
        assertEquals(windowBounds, sameBoot.windowBounds)
        assertEquals(1517, sameBoot.imeTop)

        // After full device reboot (BOOT_COUNT incremented): discard stale windowId, keep windowBounds.
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        val afterReboot = AnchorCacheStore(context, scope).restoreAttachedWindow(Configuration.ORIENTATION_PORTRAIT)
        assertNotNull(afterReboot)
        assertNull(afterReboot!!.windowId)
        assertEquals(windowBounds, afterReboot.windowBounds)
        assertEquals(1517, afterReboot.imeTop)
    }
}
