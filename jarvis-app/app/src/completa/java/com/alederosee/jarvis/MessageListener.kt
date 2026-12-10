package com.alederosee.jarvis

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Solo en la versión completa: escucha las notificaciones de mensajería mientras duermes,
 * para contártelas en el informe de la mañana.
 */
class MessageListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        try {
            MessageStore.record(this, sbn)
        } catch (e: Exception) {
            Log.w(TAG, "No pude guardar la notificación", e)
        }
    }
}
