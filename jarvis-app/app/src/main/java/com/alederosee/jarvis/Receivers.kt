package com.alederosee.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Llega cuando AlarmManager dispara la alarma. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_FIRE) return
        val snoozed = intent.getBooleanExtra(AlarmScheduler.EXTRA_SNOOZED, false)
        try {
            AlarmService.start(context, test = false, snoozed = snoozed)
        } catch (e: Exception) {
            Log.e(TAG, "No pude iniciar el servicio de la alarma", e)
            showFallback(context)
        }
        // Deja lista la alarma de mañana (o del próximo día activo).
        if (!snoozed) AlarmScheduler.schedule(context)
    }

    /** Si Android no deja iniciar el servicio, muestra la alarma a pantalla completa y la pantalla lo arranca. */
    private fun showFallback(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(AlarmService.CHANNEL, "Alarma de Jarvis", NotificationManager.IMPORTANCE_HIGH),
        )
        val screen = PendingIntent.getActivity(
            context,
            20,
            Intent(context, AlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(AlarmActivity.EXTRA_START, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, AlarmService.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("Jarvis")
            .setContentText("Es hora de despertar. Toque para escuchar su informe.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .setAutoCancel(true)
            .build()
        nm.notify(AlarmService.NOTIF_ID + 1, n)
    }

    companion object {
        const val ACTION_FIRE = "com.alederosee.jarvis.FIRE"
    }
}

/** Botones de las notificaciones: posponer y apagar la alarma, y callar a Jarvis cuando habla en segundo plano. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val service = AlarmService.instance
        when (intent.action) {
            DISMISS -> {
                if (service != null) {
                    service.dismiss()
                } else {
                    context.getSystemService(NotificationManager::class.java)?.cancel(AlarmService.NOTIF_ID)
                }
            }
            SNOOZE -> {
                if (service != null) {
                    service.snooze()
                } else {
                    AlarmScheduler.snooze(context, Prefs(context).snoozeMinutes)
                }
            }
            CALLAR -> HablaService.instancia?.callar()
        }
    }

    companion object {
        const val DISMISS = "com.alederosee.jarvis.DISMISS"
        const val SNOOZE = "com.alederosee.jarvis.SNOOZE"
        const val CALLAR = "com.alederosee.jarvis.CALLAR"
    }
}

/**
 * Reprograma la alarma, los recordatorios y las buenas noches después de reiniciar, actualizar la app o cambiar
 * la hora del sistema (la alarma también pone al día el widget).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            -> {
                AlarmScheduler.schedule(context)
                Recordatorios.reprogramar(context)
                Noche.programar(context)
            }
        }
    }
}
