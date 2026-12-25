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
 * chat completions API (Groq Llama 3.3 70B, OpenAI GPT-4o-mini, OpenRouter, etc.).
 * Accepts recent subtitle pairs so pronouns, idioms, and split sentences stay accurate.
 */
class LlmTranslatorClient(
    private val httpClient: OkHttpClient = defaultClient()
) {

    suspend fun translate(
        englishText: String,
        endpoint: String,
        apiKey: String,
        model: String,
        recentContext: List<Pair<String, String>> = emptyList()
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val messages = JSONArray()
                .put(
                    JSONObject()
                        .put("role", "system")
                        .put(
                            "content",
                            "You are an expert English-to-Arabic video subtitle translator. " +
                                "Translate naturally and accurately into clear Modern Standard Arabic (preserving idioms, tone, and speaker meaning). " +
                                "Use previous lines only for context. Do NOT translate literally word-for-word. " +
                                "Output ONLY the Arabic translation for the latest line with no quotes, labels, notes, or explanations."
                        )
                )

            // Include up to last 2 subtitle pairs for accurate context
            for ((prevEn, prevAr) in recentContext.takeLast(2)) {
                messages.put(JSONObject().put("role", "user").put("content", prevEn))
                messages.put(JSONObject().put("role", "assistant").put("content", prevAr))
            }

            messages.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", englishText)
            )

            val payload = JSONObject()
                .put("model", model)
                .put("messages", messages)
                .put("temperature", 0.15)
                .put("max_tokens", 220)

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
                Result.success(cleanModelOutput(content))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private val THINK_TAG_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

        fun cleanModelOutput(raw: String): String {
            return raw
                .replace(THINK_TAG_RE, "")
                .trim()
                .removePrefix("\"")
                .removeSuffix("\"")
                .removePrefix("«")
                .removeSuffix("»")
                .trim()
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
