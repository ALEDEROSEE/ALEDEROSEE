package com.alederosee.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.util.Calendar
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * El corazón de la alarma. Cuando suena:
 * 1. Tono de encendido.
 * 2. Jarvis saluda y dice la hora (mientras tanto junta clima, agenda y mensajes).
 * 3. Lee el informe del día con la frase motivacional.
 * 4. Si no lo apagas, insiste con el tono de alarma y vibración.
 */
class AlarmService : Service() {

    companion object {
        const val CHANNEL = "jarvis_alarma"
        const val NOTIF_ID = 42
        private const val ACTION_ALARM = "com.alederosee.jarvis.ALARM"
        private const val ACTION_TEST = "com.alederosee.jarvis.TEST"
        private const val EXTRA_SNOOZED = "snoozed"
        private const val MAX_RUN_MS = 12 * 60_000L
        private const val WAIT_BEFORE_NAG_MS = 40_000L
        private const val RING_MS = 20_000L
        private const val MAX_NAGS = 6
        private const val AI_TIMEOUT_S = 35L

        @Volatile
        var instance: AlarmService? = null
            private set

        fun start(context: Context, test: Boolean, snoozed: Boolean = false) {
            val intent = Intent(context, AlarmService::class.java)
                .setAction(if (test) ACTION_TEST else ACTION_ALARM)
                .putExtra(EXTRA_SNOOZED, snoozed)
            context.startForegroundService(intent)
        }

        // Las etiquetas entre corchetes son tonos para la voz de IA; las demás voces y la pantalla las quitan.
        // Cada frase tiene su versión coqueta, para cuando Jarvis habla con voz de mujer y esa opción está activada.
        internal val FILLERS = listOf(
            "[thoughtful] Un momento, estoy revisando su día.",
            "[curious] Deme un segundo mientras reviso el clima y su agenda.",
            "[thoughtful] Consultando sus pendientes. Ya casi.",
        )

        internal val FILLERS_COQUETA = listOf(
            "[thoughtful] Un momento, estoy revisando su día. [playfully] No se me vuelva a dormir mientras tanto.",
            "[curious] Deme un segundito, cariño, que estoy viendo el clima y su agenda.",
            "[playfully] Consultando sus pendientes... [softly] Usted quédese ahí, pero con los ojitos abiertos.",
        )

        internal val NAGS = listOf(
            "[playfully] {n}, sigue en la cama. Le recuerdo que el día ya empezó.",
            "[sighs] {n}, con todo respeto: arriba. Ya.",
            "[mischievously] Esto es lo que yo llamaría una situación crítica, {n}. Levántese, por favor.",
            "[curious] Mis sensores indican que sigue en la cama, {n}. Es hora.",
            "[playfully] {n}, si no se levanta tendré que subir el volumen. [laughs] Ah, ya está al máximo.",
            "[excited] Último aviso, {n}. El mundo no se va a salvar solo.",
        )

        internal val NAGS_COQUETA = listOf(
            "[playfully] {n}, sigue en la cama. Entiendo que sea cómoda, pero yo soy más divertida.",
            "[sighs] {n}, corazón, se lo digo con todo cariño: arriba. Ya.",
            "[mischievously] {n}, si no se levanta voy a empezar a cantar. [laughs] Y créame, nadie quiere eso.",
            "[curious] Mis sensores dicen que sigue en la cama, {n}. ¿Le cuento un chisme para que se despierte?",
            "[playfully] {n}, ya subí el volumen al máximo. [whispers] Lo siguiente es contarle a todos que ronca.",
            "[excited] Último aviso, {n}. Levántese y le prometo un gran día. [playfully] Yo le hago barra desde aquí.",
        )

        internal val FAREWELLS = listOf(
            "[cheerfully] Excelente. Que tenga un gran día, {n}.",
            "[warmly] Perfecto, {n}. Estaré aquí si me necesita.",
            "[excited] Muy bien. A conquistar el día, {n}.",
        )

        internal val FAREWELLS_COQUETA = listOf(
            "[cheerfully] ¡Eso! Sabía que podía. Que tenga un día precioso, {n}.",
            "[warmly] Perfecto, {n}. Mañana a la misma hora aquí me tiene. [playfully] No me extrañe mucho.",
            "[excited] Muy bien, {n}. Salga a conquistar el mundo. [playfully] Y si conquista a alguien de paso, me cuenta.",
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs

    private var speaker: Speaker? = null
    private var chime: ChimePlayer? = null
    private var ringer: Ringer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null
    private var savedAlarmVolume = -1

    private var running = false
    private var finished = false
    private var ending = false
    private var test = false
    private var snoozed = false
    private var startedAt = 0L

    // Avance del guion
    private var chimeDone = false
    private var speakerReady: Boolean? = null
    private var greeted = false
    private var greetingDone = false
    private var fillerSaid = false
    private var script: Script? = null
    private var scriptStarted = false
    private var nags = 0

    private val nagRunnable = Runnable { nag() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android exige pasar a primer plano enseguida cuando se usa startForegroundService.
        goForeground()
        if (running) {
            showScreen()
            return START_NOT_STICKY
        }
        running = true
        instance = this
        test = intent?.action == ACTION_TEST
        snoozed = intent?.getBooleanExtra(EXTRA_SNOOZED, false) == true
        startedAt = System.currentTimeMillis()
        begin()
        return START_NOT_STICKY
    }

    private fun begin() {
        acquireWakeLock()
        takeAudio()
        AlarmState.update(active = true, phase = "Despertando…", text = "", speaking = false)
        showScreen()

        if (!snoozed) {
            val since = maxOf(prefs.lastBriefingAt, startedAt - 24 * 3_600_000L)
            worker.execute {
                val s = composeScript(since)
                main.post { onScript(s) }
            }
        }

        speaker = Speaker(this) { ok ->
            speakerReady = ok
            if (!ok) AlarmState.update(phase = "No encontré la voz del teléfono; revisa el motor de texto a voz")
            step()
        }.also { sp ->
            sp.onSpeakingChange = { AlarmState.update(speaking = it) }
        }
        chime = ChimePlayer().also {
            it.play(repeats = 2) {
                chimeDone = true
                step()
            }
        }
        main.postDelayed({ giveUp() }, MAX_RUN_MS)
    }

    /** Avanza el guion cuando cada parte está lista. */
    private fun step() {
        if (ending) return
        val voiceOk = speakerReady ?: return
        if (!chimeDone) return

        if (!voiceOk) {
            // Sin motor de voz: al menos que suene la alarma.
            if (!greeted) {
                greeted = true
                script?.let { AlarmState.update(text = it.text) }
                nag()
            }
            return
        }

        if (!greeted) {
            greeted = true
            val hello = if (snoozed) Briefing.snoozeReminder(prefs) else Briefing.greeting(prefs)
            AlarmState.update(phase = "Hablando", text = hello)
            say(hello) {
                greetingDone = true
                step()
            }
            return
        }
        if (!greetingDone) return

        if (snoozed) {
            if (!scriptStarted) {
                scriptStarted = true
                afterBriefing()
            }
            return
        }

        val s = script
        if (s == null) {
            AlarmState.update(phase = "Preparando su informe…")
            if (!fillerSaid) {
                fillerSaid = true
                say((if (prefs.coqueta) FILLERS_COQUETA else FILLERS).random())
            }
            return
        }
        if (!scriptStarted) {
            scriptStarted = true
            AlarmState.update(phase = if (s.byAi) "Informe del día · IA" else "Informe del día", text = s.text)
            say(s.text) { afterBriefing() }
        }
    }

    private fun onScript(s: Script) {
        script = s
        prefs.lastBriefing = Texto.sinEtiquetas(s.text)
        // Sin voz, al menos que el informe se pueda leer en pantalla.
        if (speakerReady == false && !ending) AlarmState.update(phase = "Informe del día", text = s.text)
        step()
    }

    /** Arma el guion en segundo plano. Nunca falla: si la IA no responde, usa la plantilla. */
    private fun composeScript(messagesSince: Long): Script {
        val now = Calendar.getInstance()
        val data = Briefing.gather(this, prefs, messagesSince)
        val phrase = Phrases.today(prefs)
        val fallback = Script(Briefing.template(prefs, data, phrase), phrase, byAi = false)
        val key = prefs.apiKey
        val cerebro = Cerebro.of(key) ?: return fallback

        val ai = Executors.newSingleThreadExecutor()
        return try {
            val future = ai.submit<ClaudeWriter.Result> {
                val system = Briefing.aiSystem(prefs)
                // Con Gemini gratis, Google puede usar lo que se envía: va menos información personal, salvo que
                // hayas permitido compartir tus mensajes.
                val gemini = cerebro == Cerebro.GEMINI
                val prompt = Briefing.aiPrompt(prefs, data, now, prefs.usedPhrases, private = gemini && !prefs.compartirMensajes)
                if (gemini) GeminiWriter.write(key, system, prompt) else ClaudeWriter.write(key, system, prompt)
            }
            val result = future.get(AI_TIMEOUT_S, TimeUnit.SECONDS)
            result.phrase?.let { prefs.addUsedPhrase(it) }
            prefs.lastAiError = ""
            Script(result.script, result.phrase ?: phrase, byAi = true)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Log.w(TAG, "La IA no respondió; uso la plantilla", cause)
            prefs.lastAiError = if (cerebro == Cerebro.GEMINI) GeminiWriter.errorText(cause) else ClaudeWriter.errorText(cause)
            fallback
        } finally {
            ai.shutdownNow()
        }
    }

    private fun say(text: String, onDone: (() -> Unit)? = null) {
        val sp = speaker
        if (sp == null) {
            onDone?.let { main.post(it) }
            return
        }
        sp.speak(text, flush = false, onDone = onDone)
    }

    private fun afterBriefing() {
        if (ending) return
        AlarmState.update(phase = "¿Ya se levantó? Toque un botón")
        main.postDelayed(nagRunnable, WAIT_BEFORE_NAG_MS)
    }

    /** Insiste: tono de alarma con vibración y luego un recordatorio con voz. */
    private fun nag() {
        if (ending) return
        nags++
        // Con voz insiste unas cuantas veces; sin voz el tono sigue hasta el límite de tiempo.
        if (nags > MAX_NAGS && speakerReady == true) {
            giveUp()
            return
        }
        AlarmState.update(phase = "Insistiendo…")
        val r = ringer ?: Ringer(this).also { ringer = it }
        r.start()
        main.postDelayed({
            if (ending) return@postDelayed
            r.stop()
            if (speakerReady == true) {
                val list = if (prefs.coqueta) NAGS_COQUETA else NAGS
                say(list[(nags - 1) % list.size].replace("{n}", prefs.name)) {
                    main.postDelayed(nagRunnable, 25_000L)
                }
            } else {
                main.postDelayed(nagRunnable, 5_000L)
            }
        }, RING_MS)
    }

    /** "Ya estoy despierto". */
    fun dismiss() {
        if (ending) return
        ending = true
        stopSounds()
        if (!test && !snoozed) {
            prefs.lastBriefingAt = startedAt
            val from = startedAt
            val ctx = applicationContext
            Thread { MessageStore.prune(ctx, from) }.start()
        }
        AlarmState.update(phase = "Que tenga un gran día", speaking = false)
        farewell((if (prefs.coqueta) FAREWELLS_COQUETA else FAREWELLS).random().replace("{n}", prefs.name))
    }

    /** "Posponer". */
    fun snooze() {
        if (ending) return
        ending = true
        stopSounds()
        val minutes = prefs.snoozeMinutes
        AlarmScheduler.snooze(this, minutes)
        AlarmState.update(phase = "Pospuesta $minutes minutos", speaking = false)
        farewell(
            if (prefs.coqueta) {
                "[sighs] Está bien, ${prefs.name}: $minutes minutos más. [playfully] Pero solo porque es usted, ¿eh?"
            } else {
                "[sighs] Muy bien, ${prefs.name}. Le doy $minutes minutos más. [playfully] Ni uno más."
            },
        )
    }

    private fun farewell(text: String) {
        val sp = speaker
        if (sp != null && speakerReady == true) {
            sp.speak(text, flush = true) { finishService() }
            main.postDelayed({ finishService() }, 8_000L)
        } else {
            finishService()
        }
    }

    private fun giveUp() {
        if (finished) return
        ending = true
        stopSounds()
        finishService()
    }

    private fun stopSounds() {
        main.removeCallbacksAndMessages(null)
        chime?.stop()
        ringer?.stop()
        speaker?.stop()
    }

    private fun finishService() {
        if (finished) return
        finished = true
        main.removeCallbacksAndMessages(null)
        speaker?.shutdown()
        speaker = null
        chime?.stop()
        ringer?.stop()
        releaseAudio()
        releaseWakeLock()
        worker.shutdown()
        AlarmState.update(active = false, speaking = false)
        running = false
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!finished) {
            finished = true
            main.removeCallbacksAndMessages(null)
            speaker?.shutdown()
            chime?.stop()
            ringer?.stop()
            releaseAudio()
            releaseWakeLock()
            worker.shutdownNow()
            AlarmState.update(active = false, speaking = false)
            instance = null
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- Sistema

    private fun goForeground() {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            Log.e(TAG, "No pude pasar a primer plano", e)
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n)
        }
    }

    private fun showScreen() {
        try {
            startActivity(
                Intent(this, AlarmActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            )
        } catch (e: Exception) {
            // En segundo plano Android puede bloquearlo; la notificación de pantalla completa la abre igual.
            Log.i(TAG, "La pantalla de alarma se abrirá desde la notificación")
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            val channel = NotificationChannel(CHANNEL, "Alarma de Jarvis", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "La alarma diaria y el informe hablado"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val screen = PendingIntent.getActivity(
            this,
            10,
            Intent(this, AlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            flags,
        )
        val snoozeIntent = PendingIntent.getBroadcast(
            this,
            11,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.SNOOZE),
            flags,
        )
        val dismissIntent = PendingIntent.getBroadcast(
            this,
            12,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.DISMISS),
            flags,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat_jarvis)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("Jarvis")
            .setContentText("Buenos días. Es hora de despertar.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setColor(Pal.CYAN)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .addAction(Notification.Action.Builder(icon, "Posponer", snoozeIntent).build())
            .addAction(Notification.Action.Builder(icon, "Ya estoy despierto", dismissIntent).build())
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:alarma").apply {
            setReferenceCounted(false)
            acquire(MAX_RUN_MS + 60_000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    /** Pausa la música y asegura que la alarma se oiga (al menos al 80 % del volumen de alarma). */
    private fun takeAudio() {
        val am = getSystemService(AudioManager::class.java) ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val current = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val target = (max * 0.8f).roundToInt()
            if (current < target) {
                savedAlarmVolume = current
                am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No pude ajustar el volumen de alarma", e)
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        am.requestAudioFocus(request)
        focus = request
    }

    private fun releaseAudio() {
        val am = getSystemService(AudioManager::class.java) ?: return
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
        if (savedAlarmVolume >= 0) {
            try {
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
            } catch (_: Exception) {
            }
            savedAlarmVolume = -1
        }
    }
}
