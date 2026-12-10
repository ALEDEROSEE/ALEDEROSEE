package com.alederosee.jarvis

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.util.Log
import java.util.Calendar
import java.util.TimeZone

/** Un evento del calendario de hoy. */
data class Evento(val title: String, val begin: Long, val end: Long, val allDay: Boolean, val location: String)

/** Lee la agenda del día desde el calendario del teléfono (incluye Google Calendar sincronizado). */
object CalendarSource {
    private const val DAY = 86_400_000L

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Eventos de hoy ordenados por hora, o null si no hay permiso. */
    fun today(context: Context): List<Evento>? {
        if (!hasPermission(context)) return null
        val now = Calendar.getInstance()
        val dayStart = Texto.startOfDay(now)
        val dayEnd = Texto.startOfDay((now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) })
        val today = Texto.ymd(now)

        // Pedimos un margen de un día: los eventos de "todo el día" se guardan en UTC.
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, dayStart - DAY)
            ContentUris.appendId(it, dayEnd + DAY)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS,
            CalendarContract.Instances.VISIBLE,
        )
        val events = mutableListOf<Evento>()
        try {
            context.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(6) == 0) continue
                    if (c.getInt(5) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                    val begin = c.getLong(1)
                    val end = c.getLong(2)
                    val allDay = c.getInt(3) != 0
                    val isToday = if (allDay) {
                        today in utcYmd(begin)..utcYmd(maxOf(begin, end - 1))
                    } else {
                        begin < dayEnd && end > dayStart
                    }
                    if (!isToday) continue
                    val title = c.getString(0)?.trim().orEmpty().ifBlank { "un evento sin título" }
                    events += Evento(title, begin, end, allDay, c.getString(4)?.trim().orEmpty())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No pude leer el calendario", e)
        }
        return events
            .distinctBy { Triple(it.title, it.begin, it.allDay) }
            .sortedWith(compareBy({ it.allDay }, { it.begin }))
    }

    private fun utcYmd(millis: Long): Int {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
        return Texto.ymd(c)
    }
}
