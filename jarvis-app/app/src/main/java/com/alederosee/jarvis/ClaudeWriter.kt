package com.alederosee.jarvis

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeoutException

/**
 * El "cerebro" opcional de Jarvis: Claude redacta el informe de la mañana y una frase nueva cada día.
 * Solo se usa si guardas tu clave de la API de Anthropic en la app.
 */
object ClaudeWriter {
    private const val MODEL = "claude-opus-5-5"

    class Result(val phrase: String?, val script: String)

    fun write(apiKey: String, system: String, prompt: String): Result =
        parse(ask(apiKey, system, listOf(Turno(Rol.USUARIO, prompt)), 4000L))

    /** Responde en una conversación: [turnos] es el historial, el último es lo que acabas de decir. */
    fun chat(apiKey: String, system: String, turnos: List<Turno>): String = ask(apiKey, system, turnos, 2000L)

    /** Claude quiere turnos alternados que empiecen por el usuario: los seguidos del mismo rol se juntan. */
    internal fun alternados(turnos: List<Turno>): List<Turno> {
        val out = mutableListOf<Turno>()
        for (t in turnos.dropWhile { it.rol != Rol.USUARIO }) {
            val text = t.texto.trim()
            if (text.isEmpty()) continue
            val last = out.lastOrNull()
            if (last != null && last.rol == t.rol) {
                out[out.lastIndex] = Turno(t.rol, last.texto + "\n\n" + text, t.hora)
            } else {
                out += Turno(t.rol, text, t.hora)
            }
        }
        return out
    }

    private fun ask(apiKey: String, system: String, turnos: List<Turno>, maxTokens: Long): String {
        val client = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .timeout(Duration.ofSeconds(30))
            .maxRetries(1)
            .build()
        try {
            val builder = MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(maxTokens)
                .system(system)
            for (t in alternados(turnos)) {
                if (t.rol == Rol.USUARIO) builder.addUserMessage(t.texto) else builder.addAssistantMessage(t.texto)
            }
            val params = builder
                // Esfuerzo bajo: al despertar y al conversar importa que responda rápido.
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                // Si el modelo declina la solicitud, la API reintenta sola con un modelo de respaldo.
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .build()
            val message = client.beta().messages().create(params)
            if (message.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
                throw IllegalStateException("Claude no quiso responder")
            }
            val text = message.content()
                .mapNotNull { block -> block.text().orElse(null)?.text() }
                .joinToString("\n")
                .trim()
            if (text.isEmpty()) throw IllegalStateException("Claude devolvió una respuesta vacía")
            return text
        } finally {
            client.close()
        }
    }

    /** Explica en español los errores más comunes al llamar a Claude, para mostrarlos en la app. */
    fun errorText(t: Throwable): String {
        // El error de verdad puede venir envuelto en otro (por ejemplo, sin red).
        val chain = generateSequence(t) { it.cause }.take(5).toList()
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        val m = chain.joinToString(" ") { it.message.orEmpty() }.lowercase(Locale.ROOT)
        val types = chain.map { it.javaClass.simpleName }
        return when {
            "credit balance" in m || "billing" in m ->
                "no hay saldo en tu cuenta de la API de Anthropic: compra créditos en platform.claude.com, en Billing"
            "x-api-key" in m || "authentication" in m || "UnauthorizedException" in types ->
                "la clave no es válida: crea otra en platform.claude.com, en API Keys"
            "PermissionDeniedException" in types || "permission_error" in m ->
                "la clave no tiene permiso para usar Claude"
            "rate limit" in m || "rate_limit" in m || "RateLimitException" in types ->
                "Claude recibió demasiadas peticiones; mañana lo intento otra vez"
            "overloaded" in m || "InternalServerException" in types ->
                "Claude estaba saturado en ese momento"
            chain.any { it is TimeoutException || it is SocketTimeoutException } || "timed out" in m || "timeout" in m ->
                "Claude tardó demasiado en responder"
            chain.any { it is IOException } || "unable to resolve host" in m || "failed to connect" in m ->
                "no había conexión a internet"
            else -> raw.take(200)
        }
    }

    /** Espera "FRASE: …", una línea "---" y luego el texto para leer en voz alta. */
    fun parse(raw: String): Result {
        val lines = raw.lines()
        val phrase = lines
            .firstOrNull { it.trim().startsWith("FRASE:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.trim('"', '“', '”', '«', '»')
            ?.takeIf { it.isNotBlank() }
        val separator = lines.indexOfFirst { it.trim() == "---" }
        val body = if (separator >= 0) {
            lines.drop(separator + 1)
        } else {
            lines.filterNot { it.trim().startsWith("FRASE:", ignoreCase = true) }
        }
        val script = body
            .joinToString("\n")
            .replace(Regex("(?m)^\\s*[-*•]\\s+"), "")
            .replace(Regex("[*_#`]"), "")
            .trim()
        return Result(phrase, script.ifBlank { phrase.orEmpty() })
    }
}
