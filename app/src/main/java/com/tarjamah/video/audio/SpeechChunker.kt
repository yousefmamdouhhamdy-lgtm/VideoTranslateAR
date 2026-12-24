package com.tarjamah.video.audio

import kotlin.math.sqrt

/**
 * Energy-based Voice Activity Detector and smart audio chunker for 16kHz mono PCM16 audio.
 * Buffers audio while speech is detected and emits a complete chunk either after a short pause
 * or once [maxChunkDurationMs] is reached, preventing wasted API calls on silence.
 */
class SpeechChunker(
    private val sampleRate: Int = 16_000,
    private val rmsThreshold: Double = 160.0,
    private val minSpeechDurationMs: Long = 1_100L,
    private val maxChunkDurationMs: Long = 8_000L,
    private val trailingSilenceMs: Long = 600L
) {
    private val buffer = ArrayList<Short>(sampleRate * 5)
    private var hasSpeech = false
    private var silenceAccumulatorMs = 0L

    private val minSpeechSamples: Int
        get() = (sampleRate * minSpeechDurationMs / 1000L).toInt()

    private val maxChunkSamples: Int
        get() = (sampleRate * maxChunkDurationMs / 1000L).toInt()

    /**
     * Feeds a PCM16 frame and returns a complete speech chunk if ready, or null otherwise.
     */
    fun pushSamples(samples: ShortArray, count: Int): ShortArray? {
        if (count <= 0) return null
        val rms = computeRms(samples, count)
        val frameDurationMs = (count * 1000L) / sampleRate

        if (rms >= rmsThreshold) {
            hasSpeech = true
            silenceAccumulatorMs = 0L
        } else if (hasSpeech) {
            silenceAccumulatorMs += frameDurationMs
        } else {
            // Keep a tiny rolling pre-buffer (~250ms) so the first consonant isn't clipped
            val preRollMax = sampleRate / 4
            for (i in 0 until count) {
                buffer.add(samples[i])
            }
            if (buffer.size > preRollMax) {
                buffer.subList(0, buffer.size - preRollMax).clear()
            }
            return null
        }

        for (i in 0 until count) {
            buffer.add(samples[i])
        }

        val reachedPause = hasSpeech &&
            silenceAccumulatorMs >= trailingSilenceMs &&
            buffer.size >= minSpeechSamples

        val reachedMax = hasSpeech && buffer.size >= maxChunkSamples

        if (reachedPause || reachedMax) {
            return drain()
        }
        return null
    }

    fun flushIfHasSpeech(): ShortArray? {
        return if (hasSpeech && buffer.size >= minSpeechSamples / 2) {
            drain()
        } else {
            reset()
            null
        }
    }

    fun reset() {
        buffer.clear()
        hasSpeech = false
        silenceAccumulatorMs = 0L
    }

    private fun drain(): ShortArray {
        val result = ShortArray(buffer.size)
        for (i in buffer.indices) {
            result[i] = buffer[i]
        }
        reset()
        return result
    }

    companion object {
        fun computeRms(samples: ShortArray, count: Int): Double {
            if (count <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count)
        }
    }
}
