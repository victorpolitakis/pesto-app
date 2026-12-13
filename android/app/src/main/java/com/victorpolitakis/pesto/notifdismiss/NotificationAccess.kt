package com.victorpolitakis.pesto.notifdismiss

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Checks whether the user explicitly enabled [AccessibilityNotificationService] in Android's
 * Notification Access settings, and opens that settings page on user tap. Never grants or opens
 * silently.
 */
@Singleton
class NotificationAccess @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    fun isEnabled(): Boolean = isEnabled(context)

    companion object {
        private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, AccessibilityNotificationService::class.java)
            val raw = Settings.Secure.getString(context.contentResolver, ENABLED_NOTIFICATION_LISTENERS)
            return isEnabledInSetting(raw, expected)
        }

        /** Pure: checks whether [expected] appears in Android's colon-separated listener list. */
        fun isEnabledInSetting(enabledListeners: String?, expected: ComponentName): Boolean =
            enabledListeners.orEmpty()
                .split(':')
                .any { ComponentName.unflattenFromString(it) == expected }

        fun openSettings(context: Context): Boolean {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
