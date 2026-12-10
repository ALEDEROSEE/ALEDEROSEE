package com.alederosee.jarvis

import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

const val TAG = "Jarvis"

/** Ayudas para armar frases en español que suenen naturales en voz alta. */
object Texto {
    private val DIAS = arrayOf("domingo", "lunes", "martes", "miércoles", "jueves", "viernes", "sábado")
    private val MESES = arrayOf(
        "enero", "febrero", "marzo", "abril", "mayo", "junio",
        "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre",
    )

    /** Iniciales de lunes a domingo. */
    val INICIALES = arrayOf("L", "M", "M", "J", "V", "S", "D")

    fun dia(c: Calendar): String = DIAS[c.get(Calendar.DAY_OF_WEEK) - 1]

    fun fecha(c: Calendar): String =
        "${dia(c)} ${c.get(Calendar.DAY_OF_MONTH)} de ${MESES[c.get(Calendar.MONTH)]}"

    fun hora(h: Int, m: Int): String = String.format(Locale.US, "%d:%02d", h, m)

    fun hora(c: Calendar): String = hora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))

    fun hora(millis: Long): String = hora(calendar(millis))

    /** "las 6:30" o "la 1:15". */
    fun lasHora(h: Int, m: Int): String = (if (h == 1) "la " else "las ") + hora(h, m)

    /** "Son las 6:30" o "Es la 1:15". */
    fun sonLas(h: Int, m: Int): String = (if (h == 1) "Es " else "Son ") + lasHora(h, m)

    fun saludo(h: Int): String = when {
        h < 12 -> "Buenos días"
        h < 19 -> "Buenas tardes"
        else -> "Buenas noches"
    }

    /** cuenta(1, "un mensaje", "mensajes") = "un mensaje"; cuenta(3, …) = "3 mensajes". */
    fun cuenta(n: Int, singular: String, plural: String): String = if (n == 1) singular else "$n $plural"

    fun lista(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + " y " + items.last()
    }

    fun grados(v: Double): String {
        val n = v.roundToInt()
        return if (n == 1 || n == -1) "$n grado" else "$n grados"
    }

    /** "en 8 h 12 min". */
    fun falta(ms: Long): String {
        val totalMin = (ms / 60_000L).coerceAtLeast(0L)
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "en $h h $m min" else "en $m min"
    }

    /** "hoy", "mañana" o "el lunes". */
    fun cuandoDia(millis: Long): String = cuandoDia(millis, Calendar.getInstance())

    /** "hoy", "mañana" o "el lunes", contando desde [ahora]. */
    fun cuandoDia(millis: Long, ahora: Calendar): String {
        val target = calendar(millis)
        val diff = ((startOfDay(target) - startOfDay(ahora) + HALF_DAY) / DAY).toInt()
        return when (diff) {
            0 -> "hoy"
            1 -> "mañana"
            else -> "el ${dia(target)}"
        }
    }

    /**
     * La hora como la muestra el reloj del teléfono: ("18:30", "") con formato de 24 horas, o ("6:30", "p. m.")
     * con el de 12.
     */
    fun horaReloj(h: Int, m: Int, formato24: Boolean): Pair<String, String> {
        if (formato24) return hora(h, m) to ""
        val h12 = if (h % 12 == 0) 12 else h % 12
        return hora(h12, m) to (if (h < 12) "a. m." else "p. m.")
    }

    /** "8 horas", "una hora y media", "media hora": [minutos] redondeados a la media hora. */
    fun duracion(minutos: Int): String {
        val medias = ((minutos.coerceAtLeast(0) + 15) / 30)
        val horas = medias / 2
        val media = medias % 2 == 1
        return when {
            horas == 0 && !media -> "muy poco"
            horas == 0 -> "media hora"
            horas == 1 -> if (media) "una hora y media" else "una hora"
            else -> "$horas horas" + if (media) " y media" else ""
        }
    }

    fun calendar(millis: Long): Calendar = Calendar.getInstance().apply { timeInMillis = millis }

    /** Medianoche local del día de [c], en milisegundos. */
    fun startOfDay(c: Calendar): Long = (c.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private const val DAY = 86_400_000L
    private const val HALF_DAY = 43_200_000L

    /**
     * Quita las etiquetas de tono de la voz de IA ("[cheerfully] Hola" → "Hola"): no se muestran en
     * pantalla, y las otras voces las leerían en voz alta.
     */
    fun sinEtiquetas(text: String): String {
        if ('[' !in text) return text
        return text
            .replace(ETIQUETA, " ")
            .replace(ESPACIOS, " ")
            .replace(ABRE, "$1")
            .replace(ANTES_DE_SIGNO, "$1")
            .lines()
            .joinToString("\n") { it.trim() }
            .trim()
    }

    /**
     * Parte un texto largo en trozos de hasta [max] letras. Corta entre palabras, para no partir
     * una palabra ni una etiqueta de tono por la mitad.
     */
    fun trozos(text: String, max: Int): List<String> {
        val out = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > max) {
            val cut = rest.lastIndexOf(' ', max).takeIf { it > 0 } ?: max
            out += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) out += rest
        return out
    }

    private val ETIQUETA = Regex("\\[[^\\[\\]\\n]{1,40}]")
    private val ESPACIOS = Regex("[ \\t]{2,}")
    private val ABRE = Regex("([¡¿]) +")
    private val ANTES_DE_SIGNO = Regex(" +([,.;:!?…])")

    private val NOMBRES_LUNES = arrayOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")

    /** Los días de la alarma en palabras: "todos los días", "de lunes a viernes", "lunes, miércoles y viernes". */
    fun diasSemana(days: Int): String {
        val on = (0 until 7).filter { (days and (1 shl it)) != 0 }
        return when {
            on.isEmpty() -> "ningún día"
            on.size == 7 -> "todos los días"
            on == listOf(0, 1, 2, 3, 4) -> "de lunes a viernes"
            on == listOf(0, 1, 2, 3, 4, 5) -> "de lunes a sábado"
            on == listOf(5, 6) -> "los fines de semana"
            on.size == 1 -> "solo los ${plural(NOMBRES_LUNES[on[0]])}"
            else -> lista(on.map { plural(NOMBRES_LUNES[it]) }).let { "los $it" }
        }
    }

    private fun plural(dia: String): String = if (dia.endsWith("s")) dia else dia + "s"

    /** Fecha local como entero aaaammdd. */
    fun ymd(c: Calendar): Int =
        c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
}
