package com.alederosee.jarvis

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.util.Calendar

/** Programa la alarma diaria con AlarmManager.setAlarmClock (suena aunque el teléfono esté en reposo). */
object AlarmScheduler {
    const val EXTRA_SNOOZED = "snoozed"
    private const val REQ_DAILY = 100
    private const val REQ_SNOOZE = 101
    private const val REQ_SHOW = 102

    /** Próximo disparo según hora y días elegidos, o null si la alarma está apagada. */
    fun nextTrigger(prefs: Prefs, now: Long = System.currentTimeMillis()): Long? {
        if (!prefs.enabled || prefs.days == 0) return null
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        repeat(8) {
            cal.set(Calendar.HOUR_OF_DAY, prefs.hour)
            cal.set(Calendar.MINUTE, prefs.minute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            if (cal.timeInMillis > now + 1_000L && prefs.isDayOn(cal.get(Calendar.DAY_OF_WEEK))) {
                return cal.timeInMillis
            }
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }

    /** Vuelve a programar la alarma diaria (y pone al día el widget). Devuelve la hora del próximo disparo. */
    fun schedule(context: Context): Long? {
        val am = context.getSystemService(AlarmManager::class.java) ?: return null
        val op = alarmIntent(context, REQ_DAILY, snoozed = false)
        am.cancel(op)
        val at = nextTrigger(Prefs(context))
        if (at != null) {
            set(context, am, at, op)
            Log.i(TAG, "Alarma programada para ${Texto.hora(at)} (${Texto.cuandoDia(at)})")
        }
        JarvisWidget.actualizar(context)
        return at
    }

    fun snooze(context: Context, minutes: Int): Long {
        val am = context.getSystemService(AlarmManager::class.java)
        val at = System.currentTimeMillis() + minutes * 60_000L
        if (am != null) set(context, am, at, alarmIntent(context, REQ_SNOOZE, snoozed = true))
        return at
    }

    fun canExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    private fun set(context: Context, am: AlarmManager, at: Long, op: PendingIntent) {
        val show = PendingIntent.getActivity(
            context,
            REQ_SHOW,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            if (canExact(context)) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de alarma exacta, uso una aproximada", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
        }
    }

    private fun alarmIntent(context: Context, request: Int, snoozed: Boolean): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(AlarmReceiver.ACTION_FIRE)
            .putExtra(EXTRA_SNOOZED, snoozed)
        return PendingIntent.getBroadcast(
            context,
            request,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
