package com.tarjamah.video.stt

import com.tarjamah.video.audio.WavEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client for OpenAI-compatible Speech-to-Text endpoints
 * (Groq whisper-large-v3-turbo, OpenAI whisper-1, or self-hosted Whisper server).
 */
class WhisperSttClient(
    private val httpClient: OkHttpClient = defaultClient()
) {

    suspend fun transcribeEnglish(
        samples: ShortArray,
        endpoint: String,
        apiKey: String,
        model: String,
        sampleRate: Int = 16_000
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val wavBytes = WavEncoder.encodeShortsToWav(samples, sampleRate = sampleRate)
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    "chunk.wav",
                    wavBytes.toRequestBody("audio/wav".toMediaType())
                )
                .addFormDataPart("model", model)
                .addFormDataPart("language", "en")
                .addFormDataPart("response_format", "json")
                .addFormDataPart("temperature", "0")
                .build()

            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(body)

            if (apiKey.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer $apiKey")
            }

            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("STT HTTP ${response.code}: ${rawBody.take(180)}")
                    )
                }
                val text = JSONObject(rawBody).optString("text", "").trim()
                Result.success(filterHallucinations(text))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private val HALLUCINATION_PHRASES = setOf(
            "thank you.",
            "thank you",
            "thanks for watching.",
            "thanks for watching!",
            "thank you for watching.",
            "you",
            ".",
            "..."
        )

        fun filterHallucinations(text: String): String {
            val cleaned = text.trim()
            if (cleaned.length < 3) return ""
            if (cleaned.lowercase() in HALLUCINATION_PHRASES) return ""
            return cleaned
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
