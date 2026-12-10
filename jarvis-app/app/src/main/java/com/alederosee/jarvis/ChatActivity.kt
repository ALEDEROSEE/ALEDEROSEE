package com.alederosee.jarvis

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Conversar con Jarvis durante el día, por voz o por escrito. Responde con la misma personalidad del
 * despertador, conoce tu agenda, el clima, tus mensajes y tu alarma, y puede cambiar la alarma, ponerte
 * recordatorios y temporizadores o guardar lo que le cuentes de ti.
 */
class ChatActivity : Activity() {

    companion object {
        /** Abre el chat y empieza a escuchar. */
        const val ACTION_HABLAR = "com.alederosee.jarvis.HABLAR"

        /** Abre el chat con el teclado listo. */
        const val ACTION_ESCRIBIR = "com.alederosee.jarvis.ESCRIBIR"

        /** Abre el chat y pregunta cómo viene el día. */
        const val ACTION_MI_DIA = "com.alederosee.jarvis.MI_DIA"

        private const val REQ_VOZ = 10

        /** Turnos que se dibujan al abrir (la conversación guardada puede ser más larga). */
        private const val MOSTRAR = 60

        /**
         * Pregunta que deja la pantalla principal antes de abrir el chat. Va por memoria y no por el Intent,
         * para que otra app no pueda abrir el chat y hacerle preguntas a tu IA.
         */
        @Volatile
        var preguntaPendiente: String? = null

        /** Texto que deja escrito la pantalla principal para que lo completes (por ejemplo, "Recuérdame "). */
        @Volatile
        var borradorPendiente: String? = null

        private val MI_DIA = "¿Cómo viene mi día?"
    }

    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private var speaker: Speaker? = null
    private var voiceReady = false

    private lateinit var scroll: ScrollView
    private lateinit var list: LinearLayout
    private lateinit var reactor: ReactorView
    private lateinit var status: TextView
    private lateinit var muteButton: ImageView
    private lateinit var input: EditText
    private lateinit var actionButton: ImageView
    private lateinit var chipsBox: LinearLayout
    private var welcome: View? = null
    private var thinking: TextView? = null

    private val turnos = mutableListOf<Turno>()
    private var loaded = false
    private var busy = false
    private var gen = 0
    private var lastDay = 0

    /** La última pregunta fue por voz: al terminar de responder, vuelve a escuchar (si está activado). */
    private var porVoz = false

    /** Lo que hay que hacer apenas cargue la conversación: escuchar o preguntar algo. */
    private var alCargar: (() -> Unit)? = null
    private var volumeWarned = false

    private val dots = object : Runnable {
        var n = 0
        override fun run() {
            val t = thinking ?: return
            n = (n + 1) % 4
            t.text = "Pensando" + ".".repeat(n)
            main.postDelayed(this, 450L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        prefs.chatUsado = true
        // En el chat, Jarvis habla por el volumen multimedia (no por el de la alarma).
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(buildUi())
        speaker = Speaker(this, AudioAttributes.USAGE_ASSISTANT) { ok ->
            voiceReady = ok
        }.also { sp -> sp.onSpeakingChange = { updateStatus() } }
        handle(intent, fresh = savedInstanceState == null)
        io.execute {
            Recordatorios.reprogramar(applicationContext)
            val saved = Charla.cargar(applicationContext)
            main.post { onLoaded(saved) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent, fresh = true)
        if (loaded) runPending()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        speaker?.shutdown()
        speaker = null
        io.shutdown()
        super.onDestroy()
    }

    /** Qué hacer según cómo se abrió: asistente del teléfono, atajo, recordatorio o la pantalla principal. */
    private fun handle(intent: Intent?, fresh: Boolean) {
        if (!fresh) return
        val pregunta = preguntaPendiente
        val borrador = borradorPendiente
        preguntaPendiente = null
        borradorPendiente = null
        alCargar = when {
            pregunta != null -> ({ enviar(pregunta, voz = false) })
            borrador != null -> ({
                input.setText(borrador)
                input.setSelection(input.text.length)
                mostrarTeclado()
            })
            intent?.action == ACTION_MI_DIA -> ({ enviar(MI_DIA, voz = false) })
            intent?.action == ACTION_HABLAR || intent?.action == Intent.ACTION_ASSIST -> ({ escuchar() })
            intent?.action == ACTION_ESCRIBIR -> ({ mostrarTeclado() })
            else -> null
        }
    }

    private fun onLoaded(saved: List<Turno>) {
        if (isDestroyed) return
        loaded = true
        // Lo que ya se escribió mientras cargaba va después de la conversación guardada.
        val nuevos = turnos.toList()
        turnos.clear()
        turnos += saved
        turnos += nuevos
        list.removeAllViews()
        lastDay = 0
        welcome = null
        thinking = null
        if (turnos.isEmpty()) showWelcome() else turnos.takeLast(MOSTRAR).forEach { addBubble(it) }
        if (busy) showThinking()
        scrollToEnd()
        runPending()
    }

    private fun runPending() {
        val action = alCargar ?: return
        alCargar = null
        // Un respiro para que la pantalla termine de dibujarse.
        main.postDelayed({ if (!isDestroyed) action() }, 250L)
    }

    // ---------------------------------------------------------------- Pantalla

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.BG)
        }
        applyInsets(root, root, 0)

        // Barra de arriba: volver, el reactor, nombre y estado, voz y menú.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(6), dp(8))
        }
        bar.addView(iconButton(R.drawable.ic_atras, "Volver") { finish() }, lp(w = dp(44), h = dp(44)))
        reactor = ReactorView(this).apply {
            isClickable = true
            contentDescription = "Callar a Jarvis"
            setOnClickListener { callar() }
        }
        bar.addView(reactor, lp(w = dp(46), h = dp(46), start = dp(2), end = dp(10)))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("JARVIS", 17f, Pal.CYAN, bold = true).apply { letterSpacing = 0.25f }, lp())
        status = label("", 12f, Pal.DIM).apply {
            maxLines = 1
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        titles.addView(status, lp())
        bar.addView(titles, lp(w = 0, weight = 1f))
        muteButton = iconButton(R.drawable.ic_volumen, "Voz de Jarvis") { toggleVoz() }
        bar.addView(muteButton, lp(w = dp(44), h = dp(44)))
        val more = iconButton(R.drawable.ic_menu, "Más opciones") {}
        more.setOnClickListener { showMenu(more) }
        bar.addView(more, lp(w = dp(44), h = dp(44)))
        root.addView(bar, lp())
        root.addView(View(this).apply { setBackgroundColor(Pal.LINE) }, lp(h = dp(1)))

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(list, ViewGroup.LayoutParams(MATCH, WRAP))
        }
        root.addView(scroll, lp(h = 0, weight = 1f))

        // Sugerencias: tocar una la envía (las que terminan en "…" solo la escriben para que la completes).
        chipsBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipsBox)
        }
        sugerencias().forEach { s -> chipsBox.addView(chip(s), lp(w = WRAP, end = dp(8))) }
        root.addView(chipsScroll, lp())

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(12), dp(4), dp(12), dp(12))
        }
        input = EditText(this).apply {
            hint = "Escríbele a Jarvis…"
            textSize = 16f
            setTextColor(Pal.INK)
            setHintTextColor(0x998FB3C7.toInt())
            background = rounded(Pal.SURFACE, 24, Pal.LINE)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            // Se ve en varias líneas, pero Enter envía.
            setHorizontallyScrolling(false)
            maxLines = 5
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                    enviarEscrito()
                    true
                } else {
                    false
                }
            }
            onText { updateActionButton() }
        }
        row.addView(input, lp(w = 0, weight = 1f, end = dp(8)))
        actionButton = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER
            background = RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), rounded(Pal.CYAN, 26), null)
            imageTintList = ColorStateList.valueOf(Pal.BG)
            isClickable = true
            isFocusable = true
            setOnClickListener { if (input.text.isNullOrBlank()) escuchar() else enviarEscrito() }
        }
        row.addView(actionButton, lp(w = dp(52), h = dp(52)))
        root.addView(row, lp())
        updateActionButton()
        return root
    }

    private fun sugerencias(): List<String> = buildList {
        add("¿Qué tengo hoy?")
        add("¿Cómo estará el clima?")
        if (MessageStore.isSupported(this@ChatActivity)) add("¿Quién me escribió?")
        add("Recuérdame…")
        add("Despiértame a las…")
        add("Pon un temporizador de 10 minutos")
        add("Dame una frase para motivarme")
        add("¿A qué hora me acuesto?")
        add("Ayúdame a organizar mi día")
        add("Cuéntame un chiste")
        add("¿Qué sabes de mí?")
    }

    private fun chip(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(Pal.CYAN)
        gravity = Gravity.CENTER
        minHeight = dp(38)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = RippleDrawable(ColorStateList.valueOf(0x5545E0FF), rounded(Pal.SURFACE, 19, Pal.LINE), null)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            if (text.endsWith("…")) {
                input.setText(text.removeSuffix("…") + " ")
                input.setSelection(input.text.length)
                mostrarTeclado()
            } else {
                enviar(text, voz = false)
            }
        }
    }

    private fun iconButton(icon: Int, description: String, onClick: () -> Unit): ImageView = ImageView(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Pal.DIM)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        background = RippleDrawable(ColorStateList.valueOf(0x5545E0FF), null, rounded(Pal.BG, 22))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun updateActionButton() {
        val empty = input.text.isNullOrBlank()
        actionButton.setImageResource(if (empty) R.drawable.ic_mic else R.drawable.ic_enviar)
        actionButton.contentDescription = if (empty) "Hablarle a Jarvis" else "Enviar"
    }

    private fun updateStatus() {
        if (!::status.isInitialized) return
        val sp = speaker
        val speaking = sp?.speaking == true
        reactor.speaking = speaking || busy
        val cerebro = Cerebro.of(prefs.apiKey)
        status.text = when {
            busy -> "Pensando…"
            speaking -> "Hablando · toca el reactor para silenciar"
            cerebro == null -> "Sin IA · solo respuestas básicas"
            else -> "En línea · cerebro ${cerebro.label}"
        }
        status.setTextColor(if (!busy && !speaking && cerebro == null) Pal.WARN else Pal.DIM)
        muteButton.setImageResource(if (prefs.vozChat) R.drawable.ic_volumen else R.drawable.ic_silencio)
        muteButton.contentDescription = if (prefs.vozChat) "Voz activada: tocar para silenciar" else "Voz silenciada: tocar para activar"
    }

    private fun showWelcome() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(18), dp(4), dp(8))
        }
        val hola = if (prefs.coqueta) "Hola, corazón. ¿En qué le ayudo?" else "Hola, ${prefs.name}. ¿En qué le ayudo?"
        box.addView(label(hola, 22f, Pal.INK, bold = true), lp(bottom = dp(10)))
        box.addView(
            label(
                "Pregúnteme lo que quiera, escribiendo o con el micrófono. Conozco su agenda, el clima" +
                    (if (MessageStore.isSupported(this)) ", sus mensajes" else "") +
                    " y su alarma, y también puedo:",
                15f,
                Pal.DIM,
            ),
            lp(bottom = dp(8)),
        )
        listOf(
            "⏰  Cambiar su alarma: «despiértame a las 5:45»",
            "🔔  Recordarle cosas: «recuérdame en 20 minutos sacar la ropa»",
            "⏱  Poner temporizadores: «temporizador de 10 minutos»",
            "🧠  Recordar datos suyos: «recuerda que los martes voy al gimnasio»",
            "🌙  Darle las buenas noches: «activa mis buenas noches a las 10:30»",
            "💬  Ayudarle con tareas, ideas, explicaciones o lo que necesite",
        ).forEach { box.addView(label(it, 14f, Pal.INK), lp(bottom = dp(6))) }
        if (Cerebro.of(prefs.apiKey) == null) {
            val warn = card().apply {
                addView(
                    label(
                        "Sin cerebro con IA solo respondo lo básico: la hora, el clima, su agenda" +
                            (if (MessageStore.isSupported(this@ChatActivity)) ", sus mensajes" else "") +
                            ", su alarma y sus recordatorios. Para conversar de todo, pegue su clave gratis de Gemini.",
                        14f,
                        Pal.WARN,
                    ),
                    lp(),
                )
                addView(
                    pill("Activar el cerebro gratis") { abrirAjustes(MainActivity.SECCION_IA) },
                    lp(top = dp(10)),
                )
            }
            box.addView(warn, lp(top = dp(10)))
        }
        box.addView(
            label("Tocar una respuesta la repite en voz alta; mantenerla presionada la copia.", 12f, Pal.DIM),
            lp(top = dp(12)),
        )
        welcome = box
        list.addView(box, lp())
    }

    private fun removeWelcome() {
        welcome?.let { list.removeView(it) }
        welcome = null
    }

    private fun addBubble(t: Turno) {
        removeWelcome()
        val c = Texto.calendar(t.hora)
        val day = Texto.ymd(c)
        if (day != lastDay) {
            lastDay = day
            list.addView(
                label(diaTexto(c), 12f, Pal.DIM).apply { gravity = Gravity.CENTER },
                lp(top = dp(8), bottom = dp(8)),
            )
        }
        val mine = t.rol == Rol.USUARIO
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (mine) rounded(0xFF0F3A52.toInt(), 18) else rounded(Pal.SURFACE, 18, Pal.LINE)
        }
        if (!mine) {
            bubble.addView(label("JARVIS", 11f, Pal.CYAN, bold = true).apply { letterSpacing = 0.2f }, lp(bottom = dp(4)))
        }
        // Que una burbuja no ocupe todo el ancho.
        val textMax = (resources.displayMetrics.widthPixels * 0.80f).toInt() - dp(56)
        val shown = Texto.sinEtiquetas(t.texto)
        bubble.addView(label(shown, 16f, Pal.INK).apply { maxWidth = textMax }, lp(w = WRAP))
        t.notas.forEach { n ->
            val warn = n.startsWith("⚠")
            bubble.addView(
                label(if (warn) n else "✓ $n", 13f, if (warn) Pal.WARN else Pal.OK).apply { maxWidth = textMax },
                lp(w = WRAP, top = dp(6)),
            )
        }
        bubble.addView(
            label(Texto.hora(c), 10f, Pal.DIM).apply { gravity = Gravity.END },
            lp(top = dp(4)),
        )
        if (!mine) {
            bubble.isClickable = true
            bubble.contentDescription = "Jarvis dijo: $shown. Toca para escucharlo."
            bubble.setOnClickListener { hablar(t.texto, forzar = true) }
        }
        bubble.setOnLongClickListener {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Jarvis", shown))
            toast("Copiado")
            true
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
        }
        wrap.addView(bubble, LinearLayout.LayoutParams(WRAP, WRAP))
        list.addView(wrap, lp(bottom = dp(8)))
    }

    private fun diaTexto(c: Calendar): String {
        val hoy = Calendar.getInstance()
        val ayer = (hoy.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        return when (Texto.ymd(c)) {
            Texto.ymd(hoy) -> "Hoy"
            Texto.ymd(ayer) -> "Ayer"
            else -> Texto.fecha(c).replaceFirstChar { it.uppercase() }
        }
    }

    private fun showThinking() {
        if (thinking != null) return
        removeWelcome()
        val t = label("Pensando", 15f, Pal.DIM).apply {
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rounded(Pal.SURFACE, 18, Pal.LINE)
        }
        thinking = t
        list.addView(t, lp(w = WRAP, bottom = dp(8)))
        main.removeCallbacks(dots)
        main.post(dots)
        scrollToEnd()
    }

    private fun hideThinking() {
        thinking?.let { list.removeView(it) }
        thinking = null
        main.removeCallbacks(dots)
    }

    private fun scrollToEnd() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------------------------------------------------------------- Conversar

    private fun enviarEscrito() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        enviar(text, voz = false)
    }

    private fun enviar(texto: String, voz: Boolean) {
        val text = texto.trim()
        if (text.isEmpty()) return
        if (busy) {
            toast("Un momento: todavía estoy pensando la respuesta anterior.")
            return
        }
        speaker?.stop()
        porVoz = voz
        val turno = Turno(Rol.USUARIO, text)
        turnos += turno
        addBubble(turno)
        io.execute { Charla.agregar(applicationContext, turno) }
        busy = true
        updateStatus()
        showThinking()
        val historial = turnos.toList()
        val myGen = ++gen
        val app = applicationContext
        Thread {
            val r = Asistente.responder(app, historial)
            main.post { onRespuesta(myGen, r, text) }
        }.start()
    }

    private fun onRespuesta(myGen: Int, r: Asistente.Respuesta, pregunta: String) {
        if (myGen != gen) return
        if (isDestroyed) {
            // Saliste del chat mientras pensaba: igual hago lo que pediste (alarma, recordatorio…)
            // y guardo la respuesta para que la veas al volver.
            val app = applicationContext
            val notas = Asistente.ejecutar(app, r.acciones, segundoPlano = true) + listOfNotNull(r.aviso?.let { "⚠ $it" })
            val turno = Turno(Rol.JARVIS, r.texto, notas = notas)
            Thread { Charla.agregar(app, turno) }.start()
            return
        }
        busy = false
        hideThinking()
        val notas = Asistente.ejecutar(this, r.acciones) + listOfNotNull(r.aviso?.let { "⚠ $it" })
        val turno = Turno(Rol.JARVIS, r.texto, notas = notas)
        turnos += turno
        addBubble(turno)
        io.execute { Charla.agregar(applicationContext, turno) }
        scrollToEnd()
        updateStatus()
        // Solo si la respuesta se dijo en voz alta: si no, no daría tiempo de leerla.
        val seguir = porVoz && prefs.charlaContinua && prefs.vozChat && voiceReady && !Asistente.esDespedida(pregunta)
        hablar(r.texto) { if (seguir && !isDestroyed && hasWindowFocus()) escuchar() }
    }

    /** Dice la respuesta si la voz del chat está activada (o si tocaste la burbuja: [forzar]). */
    private fun hablar(texto: String, forzar: Boolean = false, onDone: (() -> Unit)? = null) {
        val sp = speaker
        if ((!prefs.vozChat && !forzar) || sp == null || !voiceReady) {
            onDone?.invoke()
            return
        }
        avisarVolumen()
        sp.speak(texto, flush = true, phoneVoice = !prefs.chatVozIa) {
            updateStatus()
            onDone?.invoke()
        }
        updateStatus()
    }

    private fun callar() {
        speaker?.stop()
        updateStatus()
    }

    private fun toggleVoz() {
        prefs.vozChat = !prefs.vozChat
        if (!prefs.vozChat) speaker?.stop()
        toast(if (prefs.vozChat) "Jarvis te responderá en voz alta" else "Jarvis solo te responderá por escrito")
        updateStatus()
    }

    private fun avisarVolumen() {
        if (volumeWarned) return
        val am = getSystemService(AudioManager::class.java) ?: return
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            volumeWarned = true
            toast("Tu volumen multimedia está en cero: súbelo para oír a Jarvis.")
        }
    }

    // ---------------------------------------------------------------- Voz

    /** Abre el reconocimiento de voz del teléfono (el de Google) y envía lo que digas. */
    private fun escuchar() {
        if (busy) return
        speaker?.stop()
        updateStatus()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, idioma())
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Háblele a Jarvis")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        try {
            startActivityForResult(intent, REQ_VOZ)
        } catch (e: ActivityNotFoundException) {
            toast("Tu teléfono no tiene reconocimiento de voz: instala o activa la app de Google. Mientras, escríbeme.")
            mostrarTeclado()
        }
    }

    /** El español del teléfono (es-PE, es-MX…) o, si el teléfono está en otro idioma, el de Perú. */
    private fun idioma(): String {
        val l = Locale.getDefault()
        return if (l.language == "es" && l.country.isNotBlank()) l.toLanguageTag() else "es-PE"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VOZ) return
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (resultCode == RESULT_OK && !text.isNullOrEmpty()) {
            enviar(text.replaceFirstChar { it.uppercase() }, voz = true)
        }
    }

    private fun mostrarTeclado() {
        input.requestFocus()
        input.post {
            getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // ---------------------------------------------------------------- Menú

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "Borrar la conversación")
        menu.menu.add(0, 2, 1, "Lo que Jarvis sabe de ti")
        menu.menu.add(0, 3, 2, if (prefs.charlaContinua) "Conversación por voz: continua ✓" else "Conversación por voz: continua")
        menu.menu.add(0, 4, 3, "Hacer de Jarvis tu asistente")
        menu.menu.add(0, 5, 4, "Ajustes")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> confirmarBorrar()
                2 -> abrirAjustes(MainActivity.SECCION_SOBRE_TI)
                3 -> {
                    prefs.charlaContinua = !prefs.charlaContinua
                    toast(
                        if (prefs.charlaContinua) {
                            "Cuando me hables por voz, al responder te volveré a escuchar"
                        } else {
                            "Cuando me hables por voz, solo responderé (toca el micrófono para seguir)"
                        },
                    )
                }
                4 -> abrirAjustes(MainActivity.SECCION_ASISTENTE)
                5 -> abrirAjustes(null)
            }
            true
        }
        menu.show()
    }

    private fun confirmarBorrar() {
        AlertDialog.Builder(this)
            .setTitle("¿Borrar la conversación?")
            .setMessage("Se borran los mensajes del chat. Lo que Jarvis sabe de ti y tus recordatorios se quedan.")
            .setPositiveButton("Borrar") { _, _ ->
                gen++
                busy = false
                hideThinking()
                speaker?.stop()
                turnos.clear()
                io.execute { Charla.borrar(applicationContext) }
                list.removeAllViews()
                lastDay = 0
                showWelcome()
                updateStatus()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun abrirAjustes(seccion: String?) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_SECCION, seccion),
        )
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
