package com.alederosee.jarvis

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import kotlin.math.roundToInt

/** El pronóstico de un día. */
data class Pronostico(val codigo: Int, val max: Double?, val min: Double?, val lluvia: Int?)

/** Clima de hoy para la ciudad elegida (y el pronóstico de mañana, para el asistente). */
data class Clima(
    val lugar: String,
    val ahora: Double?,
    val codigoAhora: Int,
    val codigoDia: Int,
    val max: Double?,
    val min: Double?,
    val lluvia: Int?,
    val uv: Double?,
    val manana: Pronostico? = null,
)

/** Pronóstico de Open-Meteo: gratis y sin clave. */
object Weather {
    fun fetch(prefs: Prefs): Clima? {
        val city = prefs.city.substringBefore(',').trim()
        if (city.isEmpty()) return null
        val geo = prefs.geo() ?: geocode(city)?.also { prefs.saveGeo(prefs.city, it) } ?: return null
        val url = "https://api.open-meteo.com/v1/forecast?latitude=${geo.lat}&longitude=${geo.lon}" +
            "&current=temperature_2m,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,uv_index_max" +
            "&timezone=auto&forecast_days=2"
        val json = getJson(url)
        val current = json.optJSONObject("current")
        val daily = json.optJSONObject("daily")

        fun dailyValue(key: String, day: Int): Double? {
            val arr = daily?.optJSONArray(key) ?: return null
            return if (arr.length() > day && !arr.isNull(day)) arr.optDouble(day) else null
        }

        fun firstDaily(key: String): Double? = dailyValue(key, 0)

        fun currentValue(key: String): Double? =
            if (current != null && current.has(key) && !current.isNull(key)) current.optDouble(key) else null

        val dayCode = firstDaily("weather_code")?.toInt() ?: -1
        return Clima(
            lugar = geo.label,
            ahora = currentValue("temperature_2m"),
            codigoAhora = currentValue("weather_code")?.toInt() ?: dayCode,
            codigoDia = dayCode,
            max = firstDaily("temperature_2m_max"),
            min = firstDaily("temperature_2m_min"),
            lluvia = firstDaily("precipitation_probability_max")?.roundToInt(),
            uv = firstDaily("uv_index_max"),
            manana = dailyValue("weather_code", 1)?.let {
                Pronostico(
                    codigo = it.toInt(),
                    max = dailyValue("temperature_2m_max", 1),
                    min = dailyValue("temperature_2m_min", 1),
                    lluvia = dailyValue("precipitation_probability_max", 1)?.roundToInt(),
                )
            },
        )
    }

    private fun geocode(city: String): Geo? {
        val json = getJson(
            "https://geocoding-api.open-meteo.com/v1/search?name=" +
                URLEncoder.encode(city, "UTF-8") + "&count=1&language=es&format=json",
        )
        val r = json.optJSONArray("results")?.optJSONObject(0) ?: return null
        return Geo(r.optString("name", city), r.getDouble("latitude"), r.getDouble("longitude"))
    }

    private fun getJson(url: String): JSONObject {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 6_000
        conn.setRequestProperty("User-Agent", "JarvisAlarma/1.0 (Android)")
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /** Código WMO a palabras. */
    fun describe(code: Int): String = when (code) {
        0 -> "cielo despejado"
        1 -> "cielo mayormente despejado"
        2 -> "cielo parcialmente nublado"
        3 -> "cielo cubierto"
        45, 48 -> "neblina"
        51, 53, 55 -> "llovizna"
        56, 57 -> "llovizna helada"
        61 -> "lluvia ligera"
        63 -> "lluvia"
        65 -> "lluvia intensa"
        66, 67 -> "lluvia helada"
        71, 73, 75, 77 -> "nieve"
        80, 81 -> "chubascos"
        82 -> "chubascos fuertes"
        85, 86 -> "chubascos de nieve"
        95 -> "tormenta eléctrica"
        96, 99 -> "tormenta con granizo"
        else -> "tiempo variable"
    }

    /** Un consejo práctico para el día, o null. */
    fun advice(c: Clima): String? {
        val tips = mutableListOf<String>()
        val uv = c.uv
        val rain = c.lluvia
        val min = c.min
        val max = c.max
        when {
            uv != null && uv >= 11 -> tips += "El índice ultravioleta será extremo: bloqueador y gorra no son opcionales."
            uv != null && uv >= 8 -> tips += "El índice ultravioleta será muy alto; no olvide el bloqueador."
        }
        when {
            rain != null && rain >= 60 -> tips += "Lleve paraguas: la probabilidad de lluvia es de $rain por ciento."
            rain != null && rain >= 30 -> tips += "Podría llover, así que un paraguas no estaría de más."
        }
        if (min != null && min <= 7) tips += "La mañana está fría; abríguese."
        if (max != null && max >= 30) tips += "Hará calor, manténgase hidratado."
        return tips.takeIf { it.isNotEmpty() }?.take(2)?.joinToString(" ")
    }
}
