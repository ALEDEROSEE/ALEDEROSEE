package com.alederosee.jarvis

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.util.Log
import android.widget.RemoteViews
import java.util.Calendar

/**
 * El widget de la pantalla de inicio: la próxima alarma, el próximo recordatorio y botones para hablarle a
 * Jarvis, escribirle o preguntarle cómo viene el día. No se actualiza cada tanto (no gasta batería): la app lo
 * actualiza cuando cambia la alarma o un recordatorio, y una vez pasada la medianoche, por el "hoy" y "mañana".
 */
class JarvisWidget : AppWidgetProvider() {

    companion object {
        private const val ACTION_REFRESCAR = "com.alederosee.jarvis.WIDGET"
        private const val REQ_ABRIR = 400
        private const val REQ_HABLAR = 401
        private const val REQ_ESCRIBIR = 402
        private const val REQ_DIA = 403
        private const val REQ_REFRESCO = 404

        /** Vuelve a dibujar el widget, si hay alguno en la pantalla de inicio. Nunca falla. */
        fun actualizar(context: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(context) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(context, JarvisWidget::class.java))
                if (ids == null || ids.isEmpty()) return
                mgr.updateAppWidget(ids, vista(context))
                programarMedianoche(context)
            } catch (e: Exception) {
                Log.w(TAG, "No pude actualizar el widget", e)
            }
        }

        /** Pide al teléfono poner el widget en la pantalla de inicio. false si hay que ponerlo a mano. */
        fun pedirAnclar(context: Context): Boolean = try {
            val mgr = AppWidgetManager.getInstance(context)
            mgr != null && mgr.isRequestPinAppWidgetSupported &&
                mgr.requestPinAppWidget(ComponentName(context, JarvisWidget::class.java), null, null)
        } catch (e: Exception) {
            Log.w(TAG, "No pude pedir el widget", e)
            false
        }

        /** true si ya hay un widget de Jarvis en la pantalla de inicio. */
        fun puesto(context: Context): Boolean = try {
            AppWidgetManager.getInstance(context)
                ?.getAppWidgetIds(ComponentName(context, JarvisWidget::class.java))
                ?.isNotEmpty() == true
        } catch (e: Exception) {
            false
        }

        private fun vista(context: Context): RemoteViews {
            val prefs = Prefs(context)
            val v = RemoteViews(context.packageName, R.layout.widget_jarvis)
            val ahora = Calendar.getInstance()
            val formato24 = DateFormat.is24HourFormat(context)
            val proxima = AlarmScheduler.nextTrigger(prefs, ahora.timeInMillis)
            if (proxima != null) {
                val c = Texto.calendar(proxima)
                val (hora, ampm) = Texto.horaReloj(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), formato24)
                v.setTextViewText(R.id.widget_hora, hora)
                v.setTextViewText(R.id.widget_ampm, ampm)
                v.setTextColor(R.id.widget_hora, Pal.INK)
                v.setTextViewText(R.id.widget_cuando, "Alarma: suena ${Texto.cuandoDia(proxima, ahora)}")
            } else {
                val (hora, ampm) = Texto.horaReloj(prefs.hour, prefs.minute, formato24)
                v.setTextViewText(R.id.widget_hora, hora)
                v.setTextViewText(R.id.widget_ampm, ampm)
                v.setTextColor(R.id.widget_hora, Pal.DIM)
                v.setTextViewText(
                    R.id.widget_cuando,
                    if (prefs.enabled) "Alarma sin días elegidos" else "Alarma apagada · toque para encenderla",
                )
            }
            val recordatorio = Recordatorios.pendientes(context).firstOrNull { it.cuando > ahora.timeInMillis - 60_000L }
            if (recordatorio != null) {
                val cuando = Asistente.cuandoTexto(recordatorio.cuando, ahora).replaceFirstChar { it.uppercase() }
                v.setTextViewText(R.id.widget_recordatorio, "🔔 $cuando · ${recordatorio.texto}")
                v.setTextColor(R.id.widget_recordatorio, Pal.GOLD)
            } else {
                v.setTextViewText(R.id.widget_recordatorio, context.getString(R.string.widget_pista))
                v.setTextColor(R.id.widget_recordatorio, Pal.DIM)
            }
            v.setOnClickPendingIntent(R.id.widget_raiz, abrir(context, REQ_ABRIR, Intent(context, MainActivity::class.java)))
            v.setOnClickPendingIntent(R.id.widget_hablar, chat(context, REQ_HABLAR, ChatActivity.ACTION_HABLAR))
            v.setOnClickPendingIntent(R.id.widget_escribir, chat(context, REQ_ESCRIBIR, ChatActivity.ACTION_ESCRIBIR))
            v.setOnClickPendingIntent(R.id.widget_dia, chat(context, REQ_DIA, ChatActivity.ACTION_MI_DIA))
            return v
        }

        private fun chat(context: Context, request: Int, action: String): PendingIntent =
            abrir(context, request, Intent(context, ChatActivity::class.java).setAction(action))

        private fun abrir(context: Context, request: Int, intent: Intent): PendingIntent = PendingIntent.getActivity(
            context,
            request,
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Un aviso que no despierta al teléfono: el widget se pone al día la próxima vez que lo uses. */
        private fun programarMedianoche(context: Context) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val manana = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
            am.set(AlarmManager.RTC, Texto.startOfDay(manana) + 30_000L, refresco(context))
        }

        private fun refresco(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            REQ_REFRESCO,
            Intent(context, JarvisWidget::class.java).setAction(ACTION_REFRESCAR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        actualizar(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESCAR) {
            actualizar(context)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onDisabled(context: Context) {
        // Se quitó el último widget: ya no hace falta el aviso de la medianoche.
        context.getSystemService(AlarmManager::class.java)?.cancel(refresco(context))
        super.onDisabled(context)
    }
}
