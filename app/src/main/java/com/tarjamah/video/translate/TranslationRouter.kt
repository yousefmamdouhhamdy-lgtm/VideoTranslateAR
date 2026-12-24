package com.tarjamah.video.translate

import android.util.LruCache
import com.tarjamah.video.data.AppPreferences

/**
 * Coordinates translation between the selected engine (ML Kit offline or optional LLM API),
 * caches recent subtitle lines to eliminate redundant work, and automatically falls back to ML Kit.
 */
class TranslationRouter(
    private val prefs: AppPreferences,
    private val mlKit: MlKitTranslator = MlKitTranslator(),
    private val llm: LlmTranslatorClient = LlmTranslatorClient()
) {
    private val cache = LruCache<String, String>(200)

    suspend fun translate(englishText: String): String {
        val cleaned = englishText.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return ""

        cache.get(cleaned)?.let { return it }

        val useLlm = prefs.translationEngine == AppPreferences.ENGINE_LLM &&
            prefs.effectiveLlmApiKey.isNotBlank()

        val result = if (useLlm) {
            llm.translate(
                englishText = cleaned,
                endpoint = prefs.llmEndpoint,
                apiKey = prefs.effectiveLlmApiKey,
                model = prefs.llmModel
            ).getOrElse {
                // Graceful fallback to offline ML Kit
                mlKit.translate(cleaned).getOrDefault(cleaned)
            }
        } else {
            mlKit.translate(cleaned).getOrDefault("")
        }

        if (result.isNotBlank() && result != cleaned) {
            cache.put(cleaned, result)
        }
        return result
    }

    suspend fun isOfflineModelReady(): Boolean = mlKit.isModelDownloaded()

    suspend fun downloadOfflineModel(): Result<Unit> = mlKit.ensureModelDownloaded()

    fun close() {
        mlKit.close()
    }
}
