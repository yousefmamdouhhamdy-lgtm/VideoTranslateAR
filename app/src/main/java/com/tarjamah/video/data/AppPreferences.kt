package com.tarjamah.video.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences = createSecurePrefs(context)

    private fun createSecurePrefs(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "tarjamah_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Fallback on rare broken Keystore devices so the app never crashes at launch
            context.getSharedPreferences("tarjamah_prefs_fallback", Context.MODE_PRIVATE)
        }
    }

    var sttEndpoint: String
        get() = prefs.getString(KEY_STT_ENDPOINT, DEFAULT_GROQ_STT_ENDPOINT) ?: DEFAULT_GROQ_STT_ENDPOINT
        set(value) = prefs.edit().putString(KEY_STT_ENDPOINT, value.trim().ifEmpty { DEFAULT_GROQ_STT_ENDPOINT }).apply()

    var sttApiKey: String
        get() = prefs.getString(KEY_STT_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_STT_API_KEY, value.trim()).apply()

    var sttModel: String
        get() = prefs.getString(KEY_STT_MODEL, DEFAULT_GROQ_STT_MODEL) ?: DEFAULT_GROQ_STT_MODEL
        set(value) = prefs.edit().putString(KEY_STT_MODEL, value.trim().ifEmpty { DEFAULT_GROQ_STT_MODEL }).apply()

    /** "mlkit" (free offline default) or "llm" (OpenAI-compatible chat completions) */
    var translationEngine: String
        get() = prefs.getString(KEY_TRANSLATION_ENGINE, ENGINE_MLKIT) ?: ENGINE_MLKIT
        set(value) = prefs.edit().putString(KEY_TRANSLATION_ENGINE, value).apply()

    var llmEndpoint: String
        get() = prefs.getString(KEY_LLM_ENDPOINT, DEFAULT_GROQ_LLM_ENDPOINT) ?: DEFAULT_GROQ_LLM_ENDPOINT
        set(value) = prefs.edit().putString(KEY_LLM_ENDPOINT, value.trim().ifEmpty { DEFAULT_GROQ_LLM_ENDPOINT }).apply()

    var llmApiKey: String
        get() = prefs.getString(KEY_LLM_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LLM_API_KEY, value.trim()).apply()

    var llmModel: String
        get() = prefs.getString(KEY_LLM_MODEL, DEFAULT_GROQ_LLM_MODEL) ?: DEFAULT_GROQ_LLM_MODEL
        set(value) = prefs.edit().putString(KEY_LLM_MODEL, value.trim().ifEmpty { DEFAULT_GROQ_LLM_MODEL }).apply()

    var showOriginalEnglish: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ENGLISH, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ENGLISH, value).apply()

    var overlayFontSizeSp: Float
        get() = prefs.getFloat(KEY_FONT_SIZE, 17f)
        set(value) = prefs.edit().putFloat(KEY_FONT_SIZE, value.coerceIn(12f, 30f)).apply()

    var overlayAlpha: Float
        get() = prefs.getFloat(KEY_OVERLAY_ALPHA, 0.88f)
        set(value) = prefs.edit().putFloat(KEY_OVERLAY_ALPHA, value.coerceIn(0.4f, 1.0f)).apply()

    var chunkMaxSeconds: Int
        get() = prefs.getInt(KEY_CHUNK_SECONDS, DEFAULT_CHUNK_SECONDS)
        set(value) = prefs.edit().putInt(KEY_CHUNK_SECONDS, value.coerceIn(2, 15)).apply()

    val effectiveLlmApiKey: String
        get() = llmApiKey.ifEmpty { sttApiKey }

    companion object {
        const val ENGINE_MLKIT = "mlkit"
        const val ENGINE_LLM = "llm"

        const val DEFAULT_GROQ_STT_ENDPOINT = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val DEFAULT_GROQ_STT_MODEL = "whisper-large-v3-turbo"
        const val DEFAULT_OPENAI_STT_ENDPOINT = "https://api.openai.com/v1/audio/transcriptions"
        const val DEFAULT_OPENAI_STT_MODEL = "whisper-1"
        const val DEFAULT_GEMINI_STT_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"
        const val DEFAULT_GEMINI_STT_MODEL = "gemini-helium"

        const val DEFAULT_GROQ_LLM_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
        const val DEFAULT_GROQ_LLM_MODEL = "llama-3.3-70b-versatile"
        const val DEFAULT_CHUNK_SECONDS = 8

        private const val KEY_STT_ENDPOINT = "stt_endpoint"
        private const val KEY_STT_API_KEY = "stt_api_key"
        private const val KEY_STT_MODEL = "stt_model"
        private const val KEY_TRANSLATION_ENGINE = "translation_engine"
        private const val KEY_LLM_ENDPOINT = "llm_endpoint"
        private const val KEY_LLM_API_KEY = "llm_api_key"
        private const val KEY_LLM_MODEL = "llm_model"
        private const val KEY_SHOW_ENGLISH = "show_english"
        private const val KEY_FONT_SIZE = "font_size_sp"
        private const val KEY_OVERLAY_ALPHA = "overlay_alpha"
        private const val KEY_CHUNK_SECONDS = "chunk_seconds"
    }
}
