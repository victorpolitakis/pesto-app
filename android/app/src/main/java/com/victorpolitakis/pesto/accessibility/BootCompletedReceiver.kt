package com.victorpolitakis.pesto.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Wakes Pesto's process right after phone reboot or app upgrade so Android binds
 * [PestoAccessibilityService] immediately (instead of waiting for a later user launch)
 * and arms [ReconnectJobService] without needing MainActivity to be opened first.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        ReconnectJobService.schedule(context.applicationContext)
    }
}
