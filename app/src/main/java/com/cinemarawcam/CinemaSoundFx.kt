package com.cinemarawcam

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Crisp Sony Alpha/FX-inspired synthesized REC start & stop audio cues.
 */
class CinemaSoundFx {
    private val executor = Executors.newSingleThreadExecutor()
    private val sampleRate = 44100

    fun playRecStart(onFinished: (() -> Unit)? = null) {
        // Ascending crisp double-beep + short acoustic decay tail before mic opens
        playToneSequence(
            segments = listOf(
                ToneSegment(2637.0, 52, 0.30),
                ToneSegment(0.0, 14, 0.0),
                ToneSegment(3520.0, 70, 0.34)
            ),
            tailDelayMs = 95L,
            onFinished = onFinished
        )
    }

    fun playRecStop() {
        // Descending crisp double-beep played AFTER mic & MP4 are closed
        playToneSequence(
            segments = listOf(
                ToneSegment(3520.0, 52, 0.30),
                ToneSegment(0.0, 14, 0.0),
                ToneSegment(2349.0, 74, 0.34)
            ),
            tailDelayMs = 60L,
            onFinished = null
        )
    }

    private data class ToneSegment(val freqHz: Double, val durationMs: Int, val volume: Double)

    private fun playToneSequence(
        segments: List<ToneSegment>,
        tailDelayMs: Long,
        onFinished: (() -> Unit)?
    ) {
        executor.execute {
            var track: AudioTrack? = null
            try {
                val totalMs = segments.sumOf { it.durationMs }
                val totalSamples = (sampleRate * totalMs) / 1000
                if (totalSamples <= 0) return@execute

                val pcm = ShortArray(totalSamples)
                var offset = 0
                for (seg in segments) {
                    val count = ((sampleRate * seg.durationMs) / 1000).coerceAtMost(totalSamples - offset)
                    if (seg.freqHz > 0.0 && count > 0) {
                        val fadeSamples = (sampleRate * 6) / 1000
                        for (i in 0 until count) {
                            var env = 1.0
                            if (i < fadeSamples) {
                                env = 0.5 * (1.0 - cos(PI * i / fadeSamples))
                            } else if (i > count - fadeSamples) {
                                val rem = count - 1 - i
                                env = 0.5 * (1.0 - cos(PI * rem / fadeSamples))
                            }
                            val angle = 2.0 * PI * seg.freqHz * i / sampleRate
                            val wave = sin(angle) * 0.88 + sin(angle * 2.0) * 0.12
                            val sample = (wave * env * seg.volume * Short.MAX_VALUE).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            pcm[offset + i] = sample.toShort()
                        }
                    }
                    offset += count
                }

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(totalMs.toLong() + tailDelayMs)
            } catch (_: Exception) {
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                try { track?.release() } catch (_: Exception) {}
                onFinished?.invoke()
            }
        }
    }

    fun release() {
        executor.shutdownNow()
    }
}