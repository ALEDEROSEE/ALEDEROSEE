package com.alederosee.jarvis

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** Estado de la alarma en curso, compartido entre el servicio y la pantalla de alarma. */
object AlarmState {
    data class Snapshot(
        val active: Boolean = false,
        val phase: String = "",
        val text: String = "",
        val speaking: Boolean = false,
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()

    @Volatile
    var snapshot = Snapshot()
        private set

    fun update(
        active: Boolean = snapshot.active,
        phase: String = snapshot.phase,
        text: String = snapshot.text,
        speaking: Boolean = snapshot.speaking,
    ) {
        // Las etiquetas de tono son para la voz de IA, no para la pantalla.
        val s = Snapshot(active, phase, Texto.sinEtiquetas(text), speaking)
        snapshot = s
        main.post { listeners.forEach { it(s) } }
    }

    fun listen(listener: (Snapshot) -> Unit) {
        listeners += listener
    }

    fun unlisten(listener: (Snapshot) -> Unit) {
        listeners -= listener
    }
}
