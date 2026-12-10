package com.alederosee.jarvis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Quién habla en la conversación. */
enum class Rol { USUARIO, JARVIS }

/** Un mensaje de la conversación. [notas] son las confirmaciones que se ven debajo; no se envían a la IA. */
data class Turno(
    val rol: Rol,
    val texto: String,
    val hora: Long = System.currentTimeMillis(),
    val notas: List<String> = emptyList(),
)

/** La conversación con Jarvis, guardada solo en el teléfono. */
object Charla {
    private const val FILE = "charla.json"
    private const val MAX = 80
    private val lock = Any()

    fun cargar(context: Context): List<Turno> = synchronized(lock) {
        val file = File(context.filesDir, FILE)
        if (file.exists()) decode(file.readText()) else emptyList()
    }

    fun agregar(context: Context, turno: Turno) {
        synchronized(lock) {
            val list = (cargar(context) + turno).takeLast(MAX)
            val tmp = File(context.filesDir, "$FILE.tmp")
            tmp.writeText(encode(list))
            if (!tmp.renameTo(File(context.filesDir, FILE))) {
                File(context.filesDir, FILE).writeText(encode(list))
                tmp.delete()
            }
        }
    }

    fun borrar(context: Context) {
        synchronized(lock) { File(context.filesDir, FILE).delete() }
    }

    internal fun encode(list: List<Turno>): String {
        val arr = JSONArray()
        list.forEach { t ->
            val notas = JSONArray()
            t.notas.forEach { notas.put(it) }
            arr.put(
                JSONObject()
                    .put("rol", t.rol.name)
                    .put("texto", t.texto)
                    .put("hora", t.hora)
                    .put("notas", notas),
            )
        }
        return arr.toString()
    }

    internal fun decode(json: String): List<Turno> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val rol = Rol.entries.firstOrNull { it.name == o.optString("rol") } ?: return@mapNotNull null
            val notas = o.optJSONArray("notas")
            Turno(
                rol,
                o.optString("texto"),
                o.optLong("hora"),
                if (notas == null) emptyList() else (0 until notas.length()).map { notas.optString(it) },
            )
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * Jarvis como asistente durante el día: responde con la misma personalidad del despertador, conoce tu
 * agenda, el clima, tus mensajes, tu alarma y lo que le contaste de ti, y puede hacer cosas en el teléfono
 * (cambiar la alarma, recordarte algo, poner un temporizador o guardar un dato tuyo).
 */
object Asistente {
    /** Turnos de la conversación que se envían a la IA. */
    private const val HISTORIAL = 16
    private const val AI_TIMEOUT_S = 40L
    private const val CLIMA_MS = 20 * 60_000L
    private const val DIA = 86_400_000L

    /** Turnos de más de 6 horas ya no se envían a la IA. */
    private const val VIGENCIA_MS = 6 * 3_600_000L

    /** Días de agenda que conoce: hoy y los seis siguientes. */
    private const val DIAS_AGENDA = 7

    /** Lo que responde Jarvis: el texto (con etiquetas de tono), lo que pidió hacer y si lo escribió la IA. */
    class Respuesta(val texto: String, val acciones: List<Accion>, val porIa: Boolean, val aviso: String? = null)

    /** Lo que Jarvis puede hacer en el teléfono. */
    sealed class Accion {
        data class PonerAlarma(val hora: Int, val minuto: Int) : Accion()
        data class ActivarAlarma(val activa: Boolean) : Accion()
        data class Recordarme(val cuando: Long, val texto: String) : Accion()
        data class Temporizador(val segundos: Int) : Accion()
        data class Guardar(val dato: String) : Accion()
        data class Olvidar(val dato: String) : Accion()
        data class Noches(val hora: Int, val minuto: Int) : Accion()
        data class ActivarNoches(val activa: Boolean) : Accion()
        data class HorasSueno(val horas: Int) : Accion()
    }

    /** Lo que Jarvis sabe del momento. */
    class Contexto(
        val ahora: Calendar,
        val eventos: List<Evento>?,
        val clima: Clima?,
        val mensajes: List<Mensaje>,
        val mensajesSoportados: Boolean,
        val lectorActivo: Boolean,
        val recordatorios: List<Recordatorio>,
    )

    @Volatile private var climaGuardado: Clima? = null
    @Volatile private var climaHora = 0L
    @Volatile private var climaCiudad = ""

    /** Junta agenda, clima, mensajes y recordatorios. Corre en un hilo de fondo. */
    fun reunir(context: Context, prefs: Prefs): Contexto {
        val ahora = Calendar.getInstance()
        val eventos = try {
            CalendarSource.days(context, DIAS_AGENDA)
        } catch (e: Exception) {
            Log.w(TAG, "Calendario", e)
            emptyList()
        }
        val soportados = MessageStore.isSupported(context)
        val activo = soportados && MessageStore.isListenerEnabled(context)
        val mensajes = if (soportados) MessageStore.since(context, ahora.timeInMillis - DIA) else emptyList()
        return Contexto(ahora, eventos, clima(prefs), mensajes, soportados, activo, Recordatorios.pendientes(context))
    }

    /** El clima se guarda unos minutos para no consultarlo en cada pregunta. */
    private fun clima(prefs: Prefs): Clima? {
        val ciudad = prefs.city
        val guardado = climaGuardado
        if (guardado != null && ciudad == climaCiudad && System.currentTimeMillis() - climaHora < CLIMA_MS) return guardado
        return try {
            Weather.fetch(prefs)?.also {
                climaGuardado = it
                climaHora = System.currentTimeMillis()
                climaCiudad = ciudad
            }
        } catch (e: Exception) {
            Log.w(TAG, "Clima", e)
            guardado.takeIf { ciudad == climaCiudad }
        }
    }

    /**
     * Responde a lo último que dijiste ([turnos] termina con tu mensaje). Corre en un hilo de fondo y nunca
     * falla: sin clave de IA, o si la IA no responde, contesta lo básico con los datos del teléfono.
     */
    fun responder(context: Context, turnos: List<Turno>): Respuesta {
        val prefs = Prefs(context)
        val pregunta = turnos.lastOrNull { it.rol == Rol.USUARIO }?.texto.orEmpty()
        val ctx = try {
            reunir(context, prefs)
        } catch (e: Exception) {
            Log.w(TAG, "No pude juntar los datos del día", e)
            Contexto(Calendar.getInstance(), null, null, emptyList(), false, false, emptyList())
        }
        val alarma = alarmaTexto(prefs)
        val dormir = Noche.sueno(AlarmScheduler.nextTrigger(prefs), ctx.ahora.timeInMillis, prefs.horasSueno)
            ?.let { Noche.suenoTexto(it, prefs.horasSueno, prefs.coqueta) }
            .orEmpty()
        val key = prefs.apiKey
        val cerebro = Cerebro.of(key)
        if (cerebro == null) {
            val (texto, acciones) = basica(prefs.name, prefs.coqueta, alarma, ctx, pregunta, conClave = false, dormir = dormir)
            return Respuesta(texto, acciones, porIa = false)
        }
        val gemini = cerebro == Cerebro.GEMINI
        // Con Gemini gratis, Google puede usar lo que se envía: los mensajes van solo como cuántos, salvo que lo permitas.
        val privado = gemini && !prefs.compartirMensajes
        val sistema = sistema(
            nombre = prefs.name,
            female = prefs.femaleVoice,
            coqueta = prefs.coqueta,
            tonos = prefs.tonesOn && prefs.chatVozIa,
            perfil = prefs.perfil,
            memorias = prefs.memorias,
            alarma = alarma,
            ctx = ctx,
            privado = privado,
            noches = nochesTexto(prefs),
        )
        val historial = recientes(turnos, System.currentTimeMillis())
        val pool = Executors.newSingleThreadExecutor()
        return try {
            val raw = pool.submit<String> {
                if (gemini) GeminiWriter.chat(key, sistema, historial) else ClaudeWriter.chat(key, sistema, historial)
            }.get(AI_TIMEOUT_S, TimeUnit.SECONDS)
            val (texto, acciones) = parsear(raw, ctx.ahora)
            if (texto.isBlank() && acciones.isEmpty()) throw IllegalStateException("${cerebro.label} devolvió una respuesta vacía")
            Respuesta(texto.ifBlank { "Listo, ${prefs.name}." }, acciones, porIa = true)
        } catch (t: Throwable) {
            val cause = if (t is ExecutionException) t.cause ?: t else t
            Log.w(TAG, "El asistente no pudo usar la IA", cause)
            val motivo = if (gemini) GeminiWriter.errorText(cause) else ClaudeWriter.errorText(cause)
            val (texto, acciones) = basica(prefs.name, prefs.coqueta, alarma, ctx, pregunta, conClave = true, dormir = dormir)
            Respuesta(texto, acciones, porIa = false, aviso = "${cerebro.label} no respondió: $motivo")
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Lo que se le manda a la IA de la conversación: los últimos turnos de las últimas horas (lo de ayer ya no
     * viene al caso y podría confundirla con datos viejos), recortados si son muy largos.
     */
    internal fun recientes(turnos: List<Turno>, ahora: Long): List<Turno> =
        turnos.filter { it.hora >= ahora - VIGENCIA_MS }
            .takeLast(HISTORIAL)
            .map { if (it.texto.length > 1500) it.copy(texto = it.texto.take(1500)) else it }

    private val DESPEDIDA = Regex(
        "^(ok |ya |bueno |listo |perfecto |genial )?(gracias|muchas gracias|chao|chau|adios|bye|hasta luego|hasta manana|" +
            "nos vemos|eso es todo|eso seria todo|nada mas|ya esta|ya no|buenas noches|me voy|deja|olvidalo)\\b.*",
    )

    private val PREGUNTA = Regex("\\b(que|como|cuando|donde|quien|cual|cuanto|cuanta|cuantos|puedes|podrias|dime|y si)\\b")

    /** true si con eso terminas la conversación por voz ("gracias", "chao", "eso es todo"), no si sigues preguntando. */
    internal fun esDespedida(texto: String): Boolean {
        val q = normal(texto)
        if (q.isEmpty()) return true
        if (q.split(' ').size > 5 || PREGUNTA.containsMatchIn(q)) return false
        return DESPEDIDA.matches(q)
    }

    // ---------------------------------------------------------------- Lo que sabe la IA

    internal fun sistema(
        nombre: String,
        female: Boolean,
        coqueta: Boolean,
        tonos: Boolean,
        perfil: String,
        memorias: List<String>,
        alarma: String,
        ctx: Contexto,
        privado: Boolean,
        noches: String = "",
    ): String = buildString {
        val ahora = ctx.ahora
        appendLine(Briefing.persona(nombre, female, coqueta))
        appendLine()
        appendLine(
            "Ahora conversas con $nombre durante el día: eres su asistente personal y te habla por voz o por escrito " +
                "desde la app. Mantén siempre tu personalidad.",
        )
        appendLine(
            "Tu respuesta se lee en voz alta: escribe para el oído, con frases cortas y naturales, sin listas, viñetas, " +
                "emojis, markdown, enlaces ni tablas. Escribe las horas como 9:30.",
        )
        appendLine("Sé breve: de una a tres frases, salvo que te pida algo más largo, como una explicación, un resumen o ideas.")
        appendLine(
            "Para su día (agenda, clima, mensajes, alarma y recordatorios) usa solo los datos de abajo y nunca los " +
                "inventes; si algo no está, dilo. Para todo lo demás, responde con lo que sabes.",
        )
        appendLine("No leas en voz alta códigos de verificación, contraseñas ni datos bancarios que aparezcan en los mensajes.")
        appendLine(
            "Al hablarle a $nombre, evita las palabras con género, como «dormido» o «listo»: di, por ejemplo, «sigue " +
                "en la cama» o «ya puede empezar».",
        )
        if (tonos) appendLine(TONOS)
        appendLine()
        appendLine(ACCIONES)
        appendLine()
        appendLine("FECHA Y HORA: ${Texto.fecha(ahora)} de ${ahora.get(Calendar.YEAR)}, ${Texto.hora(ahora)} (${iso(ahora)}).")
        appendLine("PRÓXIMOS DÍAS: " + (1..7).joinToString(", ") { i -> diaMas(ahora, i).let { "${Texto.dia(it)} ${iso(it)}" } } + ".")
        appendLine("ALARMA: $alarma")
        if (noches.isNotBlank()) appendLine("BUENAS NOCHES: $noches")
        appendLine()
        appendLine("CLIMA:")
        appendLine(climaData(ctx.clima))
        appendLine()
        appendLine("AGENDA DE LOS PRÓXIMOS 7 DÍAS:")
        appendLine(agendaData(ctx.eventos, ahora, privado))
        appendLine()
        appendLine("RECORDATORIOS PENDIENTES:")
        appendLine(recordatoriosData(ctx.recordatorios, ahora))
        appendLine()
        if (ctx.mensajesSoportados) {
            appendLine(
                "MENSAJES DE LAS ÚLTIMAS 24 HORAS" +
                    (if (privado) " (por privacidad solo sabes cuántos: no sabes de quién son ni qué dicen):" else ":"),
            )
            appendLine(Briefing.messagesData(DayData(null, ctx.mensajes, true, ctx.lectorActivo, null), privado))
        } else {
            appendLine("MENSAJES: esta versión de la app no lee mensajes.")
        }
        if (perfil.isNotBlank() || memorias.isNotEmpty()) {
            appendLine()
            appendLine("LO QUE SABES DE ${nombre.uppercase()} (te lo contó para que lo tengas en cuenta):")
            if (perfil.isNotBlank()) appendLine(perfil.trim().take(2000))
            memorias.forEach { appendLine("- $it") }
        }
    }.trim()

    private val TONOS = """
        Tu voz es una voz de IA expresiva que entiende etiquetas de emoción en inglés entre corchetes: no se leen, cambian cómo suena lo que sigue. Usa entre una y tres por respuesta, justo antes de la frase que afectan, y solo estas: [cheerfully], [warmly], [excited], [playfully], [mischievously], [softly], [curious], [thoughtful], [laughs], [chuckles], [sighs], [whispers]. No uses corchetes para nada más.
    """.trimIndent()

    private val ACCIONES = """
        PUEDES HACER COSAS EN SU TELÉFONO. Cuando te lo pida claramente, confírmalo en tu respuesta (por ejemplo «Listo, le pongo la alarma a las 6:30») y agrega al final una línea por acción, exactamente con uno de estos formatos. Esas líneas no se leen en voz alta.
        ACCION: ALARMA HH:MM (cambia la hora de su alarma diaria y la enciende)
        ACCION: ALARMA APAGAR
        ACCION: ALARMA ENCENDER
        ACCION: RECORDATORIO AAAA-MM-DD HH:MM | texto corto (le aviso con una notificación a esa hora)
        ACCION: RECORDATORIO +MINUTOS | texto corto (dentro de esos minutos; por ejemplo +20)
        ACCION: TEMPORIZADOR MINUTOS (por ejemplo TEMPORIZADOR 10)
        ACCION: RECORDAR | dato (guarda algo de su vida que deba tener en cuenta: estudios, gustos, fechas, personas)
        ACCION: OLVIDAR | dato (borra un dato que te pidió olvidar)
        ACCION: NOCHES HH:MM (cada día a esa hora le das las buenas noches: qué tiene mañana y a qué hora acostarse; también las enciende. Si dice una hora sin aclarar, como «a las 10:30», es de la noche: 22:30)
        ACCION: NOCHES APAGAR
        ACCION: NOCHES ENCENDER
        ACCION: SUEÑO HORAS (cuántas horas quiere dormir, de 5 a 10, para calcular a qué hora acostarse; por ejemplo SUEÑO 7)
        Calcula las fechas con la fecha y hora de abajo. Si a un recordatorio le falta la hora, pregúntasela en vez de inventarla. Usa RECORDAR solo si te lo pide o si te cuenta algo importante de su vida.
        No puedes llamar, enviar mensajes, abrir otras apps ni ver la pantalla: si te lo pide, dilo con gracia.
    """.trimIndent()

    private fun diaMas(c: Calendar, dias: Int): Calendar = (c.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, dias) }

    internal fun iso(c: Calendar): String = String.format(
        Locale.US,
        "%04d-%02d-%02d",
        c.get(Calendar.YEAR),
        c.get(Calendar.MONTH) + 1,
        c.get(Calendar.DAY_OF_MONTH),
    )

    internal fun climaData(w: Clima?): String {
        if (w == null) return "No disponible (sin conexión o sin ciudad)."
        val partes = mutableListOf("En ${w.lugar}.")
        w.ahora?.let { partes += "Ahora: ${it.roundToInt()} °C, ${Weather.describe(w.codigoAhora)}." }
        partes += "Hoy: ${Weather.describe(w.codigoDia)}" +
            (w.max?.let { ", máxima ${it.roundToInt()} °C" } ?: "") +
            (w.min?.let { ", mínima ${it.roundToInt()} °C" } ?: "") +
            (w.lluvia?.let { ", lluvia $it %" } ?: "") +
            (w.uv?.let { ", UV ${it.roundToInt()}" } ?: "") + "."
        w.manana?.let { m ->
            partes += "Mañana: ${Weather.describe(m.codigo)}" +
                (m.max?.let { ", máxima ${it.roundToInt()} °C" } ?: "") +
                (m.min?.let { ", mínima ${it.roundToInt()} °C" } ?: "") +
                (m.lluvia?.let { ", lluvia $it %" } ?: "") + "."
        }
        return partes.joinToString(" ")
    }

    internal fun agendaData(eventos: List<Evento>?, ahora: Calendar, privado: Boolean): String {
        if (eventos == null) return "Sin acceso al calendario (se lo puede dar desde la app)."
        if (eventos.isEmpty()) return "Sin eventos en los próximos 7 días."
        return eventos.take(30).joinToString("\n") { e ->
            val hora = if (e.allDay) "todo el día" else "${Texto.hora(e.begin)} a ${Texto.hora(e.end)}"
            val donde = if (e.location.isNotBlank() && !privado) " (en ${e.location})" else ""
            "- ${diaDe(CalendarSource.ymdDe(e), ahora)}, $hora: ${e.title}$donde"
        }
    }

    /** "Hoy", "Mañana" o "Viernes 12 de diciembre", para el día aaaammdd [ymd]. */
    internal fun diaDe(ymd: Int, ahora: Calendar): String {
        val hoy = Texto.ymd(ahora)
        if (ymd < hoy) return "Hoy (empezó antes)"
        if (ymd == hoy) return "Hoy"
        for (i in 1..DIAS_AGENDA + 1) {
            val c = diaMas(ahora, i)
            if (Texto.ymd(c) == ymd) {
                return if (i == 1) "Mañana" else Texto.fecha(c).replaceFirstChar { it.uppercase() }
            }
        }
        return "Más adelante"
    }

    internal fun recordatoriosData(lista: List<Recordatorio>, ahora: Calendar): String {
        if (lista.isEmpty()) return "Ninguno."
        return lista.take(15).joinToString("\n") { r -> "- ${cuandoTexto(r.cuando, ahora)}: ${r.texto}" }
    }

    /** "hoy a las 17:00", "mañana a las 9:00" o "el viernes 12 a las 8:00". */
    internal fun cuandoTexto(millis: Long, ahora: Calendar): String {
        val c = Texto.calendar(millis)
        val dias = ((Texto.startOfDay(c) - Texto.startOfDay(ahora) + DIA / 2) / DIA).toInt()
        val dia = when (dias) {
            0 -> "hoy"
            1 -> "mañana"
            in 2..6 -> "el ${Texto.dia(c)}"
            else -> "el ${Texto.fecha(c)}"
        }
        val h = c.get(Calendar.HOUR_OF_DAY)
        return "$dia a ${Texto.lasHora(h, c.get(Calendar.MINUTE))}"
    }

    /** Cómo está la alarma, en una frase para la IA y para las respuestas básicas. */
    fun alarmaTexto(prefs: Prefs): String {
        val hora = Texto.hora(prefs.hour, prefs.minute)
        if (!prefs.enabled) return "está apagada (la última hora elegida fue las $hora)."
        val next = AlarmScheduler.nextTrigger(prefs)
        val proxima = next?.let { "; la próxima suena ${Texto.cuandoDia(it)} a ${Texto.lasHora(prefs.hour, prefs.minute)}" } ?: ""
        return "está encendida a las $hora, ${Texto.diasSemana(prefs.days)}$proxima."
    }

    /** Cómo están las buenas noches, en una frase para la IA. */
    fun nochesTexto(prefs: Prefs): String =
        (
            if (prefs.nocheOn) {
                "encendidas: cada día a las ${Texto.hora(prefs.nocheHour, prefs.nocheMinute)} le cuentas qué tiene " +
                    "mañana y a qué hora le conviene acostarse"
            } else {
                "apagadas"
            }
        ) + "; quiere dormir ${prefs.horasSueno} horas."

    // ---------------------------------------------------------------- Las acciones

    private val LINEA_ACCION = Regex("^[\\s\\-•>]*ACCI[OÓ]N\\s*:\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val HORA = Regex("(\\d{1,2})\\s*[:.h]\\s*(\\d{2})")
    private val FECHA_HORA = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T]+(\\d{1,2})\\s*[:.h]\\s*(\\d{2})")
    private val MAS = Regex("^\\+\\s*(\\d{1,5})")

    /** Separa lo que se dice en voz alta de las líneas ACCION y las interpreta. */
    internal fun parsear(raw: String, ahora: Calendar): Pair<String, List<Accion>> {
        val acciones = mutableListOf<Accion>()
        val texto = mutableListOf<String>()
        for (line in raw.lines()) {
            val limpia = line.replace("*", "").replace("`", "").trim()
            val m = LINEA_ACCION.find(limpia)
            if (m == null) {
                texto += line
                continue
            }
            accion(m.groupValues[1].trim(), ahora)?.let { acciones += it }
        }
        val dicho = texto.joinToString("\n")
            .replace(Regex("[*#`]"), "")
            .replace(Regex("(?m)^\\s*[-•]\\s+"), "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        return dicho to acciones
    }

    private fun accion(cmd: String, ahora: Calendar): Accion? {
        val upper = cmd.uppercase(Locale.ROOT)
        val resto = cmd.substringAfter(' ', "").trim()
        return when {
            upper.startsWith("ALARMA") -> {
                val r = resto.uppercase(Locale.ROOT)
                when {
                    "APAG" in r || "DESACTIV" in r || r == "OFF" -> Accion.ActivarAlarma(false)
                    "ENCEND" in r || r.startsWith("ACTIV") || r == "ON" -> Accion.ActivarAlarma(true)
                    else -> {
                        val hm = HORA.find(resto)
                        val h = hm?.groupValues?.get(1)?.toIntOrNull() ?: resto.trim().toIntOrNull()
                        val min = hm?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        if (h != null && h in 0..23 && min in 0..59) Accion.PonerAlarma(h, min) else null
                    }
                }
            }
            upper.startsWith("RECORDATORIO") -> {
                val cuando = resto.substringBefore('|').trim()
                val que = resto.substringAfter('|', "").trim().trim('"', '“', '”', '«', '»').take(140)
                val at = momento(cuando, ahora) ?: return null
                if (que.isBlank()) null else Accion.Recordarme(at, que)
            }
            upper.startsWith("TEMPORIZADOR") -> {
                val n = Regex("(\\d+(?:[.,]\\d+)?)").find(resto)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
                val segundos = n?.let { (it * 60).roundToInt() }
                if (segundos != null && segundos in 5..(24 * 3600)) Accion.Temporizador(segundos) else null
            }
            upper.startsWith("RECORDAR") -> {
                val dato = resto.substringAfter('|', resto).trim().take(200)
                if (dato.isBlank()) null else Accion.Guardar(dato)
            }
            upper.startsWith("OLVIDAR") -> {
                val dato = resto.substringAfter('|', resto).trim().take(200)
                if (dato.isBlank()) null else Accion.Olvidar(dato)
            }
            upper.startsWith("NOCHE") || upper.startsWith("BUENAS NOCHE") -> {
                val arg = (if (upper.startsWith("BUENAS")) resto.substringAfter(' ', "") else resto).trim()
                val r = arg.uppercase(Locale.ROOT)
                when {
                    "APAG" in r || "DESACTIV" in r || r == "OFF" -> Accion.ActivarNoches(false)
                    "ENCEND" in r || r.startsWith("ACTIV") || r == "ON" -> Accion.ActivarNoches(true)
                    else -> {
                        val hm = HORA.find(arg)
                        val h = hm?.groupValues?.get(1)?.toIntOrNull() ?: arg.toIntOrNull()
                        val min = hm?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        if (h != null && h in 0..23 && min in 0..59) Accion.Noches(h, min) else null
                    }
                }
            }
            upper.startsWith("SUEÑO") || upper.startsWith("SUENO") -> {
                val n = Regex("(\\d{1,2})").find(resto)?.groupValues?.get(1)?.toIntOrNull()
                if (n != null && n in Prefs.MIN_SUENO..Prefs.MAX_SUENO) Accion.HorasSueno(n) else null
            }
            else -> null
        }
    }

    /** "+20", "17:00" (hoy, o mañana si ya pasó) o "2026-12-31 17:00". Null si no tiene sentido. */
    internal fun momento(cuando: String, ahora: Calendar): Long? {
        val now = ahora.timeInMillis
        val at = MAS.find(cuando)?.let { now + it.groupValues[1].toLong() * 60_000L }
            ?: FECHA_HORA.find(cuando)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                if (h.toInt() !in 0..23 || mi.toInt() !in 0..59 || mo.toInt() !in 1..12 || d.toInt() !in 1..31) return null
                Calendar.getInstance().apply {
                    timeInMillis = now
                    set(y.toInt(), mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
            ?: HORA.find(cuando)?.let { m ->
                val h = m.groupValues[1].toInt()
                val mi = m.groupValues[2].toInt()
                if (h !in 0..23 || mi !in 0..59) return null
                val c = (ahora.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, h)
                    set(Calendar.MINUTE, mi)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (c.timeInMillis <= now) c.add(Calendar.DAY_OF_YEAR, 1)
                c.timeInMillis
            }
            ?: return null
        // Un minuto de margen hacia atrás (suena enseguida) y como mucho un año adelante.
        return at.takeIf { it > now - 60_000L && it < now + 366L * DIA }
    }

    /**
     * Hace en el teléfono lo que pidió la IA. Va en el hilo principal (el temporizador abre el reloj).
     * Devuelve una línea por acción para mostrarla debajo de la respuesta. Con [segundoPlano] (ya no
     * hay pantalla abierta) Android no deja abrir el reloj, así que el temporizador va como recordatorio.
     */
    fun ejecutar(context: Context, acciones: List<Accion>, segundoPlano: Boolean = false): List<String> {
        if (acciones.isEmpty()) return emptyList()
        val prefs = Prefs(context)
        return acciones.map { a ->
            try {
                when (a) {
                    is Accion.PonerAlarma -> {
                        prefs.hour = a.hora
                        prefs.minute = a.minuto
                        prefs.enabled = true
                        if (prefs.days == 0) prefs.days = Prefs.ALL_DAYS
                        val at = AlarmScheduler.schedule(context)
                        "Alarma a las ${Texto.hora(a.hora, a.minuto)}" + (at?.let { " · suena ${Texto.cuandoDia(it)}" } ?: "")
                    }
                    is Accion.ActivarAlarma -> {
                        prefs.enabled = a.activa
                        if (a.activa && prefs.days == 0) prefs.days = Prefs.ALL_DAYS
                        val at = AlarmScheduler.schedule(context)
                        if (!a.activa) {
                            "Alarma apagada"
                        } else {
                            "Alarma encendida" + (at?.let { " · suena ${Texto.cuandoDia(it)} a las ${Texto.hora(it)}" } ?: "")
                        }
                    }
                    is Accion.Recordarme -> {
                        Recordatorios.programar(context, a.cuando, a.texto)
                        "Recordatorio ${cuandoTexto(a.cuando, Calendar.getInstance())}: ${a.texto}"
                    }
                    is Accion.Temporizador -> temporizador(context, a.segundos, usarReloj = !segundoPlano)
                    is Accion.Guardar -> if (prefs.agregarMemoria(a.dato)) "Lo guardé en «Sobre ti»: ${a.dato}" else "Eso ya lo tenía guardado"
                    is Accion.Olvidar -> {
                        val n = prefs.olvidar(a.dato)
                        if (n > 0) "Lo olvidé: ${a.dato}" else "No encontré ese dato en «Sobre ti»"
                    }
                    is Accion.Noches -> {
                        prefs.nocheHour = a.hora
                        prefs.nocheMinute = a.minuto
                        prefs.nocheOn = true
                        Noche.programar(context)
                        "Buenas noches a las ${Texto.hora(a.hora, a.minuto)}"
                    }
                    is Accion.ActivarNoches -> {
                        prefs.nocheOn = a.activa
                        Noche.programar(context)
                        if (a.activa) "Buenas noches encendidas · a las ${Texto.hora(prefs.nocheHour, prefs.nocheMinute)}" else "Buenas noches apagadas"
                    }
                    is Accion.HorasSueno -> {
                        prefs.horasSueno = a.horas
                        "Horas de sueño: ${a.horas}"
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "No pude hacer $a", e)
                "No pude hacerlo: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** Usa el temporizador del reloj del teléfono; si no hay, un recordatorio hace las veces. */
    private fun temporizador(context: Context, segundos: Int, usarReloj: Boolean): String {
        val duracion = if (segundos % 60 == 0) Texto.cuenta(segundos / 60, "1 minuto", "minutos") else "$segundos segundos"
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, segundos)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val reloj = usarReloj && try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "El reloj no aceptó el temporizador", e)
            false
        }
        if (reloj) return "Temporizador de $duracion en el reloj"
        Recordatorios.programar(context, System.currentTimeMillis() + segundos * 1000L, "Se acabó el temporizador de $duracion")
        return "Temporizador de $duracion (te aviso con una notificación)"
    }

    // ---------------------------------------------------------------- Sin IA

    /**
     * Respuestas básicas con los datos del teléfono, para cuando no hay clave de IA o la IA no responde.
     * También entiende lo más común que se le pide: la alarma y el temporizador.
     */
    internal fun basica(
        nombre: String,
        coqueta: Boolean,
        alarma: String,
        ctx: Contexto,
        pregunta: String,
        conClave: Boolean,
        dormir: String = "",
    ): Pair<String, List<Accion>> {
        val q = normal(pregunta)
        val manana = "manana" in q && "de la manana" !in q
        alarmaPedida(q)?.let { (h, m) ->
            val dicho = if (coqueta) {
                "[playfully] Hecho, corazón: su alarma sonará a las ${Texto.hora(h, m)}. Ahí estaré."
            } else {
                "Hecho, $nombre: su alarma sonará a las ${Texto.hora(h, m)}."
            }
            return dicho to listOf(Accion.PonerAlarma(h, m))
        }
        temporizadorPedido(q)?.let { s ->
            return "Listo, $nombre: temporizador en marcha." to listOf(Accion.Temporizador(s))
        }
        nochesPedidas(q)?.let { a ->
            val dicho = when {
                a is Accion.Noches && coqueta ->
                    "[softly] Hecho, corazón: cada noche a las ${Texto.hora(a.hora, a.minuto)} paso a darle las buenas noches."
                a is Accion.Noches -> "Hecho, $nombre: cada noche a las ${Texto.hora(a.hora, a.minuto)} le daré las buenas noches."
                a is Accion.ActivarNoches && a.activa ->
                    if (coqueta) "[playfully] Hecho, corazón: desde hoy paso cada noche a darle las buenas noches." else "Hecho, $nombre: desde hoy le daré las buenas noches cada día."
                else -> if (coqueta) "[sighs] Está bien, corazón: ya no paso a darle las buenas noches." else "Entendido, $nombre: ya no le daré las buenas noches."
            }
            return dicho to listOf(a)
        }
        val texto = when {
            has(q, "que hora es", "la hora", "hora es") -> "Son las ${Texto.hora(ctx.ahora)}, $nombre."
            has(q, "que dia es", "que fecha", "fecha de hoy", "dia es hoy") ->
                "Hoy es ${Texto.fecha(ctx.ahora)} de ${ctx.ahora.get(Calendar.YEAR)}."
            has(q, "clima", "tiempo hace", "el tiempo", "llov", "lluvia", "temperatura", "frio", "calor", "paraguas", "grados") ->
                climaTexto(ctx.clima, manana)
            has(q, "mensaje", "me escrib", "whatsapp", "correo", "telegram", "chat") -> mensajesTexto(ctx)
            has(q, "alarma", "despert", "suena") -> "Su alarma $alarma"
            has(q, "recordatorio", "recuerd") -> recordatoriosTexto(ctx)
            has(q, "agenda", "que tengo", "tengo hoy", "tengo manana", "pendiente", "evento", "clase", "reunion", "calendario", "que hago") ->
                agendaTexto(ctx, manana)
            has(q, "gracias") -> if (coqueta) "[softly] Siempre a sus órdenes, corazón." else "Para servirle, $nombre."
            has(q, "buenas noches", "a dormir", "hora de dormir", "a que hora duermo", "a que hora me acuesto", "a que hora me duermo") -> {
                val sueno = dormir.ifBlank { "Mañana no tiene alarma, así que duerma lo que necesite." }
                if (coqueta) "[softly] Buenas noches, corazón. $sueno Que sueñe bonito." else "Buenas noches, $nombre. $sueno Que descanse."
            }
            has(q, "hola", "buenas", "buenos dias", "hey", "oye") ->
                if (coqueta) "[playfully] Hola, corazón. Aquí estoy, como siempre." else "Hola, $nombre. Aquí estoy."
            conClave ->
                "Mi cerebro con IA no respondió esta vez, así que solo puedo contarle la hora, el clima, su agenda, sus " +
                    "mensajes, su alarma y sus recordatorios. Inténtelo de nuevo en un rato."
            else ->
                "Sin mi cerebro con IA solo puedo contarle la hora, el clima, su agenda, sus mensajes, su alarma y sus " +
                    "recordatorios. Para conversar de todo, pegue la clave gratis de Gemini en la app, en «Cerebro con IA»."
        }
        return texto to emptyList()
    }

    /** En minúsculas, sin tildes ni signos: para comparar lo que se dice sin importar cómo se escribió. */
    internal fun normal(s: String): String =
        Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            // Las horas quedan como 6:30 aunque se escriban 6.30 o 6h30.
            .replace(Regex("(\\d)\\s*[.:h]\\s*(\\d{2})\\b"), "$1:$2")
            .replace(Regex("[¿?¡!.,;\"“”«»()]"), " ")
            .replace(Regex("(?<!\\d):|:(?!\\d)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private val VACIAS = setOf(
        "que", "los", "las", "del", "con", "por", "para", "una", "uno", "unos", "unas", "sus", "esta", "este",
        "eso", "esa", "ese", "mis", "tus", "como", "pero", "muy", "mas", "tiene", "tengo", "son", "fue",
    )

    private fun palabras(s: String): Set<String> = normal(s).split(' ').filter { it.length >= 3 && it !in VACIAS }.toSet()

    /** true si dos datos hablan de lo mismo: uno contiene al otro o comparten casi todas sus palabras. */
    internal fun parecidos(a: String, b: String): Boolean {
        val na = normal(a)
        val nb = normal(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb || na.contains(nb) || nb.contains(na)) return true
        val pa = palabras(a)
        val pb = palabras(b)
        if (pa.isEmpty() || pb.isEmpty()) return false
        val comunes = pa.intersect(pb).size
        return comunes >= 2 && comunes * 10 >= minOf(pa.size, pb.size) * 7
    }

    /**
     * La lista de datos con [dato] agregado, o null si ya estaba. Si el dato nuevo completa a uno viejo
     * ("estudia en Tecsup" → "estudia software en Tecsup, de noche"), el viejo se reemplaza.
     */
    internal fun conMemoria(memorias: List<String>, dato: String): List<String>? {
        val limpio = dato.trim().trimEnd('.').trim().take(200)
        if (limpio.isEmpty()) return null
        val nuevo = normal(limpio)
        if (memorias.any { normal(it) == nuevo }) return null
        val quedan = memorias.filterNot { val viejo = normal(it); viejo.isNotEmpty() && nuevo.contains(viejo) }
        return (quedan + limpio).takeLast(Prefs.MAX_MEMORIAS)
    }

    private fun has(q: String, vararg words: String): Boolean = words.any { it in q }

    private val PIDE_ALARMA = Regex(
        "(despiertame|despiertenme|levantame|pon(?:me|er)? (?:la |mi )?alarma|programa (?:la |mi )?alarma|" +
            "cambia (?:la |mi )?alarma|alarma para)\\D{0,25}(\\d{1,2})(?:(?::| y | )(\\d{2}|media|cuarto))?" +
            "(?: ?(am|pm|de la manana|de la tarde|de la noche))?",
    )

    /** "despiértame a las 6:30", "pon la alarma a las 7 y media", "alarma para las 5 de la mañana". */
    internal fun alarmaPedida(q: String): Pair<Int, Int>? {
        val m = PIDE_ALARMA.find(q) ?: return null
        var h = m.groupValues[2].toIntOrNull() ?: return null
        val min = when (val x = m.groupValues[3]) {
            "" -> 0
            "media" -> 30
            "cuarto" -> 15
            else -> x.toIntOrNull() ?: return null
        }
        val tarde = m.groupValues[4].let { it == "pm" || it == "de la tarde" || it == "de la noche" }
        if (tarde && h in 1..11) h += 12
        if (m.groupValues[4] == "am" && h == 12) h = 0
        return if (h in 0..23 && min in 0..59) h to min else null
    }

    private val NOCHES_HORA = Regex(
        "\\b(activa|activame|enciende|prende|pon|ponme|programa|dame|cambia|mueve)\\b\\D{0,20}buenas noches\\D{0,15}?" +
            "(\\d{1,2})(?:(?::| y )(\\d{2}|media|cuarto))?(?: ?(am|pm|de la manana|de la tarde|de la noche))?",
    )
    private val NOCHES_ON = Regex("\\b(activa|activame|enciende|prende)\\b\\D{0,20}buenas noches")
    private val NOCHES_OFF = Regex("\\b(apaga|apagame|desactiva|quita|cancela)\\b\\D{0,20}buenas noches|\\bya no\\b.{0,25}buenas noches")

    /**
     * "dame las buenas noches a las 10:30" (sin aclarar, de la noche: 22:30), "activa mis buenas noches" o
     * "apaga las buenas noches". null si no pide nada de eso (un simple "buenas noches" es un saludo).
     */
    internal fun nochesPedidas(q: String): Accion? {
        if (NOCHES_OFF.containsMatchIn(q)) return Accion.ActivarNoches(false)
        val m = NOCHES_HORA.find(q) ?: return if (NOCHES_ON.containsMatchIn(q)) Accion.ActivarNoches(true) else null
        var h = m.groupValues[2].toIntOrNull() ?: return null
        val min = when (val x = m.groupValues[3]) {
            "" -> 0
            "media" -> 30
            "cuarto" -> 15
            else -> x.toIntOrNull() ?: return null
        }
        when (m.groupValues[4]) {
            "am", "de la manana" -> if (h == 12) h = 0
            "pm", "de la tarde", "de la noche" -> if (h in 1..11) h += 12
            // Sin aclarar: de 6 a 11 es de la noche; las 12, medianoche; de 0 a 5, de madrugada.
            else -> if (h in 6..11) h += 12 else if (h == 12) h = 0
        }
        return if (h in 0..23 && min in 0..59) Accion.Noches(h, min) else null
    }

    private val PIDE_TEMPORIZADOR = Regex("(temporizador|timer|cronometro)\\D{0,20}(\\d{1,3})\\s*(seg|min|hora)?")

    internal fun temporizadorPedido(q: String): Int? {
        val m = PIDE_TEMPORIZADOR.find(q) ?: return null
        val n = m.groupValues[2].toIntOrNull() ?: return null
        val s = when (m.groupValues[3]) {
            "seg" -> n
            "hora" -> n * 3600
            else -> n * 60
        }
        return s.takeIf { it in 5..(24 * 3600) }
    }

    private fun climaTexto(w: Clima?, manana: Boolean): String {
        if (w == null) return "No pude consultar el clima; revise su conexión o la ciudad en la app."
        val m = w.manana
        if (manana && m != null) {
            return "Mañana en ${w.lugar} se espera ${Weather.describe(m.codigo)}" +
                (if (m.max != null && m.min != null) ", con máxima de ${m.max.roundToInt()} y mínima de ${m.min.roundToInt()} grados" else "") +
                (m.lluvia?.let { if (it >= 30) ". Probabilidad de lluvia: $it por ciento" else "" } ?: "") + "."
        }
        val sb = StringBuilder("En ${w.lugar}")
        val now = w.ahora
        if (now != null) sb.append(" hay ${Texto.grados(now)} y ${Weather.describe(w.codigoAhora)}") else sb.append(" hay ${Weather.describe(w.codigoAhora)}")
        if (w.max != null && w.min != null) sb.append(". Hoy, máxima de ${w.max.roundToInt()} y mínima de ${w.min.roundToInt()}")
        sb.append('.')
        Weather.advice(w)?.let { sb.append(' ').append(it) }
        return sb.toString()
    }

    private fun agendaTexto(ctx: Contexto, manana: Boolean): String {
        val eventos = ctx.eventos ?: return "No tengo acceso a su calendario; puede dármelo desde la app."
        val objetivo = Texto.ymd(if (manana) diaMas(ctx.ahora, 1) else ctx.ahora)
        val hoy = Texto.ymd(ctx.ahora)
        val delDia = eventos.filter { e ->
            val d = CalendarSource.ymdDe(e)
            if (manana) d == objetivo else d <= hoy
        }
        val cuando = if (manana) "Mañana" else "Hoy"
        if (delDia.isEmpty()) return "$cuando no tiene compromisos en el calendario."
        val items = delDia.take(6).map { e ->
            if (e.allDay) "todo el día, ${e.title}" else "a ${Texto.lasHora(Texto.calendar(e.begin).get(Calendar.HOUR_OF_DAY), Texto.calendar(e.begin).get(Calendar.MINUTE))}, ${e.title}"
        }
        val mas = delDia.size - items.size
        return "$cuando tiene ${Texto.cuenta(delDia.size, "un compromiso", "compromisos")}: ${Texto.lista(items)}" +
            (if (mas > 0) ", y $mas más" else "") + "."
    }

    private fun mensajesTexto(ctx: Contexto): String {
        if (!ctx.mensajesSoportados) return "Esta versión de la app no lee mensajes; la versión completa sí."
        if (!ctx.lectorActivo && ctx.mensajes.isEmpty()) return "Todavía no me dio acceso a sus notificaciones, así que no sé quién le escribió."
        if (ctx.mensajes.isEmpty()) return "No recibió mensajes en las últimas 24 horas."
        val porApp = ctx.mensajes.groupBy { it.app }.entries.sortedByDescending { it.value.size }.take(3).map { (app, list) ->
            val quienes = list.groupBy { it.title }.entries.sortedByDescending { it.value.size }.take(3).map { it.key }
            "en $app, de ${Texto.lista(quienes)}"
        }
        return "Recibió ${Texto.cuenta(ctx.mensajes.size, "un mensaje", "mensajes")} en las últimas 24 horas: ${Texto.lista(porApp)}."
    }

    private fun recordatoriosTexto(ctx: Contexto): String {
        if (ctx.recordatorios.isEmpty()) return "No tiene recordatorios pendientes."
        val items = ctx.recordatorios.take(4).map { "${cuandoTexto(it.cuando, ctx.ahora)}, ${it.texto}" }
        return "Tiene ${Texto.cuenta(ctx.recordatorios.size, "un recordatorio", "recordatorios")}: ${Texto.lista(items)}."
    }
}
