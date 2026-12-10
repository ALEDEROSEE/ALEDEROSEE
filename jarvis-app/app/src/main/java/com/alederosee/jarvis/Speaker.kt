package com.alederosee.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * La voz de Jarvis: usa el motor de texto a voz del teléfono (de preferencia el de Google, que tiene
 * voces masculinas en español) por el canal de ALARMA, para que se oiga aunque el volumen multimedia
 * esté en cero. Con el efecto Jarvis activado, cada frase se sintetiza a un archivo, se procesa con
 * [JarvisFx] y se reproduce con AudioTrack. Con una clave de ElevenLabs, el audio viene de su voz de IA
 * y, si falla, de la voz del teléfono.
 */
class Speaker(
    context: Context,
    /** Por dónde suena: la alarma (se oye aunque el multimedia esté en cero) o, en el chat, el asistente. */
    private val usage: Int = AudioAttributes.USAGE_ALARM,
    private val onReady: (Boolean) -> Unit,
) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val waits = ConcurrentHashMap<String, Wait>()
    private val ids = AtomicInteger()
    private val pending = AtomicInteger()
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private var tts: TextToSpeech? = null
    @Volatile private var lastId: String? = null
    @Volatile private var generation = 0
    @Volatile private var track: AudioTrack? = null

    /** Si el motor no logra escribir el audio dos veces, el resto de la sesión habla sin efecto. */
    @Volatile private var fxFailures = 0

    /** Si AudioTrack falla dos veces, el resto de la sesión habla directo con el motor. */
    @Volatile private var trackFailures = 0

    /** ElevenLabs: tras un corte se espera un minuto; con la clave inválida o sin créditos, no se usa más. */
    @Volatile private var cloudOffUntil = 0L
    @Volatile private var cloudBroken = false

    /** La petición a ElevenLabs en curso, para cortarla si se detiene la voz. */
    @Volatile private var call: ElevenLabs.Call? = null

    /** Modelos de ElevenLabs que esta cuenta no permite: no se vuelven a probar en esta sesión. */
    private val modelsDown: MutableSet<ElevenLabs.Model> = ConcurrentHashMap.newKeySet()

    /** Una frase cuyo final espera el hilo del efecto. */
    private class Wait {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
    }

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
        // Si el motor de Google no está instalado, Android usa el motor predeterminado.
        tts = TextToSpeech(app, TextToSpeech.OnInitListener { status -> main.post { onInit(status) } }, GOOGLE_TTS)
        // Restos de una sesión que se cortó a la mitad.
        worker.execute {
            app.cacheDir.listFiles()?.forEach { if (it.name.startsWith(FX_PREFIX)) it.delete() }
        }
    }

    private fun onInit(status: Int) {
        val engine = tts
        ready = status == TextToSpeech.SUCCESS && engine != null
        if (ready && engine != null) {
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId != null && waits.containsKey(utteranceId)) return
                    main.post { setSpeaking(true) }
                }

                override fun onDone(utteranceId: String?) = finished(utteranceId, ok = true)

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finished(utteranceId, ok = false)

                override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId, ok = false)

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) {
                        waits.remove(utteranceId)?.latch?.countDown()
                        callbacks.remove(utteranceId)
                    }
                    main.post { if (pending.get() == 0) setSpeaking(false) }
                }
            })
            applyPrefs()
        }
        onReady(ready)
    }

    private fun finished(id: String?, ok: Boolean) {
        if (id != null) {
            val wait = waits.remove(id)
            if (wait != null) {
                wait.ok = ok
                wait.latch.countDown()
                return
            }
        }
        val callback = id?.let { callbacks.remove(it) }
        main.post {
            if (id != null && id == lastId && pending.get() == 0) setSpeaking(false)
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
                .setUsage(usage)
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

    /**
     * Voces en español instaladas: primero las que funcionan sin internet, luego las del tipo elegido
     * (masculina o femenina) y las de acento latino. Entre las femeninas va primero la más aguda (suena
     * más joven) y entre las masculinas la más grave.
     */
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
                    {
                        when (gender(prefs, it.name)) {
                            wanted() -> 0
                            Gender.DESCONOCIDA -> 1
                            else -> 2
                        }
                    },
                    { regionRank(it.locale) },
                    { v ->
                        measuredPitch(prefs, v.name)?.let { hz -> if (prefs.femaleVoice) -minOf(hz, 260f) else hz } ?: 1000f
                    },
                    { it.name },
                ),
            )
    }

    private fun wanted(): Gender = if (prefs.femaleVoice) Gender.FEMENINA else Gender.MASCULINA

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

    /**
     * Dice [text] en voz alta. Si [flush] es true corta lo que estaba diciendo. Con [phoneVoice] usa la voz
     * del teléfono aunque haya una voz de IA configurada.
     * [onDone] se llama en el hilo principal al terminar (o de inmediato si no hay voz).
     */
    fun speak(text: String, flush: Boolean = false, phoneVoice: Boolean = false, onDone: (() -> Unit)? = null) {
        val engine = tts
        val useCloud = !phoneVoice && cloudReady()
        // Las etiquetas de tono ("[cheerfully]") solo las entiende la voz de IA con tonos; para las demás se quitan.
        val tagged = useCloud && prefs.elevenTones && trackFailures < 2
        val chunks = split(if (tagged) text else Texto.sinEtiquetas(text))
        if (!ready || engine == null || chunks.isEmpty()) {
            onDone?.let { main.post(it) }
            return
        }
        if (trackFailures < 2 && (useCloud || (prefs.jarvisEffect && fxFailures < 2))) {
            if (flush) cancel()
            val gen = generation
            pending.incrementAndGet()
            try {
                worker.execute { speakWithEffect(chunks, gen, useCloud, onDone) }
            } catch (e: RejectedExecutionException) {
                pending.decrementAndGet()
                onDone?.let { main.post(it) }
            }
            return
        }
        if (flush) cancelEffect()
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

    // ---------------------------------------------------------------- Efecto Jarvis (hilo de fondo)

    /** Mientras suena una frase ya se prepara la siguiente, para que no haya silencios largos. */
    private fun speakWithEffect(chunks: List<String>, gen: Int, useCloud: Boolean, onDone: (() -> Unit)?) {
        try {
            var next = render(chunks[0], gen, useCloud)
            for (i in chunks.indices) {
                if (gen != generation) return
                val current = next
                val hasNext = i + 1 < chunks.size
                val playing = current?.let { startTrack(it) }
                if (current != null && playing == null && gen == generation) trackFailures++
                if (current == null || playing == null) {
                    // No salió el audio procesado: esta frase la dice el motor directamente.
                    speakDirect(Texto.sinEtiquetas(chunks[i]), gen)
                    next = if (hasNext) render(chunks[i + 1], gen, useCloud) else null
                    continue
                }
                next = if (hasNext) render(chunks[i + 1], gen, useCloud) else null
                waitTrack(playing, current, gen)
            }
        } catch (e: InterruptedException) {
            // Se cerró la app o la alarma.
        } catch (e: Exception) {
            Log.w(TAG, "Falló la voz con efecto", e)
        } finally {
            val left = pending.decrementAndGet()
            main.post {
                if (left == 0) setSpeaking(false)
                if (gen == generation) onDone?.invoke()
            }
        }
    }

    /**
     * El audio de [text] listo para sonar: de ElevenLabs si está configurado y responde; si no, del motor
     * del teléfono (solo con el efecto activado). Con el efecto, se procesa con [JarvisFx].
     */
    private fun render(text: String, gen: Int, useCloud: Boolean): JarvisFx.Pcm? {
        if (gen != generation) return null
        val effect = prefs.jarvisEffect
        val plain = Texto.sinEtiquetas(text)
        val raw = (if (useCloud) fromCloud(text, gen) else null)
            ?: (if (effect && fxFailures < 2 && plain.isNotBlank()) local(plain, gen) else null)
            ?: return null
        if (gen != generation) return null
        return if (effect) {
            JarvisFx.apply(raw, if (prefs.femaleVoice) JarvisFx.Preset.FEMENINA else JarvisFx.Preset.MASCULINA)
        } else {
            JarvisFx.normalize(raw)
        }
    }

    private fun cloudReady(): Boolean =
        !cloudBroken && prefs.elevenKey.isNotBlank() && prefs.elevenVoiceId.isNotBlank()

    private fun fromCloud(text: String, gen: Int): JarvisFx.Pcm? {
        if (!cloudReady() || gen != generation || SystemClock.uptimeMillis() < cloudOffUntil || !online()) return null
        val c = ElevenLabs.Call()
        call = c
        return try {
            // Si se detuvo justo ahora, cancelEffect() no alcanzó a ver esta petición.
            if (gen != generation) return null
            val speech = ElevenLabs.speak(
                prefs.elevenKey,
                prefs.elevenVoiceId,
                text,
                prefs.elevenTones,
                prefs.speechRate,
                File(app.cacheDir, "voz-ia"),
                c,
                modelsDown,
            )
            if (prefs.elevenError.isNotEmpty()) prefs.elevenError = ""
            if (prefs.elevenModelUsed != speech.model.name) prefs.elevenModelUsed = speech.model.name
            speech.pcm
        } catch (e: ElevenLabs.ApiException) {
            Log.w(TAG, "ElevenLabs: ${e.message}")
            prefs.elevenError = e.message.orEmpty()
            if (e.permanent) cloudBroken = true else cloudOffUntil = SystemClock.uptimeMillis() + 60_000L
            null
        } catch (e: Exception) {
            // Cortada a propósito (se detuvo la voz): no es un error.
            if (c.cancelled || gen != generation) return null
            Log.w(TAG, "ElevenLabs no respondió", e)
            if (e is IOException) {
                prefs.elevenError = "sin conexión con ElevenLabs"
                cloudOffUntil = SystemClock.uptimeMillis() + 60_000L
            } else {
                // Algo raro (p. ej., la clave con caracteres inválidos): se repetiría siempre.
                prefs.elevenError = "error inesperado (${e.javaClass.simpleName})"
                cloudBroken = true
            }
            null
        } finally {
            if (call === c) call = null
        }
    }

    /** Vuelve a intentar con ElevenLabs tras un error (al cambiar la clave o la voz). */
    fun resetCloud() {
        cloudBroken = false
        cloudOffUntil = 0L
        modelsDown.clear()
    }

    /** true si hay una red con internet (sin red, ni se intenta ElevenLabs y no se pierde tiempo). */
    private fun online(): Boolean = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (e: Exception) {
        true
    }

    /** Sintetiza [text] con el motor del teléfono a un WAV temporal y lo lee. */
    private fun local(text: String, gen: Int): JarvisFx.Pcm? {
        val engine = tts ?: return null
        if (gen != generation) return null
        val id = FX_PREFIX + ids.incrementAndGet()
        val file = File(app.cacheDir, "$id.wav")
        val wait = Wait()
        waits[id] = wait
        var pcm: JarvisFx.Pcm? = null
        try {
            if (engine.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS &&
                wait.latch.await(10L + text.length / 25, TimeUnit.SECONDS) && wait.ok
            ) {
                pcm = JarvisFx.readWav(file)?.takeIf { it.samples.isNotEmpty() }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No pude preparar la voz con efecto", e)
        } finally {
            waits.remove(id)
            file.delete()
        }
        if (pcm == null && gen == generation) fxFailures++
        return pcm
    }

    private fun startTrack(pcm: JarvisFx.Pcm): AudioTrack? {
        var t: AudioTrack? = null
        return try {
            t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(pcm.rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.samples.size * 2)
                .build()
            check(t.write(pcm.samples, 0, pcm.samples.size) == pcm.samples.size) { "AudioTrack no aceptó el audio" }
            t.play()
            track = t
            main.post { setSpeaking(true) }
            t
        } catch (e: Exception) {
            Log.w(TAG, "No pude reproducir la voz con efecto", e)
            t?.release()
            null
        }
    }

    private fun waitTrack(t: AudioTrack, pcm: JarvisFx.Pcm, gen: Int) {
        // Los últimos 50 ms son la cola del eco, casi en silencio: algunos teléfonos no los reportan.
        val end = pcm.samples.size - pcm.rate / 20
        val deadline = SystemClock.uptimeMillis() + pcm.samples.size * 1000L / pcm.rate + 1_000L
        try {
            while (gen == generation && SystemClock.uptimeMillis() < deadline) {
                if (t.playbackHeadPosition >= end) break
                Thread.sleep(25)
            }
        } finally {
            try {
                t.stop()
            } catch (_: Exception) {
            }
            t.release()
            if (track === t) track = null
        }
    }

    /** Plan B sin efecto: lo dice el motor directamente y espera a que termine. */
    private fun speakDirect(text: String, gen: Int) {
        val engine = tts ?: return
        if (gen != generation || text.isBlank()) return
        val id = "jarvis-" + ids.incrementAndGet()
        val wait = Wait()
        waits[id] = wait
        main.post { setSpeaking(true) }
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
        try {
            if (engine.speak(text, TextToSpeech.QUEUE_ADD, params, id) == TextToSpeech.SUCCESS) {
                wait.latch.await(5L + text.length / 8, TimeUnit.SECONDS)
            }
        } finally {
            waits.remove(id)
        }
    }

    // ---------------------------------------------------------------- Parar

    /** Corta la voz con efecto que esté sonando y descarta la que estaba en cola. */
    private fun cancelEffect() {
        generation++
        // Corta la descarga de ElevenLabs y despierta al hilo del efecto si estaba esperando al motor.
        call?.cancel()
        waits.values.forEach { it.latch.countDown() }
        track?.let { t ->
            try {
                t.pause()
            } catch (_: Exception) {
            }
        }
    }

    private fun cancel() {
        cancelEffect()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        callbacks.clear()
        cancel()
        setSpeaking(false)
    }

    fun shutdown() {
        stop()
        worker.shutdownNow()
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
                out += Texto.trozos(sentence, max)
            } else {
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        // Una etiqueta de tono sola no tiene nada que decir.
        return out.filter { Texto.sinEtiquetas(it).isNotBlank() }
    }

    enum class Gender { MASCULINA, FEMENINA, DESCONOCIDA }

    companion object {
        const val GOOGLE_TTS = "com.google.android.tts"

        /** Prefijo de los audios temporales; los que queden de una sesión cortada se borran al empezar. */
        const val FX_PREFIX = "jarvis-fx-"

        /** Desde este tono (Hz) una voz se considera femenina. */
        private const val FEMALE_HZ = 165f

        /**
         * Pistas en el nombre, solo para cuando todavía no se midió el tono: Google (es-US "esd", es-ES
         * "eed" y "eef" masculinas), Samsung ("SMTm"/"SMTf") y nombres propios de otros motores.
         */
        private val MALE_HINTS = listOf(
            "-esd-", "-eed-", "-eef-", "smtm", "jorge", "diego", "pablo", "enrique", "carlos", "juan", "andres",
            "alvaro",
        )
        private val FEMALE_HINTS = listOf(
            "-esc-", "-esf-", "-eea-", "-eec-", "smtf", "paulina", "monica", "lucia", "paloma", "dalia", "camila",
            "elvira", "dora", "daniela", "marisol", "carmen",
        )

        /** El nombre sin "-local" ni "-network": Google ofrece la misma voz con y sin internet. */
        fun voiceKey(name: String): String = name.removeSuffix("-local").removeSuffix("-network")

        /** Tono medido de la voz (o de su gemela con/sin internet), o null si no se ha medido. */
        fun measuredPitch(prefs: Prefs, name: String): Float? {
            val key = voiceKey(name)
            for (candidate in listOf(name, "$key-local", "$key-network")) {
                val hz = prefs.voicePitch(candidate)
                if (hz > 0f) return hz
            }
            return null
        }

        /** Si la voz es masculina o femenina: por su tono medido o, si no se midió, por pistas del nombre. */
        fun gender(prefs: Prefs, name: String): Gender {
            measuredPitch(prefs, name)?.let { return if (it >= FEMALE_HZ) Gender.FEMENINA else Gender.MASCULINA }
            return guessGender(name)
        }

        fun guessGender(name: String): Gender {
            val n = name.lowercase(Locale.ROOT)
            return when {
                "female" in n || FEMALE_HINTS.any { it in n } -> Gender.FEMENINA
                "male" in n || MALE_HINTS.any { it in n } -> Gender.MASCULINA
                else -> Gender.DESCONOCIDA
            }
        }
    }
}
