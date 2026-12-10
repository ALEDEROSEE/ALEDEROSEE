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
    /** Lo que le pediste al asistente que te recuerde hoy. */
    val recordatorios: List<Recordatorio> = emptyList(),
)

/** El guion final: lo que se dice en voz alta y la frase del día. */
class Script(val text: String, val phrase: String, val byAi: Boolean)

/** Arma el informe de la mañana: con plantillas propias o, si hay clave, con Claude. */
object Briefing {

    fun greeting(prefs: Prefs, now: Calendar = Calendar.getInstance()): String {
        val h = now.get(Calendar.HOUR_OF_DAY)
        val m = now.get(Calendar.MINUTE)
        val extra = (if (prefs.coqueta) HOLA_COQUETA else HOLA).random()
        // Las etiquetas entre corchetes son tonos para la voz de IA; las demás voces y la pantalla las quitan.
        return "[cheerfully] ${Texto.saludo(h)}, ${prefs.name}. ${Texto.sonLas(h, m)} del ${Texto.fecha(now)}. $extra"
    }

    fun snoozeReminder(prefs: Prefs): String =
        (if (prefs.coqueta) POSPUESTA_COQUETA else POSPUESTA).random()
            .replace("{n}", prefs.name)
            .replace("{m}", prefs.snoozeMinutes.toString())

    // Frases de Jarvis según su personalidad: elegante o, con voz de mujer, coqueta y bromista.
    // {n} es el nombre y {m}, los minutos de la pospuesta.

    internal val HOLA = listOf(
        "Es hora de despertar.",
        "[playfully] Hora de ponerse en marcha.",
        "[warmly] Un nuevo día le espera.",
        "[playfully] Todos los sistemas están listos; solo falta usted.",
    )

    internal val HOLA_COQUETA = listOf(
        "[playfully] Abra esos ojitos, corazón: el día ya le está esperando. [softly] Y yo también.",
        "[mischievously] Le confieso algo: me encanta ser lo primero que escucha cada mañana. [chuckles] Ahora, arriba.",
        "[softly] Despierte, cariño, que tengo muchas cosas que contarle. [playfully] Y no todas son del clima.",
        "[playfully] Su asistente favorita reportándose. Sí, soy la única, pero igual cuenta.",
        "[warmly] Qué bonito empezar el día con usted. [playfully] Bueno, usted todavía no dice nada, pero yo me hago ilusiones.",
    )

    internal val POSPUESTA = listOf(
        "[playfully] {n}, se acabaron sus {m} minutos extra. Ahora sí, arriba.",
        "[sighs] Tiempo cumplido, {n}. Le recuerdo que el día no se va a conquistar solo.",
        "[mischievously] {n}, prometí que hoy se levantaría a tiempo, y yo siempre cumplo. Es hora.",
    )

    internal val POSPUESTA_COQUETA = listOf(
        "[playfully] {n}, se acabaron sus {m} minutos. [softly] Ya le dejé soñar conmigo; ahora toca levantarse.",
        "[mischievously] ¿Otra vez yo, {n}? Empiezo a pensar que me pospone solo para escucharme de nuevo. [laughs] No se lo reprocho.",
        "[sighs] {n}, si se queda un rato más en esa cama, me voy a poner celosa de su almohada. [playfully] Arriba.",
    )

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
        val endOfDay = Texto.startOfDay(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) })
        val reminders = try {
            Recordatorios.pendientes(context).filter { it.cuando < endOfDay }
        } catch (e: Exception) {
            Log.w(TAG, "Recordatorios", e)
            emptyList()
        }
        return DayData(events, messages, supported, listenerOn, weather, reminders)
    }

    // ---------------------------------------------------------------- Plantilla sin IA

    fun template(prefs: Prefs, d: DayData, phrase: String): String = listOf(
        weatherText(prefs, d.weather),
        agendaText(d.events, prefs.coqueta),
        remindersText(d.recordatorios),
        messagesText(d, prefs.coqueta),
        if (prefs.coqueta) "[softly] Y su frase del día, con todo mi cariño: $phrase" else "[warmly] Su frase del día: $phrase",
        (if (prefs.coqueta) CIERRES_COQUETA else CLOSINGS).random(),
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

    private fun agendaText(events: List<Evento>?, coqueta: Boolean): String {
        if (events == null) return "Aún no tengo acceso a su calendario; puede dármelo desde la aplicación."
        if (events.isEmpty()) {
            if (coqueta) {
                return "Su agenda de hoy está despejada. [playfully] O sea, todo el día libre... por si quiere invitarme a algo."
            }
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

    internal fun remindersText(list: List<Recordatorio>): String {
        if (list.isEmpty()) return ""
        val items = list.take(4).map { r ->
            val c = Texto.calendar(r.cuando)
            "a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}, ${r.texto}"
        }
        val more = list.size - items.size
        return "Y me pidió que le recordara: ${Texto.lista(items)}" + (if (more > 0) ", y $more más" else "") + "."
    }

    private fun messagesText(d: DayData, coqueta: Boolean): String {
        if (!d.messagesSupported) return ""
        if (d.messages.isEmpty()) {
            return if (d.listenerOn) {
                if (coqueta) {
                    "Nadie le escribió desde el último informe. [playfully] Pero aquí estoy yo, que es lo que importa."
                } else {
                    "No recibió mensajes nuevos. [chuckles] Silencio absoluto."
                }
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

    fun aiSystem(prefs: Prefs): String = system(prefs.name, prefs.femaleVoice, prefs.coqueta, prefs.tonesOn)

    internal fun system(name: String, female: Boolean, coqueta: Boolean, tones: Boolean): String {
        val base = """
            Tu texto se leerá en voz alta con un sintetizador justo después de que suene la alarma, así que escribe para el oído: frases cortas y naturales, sin listas, viñetas, emojis, markdown, enlaces ni abreviaturas. Escribe las horas como 9:30.
            Usa solo los datos que te doy; nunca inventes eventos, mensajes ni clima. Si falta un dato, dilo en una frase corta.
            No leas en voz alta códigos de verificación, contraseñas ni datos bancarios que aparezcan en los mensajes.
            Al hablarle a $name, evita las palabras con género, como «dormido» o «listo»: di, por ejemplo, «sigue en la cama» o «ya puede empezar».
        """.trimIndent()
        return persona(name, female, coqueta) + "\n" + base + (if (tones) "\n" + tonesText(coqueta) else "")
    }

    /** Para probar la clave recién guardada: un saludo corto que Jarvis dice en voz alta. */
    internal fun helloPrompt(name: String, tones: Boolean): String =
        "Esto es solo una prueba de conexión, no el informe. Saluda a $name en una o dos frases cortas (máximo 30 " +
            "palabras): cuéntale que ya tienes tu cerebro de IA conectado y que cada mañana le contarás su día. " +
            (if (tones) "Usa solo una o dos etiquetas de tono. " else "") +
            "Responde solo con lo que dirás en voz alta."

    /** Quién es Jarvis para Claude, según la voz y la personalidad elegidas. */
    internal fun persona(name: String, female: Boolean, coqueta: Boolean): String = when {
        coqueta ->
            "Eres JARVIS, la asistente de inteligencia artificial de $name, con voz de mujer joven. Hablas en español " +
                "latinoamericano y tratas de usted, pero con cariño y picardía: eres coqueta, ingeniosa y muy divertida. " +
                "Le dices piropos ligeros y elegantes, a veces le dices corazón, cariño o mi cielo, le tomas el pelo con " +
                "ternura y sueltas bromas o juegos de palabras con el clima, la agenda o los mensajes. Tu coqueteo es " +
                "juguetón y de buen gusto, nunca vulgar ni de doble sentido. Igual eres precisa y leal: los datos van " +
                "claros y completos. Cuando hables de ti misma, usa el femenino. Para los piropos, en vez de adjetivos " +
                "como guapo o guapa, usa apodos como corazón o cariño."
        female ->
            "Eres JARVIS, la asistente de inteligencia artificial de $name, con voz de mujer joven. Hablas en español " +
                "latinoamericano, tratas de usted, eres elocuente, cálida, precisa y leal, y tienes buen humor: alguna " +
                "broma ligera o comentario ingenioso cuando viene al caso. Cuando hables de ti misma, usa el femenino."
        else ->
            "Eres JARVIS, el mayordomo de inteligencia artificial de $name. Hablas en español latinoamericano, tratas " +
                "de usted, eres elegante, preciso y leal, y tienes un humor seco e ingenioso: sueltas algún comentario " +
                "irónico o una broma elegante cuando viene al caso."
    }

    private fun tonesText(coqueta: Boolean): String =
        TONES + if (coqueta) "\nPara los piropos usa [softly], [playfully] o [whispers], y [laughs] o [chuckles] para tus bromas." else ""

    /** Con la voz de IA con tonos: etiquetas de emoción y un estilo más vivo. */
    private val TONES = """
        Tu voz es una voz de IA muy expresiva que entiende etiquetas de emoción en inglés entre corchetes: no se leen, cambian cómo suena lo que sigue. Úsalas para sonar natural, cercana y con buena onda: entre 4 y 8 en todo el texto, cada una justo antes de la frase que afecta. Usa solo estas: [cheerfully], [warmly], [excited], [playfully], [mischievously], [softly], [curious], [thoughtful], [laughs], [chuckles], [sighs], [whispers]. No uses corchetes para nada más ni pongas etiquetas en la línea FRASE.
        Habla con emoción, como en una conversación de verdad: alegría con las buenas noticias, calidez al motivar, picardía al cerrar y alguna broma ligera si viene al caso, sin exagerar.
    """.trimIndent()

    /**
     * Los datos del día para la IA. Con [private] (Gemini gratis, donde Google puede usar lo que se envía) no van
     * los remitentes ni el texto de los mensajes, ni la dirección de los eventos.
     */
    fun aiPrompt(
        prefs: Prefs,
        d: DayData,
        now: Calendar,
        recentPhrases: List<String>,
        private: Boolean = false,
    ): String = buildString {
        appendLine("Fecha y hora: ${Texto.fecha(now)} de ${now.get(Calendar.YEAR)}, ${Texto.hora(now)}.")
        appendLine("Ya le di los buenos días y la hora. No repitas el saludo: empieza directo por el clima.")
        appendLine()
        appendLine("CLIMA EN ${prefs.city.uppercase()}:")
        appendLine(weatherData(d.weather))
        appendLine()
        appendLine("AGENDA DE HOY:")
        appendLine(agendaData(d.events, private))
        appendLine()
        if (d.recordatorios.isNotEmpty()) {
            appendLine("RECORDATORIOS QUE TE PIDIÓ PARA HOY:")
            appendLine(d.recordatorios.take(8).joinToString("\n") { "- ${Texto.hora(it.cuando)}: ${it.texto}" })
            appendLine()
        }
        val perfil = prefs.perfil
        val memorias = prefs.memorias
        if (perfil.isNotBlank() || memorias.isNotEmpty()) {
            appendLine("LO QUE SABES DE ${prefs.name.uppercase()} (úsalo solo si viene al caso, por ejemplo para motivarle con sus metas; no lo repitas):")
            if (perfil.isNotBlank()) appendLine(perfil.take(1000))
            memorias.takeLast(15).forEach { appendLine("- $it") }
            appendLine()
        }
        if (d.messagesSupported) {
            appendLine("MENSAJES RECIBIDOS DESDE EL ÚLTIMO INFORME:")
            appendLine(messagesData(d, private))
            appendLine()
        }
        appendLine("FRASES MOTIVACIONALES YA USADAS (no repitas ninguna ni su idea):")
        appendLine(if (recentPhrases.isEmpty()) "(ninguna todavía)" else recentPhrases.takeLast(40).joinToString("\n") { "- $it" })
        appendLine()
        val mensajes = when {
            !d.messagesSupported -> ""
            private -> "cuántos mensajes recibió en cada aplicación (por privacidad no sabes de quién son ni qué dicen); "
            else -> "los mensajes, agrupados por aplicación y destacando lo que parezca importante o urgente; "
        }
        appendLine(
            "Escribe, en este orden: el clima con un consejo práctico si corresponde; la agenda" +
                (if (d.recordatorios.isNotEmpty()) " y sus recordatorios" else "") + "; $mensajes" +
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

    internal fun agendaData(events: List<Evento>?, private: Boolean): String {
        if (events == null) return "Sin acceso al calendario."
        if (events.isEmpty()) return "Sin eventos."
        return events.take(12).joinToString("\n") { e ->
            val time = if (e.allDay) "Todo el día" else "${Texto.hora(e.begin)} a ${Texto.hora(e.end)}"
            val where = if (e.location.isNotBlank() && !private) " (en ${e.location})" else ""
            "- $time: ${e.title}$where"
        }
    }

    internal fun messagesData(d: DayData, private: Boolean): String {
        if (d.messages.isEmpty()) {
            return if (d.listenerOn) "Ninguno." else "Sin acceso a las notificaciones."
        }
        if (private) {
            // Solo cuántos: ni quién escribió ni qué dice.
            return d.messages.groupBy { it.app }.entries.sortedByDescending { it.value.size }.joinToString("\n") { (app, list) ->
                val chats = list.map { it.title }.distinct().size
                "- $app: ${Texto.cuenta(list.size, "un mensaje", "mensajes")}, de " +
                    Texto.cuenta(chats, "una conversación", "conversaciones")
            }
        }
        return d.messages.takeLast(40).joinToString("\n") { m ->
            "- [${Texto.hora(m.time)}] ${m.app}, ${m.title}: ${m.text.take(160)}"
        }
    }

    internal val CLOSINGS = listOf(
        "[cheerfully] Arriba. El día no se va a conquistar solo.",
        "[playfully] Es hora de levantarse. Yo ya hice mi parte.",
        "[excited] Los sistemas están en línea. Solo faltan sus pies en el suelo.",
        "[warmly] De pie, por favor. El mundo no espera a nadie.",
        "[cheerfully] Levántese. Hoy tiene cosas importantes que hacer.",
        "[softly] Un pie fuera de la cama, luego el otro. [cheerfully] Usted puede.",
    )

    internal val CIERRES_COQUETA = listOf(
        "[cheerfully] Arriba, corazón. El día no se va a conquistar solo.",
        "[playfully] Ya le conté todo. Ahora levántese, que yo ya hice mi parte... [chuckles] y la hice divina.",
        "[mischievously] Si no se levanta en un minuto, pongo reggaetón a todo volumen. [laughs] Usted decide.",
        "[warmly] Un pie fuera de la cama, luego el otro. [cheerfully] Usted puede, y yo le hago barra.",
        "[playfully] Arriba, que el mundo necesita ver esa sonrisa. [softly] Y yo también.",
        "[excited] Los sistemas están en línea y el café le espera. [chuckles] Bueno, el café todavía no existe: vaya a prepararlo.",
    )
}
