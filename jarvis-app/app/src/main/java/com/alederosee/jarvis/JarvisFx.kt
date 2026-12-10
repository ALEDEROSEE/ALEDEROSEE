package com.alederosee.jarvis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * El "efecto Jarvis": toma la voz del motor de texto a voz y la deja más cálida y nítida, con un
 * doblaje digital sutil y una sala corta, para que suene a asistente de IA y no a lector de pantalla.
 */
object JarvisFx {

    /** Audio mono de 16 bits. */
    class Pcm(val samples: ShortArray, val rate: Int)

    /** Lee el WAV que escribe TextToSpeech.synthesizeToFile. Devuelve null si el formato no es PCM de 16 bits. */
    fun readWav(file: File): Pcm? {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") {
            return null
        }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var format = 0
        var channels = 1
        var rate = 0
        var bits = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            var size = bb.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                format = bb.getShort(body).toInt()
                channels = max(1, bb.getShort(body + 2).toInt())
                rate = bb.getInt(body + 4)
                bits = bb.getShort(body + 14).toInt()
            } else if (id == "data") {
                if (format != 1 || bits != 16 || rate <= 0) return null
                if (size < 0 || body + size > bytes.size) size = bytes.size - body
                val frames = size / (2 * channels)
                val out = ShortArray(frames) { f ->
                    var acc = 0
                    for (c in 0 until channels) acc += bb.getShort(body + (f * channels + c) * 2)
                    (acc / channels).toShort()
                }
                return Pcm(out, rate)
            }
            if (size < 0) return null
            pos = body + size + (size and 1)
        }
        return null
    }

    fun apply(input: Pcm): Pcm {
        val rate = input.rate
        val n = input.samples.size + (rate * 0.35).toInt() // espacio para la cola del eco
        val x = FloatArray(n)
        for (i in input.samples.indices) x[i] = input.samples[i] / 32768f

        // 1. Ecualización: sin graves sucios, con más cuerpo y más presencia.
        Biquad.highPass(rate, 90.0, 0.707).process(x)
        Biquad.lowShelf(rate, 200.0, 3.5).process(x)
        Biquad.peak(rate, 3200.0, 0.9, 3.0).process(x)

        // 2. Doblaje digital: una copia con un retardo que oscila despacio y otra fija, ambas suaves.
        val dry = x.copyOf()
        val base = 0.012 * rate
        val depth = 0.002 * rate
        val w = 2 * PI * 0.4 / rate
        val fixed = (0.021 * rate).toInt()
        for (i in 0 until n) {
            val p = i - (base + depth * sin(w * i))
            val j = floor(p).toInt()
            if (j >= 0 && j + 1 < n) {
                val f = (p - j).toFloat()
                x[i] += CHORUS * (dry[j] * (1 - f) + dry[j + 1] * f)
            }
            if (i >= fixed) x[i] += DOUBLE * dry[i - fixed]
        }

        // 3. Sala corta, para el aire de "sistema".
        val wet = room(x, rate)
        for (i in 0 until n) x[i] += ROOM * wet[i]

        // 4. Normaliza a -1 dB.
        var peak = 1e-6f
        for (v in x) peak = max(peak, abs(v))
        val gain = 0.89f / peak
        val out = ShortArray(n) { i -> (x[i] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort() }
        return Pcm(out, rate)
    }

    private const val CHORUS = 0.20f
    private const val DOUBLE = 0.10f
    private const val ROOM = 0.30f

    /** Reverberación tipo Freeverb reducida: 4 filtros peine con amortiguación y 2 pasa-todo. */
    private fun room(x: FloatArray, rate: Int): FloatArray {
        val n = x.size
        val out = FloatArray(n)
        val scale = rate / 44_100.0
        for (length in intArrayOf(1116, 1188, 1277, 1356)) {
            val len = max(1, (length * scale).roundToInt())
            val buf = FloatArray(len)
            var idx = 0
            var store = 0f
            for (i in 0 until n) {
                val y = buf[idx]
                store = y * 0.7f + store * 0.3f
                buf[idx] = x[i] * 0.1f + store * 0.72f
                out[i] += y
                if (++idx == len) idx = 0
            }
        }
        for (length in intArrayOf(556, 441)) {
            val len = max(1, (length * scale).roundToInt())
            val buf = FloatArray(len)
            var idx = 0
            for (i in 0 until n) {
                val b = buf[idx]
                val v = out[i]
                out[i] = b - v
                buf[idx] = v + b * 0.5f
                if (++idx == len) idx = 0
            }
        }
        return out
    }

    /** Filtro de segundo orden (fórmulas del "Audio EQ Cookbook" de R. Bristow-Johnson). */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        fun process(x: FloatArray) {
            var x1 = 0.0
            var x2 = 0.0
            var y1 = 0.0
            var y2 = 0.0
            for (i in x.indices) {
                val x0 = x[i].toDouble()
                val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = x0
                y2 = y1
                y1 = y0
                x[i] = y0.toFloat()
            }
        }

        companion object {
            fun highPass(fs: Int, f0: Double, q: Double): Biquad {
                val w0 = 2 * PI * f0 / fs
                val cw = cos(w0)
                val alpha = sin(w0) / (2 * q)
                val a0 = 1 + alpha
                return Biquad((1 + cw) / 2 / a0, -(1 + cw) / a0, (1 + cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
            }

            fun peak(fs: Int, f0: Double, q: Double, gainDb: Double): Biquad {
                val a = 10.0.pow(gainDb / 40)
                val w0 = 2 * PI * f0 / fs
                val cw = cos(w0)
                val alpha = sin(w0) / (2 * q)
                val a0 = 1 + alpha / a
                return Biquad((1 + alpha * a) / a0, -2 * cw / a0, (1 - alpha * a) / a0, -2 * cw / a0, (1 - alpha / a) / a0)
            }

            fun lowShelf(fs: Int, f0: Double, gainDb: Double): Biquad {
                val a = 10.0.pow(gainDb / 40)
                val w0 = 2 * PI * f0 / fs
                val cw = cos(w0)
                val sq = 2 * sqrt(a) * (sin(w0) / 2 * sqrt(2.0))
                val a0 = (a + 1) + (a - 1) * cw + sq
                return Biquad(
                    a * ((a + 1) - (a - 1) * cw + sq) / a0,
                    2 * a * ((a - 1) - (a + 1) * cw) / a0,
                    a * ((a + 1) - (a - 1) * cw - sq) / a0,
                    -2 * ((a - 1) + (a + 1) * cw) / a0,
                    ((a + 1) + (a - 1) * cw - sq) / a0,
                )
            }
        }
    }
}
