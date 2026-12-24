package com.tarjamah.video.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Optional high-quality contextual English -> Arabic translator using any OpenAI-compatible
 * chat completions API (Groq Llama, OpenAI GPT-4o-mini, OpenRouter, etc.).
 */
class LlmTranslatorClient(
    private val httpClient: OkHttpClient = defaultClient()
) {

    suspend fun translate(
        englishText: String,
        endpoint: String,
        apiKey: String,
        model: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val messages = JSONArray()
                .put(
                    JSONObject()
                        .put("role", "system")
                        .put(
                            "content",
                            "You are a fast, natural video subtitle translator. Translate the user's English subtitle line into clear, natural Arabic. Output ONLY the Arabic translation with no quotes, notes, or explanations."
                        )
                )
                .put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", englishText)
                )

            val payload = JSONObject()
                .put("model", model)
                .put("messages", messages)
                .put("temperature", 0.2)
                .put("max_tokens", 200)

            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("LLM HTTP ${response.code}: ${raw.take(160)}")
                    )
                }
                val content = JSONObject(raw)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                    .trim()
                Result.success(content)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
