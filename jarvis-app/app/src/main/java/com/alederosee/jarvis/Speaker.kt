package com.alederosee.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * La voz de Jarvis: usa el motor de texto a voz del teléfono (por ejemplo, el de Google)
 * por el canal de ALARMA, para que se oiga aunque el volumen multimedia esté en cero.
 */
class Speaker(context: Context, private val onReady: (Boolean) -> Unit) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val ids = AtomicInteger()
    private var tts: TextToSpeech? = null
    @Volatile private var lastId: String? = null

    var ready = false
        private set

    /** true si el motor no tiene voces en español instaladas. */
    var missingSpanish = false
        private set

    var speaking = false
        private set

    var onSpeakingChange: ((Boolean) -> Unit)? = null

    init {
        // El callback puede llegar antes de que termine el constructor: lo pasamos al hilo principal.
        tts = TextToSpeech(app) { status -> main.post { onInit(status) } }
    }

    private fun onInit(status: Int) {
        val engine = tts
        ready = status == TextToSpeech.SUCCESS && engine != null
        if (ready && engine != null) {
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    main.post { setSpeaking(true) }
                }

                override fun onDone(utteranceId: String?) = finished(utteranceId)

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finished(utteranceId)

                override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) callbacks.remove(utteranceId)
                    main.post { setSpeaking(false) }
                }
            })
            applyPrefs()
        }
        onReady(ready)
    }

    private fun finished(id: String?) {
        val callback = id?.let { callbacks.remove(it) }
        main.post {
            if (id != null && id == lastId) setSpeaking(false)
            callback?.invoke()
        }
    }

    private fun setSpeaking(value: Boolean) {
        if (speaking == value) return
        speaking = value
        onSpeakingChange?.invoke(value)
    }

    /** Aplica voz, velocidad y tono guardados en los ajustes. */
    fun applyPrefs() {
        val engine = tts ?: return
        if (!ready) return
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        val voice = chooseVoice()
        missingSpanish = if (voice != null) {
            engine.voice = voice
            false
        } else {
            val result = engine.setLanguage(Locale.forLanguageTag("es-US"))
            if (result >= 0) false else engine.setLanguage(Locale.forLanguageTag("es")) < 0
        }
        engine.setSpeechRate(prefs.speechRate)
        engine.setPitch(prefs.pitch)
    }

    /** Voces en español instaladas, primero las que funcionan sin internet y con acento latino. */
    fun spanishVoices(): List<Voice> {
        val engine = tts ?: return emptyList()
        if (!ready) return emptyList()
        val all: Set<Voice> = try {
            engine.voices
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        return all
            .filter { v ->
                v.locale.language == "es" &&
                    !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }
            .sortedWith(
                compareBy<Voice>(
                    { it.isNetworkConnectionRequired },
                    { regionRank(it.locale) },
                    { maleRank(it.name) },
                    { it.name },
                ),
            )
    }

    private fun chooseVoice(): Voice? {
        val voices = spanishVoices()
        val saved = prefs.voiceName
        return voices.firstOrNull { it.name == saved }
            ?: voices.firstOrNull { !it.isNetworkConnectionRequired }
            ?: voices.firstOrNull()
    }

    private fun regionRank(locale: Locale): Int = when (locale.country) {
        "US", "419", "MX", "PE", "CO", "AR", "CL" -> 0
        "ES" -> 2
        else -> 1
    }

    /** Preferimos voces graves al estilo mayordomo cuando el nombre lo deja adivinar. */
    private fun maleRank(name: String): Int =
        if (MALE_HINTS.any { name.contains(it, ignoreCase = true) }) 0 else 1

    /**
     * Dice [text] en voz alta. Si [flush] es true corta lo que estaba diciendo.
     * [onDone] se llama en el hilo principal al terminar (o de inmediato si no hay voz).
     */
    fun speak(text: String, flush: Boolean = false, onDone: (() -> Unit)? = null) {
        val engine = tts
        val chunks = split(text)
        if (!ready || engine == null || chunks.isEmpty()) {
            onDone?.let { main.post(it) }
            return
        }
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
        chunks.forEachIndexed { i, chunk ->
            val id = "jarvis-" + ids.incrementAndGet()
            val isLast = i == chunks.lastIndex
            if (isLast) {
                lastId = id
                if (onDone != null) callbacks[id] = onDone
            }
            val mode = if (i == 0 && flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = engine.speak(chunk, mode, params, id)
            if (result == TextToSpeech.ERROR && isLast) {
                callbacks.remove(id)
                onDone?.let { main.post(it) }
            }
        }
    }

    fun stop() {
        callbacks.clear()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        setSpeaking(false)
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }

    /** Parte el texto en frases cortas: el motor las lee mejor y con pausas naturales. */
    private fun split(text: String): List<String> {
        val clean = text
            .replace(Regex("[*_#`>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()
        val max = minOf(TextToSpeech.getMaxSpeechInputLength(), 380)
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in clean.split(Regex("(?<=[.!?…])\\s+"))) {
            if (current.isNotEmpty() && current.length + sentence.length + 1 > max) {
                out += current.toString()
                current.setLength(0)
            }
            if (sentence.length > max) {
                if (current.isNotEmpty()) {
                    out += current.toString()
                    current.setLength(0)
                }
                out += sentence.chunked(max)
            } else {
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    companion object {
        private val MALE_HINTS = listOf(
            "-esd-", "-eed-", "-eef-", "male", "jorge", "diego", "pablo", "enrique", "carlos", "juan", "andres",
        )
    }
}
