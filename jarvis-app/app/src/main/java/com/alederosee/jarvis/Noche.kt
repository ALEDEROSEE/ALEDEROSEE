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
import java.util.Calendar
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Las buenas noches: a la hora que elijas, Jarvis te cuenta qué tienes al día siguiente (agenda,
 * recordatorios, clima y a qué hora suena la alarma) y te dice a qué hora acostarte para dormir las horas que
 * quieres. Con el cerebro de IA lo dice a su manera; sin él, con frases propias.
 */
object Noche {
    const val ACTION = "com.alederosee.jarvis.BUENAS_NOCHES"
    const val CHANNEL = "jarvis_noche"
    private const val REQ = 300
    private const val REQ_ESCUCHAR = 301
    private const val REQ_ABRIR = 302
    private const val NOTIF_ID = 44
    private const val AI_TIMEOUT_S = 25L
    private const val CLIMA_TIMEOUT_S = 8L
    private const val MIN = 60_000L
    private const val HORA = 60 * MIN

    /** Lo que se tarda en conciliar el sueño: se cuenta al calcular la hora de acostarse. */
    const val PARA_DORMIRSE_MIN = 15

    /** De madrugada (antes de esta hora), lo que viene al despertar es el mismo día de calendario. */
    private const val MADRUGADA = 5

    /** Solo se calcula la hora de dormir si la alarma suena dentro de este rato. */
    private const val ALARMA_MAX_MS = 20 * HORA

    /** A qué hora acostarse. [yaEsHora]: ya pasó o falta muy poco; [minutos]: lo que se alcanza a dormir. */
    data class Sueno(val acostarse: Long, val yaEsHora: Boolean, val minutos: Int)

    /** Lo que Jarvis sabe para darte las buenas noches. */
    class Datos(
        val ahora: Calendar,
        /** Ya pasó la medianoche: lo que viene es hoy y no mañana. */
        val hoy: Boolean,
        val objetivo: Calendar,
        /** La agenda del día que viene; null sin permiso del calendario. */
        val eventos: List<Evento>?,
        val clima: Pronostico?,
        val lugar: String,
        /** Los recordatorios que faltan desde ahora hasta el final del día que viene. */
        val recordatorios: List<Recordatorio>,
        /** La próxima alarma, si suena dentro de 20 horas. */
        val alarma: Long?,
        val alarmaOn: Boolean,
        val sueno: Sueno?,
        val horas: Int,
    )

    // ---------------------------------------------------------------- Cuándo

    /** Programa las próximas buenas noches, o las cancela si están apagadas. Devuelve cuándo serán. */
    fun programar(context: Context): Long? {
        val am = context.getSystemService(AlarmManager::class.java) ?: return null
        val op = pending(context)
        am.cancel(op)
        val prefs = Prefs(context)
        if (!prefs.nocheOn) return null
        val at = siguiente(System.currentTimeMillis(), prefs.nocheHour, prefs.nocheMinute)
        try {
            if (AlarmScheduler.canExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de alarma exacta para las buenas noches", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
        }
        return at
    }

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQ,
        Intent(context, NocheReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** La próxima vez que sean las [h]:[m] después de [now]. */
    internal fun siguiente(now: Long, h: Int, m: Int): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (c.timeInMillis <= now + 1_000L) c.add(Calendar.DAY_OF_YEAR, 1)
        return c.timeInMillis
    }

    /** De madrugada, lo que viene al despertar es hoy; antes de la medianoche, mañana. */
    internal fun esHoy(ahora: Calendar): Boolean = ahora.get(Calendar.HOUR_OF_DAY) < MADRUGADA

    /** El día del que se habla: hoy de madrugada, mañana el resto del tiempo. */
    internal fun objetivo(ahora: Calendar): Calendar = (ahora.clone() as Calendar).apply {
        if (!esHoy(ahora)) add(Calendar.DAY_OF_YEAR, 1)
    }

    /**
     * A qué hora acostarse para dormir [horas] antes de la [alarma], con un rato para conciliar el sueño. null si
     * no hay alarma en las próximas 20 horas.
     */
    internal fun sueno(alarma: Long?, ahora: Long, horas: Int): Sueno? {
        if (alarma == null || alarma <= ahora || alarma - ahora > ALARMA_MAX_MS) return null
        val acostarse = alarma - horas * HORA - PARA_DORMIRSE_MIN * MIN
        // Si faltan menos de diez minutos, ya es hora.
        val yaEsHora = acostarse <= ahora + 10 * MIN
        val minutos = ((alarma - maxOf(ahora, acostarse)) / MIN).toInt() - PARA_DORMIRSE_MIN
        return Sueno(acostarse, yaEsHora, minutos.coerceAtLeast(0))
    }

    /** La hora de dormir en una frase. */
    internal fun suenoTexto(s: Sueno, horas: Int, coqueta: Boolean): String {
        if (!s.yaEsHora) {
            val c = Texto.calendar(s.acostarse)
            val hora = Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
            return if (coqueta) {
                "Si quiere dormir sus $horas horas, a la cama a $hora, sin excusas."
            } else {
                "Para dormir sus $horas horas, le conviene acostarse a $hora."
            }
        }
        if (s.minutos < 45) return "Su alarma suena muy pronto: aproveche para descansar lo que pueda."
        if (s.minutos >= horas * 60 - 20) {
            return if (coqueta) {
                "Ya es hora de ir a la cama: si se acuesta ahora, duerme sus $horas horas."
            } else {
                "Ya es hora de acostarse: si lo hace ahora, duerme sus $horas horas."
            }
        }
        val dur = Texto.duracion(s.minutos)
        return if (coqueta) {
            "[softly] Se nos pasó la hora de dormir: si se acuesta ahora, alcanza a dormir $dur."
        } else {
            "Ya pasó la hora ideal de acostarse: si lo hace ahora, alcanza a dormir $dur."
        }
    }

    // ---------------------------------------------------------------- Qué dice

    /** Junta lo del día que viene. Corre en un hilo de fondo; al clima lo espera unos segundos como mucho. */
    fun reunir(context: Context, prefs: Prefs): Datos {
        val ahora = Calendar.getInstance()
        val now = ahora.timeInMillis
        val hoy = esHoy(ahora)
        val objetivo = objetivo(ahora)
        val dia = Texto.ymd(objetivo)
        val pool = Executors.newSingleThreadExecutor()
        val clima: Clima?
        val eventos: List<Evento>?
        try {
            val pedido = pool.submit<Clima?> { Weather.fetch(prefs) }
            eventos = try {
                CalendarSource.days(context, 2)?.filter { CalendarSource.ymdDe(it) == dia && (it.allDay || it.end > now) }
            } catch (e: Exception) {
                Log.w(TAG, "Calendario", e)
                null
            }
            clima = try {
                pedido.get(CLIMA_TIMEOUT_S, TimeUnit.SECONDS)
            } catch (e: Exception) {
                Log.w(TAG, "Sin clima para las buenas noches", e)
                null
            }
        } finally {
            pool.shutdownNow()
        }
        val pronostico = clima?.let { if (hoy) Pronostico(it.codigoDia, it.max, it.min, it.lluvia) else it.manana }
        val finDelDia = Texto.startOfDay((objetivo.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) })
        val recordatorios = Recordatorios.pendientes(context).filter { it.cuando in now until finDelDia }
        val alarma = AlarmScheduler.nextTrigger(prefs, now)?.takeIf { it - now <= ALARMA_MAX_MS }
        val horas = prefs.horasSueno
        return Datos(
            ahora = ahora,
            hoy = hoy,
            objetivo = objetivo,
            eventos = eventos,
            clima = pronostico,
            lugar = clima?.lugar ?: prefs.city.substringBefore(',').trim(),
            recordatorios = recordatorios,
            alarma = alarma,
            alarmaOn = prefs.enabled && prefs.days != 0,
            sueno = sueno(alarma, now, horas),
            horas = horas,
        )
    }

    /**
     * Arma las buenas noches: con la IA si hay clave (y [conIa]); si no, o si la IA no responde, con frases
     * propias. Corre en un hilo de fondo y nunca falla. Guarda el texto para mostrarlo en la app.
     */
    fun componer(context: Context, conIa: Boolean = true): String {
        val prefs = Prefs(context)
        val texto = try {
            val d = reunir(context, prefs)
            (if (conIa) conIa(prefs, d) else null) ?: plantilla(prefs.name, prefs.coqueta, d, d.ahora.get(Calendar.DAY_OF_YEAR))
        } catch (e: Exception) {
            Log.w(TAG, "No pude juntar los datos de la noche", e)
            if (prefs.coqueta) "[softly] Buenas noches, corazón. Que sueñe bonito." else "Buenas noches, ${prefs.name}. Que descanse."
        }
        prefs.lastNoche = Texto.sinEtiquetas(texto)
        return texto
    }

    private fun conIa(prefs: Prefs, d: Datos): String? {
        val key = prefs.apiKey
        val cerebro = Cerebro.of(key) ?: return null
        val gemini = cerebro == Cerebro.GEMINI
        // Con Gemini gratis, Google puede usar lo que se envía: los lugares de los eventos no van, salvo que lo permitas.
        val privado = gemini && !prefs.compartirMensajes
        val sistema = sistema(prefs.name, prefs.femaleVoice, prefs.coqueta, tonos = prefs.tonesOn && prefs.chatVozIa)
        val turnos = listOf(Turno(Rol.USUARIO, prompt(prefs.name, d, privado)))
        val pool = Executors.newSingleThreadExecutor()
        return try {
            val raw = pool.submit<String> {
                if (gemini) GeminiWriter.chat(key, sistema, turnos) else ClaudeWriter.chat(key, sistema, turnos)
            }.get(AI_TIMEOUT_S, TimeUnit.SECONDS)
            val texto = Asistente.parsear(raw, d.ahora).first.trim().trim('"', '“', '”', '«', '»').trim()
            texto.takeIf { Texto.sinEtiquetas(it).length >= 20 }
        } catch (t: Throwable) {
            val cause = if (t is ExecutionException) t.cause ?: t else t
            Log.w(TAG, "Las buenas noches van sin IA", cause)
            null
        } finally {
            pool.shutdownNow()
        }
    }

    /** Las buenas noches sin IA, con los datos del teléfono. [azar] elige las frases. */
    internal fun plantilla(nombre: String, coqueta: Boolean, d: Datos, azar: Int): String {
        val dia = if (d.hoy) "Hoy" else "Mañana"
        val partes = mutableListOf<String>()
        partes += elegir(
            azar,
            if (coqueta) {
                listOf(
                    "[softly] Buenas noches, $nombre.",
                    "[warmly] Ya es de noche, corazón, y vengo a darle las buenas noches.",
                    "[playfully] $nombre, aquí su asistente favorita con el resumen de la noche.",
                )
            } else {
                listOf(
                    "Buenas noches, $nombre.",
                    "[warmly] Buenas noches, $nombre. Le dejo el resumen de lo que viene.",
                    "$nombre, antes de cerrar el día, un breve resumen.",
                )
            },
        )
        d.eventos?.let { eventos ->
            partes += if (eventos.isEmpty()) {
                if (coqueta) "$dia no tiene nada en el calendario: día libre para usted." else "$dia no tiene compromisos en el calendario."
            } else {
                val items = eventos.take(4).map { e ->
                    if (e.allDay) {
                        "${e.title}, todo el día"
                    } else {
                        val c = Texto.calendar(e.begin)
                        "${e.title} a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}"
                    }
                }
                val mas = eventos.size - items.size
                "$dia tiene ${Texto.cuenta(eventos.size, "un compromiso", "compromisos")}: ${Texto.lista(items)}" +
                    (if (mas > 0) ", y $mas más" else "") + "."
            }
        }
        if (d.recordatorios.isNotEmpty()) {
            val items = d.recordatorios.take(3).map { "${Asistente.cuandoTexto(it.cuando, d.ahora)}, ${it.texto}" }
            val mas = d.recordatorios.size - items.size
            partes += "Le tengo ${Texto.cuenta(d.recordatorios.size, "un recordatorio", "recordatorios")}: " +
                Texto.lista(items) + (if (mas > 0) ", y $mas más" else "") + "."
        }
        d.clima?.let { p ->
            val rango = if (p.max != null && p.min != null) ", entre ${p.min.roundToInt()} y ${Texto.grados(p.max)}" else ""
            partes += "$dia en ${d.lugar}: ${Weather.describe(p.codigo)}$rango."
            val lluvia = p.lluvia
            when {
                lluvia != null && lluvia >= 50 -> partes += "Hay $lluvia por ciento de probabilidad de lluvia: deje el paraguas a la mano."
                p.min != null && p.min <= 7 -> partes += "Amanecerá frío: deje un abrigo a la mano."
            }
        }
        val alarma = d.alarma
        partes += when {
            alarma != null -> {
                val c = Texto.calendar(alarma)
                "Su alarma suena a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}."
            }
            d.alarmaOn -> "$dia su alarma descansa: no suena."
            else -> "Ojo: su alarma está apagada."
        }
        d.sueno?.let { partes += suenoTexto(it, d.horas, coqueta) }
        partes += elegir(
            azar / 3,
            if (coqueta) {
                listOf(
                    "[whispers] Que sueñe bonito, corazón.",
                    "[softly] Dulces sueños. Del despertador me encargo yo.",
                    "[playfully] A descansar, que le espera un gran día.",
                )
            } else {
                listOf(
                    "Que descanse, $nombre.",
                    "Descanse bien, $nombre: le espera un buen día.",
                    "Dulces sueños, $nombre.",
                )
            },
        )
        return partes.joinToString(" ")
    }

    private fun elegir(azar: Int, frases: List<String>): String = frases[Math.floorMod(azar, frases.size)]

    /** Los datos para la IA. Con [privado] (Gemini gratis) no van los lugares de los eventos. */
    internal fun prompt(nombre: String, d: Datos, privado: Boolean): String = buildString {
        val dia = if (d.hoy) "hoy (ya pasó la medianoche)" else "mañana"
        appendLine(
            "Son las ${Texto.hora(d.ahora)} del ${Texto.fecha(d.ahora)}. Dale las buenas noches a $nombre y cuéntale " +
                "qué tiene $dia, ${Texto.fecha(d.objetivo)}.",
        )
        appendLine(
            "En pocas frases (máximo 90 palabras): lo importante de su agenda y sus recordatorios, el clima solo si " +
                "hace falta prepararse, a qué hora suena su alarma y a qué hora le conviene acostarse. Termina " +
                "deseándole buenas noches con tu estilo.",
        )
        appendLine()
        appendLine("AGENDA:")
        val eventos = d.eventos
        appendLine(
            when {
                eventos == null -> "Sin acceso al calendario (no lo menciones)."
                eventos.isEmpty() -> "Nada en el calendario."
                else -> eventos.take(12).joinToString("\n") { e ->
                    val hora = if (e.allDay) "todo el día" else "${Texto.hora(e.begin)} a ${Texto.hora(e.end)}"
                    val donde = if (e.location.isNotBlank() && !privado) " (en ${e.location})" else ""
                    "- $hora: ${e.title}$donde"
                }
            },
        )
        appendLine()
        appendLine("RECORDATORIOS:")
        appendLine(
            if (d.recordatorios.isEmpty()) {
                "Ninguno."
            } else {
                d.recordatorios.take(10).joinToString("\n") { "- ${Asistente.cuandoTexto(it.cuando, d.ahora)}: ${it.texto}" }
            },
        )
        appendLine()
        val p = d.clima
        appendLine(
            "CLIMA: " + if (p == null) {
                "no disponible (no lo menciones)."
            } else {
                "en ${d.lugar}, ${Weather.describe(p.codigo)}" +
                    (p.max?.let { ", máxima ${it.roundToInt()} °C" } ?: "") +
                    (p.min?.let { ", mínima ${it.roundToInt()} °C" } ?: "") +
                    (p.lluvia?.let { ", lluvia $it %" } ?: "") + "."
            },
        )
        val alarma = d.alarma
        appendLine(
            "ALARMA: " + when {
                alarma != null -> {
                    val c = Texto.calendar(alarma)
                    "suena ${Texto.cuandoDia(alarma, d.ahora)} a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}."
                }
                d.alarmaOn -> "está encendida, pero $dia no suena."
                else -> "está apagada (puedes recordarle que la encienda si la necesita)."
            },
        )
        val s = d.sueno
        appendLine(
            "SUEÑO: quiere dormir ${d.horas} horas. " + if (s == null) {
                "No hay alarma en las próximas horas: solo recuérdale descansar."
            } else {
                suenoTexto(s, d.horas, coqueta = false)
            },
        )
    }.trim()

    /** Quién es Jarvis y cómo da las buenas noches. */
    internal fun sistema(nombre: String, female: Boolean, coqueta: Boolean, tonos: Boolean): String = buildString {
        appendLine(Briefing.persona(nombre, female, coqueta))
        appendLine()
        appendLine(
            "Es de noche y le das las buenas noches a $nombre, que pronto se irá a dormir. Tu texto se lee en voz " +
                "alta: escribe para el oído, con frases cortas y naturales, sin listas, viñetas, emojis, markdown, " +
                "enlaces ni títulos. Escribe las horas como 22:15.",
        )
        appendLine("Usa solo los datos que te doy y nunca inventes eventos, recordatorios ni clima; lo que no esté, no lo menciones.")
        appendLine("Tono sereno y cálido, de fin del día, sin euforia. Una broma ligera o un toque de tu estilo está bien.")
        appendLine(
            "Al hablarle a $nombre, evita las palabras con género, como «tranquilo», «listo» o «dormido»: di, por " +
                "ejemplo, «con calma», «ya puede» o «en la cama».",
        )
        appendLine("Responde solo con lo que dirás en voz alta, sin comillas.")
        if (tonos) appendLine(TONOS)
    }.trim()

    private const val TONOS =
        "Tu voz es una voz de IA expresiva que entiende etiquetas de emoción en inglés entre corchetes: no se leen, " +
            "cambian cómo suena lo que sigue. Usa entre una y tres, justo antes de la frase que afectan, y solo " +
            "estas: [softly], [warmly], [whispers], [playfully], [chuckles], [thoughtful], [sighs]. No uses corchetes " +
            "para nada más."

    // ---------------------------------------------------------------- La notificación

    /** Muestra las buenas noches en una notificación sin sonido, con un botón para escucharlas. */
    fun notificar(context: Context, texto: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Buenas noches", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Cada noche, qué tienes mañana y a qué hora te conviene dormir"
                setSound(null, null)
            },
        )
        val limpio = Texto.sinEtiquetas(texto)
        val escuchar = PendingIntent.getForegroundService(
            context,
            REQ_ESCUCHAR,
            HablaService.intentDecir(context, texto),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val abrir = PendingIntent.getActivity(
            context,
            REQ_ABRIR,
            Intent(context, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("🌙 Buenas noches")
            .setContentText(limpio)
            .setStyle(Notification.BigTextStyle().bigText(limpio))
            .setColor(Pal.CYAN)
            .setContentIntent(abrir)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_volumen), "Escuchar", escuchar).build(),
            )
            .build()
        try {
            nm.notify(NOTIF_ID, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de notificaciones para las buenas noches", e)
        }
    }
}

/** Llega a la hora de las buenas noches. */
class NocheReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Noche.ACTION) return
        // Deja listas las de mañana.
        Noche.programar(context)
        if (!Prefs(context).nocheOn) return
        if (HablaService.noche(context)) return
        // Android no dejó empezar a hablar: al menos la notificación, armada sin IA para no tardar.
        val pendiente = goAsync()
        Thread {
            try {
                Noche.notificar(context, Noche.componer(context, conIa = false))
            } catch (e: Exception) {
                Log.w(TAG, "No pude mostrar las buenas noches", e)
            } finally {
                pendiente.finish()
            }
        }.start()
    }
}
