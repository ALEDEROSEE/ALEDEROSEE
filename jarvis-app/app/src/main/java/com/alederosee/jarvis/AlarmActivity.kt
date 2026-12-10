package com.alederosee.jarvis

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Calendar

/** La pantalla de la alarma: aparece sobre la pantalla de bloqueo mientras Jarvis habla. */
class AlarmActivity : Activity() {

    companion object {
        /** Si viene en true y el servicio no está corriendo, esta pantalla lo arranca. */
        const val EXTRA_START = "start"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var phase: TextView
    private lateinit var body: TextView
    private lateinit var reactor: ReactorView
    private var seenActive = false

    private val listener: (AlarmState.Snapshot) -> Unit = { render(it) }

    private val tick = object : Runnable {
        override fun run() {
            updateClock()
            main.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        maybeStart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeStart(intent)
    }

    override fun onStart() {
        super.onStart()
        AlarmState.listen(listener)
        render(AlarmState.snapshot)
        main.post(tick)
    }

    override fun onStop() {
        AlarmState.unlisten(listener)
        main.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun maybeStart(intent: Intent?) {
        val start = intent?.getBooleanExtra(EXTRA_START, false) == true
        if (start && AlarmService.instance == null) {
            try {
                AlarmService.start(this, test = false)
            } catch (e: Exception) {
                Log.e(TAG, "No pude iniciar la alarma desde la pantalla", e)
            }
        }
        // Si no hay ninguna alarma en curso (por ejemplo, una notificación vieja), se cierra sola.
        main.postDelayed({
            if (!AlarmState.snapshot.active) finishAndRemoveTask()
        }, if (start) 8_000L else 3_000L)
    }

    private fun render(s: AlarmState.Snapshot) {
        if (s.active) {
            seenActive = true
        } else if (seenActive) {
            finishAndRemoveTask()
            return
        }
        phase.text = s.phase.ifBlank { "Despertando…" }.uppercase()
        if (s.text.isNotBlank()) body.text = s.text
        reactor.speaking = s.speaking
    }

    private fun updateClock() {
        val now = Calendar.getInstance()
        clock.text = Texto.hora(now)
        date.text = Texto.fecha(now).replaceFirstChar { it.uppercase() }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Pal.BG)
        }
        applyInsets(root, root, dp(24))

        date = label("", 17f, Pal.DIM).apply { gravity = Gravity.CENTER }
        root.addView(date, lp(top = dp(8)))

        val stage = FrameLayout(this)
        reactor = ReactorView(this)
        stage.addView(reactor, FrameLayout.LayoutParams(dp(230), dp(230), Gravity.CENTER))
        clock = label("", 50f, Pal.INK, bold = true).apply { gravity = Gravity.CENTER }
        stage.addView(clock, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        root.addView(stage, lp(h = dp(240), top = dp(4)))

        phase = label("", 13f, Pal.CYAN, bold = true).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.12f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(phase, lp(top = dp(8), bottom = dp(10)))

        body = label("", 19f, Pal.INK).apply {
            setLineSpacing(0f, 1.25f)
            text = "Buenos días, ${prefs.name}."
        }
        val scroll = ScrollView(this).apply {
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(body)
        }
        root.addView(scroll, lp(h = 0, weight = 1f))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(
            pill("Posponer ${prefs.snoozeMinutes} min") {
                val service = AlarmService.instance
                if (service != null) service.snooze() else finishAndRemoveTask()
            },
            lp(w = 0, h = dp(60), weight = 1f, end = dp(8)),
        )
        buttons.addView(
            pill("Ya estoy despierto", primary = true) {
                val service = AlarmService.instance
                if (service != null) service.dismiss() else finishAndRemoveTask()
            },
            lp(w = 0, h = dp(60), weight = 1f, start = dp(8)),
        )
        root.addView(buttons, lp(top = dp(16)))
        return root
    }
}
