package com.alederosee.jarvis

import android.content.Context
import android.util.Log
import java.util.Calendar
import kotlin.math.roundToInt

/** Todo lo que Jarvis sabe de tu día. */
class DayData(
    val events: List<Evento>?,
    val messages: List<Mensaje>,
    /** false en la versión estándar, que no lee mensajes. */
    val messagesSupported: Boolean,
    val listenerOn: Boolean,
    val weather: Clima?,
)

/** El guion final: lo que se dice en voz alta y la frase del día. */
class Script(val text: String, val phrase: String, val byAi: Boolean)

/** Arma el informe de la mañana: con plantillas propias o, si hay clave, con Claude. */
object Briefing {

    fun greeting(prefs: Prefs, now: Calendar = Calendar.getInstance()): String {
        val h = now.get(Calendar.HOUR_OF_DAY)
        val m = now.get(Calendar.MINUTE)
        val extra = listOf(
            "Es hora de despertar.",
            "[playfully] Hora de ponerse en marcha.",
            "[warmly] Un nuevo día lo espera.",
            "[playfully] Todos los sistemas están listos; solo falta usted.",
        ).random()
        // Las etiquetas entre corchetes son tonos para la voz de IA; las demás voces y la pantalla las quitan.
        return "[cheerfully] ${Texto.saludo(h)}, ${prefs.name}. ${Texto.sonLas(h, m)} del ${Texto.fecha(now)}. $extra"
    }

    fun snoozeReminder(prefs: Prefs): String = listOf(
        "[playfully] ${prefs.name}, se acabaron sus ${prefs.snoozeMinutes} minutos extra. Ahora sí, arriba.",
        "[sighs] Tiempo cumplido, ${prefs.name}. Le recuerdo que el día no se va a conquistar solo.",
        "[mischievously] ${prefs.name}, prometí despertarlo y yo siempre cumplo. Es hora de levantarse.",
    ).random()

    /** Junta agenda, mensajes y clima. Se ejecuta en un hilo de fondo. */
    fun gather(context: Context, prefs: Prefs, messagesSince: Long): DayData {
        val events = try {
            CalendarSource.today(context)
        } catch (e: Exception) {
            Log.w(TAG, "Calendario", e)
            emptyList()
        }
        val supported = MessageStore.isSupported(context)
        val listenerOn = supported && MessageStore.isListenerEnabled(context)
        val messages = if (supported) MessageStore.since(context, messagesSince) else emptyList()
        var weather: Clima? = null
        // Al despertar el teléfono la red puede tardar unos segundos en volver.
        for (attempt in 0 until 3) {
            weather = try {
                Weather.fetch(prefs)
            } catch (e: Exception) {
                Log.w(TAG, "Clima (intento ${attempt + 1})", e)
                null
            }
            if (weather != null || prefs.city.isBlank()) break
            Thread.sleep(2_000L)
        }
        return DayData(events, messages, supported, listenerOn, weather)
    }

    // ---------------------------------------------------------------- Plantilla sin IA

    fun template(prefs: Prefs, d: DayData, phrase: String): String = listOf(
        weatherText(prefs, d.weather),
        agendaText(d.events),
        messagesText(d),
        "[warmly] Su frase del día: $phrase",
        CLOSINGS.random(),
    ).filter { it.isNotBlank() }.joinToString(" ")

    private fun weatherText(prefs: Prefs, w: Clima?): String {
        if (w == null) {
            return if (prefs.city.isBlank()) "" else "No pude consultar el clima de ${prefs.city}; parece que aún no hay conexión."
        }
        val sb = StringBuilder("En ${w.lugar}")
        val now = w.ahora
        if (now != null) sb.append(" hay ${Texto.grados(now)} y ${Weather.describe(w.codigoAhora)}") else sb.append(" amanece con ${Weather.describe(w.codigoAhora)}")
        val max = w.max
        val min = w.min
        if (max != null && min != null) {
            sb.append(". Para hoy se espera ${Weather.describe(w.codigoDia)}, con máxima de ${max.roundToInt()} y mínima de ${min.roundToInt()}")
        }
        sb.append('.')
        Weather.advice(w)?.let { sb.append(' ').append(it) }
        return sb.toString()
    }

    private fun agendaText(events: List<Evento>?): String {
        if (events == null) return "Aún no tengo acceso a su calendario; puede dármelo desde la aplicación."
        if (events.isEmpty()) {
            return listOf(
                "Su agenda de hoy está despejada.",
                "No tiene compromisos en el calendario. [playfully] Un lienzo en blanco.",
            ).random()
        }
        val timed = events.filter { !it.allDay }.take(5).map {
            val c = Texto.calendar(it.begin)
            "a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}, ${it.title}"
        }
        val allDay = events.filter { it.allDay }.take(3).map { "todo el día, ${it.title}" }
        val items = timed + allDay
        val more = events.size - items.size
        return "Hoy tiene ${Texto.cuenta(events.size, "un compromiso", "compromisos")}: " +
            Texto.lista(items) + (if (more > 0) ", y $more más" else "") + "."
    }

    private fun messagesText(d: DayData): String {
        if (!d.messagesSupported) return ""
        if (d.messages.isEmpty()) {
            return if (d.listenerOn) {
                "No recibió mensajes nuevos. [chuckles] Silencio absoluto."
            } else {
                "Todavía no me dio acceso a sus notificaciones, así que no sé quién le escribió."
            }
        }
        val sb = StringBuilder("Recibió ${Texto.cuenta(d.messages.size, "un mensaje", "mensajes")}.")
        d.messages.groupBy { it.app }.entries.sortedByDescending { it.value.size }.take(4).forEach { (app, list) ->
            val bySender = list.groupBy { it.title }.entries.sortedByDescending { it.value.size }
            val who = bySender.take(3).map { (sender, items) ->
                if (items.size > 1) "${items.size} de $sender" else "uno de $sender"
            }
            val others = bySender.size - who.size
            sb.append(" En $app: ").append(Texto.lista(who))
            if (others > 0) sb.append(", y ${Texto.cuenta(others, "otra conversación", "conversaciones más")}")
            sb.append('.')
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- Con Claude

    fun aiSystem(prefs: Prefs): String {
        val persona = if (prefs.femaleVoice) {
            "Eres JARVIS, la asistente de inteligencia artificial de ${prefs.name}, con voz de mujer joven. " +
                "Hablas en español latinoamericano, tratas de usted, eres elocuente, cálida, precisa y leal, " +
                "con un humor ligero y sutil. Cuando hables de ti misma, usa el femenino."
        } else {
            "Eres JARVIS, el mayordomo de inteligencia artificial de ${prefs.name}. Hablas en español " +
                "latinoamericano, tratas de usted, eres elegante, preciso, leal y tienes un humor seco y sutil."
        }
        val base = """
            Tu texto se leerá en voz alta con un sintetizador justo después de que suene la alarma, así que escribe para el oído: frases cortas y naturales, sin listas, viñetas, emojis, markdown, enlaces ni abreviaturas. Escribe las horas como 9:30.
            Usa solo los datos que te doy; nunca inventes eventos, mensajes ni clima. Si falta un dato, dilo en una frase corta.
            No leas en voz alta códigos de verificación, contraseñas ni datos bancarios que aparezcan en los mensajes.
        """.trimIndent()
        return persona + "\n" + base + (if (prefs.tonesOn) "\n" + TONES else "")
    }

    /** Con la voz de IA con tonos: etiquetas de emoción y un estilo más vivo. */
    private val TONES = """
        Tu voz es una voz de IA muy expresiva que entiende etiquetas de emoción en inglés entre corchetes: no se leen, cambian cómo suena lo que sigue. Úsalas para sonar natural, cercana y con buena onda: entre 4 y 8 en todo el texto, cada una justo antes de la frase que afecta. Usa solo estas: [cheerfully], [warmly], [excited], [playfully], [mischievously], [softly], [curious], [thoughtful], [laughs], [chuckles], [sighs], [whispers]. No uses corchetes para nada más ni pongas etiquetas en la línea FRASE.
        Habla con emoción, como en una conversación de verdad: alegría con las buenas noticias, calidez al motivar, picardía al cerrar y alguna broma ligera si viene al caso, sin exagerar.
    """.trimIndent()

    fun aiPrompt(prefs: Prefs, d: DayData, now: Calendar, recentPhrases: List<String>): String = buildString {
        appendLine("Fecha y hora: ${Texto.fecha(now)} de ${now.get(Calendar.YEAR)}, ${Texto.hora(now)}.")
        appendLine("Ya lo saludé y le dije la hora. No repitas el saludo: empieza directo por el clima.")
        appendLine()
        appendLine("CLIMA EN ${prefs.city.uppercase()}:")
        appendLine(weatherData(d.weather))
        appendLine()
        appendLine("AGENDA DE HOY:")
        appendLine(agendaData(d.events))
        appendLine()
        if (d.messagesSupported) {
            appendLine("MENSAJES RECIBIDOS DESDE EL ÚLTIMO INFORME:")
            appendLine(messagesData(d))
            appendLine()
        }
        appendLine("FRASES MOTIVACIONALES YA USADAS (no repitas ninguna ni su idea):")
        appendLine(if (recentPhrases.isEmpty()) "(ninguna todavía)" else recentPhrases.takeLast(40).joinToString("\n") { "- $it" })
        appendLine()
        val mensajes = if (d.messagesSupported) {
            "los mensajes, agrupados por aplicación y destacando lo que parezca importante o urgente; "
        } else {
            ""
        }
        appendLine(
            "Escribe, en este orden: el clima con un consejo práctico si corresponde; la agenda; $mensajes" +
                "una frase motivacional nueva y original; y un cierre breve para que se levante. " +
                "Máximo 170 palabras en total.",
        )
        appendLine()
        appendLine("Responde exactamente con este formato:")
        appendLine("FRASE: <solo la frase motivacional nueva, sin etiquetas>")
        appendLine("---")
        append("<todo lo que dirás en voz alta, incluida la frase>")
    }

    private fun weatherData(w: Clima?): String {
        if (w == null) return "No disponible (sin conexión o ciudad no encontrada)."
        val parts = mutableListOf<String>()
        w.ahora?.let { parts += "Ahora: ${it.roundToInt()} °C, ${Weather.describe(w.codigoAhora)}." }
        parts += "Pronóstico del día: ${Weather.describe(w.codigoDia)}."
        w.max?.let { parts += "Máxima ${it.roundToInt()} °C." }
        w.min?.let { parts += "Mínima ${it.roundToInt()} °C." }
        w.lluvia?.let { parts += "Probabilidad de lluvia: $it %." }
        w.uv?.let { parts += "Índice UV máximo: ${it.roundToInt()}." }
        return parts.joinToString(" ")
    }

    private fun agendaData(events: List<Evento>?): String {
        if (events == null) return "Sin acceso al calendario."
        if (events.isEmpty()) return "Sin eventos."
        return events.take(12).joinToString("\n") { e ->
            val time = if (e.allDay) "Todo el día" else "${Texto.hora(e.begin)} a ${Texto.hora(e.end)}"
            val where = if (e.location.isNotBlank()) " (en ${e.location})" else ""
            "- $time: ${e.title}$where"
        }
    }

    private fun messagesData(d: DayData): String {
        if (d.messages.isEmpty()) {
            return if (d.listenerOn) "Ninguno." else "Sin acceso a las notificaciones."
        }
        return d.messages.takeLast(40).joinToString("\n") { m ->
            "- [${Texto.hora(m.time)}] ${m.app}, ${m.title}: ${m.text.take(160)}"
        }
    }

    private val CLOSINGS = listOf(
        "[cheerfully] Arriba. El día no se va a conquistar solo.",
        "[playfully] Es hora de levantarse. Yo ya hice mi parte.",
        "[excited] Los sistemas están en línea. Solo faltan sus pies en el suelo.",
        "[warmly] De pie, por favor. El mundo no espera a nadie.",
        "[cheerfully] Levántese. Hoy tiene cosas importantes que hacer.",
        "[softly] Un pie fuera de la cama, luego el otro. [cheerfully] Usted puede.",
    )
}
