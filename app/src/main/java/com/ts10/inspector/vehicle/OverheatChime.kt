package com.ts10.inspector.vehicle

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.ts10.inspector.diagnostics.TelemetryLog
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Decides when the overheating chime sounds: on entry and then at a restrained interval. */
internal class OverheatChimeSchedule {
    private var lastChimeMs: Long? = null

    fun due(nowMs: Long, status: CoolingStatus): Boolean {
        if (status != CoolingStatus.OVERHEATING) return false
        if (lastChimeMs?.let { nowMs - it < REPEAT_MS } == true) return false
        lastChimeMs = nowMs
        return true
    }

    private companion object {
        const val REPEAT_MS = 30_000L
    }
}

/** Two falling bell notes played twice; unlike the speed beep, so each warning is recognisable. */
internal object OverheatChime {
    const val SAMPLE_RATE = 44_100
    private const val NOTE_SAMPLES = SAMPLE_RATE * 2 / 5
    private const val ATTACK_SAMPLES = SAMPLE_RATE / 200
    private const val RELEASE_SAMPLES = SAMPLE_RATE / 50
    private const val AMPLITUDE = 0.8
    private val NOTES_HZ = doubleArrayOf(880.0, 659.26, 880.0, 659.26)

    fun samples() = ShortArray(NOTES_HZ.size * NOTE_SAMPLES) { index ->
        val position = index % NOTE_SAMPLES
        val seconds = position / SAMPLE_RATE.toDouble()
        val phase = 2 * PI * NOTES_HZ[index / NOTE_SAMPLES] * seconds
        val wave = (sin(phase) + 0.35 * sin(2 * phase) + 0.15 * sin(3 * phase)) / 1.5
        // Sin rampas al principio y al final, cada nota daría un chasquido.
        val ramp = min(1.0, min(position / ATTACK_SAMPLES.toDouble(), (NOTE_SAMPLES - position) / RELEASE_SAMPLES.toDouble()))
        (wave * ramp * exp(-4.0 * seconds) * AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
    }

    suspend fun play() = withContext(Dispatchers.Default) {
        var track: AudioTrack? = null
        try {
            val samples = samples()
            track = AudioTrack.Builder()
                // Mismo canal que la música: las ROM TS10 suelen silenciar el de notificaciones.
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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
                .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            delay(samples.size * 1_000L / SAMPLE_RATE + 300L)
            TelemetryLog.event("COOLING", "chime played frames=${track.playbackHeadPosition}/${samples.size}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            TelemetryLog.event("COOLING", "chime failed error=$error")
        } finally {
            track?.release()
        }
    }
}
