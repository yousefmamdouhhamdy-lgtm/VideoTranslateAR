package com.tarjamah.video.translate

import android.util.LruCache
import com.tarjamah.video.data.AppPreferences

/**
 * Coordinates translation between the selected engine (ML Kit offline or optional LLM API),
 * cleans noisy subtitle text, keeps a short context window for LLM accuracy,
 * caches normalized subtitle lines, and automatically falls back to ML Kit on API errors.
 */
class TranslationRouter(
    private val prefs: AppPreferences,
    private val mlKit: MlKitTranslator = MlKitTranslator(),
    private val llm: LlmTranslatorClient = LlmTranslatorClient()
) {
    private val cache = LruCache<String, String>(500)
    private val contextLock = Any()
    private val recentContext = ArrayDeque<Pair<String, String>>(MAX_CONTEXT_LINES + 1)

    suspend fun translate(englishText: String): String {
        val cleaned = normalizeEnglish(englishText)
        if (cleaned.isEmpty()) return ""

        // If text is already mostly Arabic, return as-is without mangling it
        if (isMostlyArabic(cleaned)) return cleaned

        val cacheKey = cleaned.lowercase()
        cache.get(cacheKey)?.let { return it }

        val useLlm = prefs.translationEngine == AppPreferences.ENGINE_LLM &&
            prefs.effectiveLlmApiKey.isNotBlank()

        val result = if (useLlm) {
            val ctxSnapshot = synchronized(contextLock) { recentContext.toList() }
            llm.translate(
                englishText = cleaned,
                endpoint = prefs.llmEndpoint,
                apiKey = prefs.effectiveLlmApiKey,
                model = prefs.llmModel,
                recentContext = ctxSnapshot
            ).getOrElse {
                // Graceful fallback to offline ML Kit
                mlKit.translate(cleaned).getOrDefault("")
            }
        } else {
            mlKit.translate(cleaned).getOrDefault("")
        }.trim()

        if (result.isNotBlank() && result != cleaned) {
            cache.put(cacheKey, result)
            synchronized(contextLock) {
                if (recentContext.size >= MAX_CONTEXT_LINES) {
                    recentContext.removeFirst()
                }
                recentContext.addLast(cleaned to result)
            }
        }
        return result
    }

    fun clearContext() {
        synchronized(contextLock) { recentContext.clear() }
    }

    suspend fun isOfflineModelReady(): Boolean = mlKit.isModelDownloaded()

    suspend fun downloadOfflineModel(): Result<Unit> = mlKit.ensureModelDownloaded()

    fun close() {
        mlKit.close()
    }

    companion object {
        private const val MAX_CONTEXT_LINES = 2
        private val NOISE_RE = Regex(
            """(\[[^\]]*]|\((?:music|applause|laughter|sighs?|cheering|inaudible|crosstalk|coughing)\)|[♪♫]+)""",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SPACE_RE = Regex("\\s+")
        private val ARABIC_CHAR_RE = Regex("[\\u0600-\\u06FF]")

        fun normalizeEnglish(raw: String): String {
            return raw
                .replace(NOISE_RE, " ")
                .replace(MULTI_SPACE_RE, " ")
                .trim()
        }

        fun isMostlyArabic(text: String): Boolean {
            if (text.isBlank()) return false
            val arabicCount = ARABIC_CHAR_RE.findAll(text).count()
            return arabicCount > text.length * 0.35
        }
    }
}
