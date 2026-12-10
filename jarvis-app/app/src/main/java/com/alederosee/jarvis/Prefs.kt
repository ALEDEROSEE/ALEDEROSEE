package com.alederosee.jarvis

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/** Ubicación ya resuelta de la ciudad del clima. */
data class Geo(val label: String, val lat: Double, val lon: Double)

/** Ajustes de Jarvis, guardados solo en el teléfono. */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    var hour: Int
        get() = sp.getInt("hour", 6)
        set(v) = sp.edit().putInt("hour", v).apply()

    var minute: Int
        get() = sp.getInt("minute", 30)
        set(v) = sp.edit().putInt("minute", v).apply()

    /** Días activos: bit 0 = lunes … bit 6 = domingo. */
    var days: Int
        get() = sp.getInt("days", ALL_DAYS)
        set(v) = sp.edit().putInt("days", v).apply()

    /** Lo que escribió el usuario (puede estar vacío). */
    var nameRaw: String
        get() = sp.getString("name", "").orEmpty()
        set(v) = sp.edit().putString("name", v.trim()).apply()

    /** Cómo lo llama Jarvis. */
    val name: String
        get() = nameRaw.ifBlank { "señor" }

    var city: String
        get() = sp.getString("city", "Arequipa").orEmpty()
        set(v) = sp.edit().putString("city", v.trim()).apply()

    var voiceName: String?
        get() = sp.getString("voice", null)
        set(v) = sp.edit().putString("voice", v).apply()

    var speechRate: Float
        get() = sp.getFloat("rate", 0.95f)
        set(v) = sp.edit().putFloat("rate", v).apply()

    var pitch: Float
        get() = sp.getFloat("pitch", 0.85f)
        set(v) = sp.edit().putFloat("pitch", v).apply()

    /** Voz procesada para sonar a asistente de IA (con más cuerpo, nítida y con eco digital). */
    var jarvisEffect: Boolean
        get() = sp.getBoolean("jarvisEffect", true)
        set(v) = sp.edit().putBoolean("jarvisEffect", v).apply()

    /** true: voz femenina (joven y clara); false: la voz masculina de Jarvis. */
    var femaleVoice: Boolean
        get() = sp.getBoolean("femaleVoice", false)
        set(v) = sp.edit().putBoolean("femaleVoice", v).apply()

    /** Con voz de mujer: una Jarvis coqueta y bromista (true) o elegante y formal (false). */
    var flirty: Boolean
        get() = sp.getBoolean("flirty", true)
        set(v) = sp.edit().putBoolean("flirty", v).apply()

    /** true si Jarvis habla con su personalidad coqueta: voz de mujer y la opción activada. */
    val coqueta: Boolean
        get() = femaleVoice && flirty

    /** Clave de la API de ElevenLabs (opcional) para hablar con una voz de IA. */
    var elevenKey: String
        get() = sp.getString("elevenKey", "").orEmpty()
        set(v) = sp.edit().putString("elevenKey", v.trim()).apply()

    /** Voz de ElevenLabs elegida; vacía = usar la voz del teléfono. */
    var elevenVoiceId: String
        get() = sp.getString("elevenVoiceId", "").orEmpty()
        set(v) = sp.edit().putString("elevenVoiceId", v).apply()

    var elevenVoiceName: String
        get() = sp.getString("elevenVoiceName", "").orEmpty()
        set(v) = sp.edit().putString("elevenVoiceName", v).apply()

    /** true: la voz de IA usa Eleven v4, con tonos y emociones; false: el modelo rápido, que gasta menos. */
    var elevenTones: Boolean
        get() = sp.getBoolean("elevenTones", true)
        set(v) = sp.edit().putBoolean("elevenTones", v).apply()

    /** El último modelo de ElevenLabs que funcionó (un [ElevenLabs.Model]), para mostrarlo en la app. */
    var elevenModelUsed: String
        get() = sp.getString("elevenModelUsed", "").orEmpty()
        set(v) = sp.edit().putString("elevenModelUsed", v).apply()

    /** true si habla la voz de IA con tonos: entonces el informe lleva etiquetas de emoción. */
    val tonesOn: Boolean
        get() = elevenTones && elevenKey.isNotBlank() && elevenVoiceId.isNotBlank()

    /** Último error de ElevenLabs, para mostrarlo en la app. */
    var elevenError: String
        get() = sp.getString("elevenError", "").orEmpty()
        set(v) = sp.edit().putString("elevenError", v).apply()

    /** Tono medido de una voz en Hz: 0 si aún no se midió, -1 si no se pudo medir. */
    fun voicePitch(voiceName: String): Float = sp.getFloat("f0:$voiceName", 0f)

    fun setVoicePitch(voiceName: String, hz: Float) = sp.edit().putFloat("f0:$voiceName", hz).apply()

    var snoozeMinutes: Int
        get() = sp.getInt("snooze", 9)
        set(v) = sp.edit().putInt("snooze", v).apply()

    var apiKey: String
        get() = sp.getString("apiKey", "").orEmpty()
        set(v) = sp.edit().putString("apiKey", v.trim()).apply()

    var lastAiError: String
        get() = sp.getString("aiError", "").orEmpty()
        set(v) = sp.edit().putString("aiError", v).apply()

    var lastBriefing: String
        get() = sp.getString("lastBriefing", "").orEmpty()
        set(v) = sp.edit().putString("lastBriefing", v).apply()

    /** Inicio del último informe real (las pruebas no cuentan). */
    var lastBriefingAt: Long
        get() = sp.getLong("lastBriefingAt", 0L)
        set(v) = sp.edit().putLong("lastBriefingAt", v).apply()

    // --- Frases del repertorio propio: una nueva por día, sin repetir hasta agotar la lista ---

    var phraseDay: Int
        get() = sp.getInt("phraseDay", 0)
        set(v) = sp.edit().putInt("phraseDay", v).apply()

    var phraseIndex: Int
        get() = sp.getInt("phraseIndex", -1)
        set(v) = sp.edit().putInt("phraseIndex", v).apply()

    val phraseSeed: Long
        get() {
            var seed = sp.getLong("phraseSeed", 0L)
            if (seed == 0L) {
                seed = System.nanoTime() or 1L
                sp.edit().putLong("phraseSeed", seed).apply()
            }
            return seed
        }

    /** Frases que ya escribió la IA, para no repetirlas. */
    var usedPhrases: List<String>
        get() = try {
            val arr = JSONArray(sp.getString("usedPhrases", "[]"))
            List(arr.length()) { arr.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
        set(v) {
            val arr = JSONArray()
            v.takeLast(MAX_USED_PHRASES).forEach { arr.put(it) }
            sp.edit().putString("usedPhrases", arr.toString()).apply()
        }

    fun addUsedPhrase(phrase: String) {
        usedPhrases = usedPhrases + Texto.sinEtiquetas(phrase)
    }

    // --- Asistente: lo que Jarvis sabe de ti y cómo conversa ---

    /** Lo que le contaste a Jarvis de ti (estudios, horarios, gustos), para que lo tenga en cuenta. */
    var perfil: String
        get() = sp.getString("perfil", "").orEmpty()
        set(v) = sp.edit().putString("perfil", v.trim().take(MAX_PERFIL)).apply()

    /** Datos sueltos que Jarvis guardó al conversar ("recuerda que…"). */
    var memorias: List<String>
        get() = try {
            val arr = JSONArray(sp.getString("memorias", "[]"))
            List(arr.length()) { arr.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
        set(v) {
            val arr = JSONArray()
            v.takeLast(MAX_MEMORIAS).forEach { arr.put(it) }
            sp.edit().putString("memorias", arr.toString()).apply()
        }

    /** Guarda un dato nuevo (si completa uno que ya tenía, lo reemplaza). false si ya lo tenía. */
    fun agregarMemoria(dato: String): Boolean {
        val nuevas = Asistente.conMemoria(memorias, dato) ?: return false
        memorias = nuevas
        return true
    }

    /** Borra los datos que se parecen a [dato]. Devuelve cuántos borró. */
    fun olvidar(dato: String): Int {
        val actuales = memorias
        val quedan = actuales.filterNot { Asistente.parecidos(it, dato) }
        memorias = quedan
        return actuales.size - quedan.size
    }

    /** Jarvis lee en voz alta sus respuestas del chat. */
    var vozChat: Boolean
        get() = sp.getBoolean("vozChat", true)
        set(v) = sp.edit().putBoolean("vozChat", v).apply()

    /** Si le hablaste por voz, después de responder vuelve a escucharte, como una llamada. */
    var charlaContinua: Boolean
        get() = sp.getBoolean("charlaContinua", true)
        set(v) = sp.edit().putBoolean("charlaContinua", v).apply()

    /**
     * Con Gemini gratis, Google puede usar lo que se le envía: por eso, salvo que lo permitas, el asistente
     * solo sabe cuántos mensajes tienes, no de quién son ni qué dicen.
     */
    var compartirMensajes: Boolean
        get() = sp.getBoolean("compartirMensajes", false)
        set(v) = sp.edit().putBoolean("compartirMensajes", v).apply()

    /**
     * Fuera de la alarma (en el chat, los recordatorios y las buenas noches), hablar con la voz de IA de
     * ElevenLabs (gasta créditos); si no, con la voz del teléfono.
     */
    var chatVozIa: Boolean
        get() = sp.getBoolean("chatVozIa", false)
        set(v) = sp.edit().putBoolean("chatVozIa", v).apply()

    /** Los recordatorios, además de la notificación, Jarvis los dice en voz alta. */
    var recordatoriosVoz: Boolean
        get() = sp.getBoolean("recordatoriosVoz", true)
        set(v) = sp.edit().putBoolean("recordatoriosVoz", v).apply()

    // --- Buenas noches: cada noche, qué tienes al día siguiente y a qué hora te conviene dormir ---

    var nocheOn: Boolean
        get() = sp.getBoolean("nocheOn", false)
        set(v) = sp.edit().putBoolean("nocheOn", v).apply()

    var nocheHour: Int
        get() = sp.getInt("nocheHour", 22)
        set(v) = sp.edit().putInt("nocheHour", v).apply()

    var nocheMinute: Int
        get() = sp.getInt("nocheMinute", 0)
        set(v) = sp.edit().putInt("nocheMinute", v).apply()

    /** Además de la notificación, lo dice en voz alta (si el teléfono no está en silencio). */
    var nocheVoz: Boolean
        get() = sp.getBoolean("nocheVoz", true)
        set(v) = sp.edit().putBoolean("nocheVoz", v).apply()

    /** Cuántas horas quieres dormir: para calcular a qué hora acostarte. */
    var horasSueno: Int
        get() = sp.getInt("horasSueno", 8)
        set(v) = sp.edit().putInt("horasSueno", v.coerceIn(MIN_SUENO, MAX_SUENO)).apply()

    var lastNoche: String
        get() = sp.getString("lastNoche", "").orEmpty()
        set(v) = sp.edit().putString("lastNoche", v).apply()

    /** Ya abriste el chat alguna vez (para la guía de primeros pasos). */
    var chatUsado: Boolean
        get() = sp.getBoolean("chatUsado", false)
        set(v) = sp.edit().putBoolean("chatUsado", v).apply()

    /** Ocultaste la guía de primeros pasos. */
    var guiaOculta: Boolean
        get() = sp.getBoolean("guiaOculta", false)
        set(v) = sp.edit().putBoolean("guiaOculta", v).apply()

    // --- Ciudad del clima ya geolocalizada ---

    fun geo(): Geo? {
        val forCity = sp.getString("geoCity", null) ?: return null
        if (!forCity.equals(city, ignoreCase = true)) return null
        val lat = sp.getString("geoLat", null)?.toDoubleOrNull() ?: return null
        val lon = sp.getString("geoLon", null)?.toDoubleOrNull() ?: return null
        return Geo(sp.getString("geoLabel", forCity).orEmpty(), lat, lon)
    }

    fun saveGeo(forCity: String, geo: Geo) {
        sp.edit()
            .putString("geoCity", forCity)
            .putString("geoLabel", geo.label)
            .putString("geoLat", geo.lat.toString())
            .putString("geoLon", geo.lon.toString())
            .apply()
    }

    fun isDayOn(calendarDay: Int): Boolean = (days and (1 shl dayBit(calendarDay))) != 0

    companion object {
        const val ALL_DAYS = 0b1111111
        private const val MAX_USED_PHRASES = 60
        const val MAX_MEMORIAS = 40
        const val MAX_PERFIL = 2000
        const val MIN_SUENO = 5
        const val MAX_SUENO = 10

        /** Convierte Calendar.SUNDAY..SATURDAY (1..7) a índice con lunes = 0. */
        fun dayBit(calendarDay: Int): Int = (calendarDay + 5) % 7
    }
}
