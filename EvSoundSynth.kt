package dev.codesurgen.ruta

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * M7 Experimental EV Sound Synthesizer.
 * Default OFF. Generates a subtle sci-fi / retro electric hum proportional to speed using AudioTrack.
 * Clearly labeled for Demo / desk / headset experimentation only.
 */
object EvSoundSynth {
    @Volatile var enabled: Boolean = false
        private set

    private var track: AudioTrack? = null
    private var worker: Thread? = null
    @Volatile private var targetSpeedKmh = 0f

    fun setSpeed(kmh: Double) {
        targetSpeedKmh = kmh.toFloat().coerceIn(0f, 110f)
    }

    fun toggle(on: Boolean) {
        if (on == enabled) return
        if (on) start() else stop()
    }

    private fun start() {
        enabled = true
        val sampleRate = 22050
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val at = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, 2048))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: run { enabled = false; return }

        track = at
        at.play()
        worker = Thread({
            val buf = ShortArray(512)
            var phase1 = 0.0
            var phase2 = 0.0
            while (enabled) {
                val spd = targetSpeedKmh
                val baseFreq = 90.0 + spd * 5.2
                val amp = if (spd < 1f) 0.0 else (0.12 + (spd / 100.0) * 0.22).coerceAtMost(0.35)
                for (i in buf.indices) {
                    val s = (sin(phase1) * 0.7 + sin(phase2) * 0.3) * amp
                    buf[i] = (s * Short.MAX_VALUE).toInt().toShort()
                    phase1 += 2.0 * PI * baseFreq / sampleRate
                    phase2 += 2.0 * PI * (baseFreq * 1.498) / sampleRate
                }
                if (phase1 > 2.0 * PI * 1000) phase1 -= 2.0 * PI * 1000
                if (phase2 > 2.0 * PI * 1000) phase2 -= 2.0 * PI * 1000
                runCatching { at.write(buf, 0, buf.size) }
            }
        }, "RutaEvSynth").apply { isDaemon = true; start() }
    }

    fun stop() {
        enabled = false
        worker = null
        runCatching { track?.stop(); track?.release() }
        track = null
    }
}
