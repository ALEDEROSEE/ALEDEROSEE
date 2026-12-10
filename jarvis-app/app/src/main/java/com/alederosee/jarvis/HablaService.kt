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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Jarvis habla aunque la app esté cerrada: los recordatorios en voz alta y las buenas noches. Android solo
 * deja sonar desde segundo plano a un servicio en primer plano, así que este dura lo que tarda en hablar:
 * dice lo que se le pide por el volumen multimedia, baja la música mientras tanto y se cierra solo.
 */
class HablaService : Service() {

    companion object {
        private const val ACTION_DECIR = "com.alederosee.jarvis.DECIR"
        private const val ACTION_NOCHE = "com.alederosee.jarvis.NOCHE"
        private const val EXTRA_TEXTO = "texto"
        private const val EXTRA_PRUEBA = "prueba"
        private const val CHANNEL = "jarvis_hablando"
        private const val NOTIF_ID = 43
        private const val REQ_CALLAR = 30

        /** Por si algo se traba: nunca se queda más que esto. */
        private const val MAX_MS = 4 * 60_000L

        @Volatile
        var instancia: HablaService? = null
            private set

        /** Dice [texto] en voz alta si es buen momento (ver [buenMomento]). false si no va a hablar. */
        fun decir(context: Context, texto: String): Boolean {
            if (texto.isBlank() || !buenMomento(context)) return false
            return iniciar(context, intentDecir(context, texto))
        }

        /** El pedido de decir [texto]. También lo usa el botón "Escuchar" de las notificaciones. */
        fun intentDecir(context: Context, texto: String): Intent =
            Intent(context, HablaService::class.java).setAction(ACTION_DECIR).putExtra(EXTRA_TEXTO, texto)

        /**
         * Arma las buenas noches, las muestra en una notificación y las dice en voz alta si corresponde. Con
         * [prueba] (el botón de la app) habla aunque el teléfono esté en silencio. false si Android no lo dejó.
         */
        fun noche(context: Context, prueba: Boolean = false): Boolean = iniciar(
            context,
            Intent(context, HablaService::class.java).setAction(ACTION_NOCHE).putExtra(EXTRA_PRUEBA, prueba),
        )

        private fun iniciar(context: Context, intent: Intent): Boolean = try {
            context.startForegroundService(intent)
            true
        } catch (e: Exception) {
            // Desde segundo plano Android puede no dejarlo (por ejemplo, sin el permiso de alarmas exactas).
            Log.w(TAG, "No pude iniciar la voz en segundo plano", e)
            false
        }

        /**
         * true si se puede hablar sin incomodar: el teléfono con sonido (ni en silencio ni en vibración), sin
         * No molestar, sin una llamada en curso y sin la alarma sonando.
         */
        fun buenMomento(context: Context): Boolean {
            if (AlarmState.snapshot.active) return false
            val am = context.getSystemService(AudioManager::class.java) ?: return false
            if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
            if (am.mode != AudioManager.MODE_NORMAL) return false
            val filtro = context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
                ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
            return filtro == NotificationManager.INTERRUPTION_FILTER_ALL ||
                filtro == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }

        /** El volumen multimedia está en cero: no se oiría nada. */
        fun sinVolumen(context: Context): Boolean {
            val am = context.getSystemService(AudioManager::class.java) ?: return false
            return am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var worker: ExecutorService? = null
    private val cola = ArrayDeque<String>()
    private lateinit var prefs: Prefs
    private var speaker: Speaker? = null

    /** null mientras carga el motor de voz. */
    private var vozLista: Boolean? = null
    private var hablando = false
    private var preparando = 0
    private var terminado = false
    private var ultimoInicio = 0
    private var focus: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val limite = Runnable { terminar() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        instancia = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ultimoInicio = startId
        val noche = intent?.action == ACTION_NOCHE
        // Android exige pasar a primer plano enseguida.
        if (!primerPlano(if (noche) "Preparando sus buenas noches…" else "Jarvis le está hablando")) {
            terminado = false
            terminar()
            return START_NOT_STICKY
        }
        terminado = false
        tomarWakeLock()
        main.removeCallbacks(limite)
        main.postDelayed(limite, MAX_MS)
        when (intent?.action) {
            ACTION_DECIR -> intent.getStringExtra(EXTRA_TEXTO)?.takeIf { it.isNotBlank() }?.let { cola.addLast(it) }
            ACTION_NOCHE -> preparar(intent.getBooleanExtra(EXTRA_PRUEBA, false))
        }
        if (speaker == null) {
            vozLista = null
            lateinit var nuevo: Speaker
            nuevo = Speaker(this, AudioAttributes.USAGE_ASSISTANT) { ok ->
                if (speaker === nuevo) {
                    vozLista = ok
                    siguiente()
                }
            }
            speaker = nuevo
        }
        siguiente()
        return START_NOT_STICKY
    }

    /** Arma el texto de las buenas noches en un hilo de fondo (la IA puede tardar unos segundos). */
    private fun preparar(prueba: Boolean) {
        preparando++
        val app = applicationContext
        val pool = worker?.takeUnless { it.isShutdown } ?: Executors.newSingleThreadExecutor().also { worker = it }
        pool.execute {
            val texto = try {
                Noche.componer(app)
            } catch (e: Exception) {
                Log.w(TAG, "No pude armar las buenas noches", e)
                null
            }
            main.post {
                preparando--
                if (texto != null) {
                    Noche.notificar(app, texto)
                    if (!terminado && (prueba || (prefs.nocheVoz && buenMomento(app)))) cola.addLast(texto)
                }
                siguiente()
            }
        }
    }

    /** Dice lo siguiente de la cola; si no queda nada por decir ni por preparar, se cierra. */
    private fun siguiente() {
        if (terminado || hablando) return
        val ok = vozLista ?: return
        if (!ok) cola.clear()
        val texto = cola.removeFirstOrNull()
        if (texto == null) {
            if (preparando == 0) terminar()
            return
        }
        val sp = speaker ?: return terminar()
        hablando = true
        tomarAudio()
        aviso("Jarvis le está hablando")
        // Fuera de la alarma habla la voz del teléfono, salvo que hayas elegido la voz de IA también aquí.
        sp.speak(texto, flush = false, phoneVoice = !prefs.chatVozIa) {
            hablando = false
            main.postDelayed({ siguiente() }, 500L)
        }
    }

    /** El botón "Callar" de la notificación. */
    fun callar() {
        cola.clear()
        speaker?.stop()
        hablando = false
        terminar()
    }

    private fun terminar() {
        if (terminado) return
        terminado = true
        main.removeCallbacks(limite)
        cola.clear()
        hablando = false
        speaker?.shutdown()
        speaker = null
        vozLista = null
        soltarAudio()
        soltarWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Si mientras tanto llegó otro pedido, el servicio sigue para atenderlo.
        stopSelf(ultimoInicio)
    }

    override fun onDestroy() {
        terminado = true
        main.removeCallbacksAndMessages(null)
        speaker?.shutdown()
        speaker = null
        soltarAudio()
        soltarWakeLock()
        worker?.shutdownNow()
        instancia = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- Sistema

    private fun primerPlano(texto: String): Boolean {
        val n = notificacion(texto)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "No pude pasar a primer plano para hablar", e)
            false
        }
    }

    private fun aviso(texto: String) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notificacion(texto))
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de notificaciones", e)
        }
    }

    private fun notificacion(texto: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Jarvis hablando", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Aparece mientras Jarvis te dice un recordatorio o las buenas noches"
                    setSound(null, null)
                },
            )
        }
        val callar = PendingIntent.getBroadcast(
            this,
            REQ_CALLAR,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.CALLAR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("Jarvis")
            .setContentText(texto)
            .setColor(Pal.CYAN)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_silencio), "Callar", callar).build(),
            )
            .build()
    }

    /** Baja la música mientras habla (y la vuelve a subir al terminar). */
    private fun tomarAudio() {
        if (focus != null) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        am.requestAudioFocus(request)
        focus = request
    }

    private fun soltarAudio() {
        val request = focus ?: return
        getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
        focus = null
    }

    private fun tomarWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:habla").apply {
            setReferenceCounted(false)
            acquire(MAX_MS + 30_000L)
        }
    }

    private fun soltarWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }
}
