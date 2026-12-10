package com.alederosee.jarvis

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import java.time.Duration

/**
 * El "cerebro" opcional de Jarvis: Claude redacta el informe de la mañana y una frase nueva cada día.
 * Solo se usa si guardas tu clave de la API de Anthropic en la app.
 */
object ClaudeWriter {
    private const val MODEL = "claude-opus-5-5"

    class Result(val phrase: String?, val script: String)

    fun write(apiKey: String, system: String, prompt: String): Result {
        val client = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .timeout(Duration.ofSeconds(30))
            .maxRetries(1)
            .build()
        try {
            val params = MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(4000L)
                .system(system)
                .addUserMessage(prompt)
                // Esfuerzo bajo: al despertar importa que responda rápido.
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                // Si el modelo declina la solicitud, la API reintenta sola con un modelo de respaldo.
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .build()
            val message = client.beta().messages().create(params)
            if (message.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
                throw IllegalStateException("Claude no quiso redactar el informe")
            }
            val text = message.content()
                .mapNotNull { block -> block.text().orElse(null)?.text() }
                .joinToString("\n")
                .trim()
            if (text.isEmpty()) throw IllegalStateException("Claude devolvió una respuesta vacía")
            return parse(text)
        } finally {
            client.close()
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
