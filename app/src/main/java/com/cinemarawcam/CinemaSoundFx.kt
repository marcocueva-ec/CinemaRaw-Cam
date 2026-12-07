
package com.cinemarawcam



import android.media.AudioAttributes

import android.media.AudioFormat

import android.media.AudioTrack

import java.util.Random

import java.util.concurrent.Executors

import kotlin.math.PI

import kotlin.math.exp

import kotlin.math.sin



class CinemaSoundFx {

    private val executor = Executors.newSingleThreadExecutor()

    private val sampleRate = 48000



    fun playRecStart(onComplete: () -> Unit) {

        executor.execute {

            playDryTone(1040.0, 68, 0.22f)

            try { Thread.sleep(25) } catch (_: Exception) {}

            onComplete()

        }

    }



    fun playRecStop() {

        executor.execute {

            playDryTone(860.0, 46, 0.20f)

            try { Thread.sleep(32) } catch (_: Exception) {}

            playDryTone(860.0, 52, 0.20f)

        }

    }



    fun playAnalogShutter() {

        executor.execute {

            try {

                val totalMs = 75

                val numSamples = (sampleRate * totalMs) / 1000

                val pcm = ShortArray(numSamples)

                val rng = Random(42L)

                var lp1 = 0.0

                var lp2 = 0.0



                for (i in 0 until numSamples) {

                    val t = i.toDouble() / sampleRate.toDouble()

                    val white = rng.nextDouble() * 2.0 - 1.0

                    lp1 = 0.72 * lp1 + 0.28 * white

                    val hp = white - lp1



                    // First curtain snap (0..18ms)

                    val env1 = if (t < 0.018) exp(-t * 210.0) else 0.0

                    // Camera body mechanical thud (0..24ms)

                    val body = if (t < 0.024) sin(2.0 * PI * (165.0 - t * 3500.0) * t) * exp(-t * 140.0) * 0.55 else 0.0

                    // Second curtain metallic latch (32..50ms)

                    val t2 = t - 0.032

                    val env2 = if (t2 in 0.0..0.018) exp(-t2 * 240.0) else 0.0

                    // Subtle settle click (52..66ms)

                    val t3 = t - 0.052

                    lp2 = 0.82 * lp2 + 0.18 * white

                    val env3 = if (t3 in 0.0..0.014) exp(-t3 * 260.0) * 0.25 else 0.0



                    val sample = (hp * env1 * 0.85 + body + hp * env2 * 0.75 + lp2 * env3)

                        .coerceIn(-1.0, 1.0)

                    pcm[i] = (sample * Short.MAX_VALUE * 0.55).toInt().toShort()

                }

                writePcm(pcm)

            } catch (_: Exception) {}

        }

    }



    private fun playDryTone(freqHz: Double, durMs: Int, vol: Float) {

        try {

            val numSamples = (sampleRate * durMs) / 1000

            val pcm = ShortArray(numSamples)

            val fadeSamples = (sampleRate * 0.005).toInt().coerceAtLeast(1)

            for (i in 0 until numSamples) {

                val env = when {

                    i < fadeSamples -> i.toFloat() / fadeSamples.toFloat()

                    i > numSamples - fadeSamples -> (numSamples - i).toFloat() / fadeSamples.toFloat()

                    else -> 1.0f

                }

                val s = sin(2.0 * PI * freqHz * i / sampleRate) * vol * env

                pcm[i] = (s * Short.MAX_VALUE).toInt().toShort()

            }

            writePcm(pcm)

        } catch (_: Exception) {}

    }



    private fun writePcm(pcm: ShortArray) {

        val attrs = AudioAttributes.Builder()

            .setUsage(AudioAttributes.USAGE_MEDIA)

            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)

            .build()

        val fmt = AudioFormat.Builder()

            .setSampleRate(sampleRate)

            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)

            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)

            .build()

        val track = AudioTrack.Builder()

            .setAudioAttributes(attrs)

            .setAudioFormat(fmt)

            .setBufferSizeInBytes(pcm.size * 2)

            .setTransferMode(AudioTrack.MODE_STATIC)

            .build()

        track.write(pcm, 0, pcm.size)

        track.play()

        val waitMs = ((pcm.size * 1000L) / sampleRate) + 15L

        try { Thread.sleep(waitMs) } catch (_: Exception) {}

        try { track.stop(); track.release() } catch (_: Exception) {}

    }



    fun release() {

        executor.shutdownNow()

    }

}
