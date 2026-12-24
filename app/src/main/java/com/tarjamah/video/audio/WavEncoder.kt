package com.tarjamah.video.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Encodes 16-bit little-endian mono/stereo PCM samples into an in-memory RIFF WAV byte array.
 */
object WavEncoder {

    fun encodePcm16ToWav(
        pcmData: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16
    ): ByteArray {
        val dataSize = pcmData.size
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val totalDataLen = 36 + dataSize

        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        // RIFF header
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(totalDataLen)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))

        // fmt sub-chunk
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16) // Subchunk1Size for PCM
        buffer.putShort(1.toShort()) // AudioFormat = PCM
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())

        // data sub-chunk
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        buffer.put(pcmData)

        return buffer.array()
    }

    fun encodeShortsToWav(
        samples: ShortArray,
        length: Int = samples.size,
        sampleRate: Int = 16_000,
        channels: Int = 1
    ): ByteArray {
        val pcmBytes = ByteBuffer.allocate(length * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until length) {
            pcmBytes.putShort(samples[i])
        }
        return encodePcm16ToWav(pcmBytes.array(), sampleRate, channels, 16)
    }
}
