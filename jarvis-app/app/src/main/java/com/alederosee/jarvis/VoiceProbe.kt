package com.alederosee.jarvis

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Escucha" una vez cada voz en español: genera una frase corta y mide su tono. Los nombres de las voces
 * no dicen si son de hombre o de mujer, así que la app lo averigua sola. Usa su propio motor de voz, para
 * no cambiarle la voz al que está hablando.
 *
 * [onResult] recibe el tono en Hz (0 si no se pudo medir) y [onFinish] se llama al terminar, ambos en el
 * hilo principal.
 */
class VoiceProbe(
    context: Context,
    private val names: List<String>,
    private val onResult: (name: String, hz: Float) -> Unit,
    private val onFinish: () -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val waits = ConcurrentHashMap<String, Wait>()
    private var tts: TextToSpeech? = null
    private var thread: Thread? = null
    private var finished = false

    @Volatile private var cancelled = false

    private class Wait {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
    }

    fun start() {
        tts = TextToSpeech(app, TextToSpeech.OnInitListener { status -> main.post { onInit(status) } }, Speaker.GOOGLE_TTS)
    }

    /** Detiene la medición (por ejemplo, al cerrar la pantalla). No llama a [onFinish]. */
    fun cancel() {
        cancelled = true
        thread?.interrupt()
        waits.values.forEach { it.latch.countDown() }
        main.post { finish() }
    }

    private fun onInit(status: Int) {
        val engine = tts
        if (cancelled || engine == null || status != TextToSpeech.SUCCESS) {
            finish()
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) = done(utteranceId, ok = true)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = done(utteranceId, ok = false)

            override fun onError(utteranceId: String?, errorCode: Int) = done(utteranceId, ok = false)

            override fun onStop(utteranceId: String?, interrupted: Boolean) = done(utteranceId, ok = false)
        })
        thread = Thread({ measureAll(engine) }, "jarvis-voces").also { it.start() }
    }

    private fun done(id: String?, ok: Boolean) {
        val wait = id?.let { waits.remove(it) } ?: return
        wait.ok = ok
        wait.latch.countDown()
    }

    private fun measureAll(engine: TextToSpeech) {
        try {
            val voices = engine.voices.orEmpty().associateBy { it.name }
            for (name in names) {
                if (cancelled) break
                val hz = voices[name]?.let { measure(engine, it) } ?: 0f
                main.post { if (!cancelled) onResult(name, hz) }
            }
        } catch (e: InterruptedException) {
            // Se canceló.
        } catch (e: Exception) {
            Log.w(TAG, "No pude analizar las voces", e)
        } finally {
            main.post { finish() }
        }
    }

    private fun measure(engine: TextToSpeech, voice: Voice): Float {
        if (engine.setVoice(voice) != TextToSpeech.SUCCESS) return 0f
        val id = Speaker.FX_PREFIX + "probe-" + System.nanoTime()
        val file = File(app.cacheDir, "$id.wav")
        val wait = Wait()
        waits[id] = wait
        try {
            if (engine.synthesizeToFile(SAMPLE, Bundle(), file, id) != TextToSpeech.SUCCESS) return 0f
            val timeout = if (voice.isNetworkConnectionRequired) 15L else 8L
            if (!wait.latch.await(timeout, TimeUnit.SECONDS) || !wait.ok || cancelled) return 0f
            val pcm = JarvisFx.readWav(file) ?: return 0f
            return JarvisFx.pitchHz(pcm) ?: 0f
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No pude medir la voz ${voice.name}", e)
            return 0f
        } finally {
            waits.remove(id)
            file.delete()
        }
    }

    private fun finish() {
        if (finished) return
        finished = true
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        if (!cancelled) onFinish()
    }

    private companion object {
        const val SAMPLE = "Hola, buenos días. Hoy va a ser un gran día, y todo te va a salir muy bien."
    }
}
