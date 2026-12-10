package com.alederosee.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeoutException

/** Qué IA redacta el informe: se sabe por la clave que pegaste. */
enum class Cerebro(val label: String) {
    CLAUDE("Claude"),
    GEMINI("Gemini");

    companion object {
        /** Las claves de Anthropic empiezan con sk-ant-; las de Gemini cambian de formato (AIza…, AQ.…). */
        fun of(key: String): Cerebro? = when {
            key.isBlank() -> null
            key.startsWith("sk-ant-") -> CLAUDE
            else -> GEMINI
        }
    }
}

/**
 * El cerebro gratis: Gemini, de Google, redacta el informe. La clave se crea gratis en Google AI Studio y su
 * límite diario alcanza de sobra para una alarma al día.
 */
object GeminiWriter {
    /** Se cambia en las pruebas para usar un servidor falso. */
    @Volatile
    internal var baseUrl = "https://generativelanguage.googleapis.com"

    /**
     * Primero el Flash más nuevo y luego el Flash-Lite, que tiene más cuota gratis. Son alias que Google mueve al
     * modelo vigente, así la app no se rompe cuando retiran uno; el último es un respaldo fijo.
     */
    internal val MODELS = listOf("gemini-flash-latest", "gemini-flash-lite-latest", "gemini-3.5-flash")

    /**
     * Al conversar va primero el Flash-Lite: responde más rápido y su cuota gratis es mayor, así el Flash queda
     * libre para el informe de la mañana.
     */
    internal val CHAT_MODELS = listOf("gemini-flash-lite-latest", "gemini-flash-latest", "gemini-3.5-flash")

    /** Peticiones como mucho por informe (sin contar el reintento sin razonamiento). */
    private const val MAX_ATTEMPTS = 5

    /** Pausa base antes de insistir cuando Gemini está saturado. Las pruebas la acortan. */
    @Volatile
    internal var pauseMs = 1_000L

    /** Error de la API: [status] es el código HTTP y el mensaje, en español. [detail] es la respuesta, en minúsculas. */
    class ApiException(val status: Int, message: String, val detail: String = "") : IOException(message) {
        /** La clave no sirve: no tiene sentido probar otro modelo. */
        val keyProblem: Boolean
            get() = status == 401 || status == 403 || "api_key_invalid" in detail || "api key not valid" in detail

        /** El modelo no existe, se retiró o se acabó su cuota: sirve probar otro. */
        val modelProblem: Boolean
            get() = !keyProblem && (status == 404 || status == 429 || (status == 400 && "model" in detail))

        /** Gemini está saturado o tuvo una falla pasajera: sirve esperar un poco y probar otro modelo. */
        val busy: Boolean
            get() = status in 500..599 || "overloaded" in detail

        /** El modelo no aceptó el ajuste de razonamiento: se reintenta sin él. */
        val thinkingProblem: Boolean
            get() = status == 400 && "thinking" in detail

        /** Cuando Google retira un modelo, el error dice cuál usar ("…use gemini-3.6-flash"). */
        val suggested: String?
            get() = SUGERIDO.find(detail)?.groupValues?.get(1)?.trimEnd('.', '-')
    }

    private val SUGERIDO = Regex("use (gemini-[a-z0-9.-]{1,40})")

    /**
     * Redacta el informe con el primer modelo que responda. Corre en un hilo de fondo.
     * Si un modelo se retiró o se quedó sin cuota, pasa al siguiente. Si Gemini está saturado (pasa seguido en el
     * plan gratis), espera un poco, prueba otro modelo y al final le da una segunda oportunidad al saturado.
     */
    fun write(apiKey: String, system: String, prompt: String): ClaudeWriter.Result =
        ClaudeWriter.parse(generate(apiKey, system, contents(listOf(Turno(Rol.USUARIO, prompt)))))

    /** Responde en una conversación: [turnos] es el historial, el último es lo que acabas de decir. */
    fun chat(apiKey: String, system: String, turnos: List<Turno>): String =
        generate(apiKey, system, contents(turnos), CHAT_MODELS)

    /**
     * Gemini quiere los turnos como "user" y "model", empezando por el usuario. Los seguidos del mismo
     * rol se juntan en uno.
     */
    internal fun contents(turnos: List<Turno>): JSONArray {
        val merged = mutableListOf<Pair<Rol, String>>()
        for (t in turnos.dropWhile { it.rol != Rol.USUARIO }) {
            val text = t.texto.trim()
            if (text.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && last.first == t.rol) {
                merged[merged.lastIndex] = last.first to (last.second + "\n\n" + text)
            } else {
                merged += t.rol to text
            }
        }
        val arr = JSONArray()
        merged.forEach { (rol, text) ->
            arr.put(
                JSONObject()
                    .put("role", if (rol == Rol.USUARIO) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", text))),
            )
        }
        return arr
    }

    /** Pide el texto al primer modelo que responda. */
    private fun generate(apiKey: String, system: String, contents: JSONArray, models: List<String> = MODELS): String {
        val queue = ArrayDeque(models)
        val useless = HashSet<String>()
        val retried = HashSet<String>()
        var last: ApiException? = null
        var busy = 0
        var attempts = 0
        while (queue.isNotEmpty() && attempts < MAX_ATTEMPTS) {
            val model = queue.removeFirst()
            if (model in useless) continue
            // Un respiro antes de insistir: 1, 2 y hasta 3 segundos.
            if (busy > 0) Thread.sleep(pauseMs * minOf(busy, 3))
            attempts++
            try {
                return generate(apiKey, model, system, contents)
            } catch (e: ApiException) {
                when {
                    e.busy -> {
                        busy++
                        if (retried.add(model)) queue.addLast(model)
                    }
                    e.modelProblem -> {
                        useless += model
                        e.suggested?.takeIf { it !in useless }?.let {
                            queue.remove(it)
                            queue.addFirst(it)
                        }
                    }
                    else -> throw e
                }
                last = e
            }
        }
        throw last ?: ApiException(0, "ningún modelo de Gemini respondió")
    }

    private fun generate(key: String, model: String, system: String, contents: JSONArray): String = try {
        request(key, model, body(system, contents, thinking = true))
    } catch (e: ApiException) {
        if (!e.thinkingProblem) throw e
        request(key, model, body(system, contents, thinking = false))
    }

    internal fun body(system: String, contents: JSONArray, thinking: Boolean): String {
        val o = JSONObject()
        o.put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        o.put("contents", contents)
        // Razonamiento bajo: al despertar y al conversar importa que responda rápido.
        if (thinking) o.put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", "low")))
        return o.toString()
    }

    private fun request(key: String, model: String, body: String): String {
        val conn = URL("$baseUrl/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", key)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            if (code !in 200..299) throw apiError(code, text)
            return textOf(text)
        } finally {
            conn.disconnect()
        }
    }

    /** El texto de la respuesta, sin las partes de razonamiento. */
    internal fun textOf(json: String): String {
        val o = JSONObject(json)
        val blocked = o.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        if (blocked.isNotBlank()) {
            throw ApiException(200, "Gemini no quiso responder por sus filtros de seguridad", blocked.lowercase(Locale.ROOT))
        }
        val candidate = o.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw ApiException(200, "Gemini devolvió una respuesta vacía")
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = (0 until parts.length())
            .mapNotNull { parts.optJSONObject(it) }
            .filter { !it.optBoolean("thought") }
            .joinToString("") { it.optString("text") }
            .trim()
        if (text.isEmpty()) {
            val reason = candidate.optString("finishReason")
            val filtered = reason in setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION")
            throw ApiException(
                200,
                if (filtered) "Gemini no quiso responder por sus filtros de seguridad" else "Gemini devolvió una respuesta vacía",
                reason.lowercase(Locale.ROOT),
            )
        }
        return text
    }

    /** Lee errores como {"error":{"code":…,"message":…,"status":…,"details":[{"reason":…}]}} y los explica. */
    internal fun apiError(code: Int, body: String): ApiException {
        var status = ""
        var message = ""
        val reasons = mutableListOf<String>()
        try {
            val e = JSONObject(body).optJSONObject("error")
            if (e != null) {
                status = e.optString("status")
                message = e.optString("message")
                val details = e.optJSONArray("details")
                if (details != null) {
                    for (i in 0 until details.length()) {
                        details.optJSONObject(i)?.optString("reason")?.takeIf { it.isNotBlank() }?.let { reasons += it }
                    }
                }
            }
        } catch (_: Exception) {
        }
        val text = message.ifBlank { body }.replace(Regex("\\s+"), " ").trim().take(200)
        val all = (text + " " + status + " " + reasons.joinToString(" ")).lowercase(Locale.ROOT)
        val hint = when {
            "api_key_invalid" in all || "api key not valid" in all ->
                "la clave de Gemini no es válida: crea otra en aistudio.google.com"
            "access_token_type_unsupported" in all -> "Google no aceptó esa clave: crea una nueva en aistudio.google.com"
            "location is not supported" in all -> "Gemini no está disponible desde tu país con la cuenta gratis"
            code == 429 || "resource_exhausted" in all -> "se acabó la cuota gratis de Gemini por ahora; se renueva cada día"
            code == 404 -> "ese modelo de Gemini ya no está disponible"
            code == 401 -> "la clave de Gemini no es válida"
            code == 403 -> "esa clave no tiene permiso para usar Gemini: créala en aistudio.google.com"
            code == 503 || "overloaded" in all -> "Gemini estaba saturado; eso es cosa de Google, no de tu clave"
            code >= 500 -> "Gemini tuvo una falla en ese momento; eso es cosa de Google, no de tu clave"
            else -> null
        }
        val shown = when {
            hint != null -> "$hint (HTTP $code)"
            text.isNotBlank() -> "HTTP $code: $text"
            else -> "HTTP $code"
        }
        return ApiException(code, shown, all)
    }

    /** Fallas pasajeras (Gemini saturado, red lenta o sin conexión): sirve volver a probar en un rato. */
    fun transient(t: Throwable): Boolean {
        val chain = generateSequence(t) { it.cause }.take(5).toList()
        chain.filterIsInstance<ApiException>().firstOrNull()?.let { return it.busy }
        return chain.any { it is TimeoutException || it is IOException }
    }

    /** Explica en español por qué falló, para mostrarlo en la app. */
    fun errorText(t: Throwable): String {
        val chain = generateSequence(t) { it.cause }.take(5).toList()
        chain.firstOrNull { it is ApiException }?.let { return it.message.orEmpty() }
        return when {
            chain.any { it is TimeoutException || it is SocketTimeoutException } -> "Gemini tardó demasiado en responder"
            chain.any { it is IOException } -> "no había conexión a internet"
            else -> (t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName).take(200)
        }
    }
}
