package com.tarjamah.video

import com.tarjamah.video.audio.SpeechChunker
import com.tarjamah.video.audio.WavEncoder
import com.tarjamah.video.stt.WhisperSttClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioAndSttTest {

    @Test
    fun wavEncoderProducesValidRiffHeader() {
        val samples = ShortArray(160) { (it * 10).toShort() }
        val wav = WavEncoder.encodeShortsToWav(samples, sampleRate = 16_000, channels = 1)

        assertEquals(44 + 160 * 2, wav.size)
        assertArrayEquals("RIFF".toByteArray(), wav.copyOfRange(0, 4))
        assertArrayEquals("WAVE".toByteArray(), wav.copyOfRange(8, 12))
        assertArrayEquals("fmt ".toByteArray(), wav.copyOfRange(12, 16))
        assertArrayEquals("data".toByteArray(), wav.copyOfRange(36, 40))

        val sampleRate = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val dataSize = ByteBuffer.wrap(wav, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16_000, sampleRate)
        assertEquals(320, dataSize)
    }

    @Test
    fun speechChunkerIgnoresSilence() {
        val chunker = SpeechChunker(sampleRate = 16_000, rmsThreshold = 500.0)
        val silence = ShortArray(1600) { 10 }
        repeat(20) {
            assertNull(chunker.pushSamples(silence, silence.size))
        }
        assertNull(chunker.flushIfHasSpeech())
    }

    @Test
    fun speechChunkerEmitsOnTrailingSilenceAfterSpeech() {
        val chunker = SpeechChunker(
            sampleRate = 16_000,
            rmsThreshold = 400.0,
            minSpeechDurationMs = 1_000L,
            maxChunkDurationMs = 4_000L,
            trailingSilenceMs = 500L
        )
        val speech = ShortArray(1600) { 2_000 } // 100ms loud frame
        val silence = ShortArray(1600) { 0 }    // 100ms silent frame

        // 1.2s speech
        var emitted: ShortArray? = null
        repeat(12) {
            emitted = chunker.pushSamples(speech, speech.size)
        }
        assertNull(emitted)

        // 600ms trailing silence triggers emission
        for (i in 0 until 6) {
            val res = chunker.pushSamples(silence, silence.size)
            if (res != null) {
                emitted = res
                break
            }
        }
        assertNotNull(emitted)
        assertTrue(emitted!!.size >= 16_000)
    }

    @Test
    fun hallucinationFilterRemovesCommonWhisperArtifacts() {
        assertEquals("", WhisperSttClient.filterHallucinations("Thank you."))
        assertEquals("", WhisperSttClient.filterHallucinations("Thanks for watching!"))
        assertEquals("", WhisperSttClient.filterHallucinations("[Music]"))
        assertEquals("", WhisperSttClient.filterHallucinations("Subtitles by Amara.org"))
        assertEquals("", WhisperSttClient.filterHallucinations(".."))
        assertEquals(
            "Hello everyone, welcome to this video.",
            WhisperSttClient.filterHallucinations(" [Music] Hello everyone, welcome to this video. ")
        )
    }

    @Test
    fun llmOutputCleanupStripsThinkTagsAndQuotes() {
        val raw = "<think>reasoning here</think>\n«مرحباً بكم في الفيديو»"
        assertEquals(
            "مرحباً بكم في الفيديو",
            com.tarjamah.video.translate.LlmTranslatorClient.cleanModelOutput(raw)
        )
    }

    @Test
    fun translationRouterNormalizesNoiseAndDetectsArabic() {
        assertEquals(
            "Hello world",
            com.tarjamah.video.translate.TranslationRouter.normalizeEnglish("[Music] Hello   world ♪")
        )
        assertTrue(
            com.tarjamah.video.translate.TranslationRouter.isMostlyArabic("مرحباً بك في التطبيق")
        )
        org.junit.Assert.assertFalse(
            com.tarjamah.video.translate.TranslationRouter.isMostlyArabic("Welcome to the video")
        )
    }

    @Test
    fun defaultSpeechChunkerCapturesQuietSpeech() {
        val chunker = SpeechChunker()
        val quietSpeech = ShortArray(1600) { 180 } // 100ms quiet frame (~RMS 180)
        val silence = ShortArray(1600) { 0 }

        var emitted: ShortArray? = null
        repeat(8) {
            emitted = chunker.pushSamples(quietSpeech, quietSpeech.size)
        }
        assertNull(emitted)

        for (i in 0 until 6) {
            val res = chunker.pushSamples(silence, silence.size)
            if (res != null) {
                emitted = res
                break
            }
        }
        assertNotNull(emitted)
        assertTrue(emitted!!.size >= 9_600)
    }
}
