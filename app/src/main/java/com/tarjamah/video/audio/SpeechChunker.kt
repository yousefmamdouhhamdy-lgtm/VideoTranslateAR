package com.tarjamah.video.audio

import kotlin.math.sqrt

/**
 * Energy-based Voice Activity Detector and smart audio chunker for 16kHz mono PCM16 audio.
 * Buffers audio while speech is detected and emits a complete chunk either after a short pause
 * or once [maxChunkDurationMs] is reached, preventing wasted API calls on silence.
 */
class SpeechChunker(
    private val sampleRate: Int = 16_000,
    private val rmsThreshold: Double = 95.0,
    private val minSpeechDurationMs: Long = 800L,
    private val maxChunkDurationMs: Long = 8_000L,
    private val trailingSilenceMs: Long = 550L
) {
    private val preRollMax: Int = sampleRate / 4
    private val minSpeechSamples: Int
        get() = (sampleRate * minSpeechDurationMs / 1000L).toInt()
    private val maxChunkSamples: Int
        get() = (sampleRate * maxChunkDurationMs / 1000L).toInt()

    // Primitive ShortArray avoids boxing 16,000 Short objects/sec and prevents GC stutter over videos
    private var buffer = ShortArray(maxOf(sampleRate * 9, preRollMax * 2))
    private var bufferSize = 0
    private var hasSpeech = false
    private var silenceAccumulatorMs = 0L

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
            appendSamples(samples, count)
            if (bufferSize > preRollMax) {
                val drop = bufferSize - preRollMax
                System.arraycopy(buffer, drop, buffer, 0, preRollMax)
                bufferSize = preRollMax
            }
            return null
        }

        appendSamples(samples, count)

        val reachedPause = hasSpeech &&
            silenceAccumulatorMs >= trailingSilenceMs &&
            bufferSize >= minSpeechSamples

        val reachedMax = hasSpeech && bufferSize >= maxChunkSamples

        if (reachedPause || reachedMax) {
            return drain()
        }
        return null
    }

    fun flushIfHasSpeech(): ShortArray? {
        return if (hasSpeech && bufferSize >= minSpeechSamples / 2) {
            drain()
        } else {
            reset()
            null
        }
    }

    fun reset() {
        bufferSize = 0
        hasSpeech = false
        silenceAccumulatorMs = 0L
    }

    private fun appendSamples(samples: ShortArray, count: Int) {
        val needed = bufferSize + count
        if (needed > buffer.size) {
            val newCap = maxOf(needed, buffer.size * 2)
            buffer = buffer.copyOf(newCap)
        }
        System.arraycopy(samples, 0, buffer, bufferSize, count)
        bufferSize = needed
    }

    private fun drain(): ShortArray {
        val result = buffer.copyOf(bufferSize)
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
