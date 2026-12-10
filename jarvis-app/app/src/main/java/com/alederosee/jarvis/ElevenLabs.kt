package com.alederosee.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Voces de IA de ElevenLabs (opcional): con la clave de tu cuenta, Jarvis habla con una voz mucho más
 * natural que la del teléfono. Pide el audio en PCM de 16 bits a 24 kHz, que va directo al efecto Jarvis.
 * Con tonos, el texto lleva etiquetas de emoción en inglés ("[cheerfully] ¡Buenos días!") que los modelos
 * v4 y v3 interpretan en vez de leer.
 */
object ElevenLabs {
    /** Se puede cambiar solo en las pruebas. */
    internal var baseUrl = "https://api.elevenlabs.io"

    const val RATE = 24_000

    enum class Model(val id: String, val tones: Boolean, val label: String) {
        V4("eleven_v4", true, "Eleven v4, con tonos"),
        V3("eleven_v3", true, "Eleven v3, con tonos"),
        FLASH("eleven_flash_v2_5", false, "Flash v2.5, rápido y sin tonos"),
    }

    /** Con tonos se prueba v4; si la cuenta no lo permite, v3; y al final el rápido, sin etiquetas. */
    fun models(tones: Boolean): List<Model> = if (tones) listOf(Model.V4, Model.V3, Model.FLASH) else listOf(Model.FLASH)

    /** El audio y el modelo que lo generó. */
    class Speech(val pcm: JarvisFx.Pcm, val model: Model)

    class Voice(
        val id: String,
        val name: String,
        val gender: String?,
        val age: String?,
        val accent: String?,
        val description: String?,
        /** true si ElevenLabs la verificó en español: suena nativa. */
        val spanish: Boolean,
        /** "premade" son las voces predeterminadas de ElevenLabs; las demás las agregaste tú. */
        val category: String? = null,
    ) {
        /** Las predeterminadas funcionan con cualquier plan; las de la biblioteca, por API, solo con planes de pago. */
        val premade: Boolean get() = category == "premade"

        /** El nombre sin la descripción en inglés: "Sarah - Mature, Reassuring" → "Sarah". */
        val shortName: String get() = name.substringBefore(" - ").trim().ifEmpty { name }

        val female: Boolean? get() = when (gender?.lowercase(Locale.ROOT)) {
            "female" -> true
            "male" -> false
            else -> null
        }

        val young: Boolean get() = age?.lowercase(Locale.ROOT)?.contains("young") == true

        /** Ej.: "Sarah · mujer joven · estadounidense · suave · habla español". */
        val label: String
            get() = listOfNotNull(
                shortName,
                listOfNotNull(
                    when (female) {
                        true -> "mujer"
                        false -> "hombre"
                        null -> null
                    },
                    age?.let { translate(it, female == true) },
                ).joinToString(" ").ifBlank { null },
                accent?.let { translate(it, female == true) },
                description?.let { translate(it, female == true) },
                if (spanish) "habla español" else null,
                if (premade || category == null) null else "agregada",
            ).joinToString(" · ")
    }

    /** Una petición en curso: [cancel] la corta desde otro hilo (al detener la alarma o cambiar de frase). */
    class Call {
        @Volatile var cancelled = false
            private set

        @Volatile internal var conn: HttpURLConnection? = null

        fun cancel() {
            cancelled = true
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Error de la API: [status] es el código HTTP y el mensaje, en español si es uno conocido. [detail] es
     * lo que respondió ElevenLabs, en minúsculas.
     */
    class ApiException(val status: Int, message: String, val detail: String = "") : IOException(message) {
        /** Clave inválida, sin permisos o sin créditos: no sirve reintentar enseguida. */
        val permanent: Boolean get() = status in 400..403 || status == 404 || status == 422

        /** A la clave le falta un permiso (las claves de ElevenLabs vienen restringidas). */
        val missingPermission: Boolean
            get() = "missing the permission" in detail || "missing_permission" in detail

        /** El problema es el modelo (no existe, no está en tu plan o no acepta un ajuste): sirve probar otro. */
        val modelProblem: Boolean
            get() = (status in 400..404 || status == 422) && !missingPermission && MODEL_WORDS.any { it in detail }
    }

    private val MODEL_WORDS = listOf("model", "eleven_v", "eleven v", "stability", "voice_settings", "speed", "language_code")

    /**
     * Voces en el orden en que conviene ofrecerlas: primero las del tipo pedido; luego las predeterminadas
     * (las de la biblioteca no se pueden usar por API con la cuenta gratis), las verificadas en español y,
     * entre las femeninas, las jóvenes; entre las masculinas, las de edad media (más a lo Jarvis).
     */
    fun sorted(voices: List<Voice>, female: Boolean): List<Voice> = voices.sortedWith(
        compareBy<Voice>(
            {
                when (it.female) {
                    female -> 0
                    null -> 1
                    else -> 2
                }
            },
            { !it.premade },
            { !it.spanish },
            {
                val age = it.age?.lowercase(Locale.ROOT).orEmpty()
                if (female) (if (it.young) 0 else 1) else (if ("middle" in age) 0 else 1)
            },
            { it.shortName.lowercase(Locale.ROOT) },
        ),
    )

    /** Las voces de la cuenta (las predeterminadas y las que agregaste), hasta 300. */
    fun voices(key: String): List<Voice> {
        val out = ArrayList<Voice>()
        var token: String? = null
        repeat(3) {
            val page = token?.let { "&next_page_token=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
            val json = JSONObject(String(request("GET", "/v2/voices?page_size=100$page", key, null), Charsets.UTF_8))
            val list = json.optJSONArray("voices") ?: JSONArray()
            for (i in 0 until list.length()) list.optJSONObject(i)?.let { parseVoice(it) }?.let { out += it }
            token = if (json.optBoolean("has_more")) str(json, "next_page_token") else null
            if (token == null) return out
        }
        return out
    }

    /** Créditos usados y total del mes, o null si la clave no tiene permiso para verlo. */
    fun credits(key: String): Pair<Int, Int>? = try {
        val o = JSONObject(String(request("GET", "/v1/user/subscription", key, null), Charsets.UTF_8))
        val used = o.optInt("character_count", -1)
        val limit = o.optInt("character_limit", -1)
        if (used >= 0 && limit > 0) used to limit else null
    } catch (e: ApiException) {
        null
    }

    /**
     * Genera [text] con la voz [voiceId] y el primer modelo de [models] que funcione. Los que fallan por
     * ser del modelo (no existe o no está en tu plan) se anotan en [skip] para no volver a probarlos.
     */
    fun speak(
        key: String,
        voiceId: String,
        text: String,
        tones: Boolean,
        speed: Float,
        cacheDir: File,
        call: Call? = null,
        skip: MutableSet<Model> = mutableSetOf(),
    ): Speech {
        var last: ApiException? = null
        for (model in models(tones)) {
            if (model in skip) continue
            try {
                return Speech(speakWith(key, voiceId, text, model, speed, cacheDir, call), model)
            } catch (e: ApiException) {
                if (!e.modelProblem) throw e
                skip += model
                last = e
            }
        }
        throw last ?: ApiException(400, "ningún modelo de ElevenLabs está disponible")
    }

    /**
     * Genera [text] con un modelo. Los que no entienden etiquetas de tono las reciben quitadas. Las frases
     * cortas que se repiten (recordatorios, despedidas) se guardan en [cacheDir] para no pagarlas dos veces.
     */
    internal fun speakWith(
        key: String,
        voiceId: String,
        text: String,
        model: Model,
        speed: Float,
        cacheDir: File,
        call: Call?,
    ): JarvisFx.Pcm {
        val say = if (model.tones) text.trim() else Texto.sinEtiquetas(text)
        if (say.isBlank()) throw IOException("no hay texto para decir")
        val rate = (speed.coerceIn(0.7f, 1.2f) * 100).roundToInt() / 100.0
        val id = if (model.tones) "$voiceId|${model.id}|$say" else "$voiceId|${model.id}|$rate|$say"
        val cached = if (say.length <= 160) File(cacheDir, sha1(id) + ".pcm") else null
        if (cached != null && cached.length() > 0) {
            cached.setLastModified(System.currentTimeMillis())
            return JarvisFx.Pcm(toShorts(cached.readBytes()), RATE)
        }
        val body = JSONObject().apply {
            put("text", say)
            put("model_id", model.id)
            if (model.tones) {
                // v4 y v3 eligen la entonación solos (la velocidad no se ajusta). "Natural": expresiva, pero estable.
                put("voice_settings", JSONObject().put("stability", 0.5))
            } else {
                put("language_code", "es") // Flash acepta fijar el idioma.
                put(
                    "voice_settings",
                    JSONObject().apply {
                        put("stability", 0.5)
                        put("similarity_boost", 0.75)
                        put("style", 0.0)
                        put("use_speaker_boost", true)
                        put("speed", rate)
                    },
                )
            }
        }
        val path = "/v1/text-to-speech/" + URLEncoder.encode(voiceId, "UTF-8") + "?output_format=pcm_24000"
        val bytes = request("POST", path, key, body.toString(), call)
        if (bytes.size < 2) throw IOException("ElevenLabs devolvió un audio vacío")
        if (cached != null) {
            try {
                // Primero a un temporal: si la app se cierra a la mitad, no queda un audio cortado.
                cacheDir.mkdirs()
                val tmp = File(cacheDir, cached.name + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(cached)) tmp.delete()
                prune(cacheDir)
            } catch (_: Exception) {
            }
        }
        return JarvisFx.Pcm(toShorts(bytes), RATE)
    }

    // ---------------------------------------------------------------- Detalles

    private fun request(method: String, path: String, key: String, json: String?, call: Call? = null): ByteArray {
        val conn = URI(baseUrl + path).toURL().openConnection() as HttpURLConnection
        call?.conn = conn
        try {
            if (call?.cancelled == true) throw IOException("cancelado")
            conn.requestMethod = method
            conn.connectTimeout = 8_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("xi-api-key", key)
            if (json != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val error = conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
                throw apiError(code, error)
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            call?.conn = null
            conn.disconnect()
        }
    }

    internal fun errorMessage(code: Int, body: String): String = apiError(code, body).message.orEmpty()

    /**
     * Lee errores como {"detail":{"status":"…","message":"…"}} o {"detail":"…"} y, si es uno conocido, lo
     * explica en español.
     */
    internal fun apiError(code: Int, body: String): ApiException {
        var status: String? = null
        val detail = try {
            val o = JSONObject(body)
            when (val d = o.opt("detail")) {
                is JSONObject -> {
                    status = str(d, "status") ?: str(d, "code")
                    str(d, "message") ?: status
                }
                is JSONArray -> d.optJSONObject(0)?.let { str(it, "msg") }
                is String -> d
                else -> null
            }
        } catch (e: Exception) {
            null
        }
        val text = (detail ?: body).replace(Regex("\\s+"), " ").trim().take(200)
        val all = (text + " " + status.orEmpty()).lowercase(Locale.ROOT)
        val hint = when {
            "quota" in all -> "se acabaron los créditos de este mes"
            "missing the permission" in all || "missing_permission" in all ->
                faltaPermiso(PERMISO.find(all)?.groupValues?.get(1))
            "model" in all || "eleven_v" in all || "eleven v" in all -> "ese modelo no está disponible para tu cuenta"
            "free user" in all || "free_user" in all || "not available for free" in all ->
                "esa voz no se puede usar con la cuenta gratis: elige una que no diga «agregada»"
            "unusual" in all -> "ElevenLabs pausó la cuenta gratis por «actividad inusual» (pasa con VPN o proxy)"
            "invalid api key" in all || "invalid_api_key" in all || (code == 401 && text.isBlank()) ->
                "la clave no es válida"
            "voice_not_found" in all -> "esa voz ya no está en tu cuenta"
            code == 429 -> "ElevenLabs está recibiendo demasiadas peticiones; se reintentará en un minuto"
            code >= 500 -> "ElevenLabs tiene problemas en este momento"
            else -> null
        }
        val message = when {
            hint != null -> "$hint (HTTP $code)"
            text.isNotBlank() -> "HTTP $code: $text"
            else -> "HTTP $code"
        }
        return ApiException(code, message, all)
    }

    private val PERMISO = Regex("permission ([a-z_]+)")

    /** Qué permiso le falta a la clave, con el nombre que tiene en la web de ElevenLabs. */
    private fun faltaPermiso(permission: String?): String = when (permission) {
        "voices_read" -> "a la clave le falta el permiso «Voces» (Voices) de lectura; ojo, no es «Voz a voz»"
        "text_to_speech" -> "a la clave le falta el permiso «Texto a voz» (Text to Speech)"
        "user_read" -> "a la clave le falta el permiso «Usuario» (User) de lectura"
        "models_read" -> "a la clave le falta el permiso «Modelos» (Models) de lectura"
        null -> "a la clave le falta un permiso: dale «Texto a voz» y «Voces» de lectura"
        else -> "a la clave le falta el permiso $permission"
    }

    internal fun parseVoice(o: JSONObject): Voice? {
        val id = str(o, "voice_id") ?: return null
        val labels = o.optJSONObject("labels")
        val langs = o.optJSONArray("verified_languages")
        val spanish = langs != null && (0 until langs.length()).any { i ->
            langs.optJSONObject(i)?.let { str(it, "language") }?.lowercase(Locale.ROOT)?.startsWith("es") == true
        }
        return Voice(
            id = id,
            name = str(o, "name") ?: id,
            gender = labels?.let { str(it, "gender") },
            age = labels?.let { str(it, "age") },
            accent = labels?.let { str(it, "accent") },
            description = labels?.let { str(it, "descriptive") ?: str(it, "description") },
            spanish = spanish,
            category = str(o, "category"),
        )
    }

    /** Texto de un campo, o null si falta, es null en el JSON o está vacío. */
    private fun str(o: JSONObject, name: String): String? {
        if (!o.has(name) || o.isNull(name)) return null
        return o.optString(name).trim().takeIf { it.isNotEmpty() }
    }

    internal fun toShorts(bytes: ByteArray): ShortArray {
        val bb = ByteBuffer.wrap(bytes, 0, bytes.size and 1.inv()).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { bb.getShort() }
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Deja como máximo 60 audios guardados: borra los que hace más tiempo no se usan. */
    private fun prune(dir: File) {
        val files = dir.listFiles { f -> f.name.endsWith(".pcm") } ?: return
        if (files.size <= 60) return
        files.sortedBy { it.lastModified() }.take(files.size - 60).forEach { it.delete() }
    }

    private fun translate(value: String, female: Boolean): String {
        val v = value.lowercase(Locale.ROOT).replace('_', ' ').replace('-', ' ').trim()
        val o = if (female) "a" else "o"
        return when (v) {
            "young" -> "joven"
            "middle aged", "middle age" -> "adult$o"
            "old" -> "mayor"
            "american" -> "estadounidense"
            "british" -> "británic$o"
            "australian" -> "australian$o"
            "irish" -> "irlandés".let { if (female) "irlandesa" else it }
            "swedish" -> "sueco".let { if (female) "sueca" else it }
            "transatlantic" -> "transatlántic$o"
            "latin american", "latino" -> "latin$o"
            "mexican" -> "mexican$o"
            "spanish", "castilian", "peninsular" -> "de España"
            "argentine", "argentinian" -> "argentin$o"
            "colombian" -> "colombian$o"
            "soft", "gentle", "smooth" -> "suave"
            "sweet" -> "dulce"
            "bright" -> "brillante"
            "mature" -> "madur$o"
            "energetic" -> "enérgic$o"
            "cheerful" -> "alegre"
            "husky" -> "ronc$o"
            "classy" -> "elegante"
            "chill", "relaxed" -> "relajad$o"
            "resonant" -> "resonante"
            "trustworthy" -> "confiable"
            "pleasant" -> "agradable"
            "formal" -> "formal"
            "neutral" -> "neutr$o"
            "warm" -> "cálid$o"
            "calm" -> "tranquil$o"
            "confident" -> "segur$o"
            "upbeat" -> "alegre"
            "expressive" -> "expresiv$o"
            "friendly" -> "amable"
            "deep" -> "grave"
            "raspy" -> "ronc$o"
            "articulate" -> "elocuente"
            "authoritative" -> "con autoridad"
            "seductive" -> "seductor".let { if (female) "seductora" else it }
            "casual" -> "relajad$o"
            "professional" -> "profesional"
            "intense" -> "intens$o"
            "playful" -> "juguet${if (female) "ona" else "ón"}"
            "sassy" -> "atrevid$o"
            "crisp" -> "nítid$o"
            "natural" -> "natural"
            else -> value
        }
    }
}
