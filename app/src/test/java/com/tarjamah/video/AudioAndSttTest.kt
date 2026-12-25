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

    @Test
    fun parsesGroqPerMinuteRateLimitWithTryAgainDuration() {
        val body = """{"error":{"message":"Rate limit reached for model `whisper-large-v3-turbo` in organization `org_123` service tier `on_demand` on requests per minute (RPM): Limit 10, Used 10, Requested 1. Please try again in 1m12.5s.","type":"requests"}}"""
        val err = WhisperSttClient.parseRateLimitError(
            retryAfterHeader = null,
            rawBody = body,
            model = "whisper-large-v3-turbo"
        )
        assertEquals(WhisperSttClient.RateLimitScope.MINUTE, err.scope)
        assertEquals(72_500L, err.retryAfterMs)
        assertTrue(err.userMessageAr.contains("الدقيقة"))
    }

    @Test
    fun parsesGroqDailyRateLimitAndUsesRetryAfterHeader() {
        val body = """{"error":{"message":"Rate limit reached for model `whisper-large-v3-turbo` on requests per day (RPD): Limit 100, Used 100, Requested 1.","type":"requests"}}"""
        val err = WhisperSttClient.parseRateLimitError(
            retryAfterHeader = "30",
            rawBody = body,
            model = "whisper-large-v3-turbo"
        )
        assertEquals(WhisperSttClient.RateLimitScope.DAY, err.scope)
        assertEquals(30_000L, err.retryAfterMs)
        assertTrue(err.userMessageAr.contains("اليومي"))
        assertTrue(err.userMessageAr.contains("whisper-large-v3-turbo"))
    }

    @Test
    fun parsesRetryAfterDurationFormats() {
        assertEquals(6_500L, WhisperSttClient.parseRetryAfterDurationMs("Please try again in 6.5s."))
        assertEquals(90_000L, WhisperSttClient.parseRetryAfterDurationMs("Please try again in 1m30s."))
        assertEquals(3_600_000L, WhisperSttClient.parseRetryAfterDurationMs("Please try again in 1h."))
        assertEquals(500L, WhisperSttClient.parseRetryAfterDurationMs("Please try again in 500ms."))
    }

    @Test
    fun fallbackGroqModelSwitchesBetweenTurboAndLargeV3() {
        assertEquals("whisper-large-v3", WhisperSttClient.fallbackGroqModel("whisper-large-v3-turbo"))
        assertEquals("whisper-large-v3-turbo", WhisperSttClient.fallbackGroqModel("whisper-large-v3"))
        assertNull(WhisperSttClient.fallbackGroqModel("whisper-1"))
        assertTrue(WhisperSttClient.isGroqEndpoint("https://api.groq.com/openai/v1/audio/transcriptions"))
        org.junit.Assert.assertFalse(WhisperSttClient.isGroqEndpoint("https://api.openai.com/v1/audio/transcriptions"))
    }

    @Test
    fun mergeAudioChunksRespectsMaxSamplesKeepingLatest() {
        val a = shortArrayOf(1, 2, 3, 4)
        val b = shortArrayOf(5, 6, 7)
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5, 6, 7), WhisperSttClient.mergeAudioChunks(a, b, 10))
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7), WhisperSttClient.mergeAudioChunks(a, b, 5))
        assertArrayEquals(shortArrayOf(6, 7), WhisperSttClient.mergeAudioChunks(a, b, 2))
    }

    @Test
    fun buildsGeminiGenerateContentEndpointCorrectly() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-helium:generateContent",
            WhisperSttClient.buildGeminiEndpoint(
                "https://generativelanguage.googleapis.com/v1beta/models",
                "gemini-helium"
            )
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-helium:generateContent",
            WhisperSttClient.buildGeminiEndpoint(
                "https://generativelanguage.googleapis.com/v1beta/models/old-model:generateContent",
                "models/gemini-helium"
            )
        )
        assertTrue(WhisperSttClient.isGeminiEndpoint("https://generativelanguage.googleapis.com/v1beta/models"))
        assertNull(
            WhisperSttClient.fallbackModel(
                "https://generativelanguage.googleapis.com/v1beta/models",
                "gemini-helium"
            )
        )
        assertEquals(
            "whisper-large-v3",
            WhisperSttClient.fallbackModel(
                "https://api.groq.com/openai/v1/audio/transcriptions",
                "whisper-large-v3-turbo"
            )
        )
    }

    @Test
    fun parsesGeminiResponseIgnoringThoughtPartsAndCodeFences() {
        val raw = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {"text": "thinking about audio...", "thought": true},
                    {"text": "```json\n{\"en\":\"Hello everyone, let's begin.\",\"ar\":\"مرحبًا بالجميع، لنبدأ.\"}\n```"}
                  ]
                }
              }]
            }
        """.trimIndent()
        val parsed = WhisperSttClient.parseGeminiResponseBody(raw)
        assertEquals("Hello everyone, let's begin.", parsed.english)
        assertEquals("مرحبًا بالجميع، لنبدأ.", parsed.arabic)
    }

    @Test
    fun parsesGeminiSilenceResponseAsEmpty() {
        val parsed = WhisperSttClient.parseGeminiTranscriptJson("""{"en":"","ar":""}""")
        assertEquals("", parsed.english)
        assertNull(parsed.arabic)
    }

    @Test
    fun detectsApiKeyProviderMismatch() {
        assertNotNull(
            WhisperSttClient.detectKeyMismatchMessage(
                "https://generativelanguage.googleapis.com/v1beta/models",
                "gsk_123456"
            )
        )
        assertNotNull(
            WhisperSttClient.detectKeyMismatchMessage(
                "https://api.groq.com/openai/v1/audio/transcriptions",
                "AIzaSyTestKey"
            )
        )
        assertNull(
            WhisperSttClient.detectKeyMismatchMessage(
                "https://generativelanguage.googleapis.com/v1beta/models",
                "AIzaSyTestKey"
            )
        )
    }

    @Test
    fun reportsGeminiBlockReasonAndEmptyCandidatesAsFailure() {
        val blocked = WhisperSttClient.parseGeminiResponseResult(
            """{"promptFeedback":{"blockReason":"SAFETY"}}""",
            "gemini-helium"
        )
        assertTrue(blocked.isFailure)
        assertTrue(blocked.exceptionOrNull()!!.message!!.contains("SAFETY"))

        val empty = WhisperSttClient.parseGeminiResponseResult(
            """{"candidates":[{"finishReason":"MAX_TOKENS"}]}""",
            "gemini-helium"
        )
        assertTrue(empty.isFailure)
        assertTrue(empty.exceptionOrNull()!!.message!!.contains("MAX_TOKENS"))
    }

    @Test
    fun mapsEndpointsToSeparateProviderSlots() {
        assertEquals(
            com.tarjamah.video.data.AppPreferences.PROVIDER_GEMINI,
            com.tarjamah.video.data.AppPreferences.providerForEndpoint("https://generativelanguage.googleapis.com/v1beta/models")
        )
        assertEquals(
            com.tarjamah.video.data.AppPreferences.PROVIDER_GROQ,
            com.tarjamah.video.data.AppPreferences.providerForEndpoint("https://api.groq.com/openai/v1/audio/transcriptions")
        )
        assertEquals(
            com.tarjamah.video.data.AppPreferences.PROVIDER_OPENAI,
            com.tarjamah.video.data.AppPreferences.providerForEndpoint("https://api.openai.com/v1/audio/transcriptions")
        )
    }
}
