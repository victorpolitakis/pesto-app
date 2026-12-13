package com.victorpolitakis.pesto.notifdismiss

import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.victorpolitakis.pesto.BuildConfig

/**
 * Optional, off-by-default listener that dismisses or snoozes ONLY the system notification
 * stating that Pesto has accessibility access. Never logs, stores, or transmits notification
 * content. Handles reboot/reconnect via [onListenerConnected] and 24 h snooze re-posts via
 * [onNotificationPosted].
 */
class AccessibilityNotificationService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        val active = try {
            activeNotifications
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalStateException) {
            null
        } ?: return
        for (sbn in active) {
            handle(sbn)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handle(sbn)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (NotificationAccess.isEnabled(this)) {
            try {
                requestRebind(ComponentName(this, AccessibilityNotificationService::class.java))
            } catch (_: SecurityException) {
                // Access was revoked concurrently.
            }
        }
    }

    private fun handle(sbn: StatusBarNotification) {
        val meta = AccessibilityNotificationMatcher.fromStatusBarNotification(sbn)
        val action = AccessibilityNotificationMatcher.evaluate(meta)
        if (BuildConfig.DEBUG && AccessibilityNotificationMatcher.shouldLogDebugMetadata(meta)) {
            // Metadata only (pkg, channel, id, tag, flags); never title or text content.
            Log.i(DEBUG_TAG, AccessibilityNotificationMatcher.formatDebugMetadata(meta, action))
        }
        when (action) {
            NotificationAction.IGNORE -> Unit
            NotificationAction.CANCEL -> try {
                cancelNotification(sbn.key)
            } catch (_: SecurityException) {
                // Listener disconnected or access revoked.
            } catch (_: IllegalStateException) {
                // Listener not bound.
            }
            NotificationAction.SNOOZE -> try {
                snoozeNotification(sbn.key, AccessibilityNotificationMatcher.SNOOZE_DURATION_MS)
            } catch (_: SecurityException) {
                // Listener disconnected or access revoked.
            } catch (_: IllegalStateException) {
                // Listener not bound.
            }
        }
    }

    private companion object {
        const val DEBUG_TAG = "Pesto/Notif"
    }
}
