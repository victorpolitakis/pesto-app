package com.victorpolitakis.pesto.accessibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import com.victorpolitakis.pesto.R

/**
 * HyperOS kills an app swiped from the recent apps even while its accessibility service is
 * bound, and Android then reconnects the service later each time (1, 4, 16, 64, 256 s). Global
 * HyperOS spares apps with a foreground service, so the mic button is there at once.
 * Android wants a notification for it: without POST_NOTIFICATIONS it is never shown.
 */
internal object KeepAliveNotification {
    private const val CHANNEL = "keep_alive"
    private const val ID = 7_200

    /** False when Android refuses: the service then works as before, without the protection. */
    fun start(service: Service): Boolean = try {
        service.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, service.getString(R.string.keep_alive_channel), NotificationManager.IMPORTANCE_MIN),
        )
        val notification = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(service.getString(R.string.keep_alive_title))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            service.startForeground(ID, notification)
        }
        true
    } catch (_: IllegalStateException) { // ForegroundServiceStartNotAllowedException
        false
    } catch (_: SecurityException) {
        false
    }
}
