package com.alederosee.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.InputType
import android.text.format.DateFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/** Pantalla principal: hora de la alarma, voz, clave opcional de IA y permisos. */
class MainActivity : Activity() {

    private companion object {
        const val REQ_NOTIFICATIONS = 1
        const val REQ_CALENDAR = 2
        val DIAS = listOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")
        const val DOWNLOADS = "https://github.com/ALEDEROSEE/ALEDEROSEE/releases/tag/jarvis-latest"
        const val GOOGLE_TTS = "com.google.android.tts"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var speaker: Speaker? = null

    /** null mientras carga el motor de voz. */
    private var voiceReady: Boolean? = null
    private var binding = false
    private val asked = mutableSetOf<String>()

    private lateinit var timeText: TextView
    private lateinit var nextText: TextView
    private lateinit var enabledSwitch: Switch
    private val dayChips = mutableListOf<TextView>()
    private lateinit var cityStatus: TextView
    private lateinit var voiceSpinner: Spinner
    private lateinit var voiceNote: TextView
    private lateinit var voiceFix: TextView
    private lateinit var keyInput: EditText
    private lateinit var aiStatus: TextView
    private lateinit var permsBox: LinearLayout
    private lateinit var lastText: TextView
    private var voiceNames: List<String?> = listOf(null)
    private var voicePos = 0

    private var voiceLabels: List<String> = emptyList()
    private var voicesShown = false
    private lateinit var maleKind: TextView
    private lateinit var femaleKind: TextView
    private lateinit var voiceStatus: TextView
    private lateinit var voiceTip: TextView
    private lateinit var pitchBar: SeekBar

    /** false si el teléfono no tiene ninguna voz del tipo elegido (masculina o femenina). */
    private var kindAvailable = true

    /** Mide el tono de las voces nuevas. Cada voz se intenta una sola vez. */
    private var probe: VoiceProbe? = null
    private val probeTried = mutableSetOf<String>()

    private val ticker = object : Runnable {
        override fun run() {
            updateNext()
            main.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
        speaker = Speaker(this) { ok -> onVoiceReady(ok) }
        AlarmScheduler.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            asked += Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        main.post(ticker)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        probe?.cancel()
        probe = null
        speaker?.shutdown()
        speaker = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    // ---------------------------------------------------------------- Pantalla

    private fun buildUi(): View {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Pal.BG)
            clipToPadding = false
            addView(content, ViewGroup.LayoutParams(MATCH, WRAP))
        }
        applyInsets(scroll, content, dp(20))

        content.addView(
            label("JARVIS", 28f, Pal.CYAN, bold = true).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0.4f
            },
            lp(),
        )
        content.addView(
            label("Tu despertador que te habla", 14f, Pal.DIM).apply { gravity = Gravity.CENTER },
            lp(bottom = dp(4)),
        )

        // El reactor con la hora: tocarlo abre el selector de hora.
        val stage = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Cambiar la hora de la alarma"
            setOnClickListener { pickTime() }
        }
        stage.addView(ReactorView(this), FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))
        val timeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        timeText = label("", 46f, Pal.INK, bold = true).apply { gravity = Gravity.CENTER }
        timeBox.addView(timeText, lp(w = WRAP))
        timeBox.addView(label("toca para cambiar", 12f, Pal.DIM).apply { gravity = Gravity.CENTER }, lp(w = WRAP))
        stage.addView(timeBox, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        content.addView(stage, lp(h = dp(262)))

        nextText = label("", 15f, Pal.DIM).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(nextText, lp(bottom = dp(18)))

        content.addView(alarmCard(), lp(bottom = dp(14)))
        content.addView(voiceCard(), lp(bottom = dp(14)))
        content.addView(aiCard(), lp(bottom = dp(14)))
        content.addView(permissionsCard(), lp(bottom = dp(14)))
        content.addView(lastCard(), lp(bottom = dp(14)))
        content.addView(
            label(footer(), 12f, Pal.DIM).apply { gravity = Gravity.CENTER },
            lp(top = dp(4), bottom = dp(8)),
        )
        return scroll
    }

    private fun alarmCard(): View = card("Alarma").apply {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(label("Alarma activada", 16f), lp(w = 0, weight = 1f))
        enabledSwitch = themedSwitch("Alarma activada").apply {
            setOnCheckedChangeListener { _, on ->
                if (!binding) {
                    prefs.enabled = on
                    onScheduleChanged(speak = on)
                }
            }
        }
        row.addView(enabledSwitch, lp(w = WRAP))
        addView(row, lp())

        addView(label("Días", 13f, Pal.DIM), lp(top = dp(12), bottom = dp(6)))
        val days = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 7) {
            val chip = TextView(this@MainActivity).apply {
                text = Texto.INICIALES[i]
                gravity = Gravity.CENTER
                textSize = 15f
                contentDescription = DIAS[i]
                setOnClickListener {
                    prefs.days = prefs.days xor (1 shl i)
                    updateChips()
                    onScheduleChanged(speak = false)
                }
            }
            dayChips += chip
            days.addView(chip, lp(w = 0, h = dp(42), weight = 1f, start = dp(3), end = dp(3)))
        }
        addView(days, lp())

        val buttons = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(pill("Probar alarma", primary = true) { testAlarm() }, lp(w = 0, weight = 1f, end = dp(6)))
        buttons.addView(pill("Probar voz") { testVoice() }, lp(w = 0, weight = 1f, start = dp(6)))
        addView(buttons, lp(top = dp(16)))
        addView(
            label("Jarvis habla por el volumen de ALARMA. Durante la alarma lo sube al 80 % si está más bajo.", 12f, Pal.DIM),
            lp(top = dp(10)),
        )
    }

    private fun voiceCard(): View = card("Personalizar").apply {
        addView(label("¿Cómo quieres que te llame?", 13f, Pal.DIM), lp(bottom = dp(6)))
        addView(input("señor", prefs.nameRaw).apply { onText { prefs.nameRaw = it } }, lp())

        addView(label("Ciudad para el clima", 13f, Pal.DIM), lp(top = dp(14), bottom = dp(6)))
        val cityRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cityRow.addView(
            input("Arequipa", prefs.city).apply {
                onText {
                    prefs.city = it
                    cityStatus.text = ""
                }
            },
            lp(w = 0, weight = 1f),
        )
        cityRow.addView(pill("Comprobar") { checkWeather() }.apply { textSize = 13f }, lp(w = WRAP, start = dp(8)))
        addView(cityRow, lp())
        cityStatus = label("", 13f, Pal.DIM)
        addView(cityStatus, lp(top = dp(6)))

        addView(label("Tipo de voz", 13f, Pal.DIM), lp(top = dp(14), bottom = dp(6)))
        val kinds = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        maleKind = pill("Masculina · Jarvis") { chooseKind(female = false) }
        femaleKind = pill("Femenina · joven") { chooseKind(female = true) }
        kinds.addView(maleKind, lp(w = 0, weight = 1f, end = dp(6)))
        kinds.addView(femaleKind, lp(w = 0, weight = 1f, start = dp(6)))
        addView(kinds, lp())

        addView(label("Voz", 13f, Pal.DIM), lp(top = dp(14), bottom = dp(6)))
        voiceSpinner = Spinner(this@MainActivity).apply {
            background = rounded(Pal.BG, 12, Pal.LINE)
            setPopupBackgroundDrawable(rounded(Pal.SURFACE, 12, Pal.LINE))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (position == voicePos) return
                    voicePos = position
                    val name = voiceNames.getOrNull(position)
                    prefs.voiceName = name
                    // Si eliges una voz del otro tipo, el efecto y el estilo la siguen.
                    when (name?.let { Speaker.gender(prefs, it) }) {
                        Speaker.Gender.FEMENINA -> prefs.femaleVoice = true
                        Speaker.Gender.MASCULINA -> prefs.femaleVoice = false
                        else -> Unit
                    }
                    showKind()
                    speaker?.applyPrefs()
                    sample()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        addView(voiceSpinner, lp(h = dp(50)))
        setVoiceItems(listOf("Cargando voces…"), listOf(null))
        voiceStatus = label("", 12f, Pal.DIM).apply { visibility = View.GONE }
        addView(voiceStatus, lp(top = dp(6)))
        voiceNote = label("", 13f, Pal.WARN).apply { visibility = View.GONE }
        addView(voiceNote, lp(top = dp(8)))
        voiceFix = pill("Instalar voces en español") { installVoices() }.apply { visibility = View.GONE }
        addView(voiceFix, lp(top = dp(8)))

        val fxRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fxText = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        fxText.addView(label("Efecto Jarvis", 16f), lp())
        fxText.addView(
            label("Procesa la voz para que suene a asistente de IA: más nítida y con un eco digital suave.", 12f, Pal.DIM),
            lp(top = dp(2)),
        )
        fxRow.addView(fxText, lp(w = 0, weight = 1f))
        fxRow.addView(
            themedSwitch("Efecto Jarvis").apply {
                isChecked = prefs.jarvisEffect
                setOnCheckedChangeListener { _, on ->
                    prefs.jarvisEffect = on
                    sample()
                }
            },
            lp(w = WRAP, start = dp(8)),
        )
        addView(fxRow, lp(top = dp(16)))

        addView(
            slider("Velocidad", 50, 150, (prefs.speechRate * 100).roundToInt(), { "$it %" }, {
                prefs.speechRate = it / 100f
            }) { applyAndSample() },
        )
        val pitchSlider = slider("Tono (más bajo = más grave)", 50, 150, (prefs.pitch * 100).roundToInt(), { "$it %" }, {
            prefs.pitch = it / 100f
        }) { applyAndSample() }
        pitchBar = (pitchSlider as ViewGroup).getChildAt(1) as SeekBar
        addView(pitchSlider)
        voiceTip = label("", 12f, Pal.DIM)
        addView(voiceTip, lp(top = dp(10)))
        addView(
            slider("Posponer", 1, 30, prefs.snoozeMinutes, { "$it min" }, { prefs.snoozeMinutes = it }),
        )
        showKind()
    }

    private fun aiCard(): View = card("Cerebro con IA (opcional)").apply {
        addView(
            label(
                "Con una clave de la API de Anthropic, Claude redacta cada mañana un informe distinto, " +
                    "con una frase motivacional nueva que no repite. Sin clave, Jarvis usa su propio " +
                    "repertorio de ${Phrases.size} frases: una distinta cada día.",
                14f,
            ),
            lp(),
        )
        keyInput = input(
            "Pega aquí tu clave (sk-ant-…)",
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        addView(keyInput, lp(top = dp(12)))
        val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pill("Guardar clave", primary = true) { saveKey() }, lp(w = 0, weight = 1f, end = dp(6)))
        row.addView(
            pill("Borrar") {
                prefs.apiKey = ""
                prefs.lastAiError = ""
                updateAiStatus()
                toast("Clave borrada")
            },
            lp(w = 0, weight = 1f, start = dp(6)),
        )
        addView(row, lp(top = dp(10)))
        aiStatus = label("", 13f, Pal.DIM)
        addView(aiStatus, lp(top = dp(10)))
        addView(
            label(
                "Privacidad: con clave, cada mañana se envían a Anthropic el clima, tus eventos de hoy" +
                    (if (MessageStore.isSupported(this@MainActivity)) " y los mensajes recibidos (remitente y texto)" else "") +
                    " para redactar el informe. Sin clave, solo sale del " +
                    "teléfono la consulta del clima (a Open-Meteo, con tu ciudad). La clave se guarda solo en " +
                    "este teléfono y la API se cobra por uso en tu cuenta de Anthropic. Créala en " +
                    "console.anthropic.com, en la sección API Keys.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(10)),
        )
    }

    private fun permissionsCard(): View = card("Permisos").apply {
        addView(label("Para que Jarvis suene a la hora y sepa qué contarte:", 14f), lp(bottom = dp(4)))
        permsBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        addView(permsBox, lp())
    }

    private fun lastCard(): View = card("Último informe").apply {
        lastText = label("", 14f).apply { setTextIsSelectable(true) }
        addView(lastText, lp())
    }

    private fun slider(
        title: String,
        from: Int,
        to: Int,
        value: Int,
        format: (Int) -> String,
        onChange: (Int) -> Unit,
        onDone: (() -> Unit)? = null,
    ): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = label("", 13f, Pal.DIM)
        fun show(v: Int) {
            head.text = "$title: ${format(v)}"
        }
        show(value)
        box.addView(head, lp(top = dp(14)))
        val bar = SeekBar(this).apply {
            max = to - from
            progress = (value - from).coerceIn(0, to - from)
            progressTintList = ColorStateList.valueOf(Pal.CYAN)
            thumbTintList = ColorStateList.valueOf(Pal.CYAN)
            progressBackgroundTintList = ColorStateList.valueOf(Pal.LINE)
            contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    show(progress + from)
                    if (fromUser) onChange(progress + from)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    onDone?.invoke()
                }
            })
        }
        box.addView(bar, lp(h = dp(40)))
        return box
    }

    private fun footer(): String {
        val version = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        return "Jarvis ${version.orEmpty()} · Tus ajustes se guardan solo en este teléfono."
    }

    // ---------------------------------------------------------------- Estado

    private fun refresh() {
        binding = true
        enabledSwitch.isChecked = prefs.enabled
        binding = false
        timeText.text = displayTime(prefs.hour, prefs.minute)
        updateNext()
        updateChips()
        if (voiceReady == true) loadVoices() else updateVoiceNote()
        updateAiStatus()
        buildPerms()
        lastText.text = prefs.lastBriefing.ifBlank {
            "Todavía no hay informes. Toca \"Probar alarma\" para escuchar uno ahora mismo."
        }
    }

    private fun displayTime(h: Int, m: Int): String {
        val c = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
        }
        return DateFormat.getTimeFormat(this).format(c.time)
    }

    private fun updateNext() {
        val at = AlarmScheduler.nextTrigger(prefs)
        nextText.text = when {
            !prefs.enabled -> "Alarma apagada. Actívala abajo o toca la hora."
            at == null -> "Elige al menos un día."
            else -> {
                val c = Texto.calendar(at)
                "Sonará ${Texto.cuandoDia(at)} a " +
                    "${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))} · " +
                    Texto.falta(at - System.currentTimeMillis())
            }
        }
        nextText.setTextColor(if (prefs.enabled && at != null) Pal.CYAN else Pal.DIM)
    }

    private fun updateChips() {
        dayChips.forEachIndexed { i, chip ->
            val on = (prefs.days and (1 shl i)) != 0
            chip.background = rounded(if (on) Pal.CYAN else Pal.BG, 21, if (on) null else Pal.LINE)
            chip.setTextColor(if (on) Pal.BG else Pal.DIM)
            chip.isSelected = on
        }
    }

    private fun updateAiStatus() {
        val key = prefs.apiKey
        val tail = key.takeLast(4)
        aiStatus.text = when {
            key.isBlank() -> "Estado: sin clave. Jarvis usa su repertorio propio."
            prefs.lastAiError.isNotBlank() ->
                "Clave guardada (…$tail). El último intento falló: ${prefs.lastAiError}. " +
                    "Ese día se usó el repertorio propio."
            else -> "Clave guardada (…$tail). Claude redactará el próximo informe."
        }
        aiStatus.setTextColor(if (key.isNotBlank() && prefs.lastAiError.isNotBlank()) Pal.WARN else Pal.DIM)
        keyInput.hint = if (key.isBlank()) "Pega aquí tu clave (sk-ant-…)" else "Clave guardada · pega otra para cambiarla"
    }

    private fun onScheduleChanged(speak: Boolean) {
        val at = AlarmScheduler.schedule(this)
        updateNext()
        if (speak && at != null && voiceReady == true) {
            val c = Texto.calendar(at)
            speaker?.speak(
                "Entendido, ${prefs.name}. Lo despertaré ${Texto.cuandoDia(at)} a " +
                    "${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}.",
                flush = true,
            )
        }
    }

    // ---------------------------------------------------------------- Acciones

    private fun pickTime() {
        TimePickerDialog(
            this,
            { _, h, m ->
                prefs.hour = h
                prefs.minute = m
                prefs.enabled = true
                refresh()
                onScheduleChanged(speak = true)
            },
            prefs.hour,
            prefs.minute,
            DateFormat.is24HourFormat(this),
        ).show()
    }

    private fun testAlarm() {
        if (AlarmService.instance != null) {
            startActivity(Intent(this, AlarmActivity::class.java))
            return
        }
        speaker?.stop()
        AlarmService.start(this, test = true)
    }

    private fun testVoice() {
        when (voiceReady) {
            null -> toast("La voz todavía se está cargando…")
            false -> toast("No encontré un motor de voz. Instala \"Speech Services by Google\".")
            true -> {
                warnIfSilent()
                speaker?.speak("${Briefing.greeting(prefs)} Así le hablaré cada mañana.", flush = true)
            }
        }
    }

    private fun sample() {
        if (voiceReady != true) return
        warnIfSilent()
        speaker?.speak("Así sonará mi voz cada mañana, ${prefs.name}.", flush = true)
    }

    private fun applyAndSample() {
        speaker?.applyPrefs()
        sample()
    }

    private fun warnIfSilent() {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (am.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
            toast("Tu volumen de alarma está en cero: súbelo para oír a Jarvis.")
        }
    }

    private fun checkWeather() {
        val city = prefs.city
        if (city.isBlank()) {
            cityStatus.text = "Escribe una ciudad."
            return
        }
        cityStatus.setTextColor(Pal.DIM)
        cityStatus.text = "Consultando…"
        Thread {
            val result = try {
                val w = Weather.fetch(prefs)
                if (w == null) {
                    "No encontré \"$city\". Prueba con el nombre de la ciudad sin abreviaturas."
                } else {
                    val now = w.ahora?.let { "${it.roundToInt()} °C, " }.orEmpty()
                    "✓ ${w.lugar}: $now${Weather.describe(w.codigoAhora)}."
                }
            } catch (e: Exception) {
                Log.w(TAG, "Clima", e)
                "Sin conexión. Se volverá a intentar al sonar la alarma."
            }
            main.post {
                if (!isDestroyed) {
                    cityStatus.setTextColor(if (result.startsWith("✓")) Pal.OK else Pal.WARN)
                    cityStatus.text = result
                }
            }
        }.start()
    }

    private fun saveKey() {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) {
            toast("Pega la clave primero")
            return
        }
        prefs.apiKey = key
        prefs.lastAiError = ""
        keyInput.setText("")
        updateAiStatus()
        toast(if (key.startsWith("sk-ant-")) "Clave guardada" else "Guardada, aunque no parece una clave de Anthropic")
    }

    // ---------------------------------------------------------------- Voz

    private fun onVoiceReady(ok: Boolean) {
        if (isDestroyed) return
        voiceReady = ok
        if (ok) {
            loadVoices()
        } else {
            setVoiceItems(listOf("Sin voz disponible"), listOf(null))
            updateVoiceNote()
        }
    }

    /** Llena la lista de voces. Se repite al volver a la app, por si instalaste voces nuevas. */
    private fun loadVoices() {
        val sp = speaker ?: return
        val voices = sp.spanishVoices()
        val kind = if (prefs.femaleVoice) Speaker.Gender.FEMENINA else Speaker.Gender.MASCULINA
        kindAvailable = voices.any { Speaker.gender(prefs, it.name) == kind }
        val names = listOf<String?>(null) + voices.map { it.name }
        val labels = listOf("Automática (recomendada)") + voices.map { voiceLabel(it) }
        if (!voicesShown || names != voiceNames || labels != voiceLabels) {
            voicesShown = true
            setVoiceItems(labels, names)
            // Si apareció una voz mejor, la automática la toma.
            sp.applyPrefs()
        }
        probeVoices(voices)
        updateVoiceNote()
    }

    /**
     * Los nombres de las voces no dicen si son de hombre o de mujer: la app genera una frase con cada
     * voz nueva y mide su tono. Solo las que funcionan sin internet; se hace una vez por voz.
     */
    private fun probeVoices(voices: List<Voice>) {
        if (probe != null) return
        val todo = voices
            .filter { !it.isNetworkConnectionRequired && prefs.voicePitch(it.name) == 0f && it.name !in probeTried }
            .map { it.name }
        if (todo.isEmpty()) return
        probeTried += todo
        voiceStatus.text = "Escuchando las voces de tu teléfono para saber cuáles son femeninas y masculinas…"
        voiceStatus.visibility = View.VISIBLE
        probe = VoiceProbe(this, todo, { name, hz -> prefs.setVoicePitch(name, if (hz > 0f) hz else -1f) }) {
            probe = null
            voiceStatus.visibility = View.GONE
            loadVoices()
        }.also { it.start() }
    }

    /** Masculina (Jarvis) o femenina: cambia la voz automática, el tono y el efecto. */
    private fun chooseKind(female: Boolean) {
        if (prefs.femaleVoice != female) {
            prefs.femaleVoice = female
            prefs.voiceName = null
            prefs.pitch = if (female) 1.05f else 0.85f
            pitchBar.progress = (prefs.pitch * 100).roundToInt() - 50
            showKind()
            if (voiceReady == true) {
                voicesShown = false
                loadVoices()
            }
        }
        sample()
    }

    private fun showKind() {
        val female = prefs.femaleVoice
        markChoice(maleKind, !female)
        markChoice(femaleKind, female)
        voiceTip.text = if (female) {
            "Para una voz joven y clara: elige una \"femenina\", deja el tono entre 100 y 110 % y el efecto Jarvis activado."
        } else {
            "Para que suene más a Jarvis: elige una voz \"masculina\", deja el tono entre 80 y 90 % y el efecto Jarvis activado."
        }
    }

    private fun markChoice(v: TextView, on: Boolean) {
        v.setTextColor(if (on) Pal.BG else Pal.CYAN)
        v.background = RippleDrawable(
            ColorStateList.valueOf(0x5545E0FF),
            rounded(if (on) Pal.CYAN else 0x00000000, 24, if (on) null else Pal.CYAN),
            null,
        )
        v.isSelected = on
    }

    private fun setVoiceItems(labels: List<String>, names: List<String?>) {
        voiceNames = names
        voiceLabels = labels
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getView(position, convertView, parent))

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getDropDownView(position, convertView, parent))

            private fun style(v: View): View {
                (v as? TextView)?.apply {
                    setTextColor(Pal.INK)
                    textSize = 15f
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                return v
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        voiceSpinner.adapter = adapter
        voicePos = names.indexOf(prefs.voiceName).coerceAtLeast(0)
        voiceSpinner.setSelection(voicePos, false)
    }

    private fun voiceLabel(v: Voice): String {
        val country = v.locale.getDisplayCountry(Locale.forLanguageTag("es")).ifBlank { "general" }
        val id = v.name.substringAfter("-x-", "").substringBefore("-").ifBlank { v.name }
        val kind = when (Speaker.gender(prefs, v.name)) {
            Speaker.Gender.FEMENINA -> " · femenina"
            Speaker.Gender.MASCULINA -> " · masculina"
            Speaker.Gender.DESCONOCIDA -> ""
        }
        val net = if (v.isNetworkConnectionRequired) " · usa internet" else ""
        return "Español ($country) · $id$kind$net"
    }

    private fun updateVoiceNote() {
        val message = when {
            voiceReady == false ->
                "No encontré un motor de texto a voz. Instala \"Speech Services by Google\" desde Play Store."
            voiceReady == true && speaker?.missingSpanish == true ->
                "Tu motor de voz no tiene español instalado. Instálalo para que Jarvis te hable bien."
            voiceReady == true && !kindAvailable && probe == null -> {
                val kind = if (prefs.femaleVoice) "femenina" else "masculina"
                "No encontré una voz $kind en español. En las voces de Google, descarga " +
                    "\"Español (Estados Unidos)\" o \"Español (España)\" y luego elige aquí una \"$kind\"."
            }
            else -> null
        }
        voiceNote.visibility = if (message != null) View.VISIBLE else View.GONE
        voiceFix.visibility = voiceNote.visibility
        voiceNote.text = message.orEmpty()
    }

    private fun installVoices() {
        // El motor de Google es el que trae voces masculinas en español: su instalador de voces o,
        // si no lo tienes, su página en Play Store.
        val store = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$GOOGLE_TTS"))
        val google = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(GOOGLE_TTS)
        if (google.resolveActivity(packageManager) != null) {
            open(google, store)
        } else {
            open(store, Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
        }
    }

    private fun themedSwitch(description: String): Switch = Switch(this).apply {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Pal.CYAN, Pal.DIM))
        trackTintList = ColorStateList(states, intArrayOf(0x8045E0FF.toInt(), Pal.LINE))
        contentDescription = description
    }

    // ---------------------------------------------------------------- Permisos

    private fun buildPerms() {
        permsBox.removeAllViews()
        if (Build.VERSION.SDK_INT >= 33) {
            permRow(
                "Notificaciones",
                "Para mostrar la alarma a pantalla completa con sus botones.",
                granted(Manifest.permission.POST_NOTIFICATIONS),
                "Permitir",
            ) { askOrSettings(Manifest.permission.POST_NOTIFICATIONS, REQ_NOTIFICATIONS) { openNotificationSettings() } }
        }
        permRow(
            "Calendario",
            "Para contarte tus eventos de hoy. Solo lectura.",
            CalendarSource.hasPermission(this),
            "Permitir",
        ) { askOrSettings(Manifest.permission.READ_CALENDAR, REQ_CALENDAR) { open(appDetails()) } }

        val listenerOn = MessageStore.isListenerEnabled(this)
        if (!MessageStore.isSupported(this)) {
            permRow(
                "Mensajes (versión completa)",
                "Esta versión no lee tus mensajes: Google bloquea instalar desde el navegador las apps que " +
                    "leen notificaciones. Si quieres que Jarvis te diga quién te escribió, instala " +
                    "Jarvis-completa.apk desde la PC (los pasos están en la página de descarga).",
                null,
                "Ver cómo",
            ) { open(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOADS))) }
        } else if (listenerOn) {
            val n = MessageStore.since(this, System.currentTimeMillis() - 24 * 3_600_000L).size
            permRow("Leer mensajes", "Activo. Mensajes de las últimas 24 h: $n (se borran solos).", true, "") {}
        } else {
            permRow(
                "Leer mensajes",
                "Para decirte quién te escribió (WhatsApp, Telegram, Gmail…). Si Android dice " +
                    "\"Ajuste restringido\": toca \"Info de la app\", abre el menú ⋮, elige " +
                    "\"Permitir ajustes restringidos\" y vuelve a tocar \"Activar\".",
                false,
                "Activar",
                "Info de la app" to { open(appDetails()) },
            ) { openListenerSettings() }
        }
        if (Build.VERSION.SDK_INT >= 31 && !AlarmScheduler.canExact(this)) {
            permRow("Alarmas exactas", "Para sonar al minuto exacto.", false, "Permitir") {
                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri()), appDetails())
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val ok = getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() ?: true
            permRow("Pantalla completa", "Para que la alarma aparezca sobre la pantalla de bloqueo.", ok, "Permitir") {
                open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, packageUri()), appDetails())
            }
        }
        val unrestricted = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: true
        permRow(
            "Batería sin restricciones",
            "Para que el ahorro de batería no la apague de noche.",
            unrestricted,
            "Quitar límite",
        ) { requestBatteryExemption() }
        if (isXiaomi()) {
            permRow(
                "Xiaomi: inicio automático",
                "En los Xiaomi activa el inicio automático de Jarvis o la alarma puede no sonar.",
                null,
                "Abrir",
            ) { openXiaomiAutostart() }
            permRow(
                "Xiaomi: otros permisos",
                "Activa \"Mostrar en pantalla de bloqueo\" y \"Mostrar ventanas emergentes mientras se ejecuta en segundo plano\".",
                null,
                "Abrir",
            ) { openXiaomiPermissions() }
        }
    }

    /** Una fila de permiso: verde si está listo, naranja si falta, amarillo si no se puede comprobar. */
    private fun permRow(
        title: String,
        detail: String,
        ok: Boolean?,
        action: String,
        extra: Pair<String, () -> Unit>? = null,
        onClick: () -> Unit,
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val state = when (ok) {
                true -> "listo"
                false -> "falta"
                null -> "revisar"
            }
            contentDescription = "$title, $state. $detail"
        }
        val (mark, color) = when (ok) {
            true -> "✓  " to Pal.OK
            false -> "!  " to Pal.WARN
            null -> "•  " to Pal.GOLD
        }
        texts.addView(label(mark + title, 15f, color, bold = true), lp())
        texts.addView(label(detail, 13f, Pal.DIM), lp(top = dp(2)))
        row.addView(texts, lp(w = 0, weight = 1f))
        if (ok != true) {
            val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            buttons.addView(smallPill(action, onClick), lp(w = MATCH))
            if (extra != null) buttons.addView(smallPill(extra.first, extra.second), lp(w = MATCH, top = dp(6)))
            row.addView(buttons, lp(w = WRAP, start = dp(10)))
        }
        permsBox.addView(row, lp())
    }

    private fun smallPill(text: String, onClick: () -> Unit): TextView = pill(text) { onClick() }.apply {
        textSize = 13f
        minHeight = dp(40)
    }

    private fun granted(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Primero pide el permiso; si Android ya no muestra el diálogo, abre los ajustes. */
    private fun askOrSettings(permission: String, request: Int, fallback: () -> Unit) {
        if (permission !in asked || shouldShowRequestPermissionRationale(permission)) {
            asked += permission
            requestPermissions(arrayOf(permission), request)
        } else {
            fallback()
        }
    }

    private fun packageUri(): Uri = Uri.parse("package:$packageName")

    private fun appDetails(): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri())

    private fun openNotificationSettings() {
        open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName), appDetails())
    }

    private fun openListenerSettings() {
        val generic = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        if (Build.VERSION.SDK_INT >= 30) {
            val component = MessageStore.listenerComponent(this).flattenToString()
            open(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component),
                generic,
            )
        } else {
            open(generic)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        open(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
    }

    private fun isXiaomi(): Boolean =
        listOf(Build.MANUFACTURER, Build.BRAND).any { it.lowercase(Locale.ROOT) in setOf("xiaomi", "redmi", "poco") }

    private fun openXiaomiAutostart() {
        open(
            Intent().setComponent(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ),
            appDetails(),
        )
    }

    private fun openXiaomiPermissions() {
        open(
            Intent("miui.intent.action.APP_PERM_EDITOR")
                .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                .putExtra("extra_pkgname", packageName),
            appDetails(),
        )
    }

    private fun open(intent: Intent, fallback: Intent? = null) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                if (fallback == null) throw e
                startActivity(fallback)
            } catch (_: Exception) {
                toast("No pude abrir los ajustes. Búscalo en Ajustes > Aplicaciones > Jarvis.")
            }
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
