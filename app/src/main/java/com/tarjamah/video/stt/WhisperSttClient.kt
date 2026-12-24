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
                if (response.code == 429) {
                    return@withContext Result.failure(
                        parseRateLimitError(
                            retryAfterHeader = response.header("Retry-After"),
                            rawBody = rawBody,
                            model = model
                        )
                    )
                }
                if (!response.isSuccessful) {
                    val cleanMsg = extractApiErrorMessage(rawBody)
                    return@withContext Result.failure(
                        IllegalStateException("STT HTTP ${response.code}: ${cleanMsg.take(140)}")
                    )
                }
                val text = JSONObject(rawBody).optString("text", "").trim()
                Result.success(filterHallucinations(text))
            }
        } catch (e: Exception) {
            Result.failure(e)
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
            """try again in\s+(?:(\d+(?:\.\d+)?)h)?(?:(\d+(?:\.\d+)?)m(?!s))?(?:(\d+(?:\.\d+)?)s)?(?:(\d+(?:\.\d+)?)ms)?""",
            RegexOption.IGNORE_CASE
        )

        fun isGroqEndpoint(endpoint: String): Boolean =
            endpoint.contains("api.groq.com", ignoreCase = true)

        fun fallbackGroqModel(currentModel: String): String? = when (currentModel.trim().lowercase()) {
            "whisper-large-v3-turbo" -> "whisper-large-v3"
            "whisper-large-v3" -> "whisper-large-v3-turbo"
            else -> null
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
            model: String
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
                RateLimitScope.UNKNOWN -> 20_000L
            }).coerceAtLeast(2_000L)

            val waitText = formatWaitAr(retryAfterMs)
            val userMessageAr = when (scope) {
                RateLimitScope.DAY -> "تم استهلاك الحد اليومي لنموذج $model على Groq (يتصفّر الساعة 2 ص بتوقيت مصر)"
                RateLimitScope.HOUR -> "تم بلوغ حد الصوت في الساعة لنموذج $model — الانتظار $waitText"
                RateLimitScope.MINUTE -> "تم بلوغ حد الطلبات في الدقيقة — إعادة المحاولة بعد $waitText"
                RateLimitScope.UNKNOWN -> "تم بلوغ حد الطلبات (429) — إعادة المحاولة بعد $waitText"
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
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
