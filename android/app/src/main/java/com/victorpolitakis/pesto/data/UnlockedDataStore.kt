package com.victorpolitakis.pesto.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The accessibility service starts before the first unlock after a reboot (directBootAware), when
 * the app's files are still encrypted. A DataStore read then finds no file, keeps the empty
 * values, and the next edit would write them over the real ones: here everything waits.
 */
class UnlockedDataStore<T>(
    private val store: DataStore<T>,
    private val awaitUnlocked: suspend () -> Unit,
) : DataStore<T> {
    override val data: Flow<T> = flow {
        awaitUnlocked()
        emitAll(store.data)
    }

    override suspend fun updateData(transform: suspend (t: T) -> T): T {
        awaitUnlocked()
        return store.updateData(transform)
    }
}

fun Context.isUserUnlocked(): Boolean = getSystemService(UserManager::class.java)?.isUserUnlocked != false

/** Returns at once, except between a reboot and the first unlock. */
suspend fun Context.awaitUserUnlocked() {
    if (isUserUnlocked()) return
    suspendCancellableCoroutine { continuation ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                runCatching { context.unregisterReceiver(this) }
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
        registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
        continuation.invokeOnCancellation { runCatching { unregisterReceiver(receiver) } }
        // Unlocked between the check and the registration: the broadcast may have been missed.
        if (isUserUnlocked()) receiver.onReceive(this, null)
    }
}
