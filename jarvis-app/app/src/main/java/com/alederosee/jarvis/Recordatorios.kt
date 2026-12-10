package com.alederosee.jarvis

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Algo que Jarvis te tiene que recordar. */
data class Recordatorio(val id: Int, val cuando: Long, val texto: String)

/**
 * Los recordatorios que pides al conversar ("recuérdame en 20 minutos sacar la ropa"). Se guardan en el
 * teléfono y avisan con una notificación a la hora exacta, aunque la app esté cerrada; si lo dejas activado,
 * Jarvis además te lo dice en voz alta.
 */
object Recordatorios {
    private const val FILE = "recordatorios.json"
    const val CHANNEL = "jarvis_recordatorios"
    const val EXTRA_ID = "id"
    const val ACTION_AVISAR = "com.alederosee.jarvis.RECORDATORIO"
    const val ACTION_POSPONER = "com.alederosee.jarvis.RECORDATORIO_POSPONER"
    private const val REQ_BASE = 1_000
    private const val NOTIF_BASE = 5_000
    private const val POSPONER_MIN = 10
    private const val MAX = 50
    private val lock = Any()

    /** Los que aún no avisaron, del más cercano al más lejano. */
    fun pendientes(context: Context): List<Recordatorio> = cargar(context).sortedBy { it.cuando }

    fun programar(context: Context, cuando: Long, texto: String): Recordatorio {
        val r = synchronized(lock) {
            val list = cargar(context)
            val r = Recordatorio(siguienteId(list), cuando, texto.trim().take(140))
            guardar(context, (list + r).sortedBy { it.cuando }.takeLast(MAX))
            r
        }
        alarma(context, r)
        JarvisWidget.actualizar(context)
        return r
    }

    fun borrar(context: Context, id: Int) {
        synchronized(lock) { guardar(context, cargar(context).filterNot { it.id == id }) }
        context.getSystemService(AlarmManager::class.java)?.cancel(intent(context, id))
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_BASE + id)
        JarvisWidget.actualizar(context)
    }

    /**
     * Al reiniciar el teléfono (o si Android borró las alarmas de la app) se vuelven a programar.
     * Los que se pasaron mientras tanto avisan enseguida.
     */
    fun reprogramar(context: Context) {
        val now = System.currentTimeMillis()
        pendientes(context).forEach { r -> if (r.cuando <= now) disparar(context, r.id) else alarma(context, r) }
    }

    /**
     * Llegó la hora: lo saca de la lista y avisa. Si otro aviso ya lo tomó, no hace nada. Con [hablar] (cuando
     * llega a tiempo, no al reiniciar el teléfono) Jarvis también lo dice en voz alta.
     */
    fun disparar(context: Context, id: Int, hablar: Boolean = false) {
        val r = synchronized(lock) {
            val list = cargar(context)
            val r = list.firstOrNull { it.id == id } ?: return
            guardar(context, list - r)
            r
        }
        avisar(context, r, hablar)
        JarvisWidget.actualizar(context)
    }

    fun posponer(context: Context, id: Int, texto: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_BASE + id)
        programar(context, System.currentTimeMillis() + POSPONER_MIN * 60_000L, texto)
    }

    /** Lo que dice Jarvis en voz alta cuando llega la hora de [texto]. [azar] elige la frase. */
    internal fun frase(nombre: String, coqueta: Boolean, texto: String, azar: Int): String {
        val t = texto.trim().trimEnd('.', '!', ' ')
        if (t.startsWith("Se acabó el temporizador", ignoreCase = true)) {
            return if (coqueta) "[playfully] $nombre, corazón: ${t.replaceFirstChar { it.lowercase() }}." else "$nombre, ${t.replaceFirstChar { it.lowercase() }}."
        }
        val frases = if (coqueta) {
            listOf(
                "[playfully] $nombre, le recuerdo algo: $t.",
                "[softly] Psst, $nombre. Me pidió que le recordara esto: $t.",
                "[cheerfully] $nombre, corazón, llegó la hora: $t.",
            )
        } else {
            listOf(
                "$nombre, le recuerdo: $t.",
                "[warmly] $nombre, me pidió que le recordara esto: $t.",
                "$nombre, llegó la hora: $t.",
            )
        }
        return frases[Math.floorMod(azar, frases.size)]
    }

    internal fun siguienteId(list: List<Recordatorio>): Int {
        val max = list.maxOfOrNull { it.id } ?: 0
        return if (max >= 99_999) (1..99_999).first { id -> list.none { it.id == id } } else max + 1
    }

    private fun alarma(context: Context, r: Recordatorio) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val op = intent(context, r.id)
        try {
            if (AlarmScheduler.canExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.cuando, op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.cuando, op)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de alarma exacta para el recordatorio", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.cuando, op)
        }
    }

    private fun intent(context: Context, id: Int): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQ_BASE + id,
        Intent(context, RecordatorioReceiver::class.java).setAction(ACTION_AVISAR).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun avisar(context: Context, r: Recordatorio, hablar: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Recordatorios de Jarvis", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Lo que le pides a Jarvis que te recuerde"
            },
        )
        val abrir = PendingIntent.getActivity(
            context,
            REQ_BASE + r.id,
            Intent(context, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val posponer = PendingIntent.getBroadcast(
            context,
            REQ_BASE + 100_000 + r.id,
            Intent(context, RecordatorioReceiver::class.java)
                .setAction(ACTION_POSPONER)
                .putExtra(EXTRA_ID, r.id)
                .putExtra(Intent.EXTRA_TEXT, r.texto),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val tarde = System.currentTimeMillis() - r.cuando > 5 * 60_000L
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(if (tarde) "Jarvis: se le pasó la hora de esto" else "Jarvis le recuerda")
            .setContentText(r.texto)
            .setStyle(Notification.BigTextStyle().bigText(r.texto))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setWhen(r.cuando)
            .setShowWhen(true)
            .setContentIntent(abrir)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_stat_jarvis), "Posponer $POSPONER_MIN min", posponer)
                    .build(),
            )
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(NOTIF_BASE + r.id, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso para mostrar el recordatorio", e)
        }
        if (hablar && !tarde) {
            val prefs = Prefs(context)
            if (prefs.recordatoriosVoz) HablaService.decir(context, frase(prefs.name, prefs.coqueta, r.texto, r.id))
        }
    }

    private fun cargar(context: Context): List<Recordatorio> = synchronized(lock) {
        val file = File(context.filesDir, FILE)
        if (file.exists()) decode(file.readText()) else emptyList()
    }

    private fun guardar(context: Context, list: List<Recordatorio>) {
        val tmp = File(context.filesDir, "$FILE.tmp")
        tmp.writeText(encode(list))
        if (!tmp.renameTo(File(context.filesDir, FILE))) {
            File(context.filesDir, FILE).writeText(encode(list))
            tmp.delete()
        }
    }

    internal fun encode(list: List<Recordatorio>): String {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("cuando", it.cuando).put("texto", it.texto)) }
        return arr.toString()
    }

    internal fun decode(json: String): List<Recordatorio> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val texto = o.optString("texto")
            if (texto.isBlank()) null else Recordatorio(o.optInt("id"), o.optLong("cuando"), texto)
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/** Llega a la hora de un recordatorio, o al tocar "Posponer" en su notificación. */
class RecordatorioReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(Recordatorios.EXTRA_ID, -1)
        when (intent.action) {
            Recordatorios.ACTION_AVISAR -> if (id >= 0) Recordatorios.disparar(context, id, hablar = true)
            Recordatorios.ACTION_POSPONER -> {
                val texto = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (texto.isNotBlank()) Recordatorios.posponer(context, id, texto)
            }
        }
    }
}
