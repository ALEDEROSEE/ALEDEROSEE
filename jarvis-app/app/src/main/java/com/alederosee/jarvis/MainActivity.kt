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
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.InputType
import android.text.TextUtils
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

/** Pantalla principal: hora de la alarma, voz (del teléfono o de ElevenLabs), clave opcional de IA y permisos. */
class MainActivity : Activity() {

    private companion object {
        const val REQ_NOTIFICATIONS = 1
        const val REQ_CALENDAR = 2
        val DIAS = listOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")
        const val DOWNLOADS = "https://github.com/ALEDEROSEE/ALEDEROSEE/releases/tag/jarvis-latest"
        const val GOOGLE_TTS = "com.google.android.tts"
        const val AI_TEST_TIMEOUT_MS = 45_000L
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
    private lateinit var aiTestButton: TextView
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
    /** El interruptor de la personalidad coqueta: solo se ve con voz de mujer. */
    private var flirtyRow: View? = null
    private lateinit var pitchBar: SeekBar

    /** false si el teléfono no tiene ninguna voz del tipo elegido (masculina o femenina). */
    private var kindAvailable = true

    /** Mide el tono de las voces nuevas. Cada voz se intenta una sola vez. */
    private var probe: VoiceProbe? = null
    private val probeTried = mutableSetOf<String>()

    private lateinit var voiceHead: TextView

    // Voz de IA (ElevenLabs).
    private lateinit var elevenInput: EditText
    private lateinit var elevenStatus: TextView
    private lateinit var elevenBox: LinearLayout
    private lateinit var elevenSpinner: Spinner
    private var elevenVoices: List<ElevenLabs.Voice> = emptyList()

    /** Las voces en el orden de la lista (la posición 0 es "No usar"). */
    private var elevenShown: List<ElevenLabs.Voice> = emptyList()
    private var elevenPos = 0
    private var elevenCredits: Pair<Int, Int>? = null
    private var elevenLoading = false
    private var elevenLoadError: String? = null
    private var elevenLoadedKey = ""
    private var elevenLoadedAt = 0L

    /** Al guardar una clave nueva, se elige sola la mejor voz y suena una muestra. */
    private var elevenPick = false

    // Prueba de la clave de IA recién guardada (solo mientras la app está abierta).
    private var aiTesting = false
    private var aiTestGen = 0
    private var aiTestLine: String? = null
    private var aiTestError: String? = null
    private var aiTestRetry = false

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
        content.addView(elevenCard(), lp(bottom = dp(14)))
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

        voiceHead = label("Voz", 13f, Pal.DIM)
        addView(voiceHead, lp(top = dp(14), bottom = dp(6)))
        voiceSpinner = styledSpinner { position ->
            if (position != voicePos) {
                voicePos = position
                val name = voiceNames.getOrNull(position)
                prefs.voiceName = name
                // Si eliges una voz del otro tipo, el efecto y el estilo la siguen. Con la voz de IA
                // activa, esta es solo la de respaldo y no cambia el tipo.
                if (!cloudActive()) {
                    when (name?.let { Speaker.gender(prefs, it) }) {
                        Speaker.Gender.FEMENINA -> prefs.femaleVoice = true
                        Speaker.Gender.MASCULINA -> prefs.femaleVoice = false
                        else -> Unit
                    }
                }
                showKind()
                speaker?.applyPrefs()
                sample(phone = true)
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

        val personality = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val personalityText = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        personalityText.addView(label("Coqueta y bromista", 16f), lp())
        personalityText.addView(
            label(
                "Con voz de mujer, Jarvis te echa piropos, te dice «corazón» y bromea más, también en el informe " +
                    "de la IA. Apágalo para una asistente elegante y formal.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(2)),
        )
        personality.addView(personalityText, lp(w = 0, weight = 1f))
        personality.addView(
            themedSwitch("Coqueta y bromista").apply {
                isChecked = prefs.flirty
                setOnCheckedChangeListener { _, on ->
                    prefs.flirty = on
                    sample()
                }
            },
            lp(w = WRAP, start = dp(8)),
        )
        flirtyRow = personality
        addView(personality, lp(top = dp(16)))

        addView(
            slider("Velocidad", 50, 150, (prefs.speechRate * 100).roundToInt(), { "$it %" }, {
                prefs.speechRate = it / 100f
            }) { applyAndSample() },
        )
        val pitchSlider = slider("Tono (más bajo = más grave)", 50, 150, (prefs.pitch * 100).roundToInt(), { "$it %" }, {
            prefs.pitch = it / 100f
        }) {
            // El tono solo cambia la voz del teléfono: la muestra es con esa.
            speaker?.applyPrefs()
            sample(phone = true)
        }
        pitchBar = (pitchSlider as ViewGroup).getChildAt(1) as SeekBar
        addView(pitchSlider)
        voiceTip = label("", 12f, Pal.DIM)
        addView(voiceTip, lp(top = dp(10)))
        addView(
            slider("Posponer", 1, 30, prefs.snoozeMinutes, { "$it min" }, { prefs.snoozeMinutes = it }),
        )
        showKind()
    }

    private fun elevenCard(): View = card("Voz de IA · ElevenLabs (opcional)").apply {
        addView(
            label(
                "Con una clave de ElevenLabs, Jarvis habla con una voz de IA realista y con emociones, mucho más " +
                    "natural que la del teléfono, y puedes elegir entre muchas voces de hombre y de mujer. La cuenta " +
                    "gratis trae 10 000 créditos al mes: con tonos alcanzan para una semana de alarmas, y con el modelo " +
                    "rápido para unas dos. Si no hay internet o se acaban los créditos, Jarvis usa la voz del teléfono.",
                14f,
            ),
            lp(),
        )
        addView(
            label(
                "Al crear la clave en elevenlabs.io (sección API Keys), dale estos permisos: «Texto a voz» (Text to " +
                    "Speech), «Voces» (Voices) de lectura y, para ver aquí tus créditos, «Usuario» (User) de lectura. " +
                    "«Voz a voz» no hace falta.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(8)),
        )
        elevenInput = input(
            "Pega aquí tu clave de ElevenLabs",
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        addView(elevenInput, lp(top = dp(12)))
        val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pill("Guardar clave", primary = true) { saveElevenKey() }, lp(w = 0, weight = 1f, end = dp(6)))
        row.addView(pill("Borrar") { clearElevenKey() }, lp(w = 0, weight = 1f, start = dp(6)))
        addView(row, lp(top = dp(10)))
        elevenStatus = label("", 13f, Pal.DIM).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        addView(elevenStatus, lp(top = dp(10)))

        elevenBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val headRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(label("Voz de IA", 13f, Pal.DIM), lp(w = 0, weight = 1f))
        headRow.addView(
            smallPill("Actualizar") {
                toast("Actualizando tus voces…")
                loadEleven(force = true)
            },
            lp(w = WRAP),
        )
        elevenBox.addView(headRow, lp(top = dp(10), bottom = dp(6)))
        elevenSpinner = styledSpinner { onElevenPicked(it) }
        elevenBox.addView(elevenSpinner, lp(h = dp(50)))
        elevenBox.addView(
            label(
                "¿No aparece una voz que elegiste en la web? En ElevenLabs agrégala a \"Mis voces\" y toca Actualizar.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(6)),
        )
        val bestRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bestText = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        bestText.addView(label("Con tonos y emociones", 16f), lp())
        bestText.addView(
            label(
                "Usa Eleven v4, el modelo más expresivo: la voz suena alegre, cálida o juguetona según lo que dice, " +
                    "como en la web de ElevenLabs. Gasta cerca de un crédito por letra (el doble que el modelo rápido) " +
                    "y la velocidad la pone la voz.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(2)),
        )
        bestRow.addView(bestText, lp(w = 0, weight = 1f))
        bestRow.addView(
            themedSwitch("Con tonos y emociones").apply {
                isChecked = prefs.elevenTones
                setOnCheckedChangeListener { _, on ->
                    prefs.elevenTones = on
                    speaker?.resetCloud()
                    if (cloudActive()) sample()
                }
            },
            lp(w = WRAP, start = dp(8)),
        )
        elevenBox.addView(bestRow, lp(top = dp(16)))
        addView(elevenBox, lp())

        addView(
            label(
                "El efecto Jarvis también se aplica a la voz de IA: apágalo si la quieres igual que en la web. La " +
                    "velocidad solo cambia el modelo rápido, y el tono solo la voz del teléfono. " +
                    "Privacidad: con la voz de IA, todo lo que Jarvis dice (el informe con el clima, tus eventos" +
                    (if (MessageStore.isSupported(this@MainActivity)) " y tus mensajes" else "") +
                    ") se envía a ElevenLabs para convertirlo en audio. La clave se guarda solo en este teléfono.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(12)),
        )
    }

    private fun aiCard(): View = card("Cerebro con IA (opcional)").apply {
        addView(
            label(
                "Con una clave de IA, cada mañana una inteligencia artificial redacta un informe distinto, con la " +
                    "personalidad que elegiste y una frase motivacional nueva que no repite. Sin clave, Jarvis usa " +
                    "su propio repertorio de ${Phrases.size} frases: una distinta cada día.",
                14f,
            ),
            lp(),
        )
        addView(
            label(
                "Gratis, con Gemini: entra a aistudio.google.com con tu cuenta de Google, toca «Get API key» " +
                    "(Obtener clave de API) y luego «Create API key», cópiala y pégala aquí. Su límite diario gratis " +
                    "alcanza de sobra para tu alarma.\n" +
                    "De pago, con Claude: crea la clave en platform.claude.com (API Keys) y compra créditos en Billing.",
                12f,
                Pal.DIM,
            ),
            lp(top = dp(8)),
        )
        keyInput = input(
            "Pega aquí tu clave de Gemini o de Claude",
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
                aiTestLine = null
                aiTestError = null
                updateAiStatus()
                toast("Clave borrada")
            },
            lp(w = 0, weight = 1f, start = dp(6)),
        )
        addView(row, lp(top = dp(10)))
        aiStatus = label("", 13f, Pal.DIM)
        addView(aiStatus, lp(top = dp(10)))
        aiTestButton = smallPill("Probar la clave") {
            toast("Probando tu clave…")
            testAiKey()
        }
        addView(aiTestButton, lp(w = WRAP, top = dp(8)))
        addView(
            label(
                "Privacidad: con clave, cada mañana se envían a la IA el clima y tus eventos de hoy para redactar " +
                    "el informe" +
                    (
                        if (MessageStore.isSupported(this@MainActivity)) {
                            "; a Claude también le llegan tus mensajes (remitente y texto), y a Gemini solo cuántos recibiste"
                        } else {
                            ""
                        }
                        ) +
                    ". Ojo: con la clave gratis de Gemini, Google puede usar lo que se envía para mejorar sus " +
                    "productos y algunas personas pueden leerlo, así que no la uses si tu agenda tiene algo que no " +
                    "quieres compartir. Claude se cobra por uso en tu cuenta de Anthropic. Sin clave, solo sale del " +
                    "teléfono la consulta del clima (a Open-Meteo, con tu ciudad). La clave se guarda solo en este teléfono.",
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
        // Si la voz de IA falló (por ejemplo, por un permiso que ya arreglaste en la web), se vuelve a intentar.
        if (prefs.elevenError.isNotBlank()) speaker?.resetCloud()
        updateElevenStatus()
        loadEleven()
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
        val ia = Cerebro.of(key)?.label.orEmpty()
        val testError = aiTestError
        val testLine = aiTestLine
        aiStatus.text = when {
            key.isBlank() -> "Estado: sin clave. Jarvis usa su repertorio propio."
            aiTesting -> "Clave de $ia guardada (…$tail). Probando si $ia responde…"
            testError != null ->
                "Clave de $ia guardada (…$tail), pero la prueba falló: $testError. " +
                    (if (aiTestRetry) "Vuelve a tocar «Probar la clave» en unos minutos. " else "") +
                    "Mientras no funcione, Jarvis usa su repertorio propio."
            prefs.lastAiError.isNotBlank() ->
                "Clave de $ia guardada (…$tail). El último intento falló: ${prefs.lastAiError}. " +
                    "Ese día se usó el repertorio propio."
            testLine != null ->
                "¡Funciona! $ia respondió: «${Texto.sinEtiquetas(testLine)}» Desde ahora $ia redactará tus informes."
            else -> "Clave de $ia guardada (…$tail). $ia redactará el próximo informe."
        }
        aiStatus.setTextColor(
            when {
                key.isBlank() || aiTesting -> Pal.DIM
                testError != null || prefs.lastAiError.isNotBlank() -> Pal.WARN
                testLine != null -> Pal.OK
                else -> Pal.DIM
            },
        )
        aiTestButton.visibility = if (key.isBlank()) View.GONE else View.VISIBLE
        aiTestButton.isEnabled = !aiTesting
        aiTestButton.alpha = if (aiTesting) 0.5f else 1f
        keyInput.hint = if (key.isBlank()) "Pega aquí tu clave de Gemini o de Claude" else "Clave guardada · pega otra para cambiarla"
    }

    private fun onScheduleChanged(speak: Boolean) {
        val at = AlarmScheduler.schedule(this)
        updateNext()
        if (speak && at != null && voiceReady == true) {
            val c = Texto.calendar(at)
            val cuando = "${Texto.cuandoDia(at)} a ${Texto.lasHora(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))}"
            speaker?.speak(
                if (prefs.coqueta) {
                    "[playfully] Hecho, ${prefs.name}: $cuando me tiene a su lado. [softly] Puntual, como siempre."
                } else {
                    "Entendido, ${prefs.name}. Su alarma sonará $cuando."
                },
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

    /** Una frase de muestra; con [phone] la dice la voz del teléfono aunque esté activa la voz de IA. */
    private fun sample(phone: Boolean = false) {
        if (voiceReady != true) return
        warnIfSilent()
        // Las etiquetas de tono solo las oye la voz de IA; las otras voces las quitan.
        val text = when {
            prefs.coqueta ->
                "[softly] Hola, ${prefs.name}. Desde hoy seré lo primero que escuche cada mañana. " +
                    "[playfully] Y si se vuelve a dormir, le insistiré con mucho cariño. [laughs]"
            !phone && prefs.tonesOn ->
                "[cheerfully] ¡Hola, ${prefs.name}! Así le voy a hablar cada mañana. " +
                    "[playfully] Y si se vuelve a dormir, le insistiré hasta que se levante. [laughs]"
            else -> "Así sonará mi voz cada mañana, ${prefs.name}."
        }
        speaker?.speak(text, flush = true, phoneVoice = phone) {
            // Si ElevenLabs falló, que se vea el motivo.
            if (!isDestroyed && cloudActive()) updateElevenStatus()
        }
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
            toast(if (prefs.apiKey.isBlank()) "Pega la clave primero" else "Pega otra clave, o toca «Probar la clave»")
            return
        }
        if (key.startsWith("sk_")) {
            toast("Esa es la clave de ElevenLabs: va en \"Voz de IA\". Aquí va la de Gemini o la de Claude.")
            return
        }
        if (key.any { it.code !in 33..126 }) {
            toast("La clave tiene espacios o caracteres raros: cópiala de nuevo.")
            return
        }
        prefs.apiKey = key
        prefs.lastAiError = ""
        keyInput.setText("")
        toast("Clave de ${Cerebro.of(key)?.label.orEmpty()} guardada: la estoy probando…")
        testAiKey()
    }

    /** Le pide a la IA un saludo corto: así se sabe enseguida si la clave funciona, y Jarvis lo dice en voz alta. */
    private fun testAiKey() {
        val key = prefs.apiKey
        val cerebro = Cerebro.of(key) ?: return
        // Si ya hay una prueba en curso y cambiaste la clave, al terminar esa se prueba la nueva.
        if (aiTesting) {
            updateAiStatus()
            return
        }
        aiTesting = true
        aiTestLine = null
        aiTestError = null
        updateAiStatus()
        val gen = ++aiTestGen
        val system = Briefing.aiSystem(prefs)
        val prompt = Briefing.helloPrompt(prefs.name, prefs.tonesOn)
        Thread {
            var line: String? = null
            var retry = false
            val error = try {
                val r = if (cerebro == Cerebro.GEMINI) {
                    GeminiWriter.write(key, system, prompt)
                } else {
                    ClaudeWriter.write(key, system, prompt)
                }
                line = r.script
                null
            } catch (e: Exception) {
                Log.w(TAG, "Prueba de la clave de IA", e)
                retry = GeminiWriter.transient(e)
                if (cerebro == Cerebro.GEMINI) GeminiWriter.errorText(e) else ClaudeWriter.errorText(e)
            }
            val said = line
            val again = retry
            main.post { onAiTested(gen, key, said, error, again) }
        }.start()
        // Que la prueba no se quede colgada si la red está muy lenta.
        main.postDelayed(
            { onAiTested(gen, key, null, "${cerebro.label} tardó demasiado en responder", retry = true) },
            AI_TEST_TIMEOUT_MS,
        )
    }

    private fun onAiTested(gen: Int, key: String, line: String?, error: String?, retry: Boolean = false) {
        if (isDestroyed || gen != aiTestGen || !aiTesting) return
        aiTesting = false
        if (prefs.apiKey != key) {
            // Cambiaste la clave mientras se probaba: toca probar la nueva (si la borraste, no hay nada que probar).
            if (prefs.apiKey.isNotBlank()) testAiKey() else updateAiStatus()
            return
        }
        val ia = Cerebro.of(key)?.label.orEmpty()
        if (!line.isNullOrBlank()) {
            aiTestLine = line
            aiTestError = null
            prefs.lastAiError = ""
            updateAiStatus()
            toast("¡$ia respondió! Tu cerebro con IA funciona.")
            if (voiceReady == true) {
                warnIfSilent()
                speaker?.speak(line, flush = true) {
                    if (!isDestroyed && cloudActive()) updateElevenStatus()
                }
            }
        } else {
            aiTestLine = null
            aiTestError = error ?: "$ia no respondió"
            aiTestRetry = retry
            updateAiStatus()
            toast(if (retry) "$ia no respondió esta vez: mira el motivo en la tarjeta" else "La clave no funcionó: mira el motivo en la tarjeta")
        }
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

    /** Masculina (Jarvis) o femenina: cambia la voz automática, el tono, el efecto y la voz de IA. */
    private fun chooseKind(female: Boolean) {
        setKind(female)
        // Si habla una voz de IA del otro tipo, se cambia por la mejor del tipo elegido.
        val current = elevenVoices.firstOrNull { it.id == prefs.elevenVoiceId }
        if (current != null && current.female == !female) {
            ElevenLabs.sorted(elevenVoices, female).firstOrNull { it.female == female }?.let { useEleven(it) }
        }
        if (elevenVoices.isNotEmpty()) showElevenVoices()
        showKind()
        updateElevenStatus()
        sample()
    }

    /** Cambia el tipo de voz: la del teléfono vuelve a la automática de ese tipo, con su tono. */
    private fun setKind(female: Boolean) {
        if (prefs.femaleVoice == female) return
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

    private fun showKind() {
        val female = prefs.femaleVoice
        markChoice(maleKind, !female)
        markChoice(femaleKind, female)
        flirtyRow?.visibility = if (female) View.VISIBLE else View.GONE
        val cloud = cloudActive()
        voiceHead.text = if (cloud) "Voz del teléfono (respaldo)" else "Voz"
        voiceTip.text = when {
            cloud ->
                "Ahora habla la voz de IA «${prefs.elevenVoiceName}». La del teléfono solo se usa si no hay " +
                    "internet o créditos, y el tono cambia solo esa."
            female ->
                "Para una voz joven y clara: elige una \"femenina\", deja el tono entre 100 y 110 % y el efecto Jarvis activado."
            else ->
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
        voiceSpinner.adapter = styledAdapter(labels)
        voicePos = names.indexOf(prefs.voiceName).coerceAtLeast(0)
        voiceSpinner.setSelection(voicePos, false)
    }

    private fun styledSpinner(onPick: (Int) -> Unit): Spinner = Spinner(this).apply {
        background = rounded(Pal.BG, 12, Pal.LINE)
        setPopupBackgroundDrawable(rounded(Pal.SURFACE, 12, Pal.LINE))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onPick(position)

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun styledAdapter(labels: List<String>): ArrayAdapter<String> {
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getView(position, convertView, parent), dropDown = false)

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getDropDownView(position, convertView, parent), dropDown = true)

            private fun style(v: View, dropDown: Boolean): View {
                (v as? TextView)?.apply {
                    setTextColor(Pal.INK)
                    textSize = 15f
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    ellipsize = TextUtils.TruncateAt.END
                    if (dropDown) {
                        // En la lista abierta, los nombres largos se ven completos.
                        setSingleLine(false)
                        maxLines = 3
                        minHeight = dp(48)
                        layoutParams?.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                }
                return v
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return adapter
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

    // ---------------------------------------------------------------- Voz de IA (ElevenLabs)

    /** true si hay clave y voz de IA elegida: entonces habla ElevenLabs y el teléfono queda de respaldo. */
    private fun cloudActive(): Boolean = prefs.elevenKey.isNotBlank() && prefs.elevenVoiceId.isNotBlank()

    private fun saveElevenKey() {
        val key = elevenInput.text.toString().trim()
        if (key.isEmpty()) {
            toast("Pega la clave primero")
            return
        }
        if (key.startsWith("sk-ant-") || key.startsWith("AIza") || key.startsWith("AQ.")) {
            toast("Esa es una clave de Claude o de Gemini: va en \"Cerebro con IA\". Aquí va la de ElevenLabs.")
            return
        }
        if (key.any { it.code !in 33..126 }) {
            toast("La clave tiene espacios o caracteres raros: cópiala de nuevo desde ElevenLabs.")
            return
        }
        if (key != prefs.elevenKey) {
            elevenVoices = emptyList()
            elevenCredits = null
            elevenLoadedKey = ""
        }
        prefs.elevenKey = key
        prefs.elevenError = ""
        elevenInput.setText("")
        speaker?.resetCloud()
        elevenPick = true
        toast("Clave guardada")
        loadEleven(force = true)
    }

    private fun clearElevenKey() {
        prefs.elevenKey = ""
        prefs.elevenError = ""
        elevenVoices = emptyList()
        elevenCredits = null
        elevenLoadError = null
        elevenLoadedKey = ""
        elevenPick = false
        showKind()
        updateElevenStatus()
        toast("Clave borrada: Jarvis usará la voz del teléfono")
    }

    /** Trae las voces y los créditos de la cuenta en segundo plano (como mucho cada 2 minutos). */
    private fun loadEleven(force: Boolean = false) {
        val key = prefs.elevenKey
        if (key.isBlank() || elevenLoading) return
        if (!force && key == elevenLoadedKey && SystemClock.elapsedRealtime() - elevenLoadedAt < 120_000L) return
        elevenLoading = true
        elevenLoadError = null
        updateElevenStatus()
        Thread {
            var voices: List<ElevenLabs.Voice>? = null
            var credits: Pair<Int, Int>? = null
            val error = try {
                voices = ElevenLabs.voices(key)
                credits = try {
                    ElevenLabs.credits(key)
                } catch (e: Exception) {
                    null
                }
                null
            } catch (e: ElevenLabs.ApiException) {
                "No pude traer tus voces: ${e.message}." +
                    (if (e.missingPermission) " Arréglalo en elevenlabs.io, en API Keys, y vuelve a la app." else "")
            } catch (e: java.io.IOException) {
                Log.w(TAG, "ElevenLabs", e)
                "Sin conexión con ElevenLabs. Lo intentaré de nuevo al volver a la app."
            } catch (e: Exception) {
                Log.w(TAG, "ElevenLabs", e)
                "ElevenLabs respondió algo que no entendí (${e.javaClass.simpleName})."
            }
            val list = voices
            val used = credits
            main.post { onElevenLoaded(key, list, used, error) }
        }.start()
    }

    private fun onElevenLoaded(key: String, voices: List<ElevenLabs.Voice>?, credits: Pair<Int, Int>?, error: String?) {
        if (isDestroyed) return
        elevenLoading = false
        if (prefs.elevenKey != key) {
            // Cambiaste o borraste la clave mientras cargaba.
            loadEleven(force = true)
            updateElevenStatus()
            return
        }
        elevenLoadError = error
        if (voices != null) {
            elevenVoices = voices
            elevenCredits = credits
            elevenLoadedKey = key
            elevenLoadedAt = SystemClock.elapsedRealtime()
            if (voices.isEmpty()) elevenLoadError = "Tu cuenta de ElevenLabs no tiene voces."
            val pick = elevenPick && prefs.elevenVoiceId.isBlank()
            elevenPick = false
            if (pick) {
                // La mejor del tipo elegido, para que la oigas enseguida.
                ElevenLabs.sorted(voices, prefs.femaleVoice).firstOrNull()?.let { v ->
                    useEleven(v)
                    v.female?.let { setKind(it) }
                    sample()
                }
            }
            showElevenVoices()
            showKind()
        }
        updateElevenStatus()
    }

    /** Llena la lista de voces de IA: primero las del tipo elegido. */
    private fun showElevenVoices() {
        var voices = ElevenLabs.sorted(elevenVoices, prefs.femaleVoice)
        val saved = prefs.elevenVoiceId
        if (saved.isNotBlank() && voices.none { it.id == saved }) {
            // No vino en la lista (por ejemplo, una cuenta con más de 300 voces): igual se muestra.
            val name = prefs.elevenVoiceName.ifBlank { "Voz elegida" }
            voices = listOf(ElevenLabs.Voice(saved, name, null, null, null, null, false)) + voices
        }
        elevenShown = voices
        elevenSpinner.adapter = styledAdapter(listOf("No usar (voz del teléfono)") + voices.map { it.label })
        elevenPos = voices.indexOfFirst { it.id == saved } + 1
        elevenSpinner.setSelection(elevenPos, false)
    }

    private fun onElevenPicked(position: Int) {
        if (position == elevenPos) return
        elevenPos = position
        val v = elevenShown.getOrNull(position - 1)
        useEleven(v)
        // Una voz de IA de mujer o de hombre también cambia el tipo: efecto, estilo y voz de respaldo.
        v?.female?.let { setKind(it) }
        showKind()
        updateElevenStatus()
        sample()
    }

    private fun useEleven(v: ElevenLabs.Voice?) {
        prefs.elevenVoiceId = v?.id.orEmpty()
        prefs.elevenVoiceName = v?.shortName.orEmpty()
        prefs.elevenError = ""
        speaker?.resetCloud()
    }

    private fun updateElevenStatus() {
        val key = prefs.elevenKey
        elevenInput.hint = if (key.isBlank()) "Pega aquí tu clave de ElevenLabs" else "Clave guardada · pega otra para cambiarla"
        elevenBox.visibility = if (key.isNotBlank() && elevenVoices.isNotEmpty()) View.VISIBLE else View.GONE
        if (key.isBlank()) {
            elevenStatus.setTextColor(Pal.DIM)
            elevenStatus.text = "Estado: sin clave. Jarvis usa la voz del teléfono."
            return
        }
        val cloud = cloudActive()
        val loadError = elevenLoadError
        val lastError = prefs.elevenError.takeIf { it.isNotBlank() && cloud }
        val parts = mutableListOf("Clave guardada (…${key.takeLast(4)}).")
        when {
            elevenLoading -> parts += "Cargando tus voces…"
            loadError != null -> parts += loadError
            cloud -> parts += "Habla la voz de IA «${prefs.elevenVoiceName}»."
            elevenVoices.isNotEmpty() -> parts += "Elige una voz de IA para usarla."
        }
        val model = ElevenLabs.Model.entries.firstOrNull { it.name == prefs.elevenModelUsed }
        // Pediste tonos, pero la cuenta solo dejó usar el modelo rápido.
        val noTones = cloud && prefs.elevenTones && model == ElevenLabs.Model.FLASH
        if (cloud && model != null) {
            parts += if (noTones) {
                "Tu cuenta no dejó usar los modelos con tonos: habla con el rápido, sin tonos."
            } else {
                "Modelo: ${model.label}."
            }
        }
        elevenCredits?.let { (used, limit) -> parts += "Créditos usados este mes: ${number(used)} de ${number(limit)}." }
        if (lastError != null) parts += "Último intento: $lastError. Mientras tanto habla la voz del teléfono."
        elevenStatus.text = parts.joinToString(" ")
        elevenStatus.setTextColor(
            when {
                loadError != null || lastError != null || noTones -> Pal.WARN
                cloud -> Pal.OK
                else -> Pal.DIM
            },
        )
    }

    private fun number(n: Int): String = String.format(Locale.getDefault(), "%,d", n)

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
