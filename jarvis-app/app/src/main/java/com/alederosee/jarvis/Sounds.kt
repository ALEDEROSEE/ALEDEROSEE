package com.alederosee.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Tono de "sistema encendiendo": un arpegio sintetizado, sin archivos de audio. */
class ChimePlayer {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false

    fun play(repeats: Int, onDone: () -> Unit) {
        Thread {
            var track: AudioTrack? = null
            try {
                val pcm = synth(repeats)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                track.write(pcm, 0, pcm.size)
                if (!stopped) track.play()
                val lengthMs = pcm.size * 1000L / SAMPLE_RATE + 150L
                var waited = 0L
                while (!stopped && waited < lengthMs) {
                    Thread.sleep(50)
                    waited += 50
                }
            } catch (e: Exception) {
                Log.w(TAG, "No pude reproducir el tono", e)
            } finally {
                try {
                    track?.stop()
                } catch (_: Exception) {
                }
                track?.release()
            }
            if (!stopped) main.post(onDone)
        }.start()
    }

    fun stop() {
        stopped = true
    }

    private fun synth(repeats: Int): ShortArray {
        val notes = doubleArrayOf(523.25, 659.25, 783.99, 1046.50)
        val step = 0.15
        val noteLength = 1.0
        val gap = 0.35
        val pattern = step * (notes.size - 1) + noteLength
        val total = pattern * repeats + gap * (repeats - 1)
        val n = (total * SAMPLE_RATE).toInt()
        val buffer = DoubleArray(n)
        for (r in 0 until repeats) {
            val base = r * (pattern + gap)
            notes.forEachIndexed { i, f ->
                val start = ((base + i * step) * SAMPLE_RATE).toInt()
                val len = (noteLength * SAMPLE_RATE).toInt()
                for (k in 0 until len) {
                    val idx = start + k
                    if (idx >= n) break
                    val t = k.toDouble() / SAMPLE_RATE
                    val attack = if (t < 0.012) t / 0.012 else 1.0
                    val envelope = attack * exp(-t * 4.2)
                    val wave = sin(2 * PI * f * t) + 0.35 * sin(4 * PI * f * t) + 0.12 * sin(6 * PI * f * t)
                    buffer[idx] += 0.2 * envelope * wave
                }
            }
        }
        return ShortArray(n) { (buffer[it].coerceIn(-1.0, 1.0) * 32767).toInt().toShort() }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
    }
}

/** Alarma de respaldo: el tono de alarma del teléfono, subiendo de volumen, con vibración. */
class Ringer(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var volume = 0.2f

    private val ramp = object : Runnable {
        override fun run() {
            val p = player ?: return
            volume = (volume + 0.1f).coerceAtMost(1f)
            try {
                p.setVolume(volume, volume)
            } catch (_: Exception) {
            }
            if (volume < 1f) main.postDelayed(this, 1500L)
        }
    }

    fun start() {
        stop()
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            p.setDataSource(context, uri)
            p.isLooping = true
            p.prepare()
            volume = 0.2f
            p.setVolume(volume, volume)
            p.start()
            player = p
            main.postDelayed(ramp, 1500L)
        } catch (e: Exception) {
            Log.w(TAG, "No pude reproducir el tono de alarma", e)
        }
        vibrate()
    }

    private fun vibrate() {
        val v = context.getSystemService(Vibrator::class.java) ?: return
        if (!v.hasVibrator()) return
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 700, 900), 0)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
            }
            vibrator = v
        } catch (e: Exception) {
            Log.w(TAG, "No pude vibrar", e)
        }
    }

    fun stop() {
        main.removeCallbacks(ramp)
        player?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        player = null
        vibrator?.cancel()
        vibrator = null
    }
}
