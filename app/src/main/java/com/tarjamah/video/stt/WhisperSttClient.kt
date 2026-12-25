package com.tarjamah.video.stt

import com.tarjamah.video.audio.WavEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Client for Speech-to-Text endpoints:
 * - Google AI Studio / Gemini API (single-request audio transcription + Arabic translation)
 * - OpenAI-compatible Whisper endpoints (Groq whisper-large-v3-turbo, OpenAI whisper-1, or self-hosted).
 */
class WhisperSttClient(
    private val httpClient: OkHttpClient = defaultClient()
) {

    data class SttTranscript(
        val english: String,
        val arabic: String? = null
    )

    suspend fun transcribeEnglish(
        samples: ShortArray,
        endpoint: String,
        apiKey: String,
        model: String,
        sampleRate: Int = 16_000
    ): Result<String> = transcribeAudio(samples, endpoint, apiKey, model, sampleRate).map { it.english }

    suspend fun transcribeAudio(
        samples: ShortArray,
        endpoint: String,
        apiKey: String,
        model: String,
        sampleRate: Int = 16_000
    ): Result<SttTranscript> = withContext(Dispatchers.IO) {
        try {
            val mismatch = detectKeyMismatchMessage(endpoint, apiKey)
            if (mismatch != null) {
                return@withContext Result.failure(IllegalArgumentException(mismatch))
            }
            val wavBytes = WavEncoder.encodeShortsToWav(samples, sampleRate = sampleRate)
            if (isGeminiEndpoint(endpoint)) {
                transcribeWithGemini(wavBytes, endpoint, apiKey, model)
            } else {
                transcribeWithWhisper(wavBytes, endpoint, apiKey, model)
            }
        } catch (e: java.io.InterruptedIOException) {
            val provider = when {
                isGeminiEndpoint(endpoint) -> "Gemini"
                isGroqEndpoint(endpoint) -> "Groq"
                else -> "الخادم"
            }
            Result.failure(
                IllegalStateException("انتهت مهلة الاتصال بـ $provider (20 ثانية) — تحقق من سرعة الإنترنت")
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun transcribeWithWhisper(
        wavBytes: ByteArray,
        endpoint: String,
        apiKey: String,
        model: String
    ): Result<SttTranscript> {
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

        val provider = if (isGroqEndpoint(endpoint)) "Groq" else "الخادم"
        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (response.code == 429) {
                return Result.failure(
                    parseRateLimitError(
                        retryAfterHeader = response.header("Retry-After"),
                        rawBody = rawBody,
                        model = model,
                        provider = provider
                    )
                )
            }
            if (!response.isSuccessful) {
                val cleanMsg = extractApiErrorMessage(rawBody)
                return Result.failure(
                    IllegalStateException("STT HTTP ${response.code}: ${cleanMsg.take(160)}")
                )
            }
            val text = JSONObject(rawBody).optString("text", "").trim()
            return Result.success(SttTranscript(english = filterHallucinations(text)))
        }
    }

    private fun transcribeWithGemini(
        wavBytes: ByteArray,
        endpoint: String,
        apiKey: String,
        model: String
    ): Result<SttTranscript> {
        val url = buildGeminiEndpoint(endpoint, model)
        val base64Audio = Base64.getEncoder().encodeToString(wavBytes)

        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "text",
                    "Listen carefully to this audio clip. " +
                        "Transcribe any spoken English (even if quiet or with background music) and translate it into natural Modern Standard Arabic. " +
                        "Respond ONLY with a JSON object: {\"en\":\"exact English transcript\",\"ar\":\"Arabic translation\"}. " +
                        "If there is truly only silence or pure music with zero spoken words, respond ONLY with {\"en\":\"\",\"ar\":\"\"}."
                )
            )
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", base64Audio)
                )
            )

        val useMinimalThinking = model.trim().equals("gemini-helium", ignoreCase = true) ||
            model.trim().equals("gemini-3.5-flash-lite", ignoreCase = true)

        val firstResult = executeGeminiCall(url, apiKey, model, parts, thinkingLevel = if (useMinimalThinking) "MINIMAL" else null)
        // If MINIMAL thinkingConfig is rejected with HTTP 400, automatically retry once without thinkingConfig
        val errMsg = firstResult.exceptionOrNull()?.message.orEmpty()
        if (firstResult.isFailure && useMinimalThinking && "HTTP 400" in errMsg &&
            (errMsg.contains("thinking", ignoreCase = true) || errMsg.contains("MINIMAL", ignoreCase = true))
        ) {
            return executeGeminiCall(url, apiKey, model, parts, thinkingLevel = null)
        }
        return firstResult
    }

    private fun executeGeminiCall(
        url: String,
        apiKey: String,
        model: String,
        parts: JSONArray,
        thinkingLevel: String?
    ): Result<SttTranscript> {
        val generationConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("maxOutputTokens", 1024)
        if (!thinkingLevel.isNullOrBlank()) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))
        }

        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", parts)
                )
            )
            .put("generationConfig", generationConfig)

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (response.code == 429) {
                return Result.failure(
                    parseRateLimitError(
                        retryAfterHeader = response.header("Retry-After"),
                        rawBody = rawBody,
                        model = model,
                        provider = "Gemini"
                    )
                )
            }
            if (!response.isSuccessful) {
                val cleanMsg = extractApiErrorMessage(rawBody)
                return Result.failure(
                    IllegalStateException("Gemini ($model) HTTP ${response.code}: ${cleanMsg.take(160)}")
                )
            }
            return parseGeminiResponseResult(rawBody, model)
        }
    }

    enum class RateLimitScope { MINUTE, HOUR, DAY, UNKNOWN }

    class SttRateLimitException(
        val retryAfterMs: Long,
        val scope: RateLimitScope,
        val model: String,
        val userMessageAr: String,
        val rawMessage: String
    ) : IllegalStateException(userMessageAr)

    companion object {
        private val HALLUCINATION_PHRASES = setOf(
            "thank you.",
            "thank you",
            "thanks for watching.",
            "thanks for watching!",
            "thank you for watching.",
            "thank you for watching!",
            "thank you for listening.",
            "please subscribe.",
            "like and subscribe.",
            "subtitles by",
            "bye.",
            "bye",
            "you",
            ".",
            "..."
        )
        private val BRACKET_NOISE_RE = Regex("""\[(?:music|applause|silence|laughter|blank_audio)\s*]|\((?:music|applause|silence|laughter)\)""", RegexOption.IGNORE_CASE)
        private val TRY_AGAIN_RE = Regex(
            """(?:try again|retry)\s+in\s+(?:(\d+(?:\.\d+)?)h)?(?:(\d+(?:\.\d+)?)m(?!s))?(?:(\d+(?:\.\d+)?)s)?(?:(\d+(?:\.\d+)?)ms)?""",
            RegexOption.IGNORE_CASE
        )
        private val JSON_FENCE_RE = Regex("""^```(?:json)?\s*|\s*```$""", RegexOption.IGNORE_CASE)

        fun isGroqEndpoint(endpoint: String): Boolean =
            endpoint.contains("api.groq.com", ignoreCase = true)

        fun isGeminiEndpoint(endpoint: String): Boolean =
            endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true)

        fun detectKeyMismatchMessage(endpoint: String, apiKey: String): String? {
            val key = apiKey.trim()
            if (key.isEmpty()) return "لا يوجد مفتاح API — أضف المفتاح من الإعدادات"
            if (isGeminiEndpoint(endpoint) && key.startsWith("gsk_")) {
                return "المفتاح المحفوظ خاص بـ Groq (gsk_...) وليس Google Gemini (AIza...) — الصق مفتاح Gemini في الإعدادات"
            }
            if (isGeminiEndpoint(endpoint) && key.startsWith("sk-")) {
                return "المفتاح المحفوظ خاص بـ OpenAI (sk-...) وليس Google Gemini (AIza...) — الصق مفتاح Gemini في الإعدادات"
            }
            if (isGroqEndpoint(endpoint) && key.startsWith("AIza")) {
                return "المفتاح المحفوظ خاص بـ Google Gemini (AIza...) وليس Groq — اضغط زر Gemini في الإعدادات"
            }
            if (isGroqEndpoint(endpoint) && key.startsWith("sk-")) {
                return "المفتاح المحفوظ خاص بـ OpenAI (sk-...) وليس Groq — اضغط زر OpenAI في الإعدادات"
            }
            if (endpoint.contains("api.openai.com", ignoreCase = true) && key.startsWith("AIza")) {
                return "المفتاح المحفوظ خاص بـ Google Gemini (AIza...) وليس OpenAI — اضغط زر Gemini في الإعدادات"
            }
            if (endpoint.contains("api.openai.com", ignoreCase = true) && key.startsWith("gsk_")) {
                return "المفتاح المحفوظ خاص بـ Groq (gsk_...) وليس OpenAI — اضغط زر Groq في الإعدادات"
            }
            return null
        }

        fun buildGeminiEndpoint(endpoint: String, model: String): String {
            val cleanModel = model.trim().removePrefix("models/").ifEmpty { "gemini-helium" }
            val trimmed = endpoint.trim().trimEnd('/')
            val modelsIdx = trimmed.indexOf("/models")
            val base = if (modelsIdx >= 0) {
                trimmed.substring(0, modelsIdx)
            } else {
                trimmed.ifEmpty { "https://generativelanguage.googleapis.com/v1beta" }
            }
            return "$base/models/$cleanModel:generateContent"
        }

        fun fallbackModel(endpoint: String, currentModel: String): String? = when {
            isGroqEndpoint(endpoint) -> fallbackGroqModel(currentModel)
            else -> null
        }

        fun fallbackGroqModel(currentModel: String): String? = when (currentModel.trim().lowercase()) {
            "whisper-large-v3-turbo" -> "whisper-large-v3"
            "whisper-large-v3" -> "whisper-large-v3-turbo"
            else -> null
        }

        fun parseGeminiResponseResult(rawBody: String, model: String = "gemini-helium"): Result<SttTranscript> {
            return try {
                val root = JSONObject(rawBody)
                val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                if (blockReason.isNotBlank()) {
                    return Result.failure(IllegalStateException("Gemini ($model) حجب الصوت: $blockReason"))
                }
                val candidates = root.optJSONArray("candidates")
                if (candidates == null || candidates.length() == 0) {
                    return Result.failure(IllegalStateException("Gemini ($model) رجّع ردًا فارغًا: ${rawBody.take(120)}"))
                }
                val first = candidates.optJSONObject(0)
                val finishReason = first?.optString("finishReason").orEmpty()
                val parts = first?.optJSONObject("content")?.optJSONArray("parts")
                if (parts == null || parts.length() == 0) {
                    val reasonLabel = finishReason.ifBlank { "بدون أجزاء نصية" }
                    return Result.failure(IllegalStateException("Gemini ($model) لم يُرجع نصًا ($reasonLabel)"))
                }
                val textBuilder = StringBuilder()
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotBlank()) textBuilder.append(t)
                }
                val combined = textBuilder.toString()
                if (combined.isBlank()) {
                    val reasonLabel = finishReason.ifBlank { "EMPTY" }
                    return Result.failure(IllegalStateException("Gemini ($model) رد بدون نص ($reasonLabel)"))
                }
                Result.success(parseGeminiTranscriptJson(combined))
            } catch (e: Exception) {
                Result.failure(IllegalStateException("تعذر قراءة رد Gemini: ${e.message ?: rawBody.take(100)}"))
            }
        }

        fun parseGeminiResponseBody(rawBody: String): SttTranscript {
            return parseGeminiResponseResult(rawBody).getOrDefault(SttTranscript(""))
        }

        fun parseGeminiTranscriptJson(rawText: String): SttTranscript {
            val stripped = rawText.trim().replace(JSON_FENCE_RE, "").trim()
            if (stripped.isEmpty()) return SttTranscript("")
            return try {
                val jsonStart = stripped.indexOf('{')
                val jsonEnd = stripped.lastIndexOf('}')
                val jsonStr = if (jsonStart >= 0 && jsonEnd > jsonStart) {
                    stripped.substring(jsonStart, jsonEnd + 1)
                } else {
                    stripped
                }
                val obj = JSONObject(jsonStr)
                val en = filterHallucinations(obj.optString("en", "").trim())
                val ar = obj.optString("ar", "").trim().takeIf { en.isNotBlank() && it.isNotBlank() }
                SttTranscript(english = en, arabic = ar)
            } catch (_: Exception) {
                val cleaned = filterHallucinations(stripped)
                SttTranscript(english = cleaned, arabic = null)
            }
        }

        fun extractApiErrorMessage(rawBody: String): String {
            if (rawBody.isBlank()) return "استجابة فارغة من الخادم"
            return try {
                val obj = JSONObject(rawBody)
                obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("message").takeIf { it.isNotBlank() }
                    ?: rawBody.trim()
            } catch (_: Exception) {
                rawBody.trim()
            }
        }

        fun parseRetryAfterDurationMs(text: String): Long? {
            val match = TRY_AGAIN_RE.find(text) ?: return null
            val hours = match.groupValues[1].toDoubleOrNull() ?: 0.0
            val minutes = match.groupValues[2].toDoubleOrNull() ?: 0.0
            val seconds = match.groupValues[3].toDoubleOrNull() ?: 0.0
            val millis = match.groupValues[4].toDoubleOrNull() ?: 0.0
            val totalMs = ((hours * 3600.0 + minutes * 60.0 + seconds) * 1000.0 + millis).toLong()
            return if (totalMs > 0L) totalMs else null
        }

        fun parseRateLimitError(
            retryAfterHeader: String?,
            rawBody: String,
            model: String,
            provider: String = "Groq"
        ): SttRateLimitException {
            val rawMessage = extractApiErrorMessage(rawBody)
            val lower = rawMessage.lowercase()

            val scope = when {
                "per day" in lower || "daily" in lower || "(rpd)" in lower || "(asd)" in lower || "requests per day" in lower || "audio seconds per day" in lower -> RateLimitScope.DAY
                "per hour" in lower || "hourly" in lower || "(ash)" in lower || "audio seconds per hour" in lower -> RateLimitScope.HOUR
                "per minute" in lower || "(rpm)" in lower || "(tpm)" in lower || "requests per minute" in lower -> RateLimitScope.MINUTE
                else -> RateLimitScope.UNKNOWN
            }

            val headerMs = retryAfterHeader?.trim()?.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
            val bodyMs = parseRetryAfterDurationMs(rawMessage)
            val retryAfterMs = (headerMs ?: bodyMs ?: when (scope) {
                RateLimitScope.DAY -> 3_600_000L
                RateLimitScope.HOUR -> 120_000L
                RateLimitScope.MINUTE -> 15_000L
                RateLimitScope.UNKNOWN -> 15_000L
            }).coerceAtLeast(2_000L)

            val waitText = formatWaitAr(retryAfterMs)
            val userMessageAr = when (scope) {
                RateLimitScope.DAY -> "تم استهلاك الحد اليومي لنموذج $model على $provider"
                RateLimitScope.HOUR -> "تم بلوغ حد الصوت في الساعة لنموذج $model — الانتظار $waitText"
                RateLimitScope.MINUTE -> "تم بلوغ حد الطلبات في الدقيقة على $provider — إعادة المحاولة بعد $waitText"
                RateLimitScope.UNKNOWN -> "تم بلوغ حد الطلبات (429) على $provider — إعادة المحاولة بعد $waitText"
            }

            return SttRateLimitException(
                retryAfterMs = retryAfterMs,
                scope = scope,
                model = model,
                userMessageAr = userMessageAr,
                rawMessage = rawMessage
            )
        }

        fun formatWaitAr(ms: Long): String {
            val totalSec = ((ms + 999L) / 1000L).coerceAtLeast(1L)
            return when {
                totalSec < 60L -> "$totalSec ثانية"
                totalSec < 3600L -> {
                    val mins = totalSec / 60L
                    val secs = totalSec % 60L
                    if (secs == 0L) "$mins دقيقة" else "$mins د و$secs ث"
                }
                else -> {
                    val hours = totalSec / 3600L
                    val mins = (totalSec % 3600L) / 60L
                    if (mins == 0L) "$hours ساعة" else "$hours س و$mins د"
                }
            }
        }

        fun mergeAudioChunks(first: ShortArray, second: ShortArray, maxSamples: Int): ShortArray {
            val total = first.size + second.size
            if (total <= maxSamples) {
                return ShortArray(total).also { out ->
                    System.arraycopy(first, 0, out, 0, first.size)
                    System.arraycopy(second, 0, out, first.size, second.size)
                }
            }
            // Keep the most recent maxSamples across first + second
            val keepFromFirst = (maxSamples - second.size).coerceAtLeast(0)
            return if (keepFromFirst == 0) {
                second.copyOfRange(second.size - maxSamples, second.size)
            } else {
                ShortArray(maxSamples).also { out ->
                    System.arraycopy(first, first.size - keepFromFirst, out, 0, keepFromFirst)
                    System.arraycopy(second, 0, out, keepFromFirst, second.size)
                }
            }
        }

        fun filterHallucinations(text: String): String {
            val cleaned = text.replace(BRACKET_NOISE_RE, " ").replace(Regex("\\s+"), " ").trim()
            if (cleaned.length < 3) return ""
            val lower = cleaned.lowercase()
            if (lower in HALLUCINATION_PHRASES) return ""
            if (lower.startsWith("subtitles by") || lower.startsWith("translated by")) return ""
            return cleaned
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
