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

    var geminiApiKey: String
        get() = getProviderKey(PROVIDER_GEMINI)
        set(value) = setProviderKey(PROVIDER_GEMINI, value)

    var groqApiKey: String
        get() = getProviderKey(PROVIDER_GROQ)
        set(value) = setProviderKey(PROVIDER_GROQ, value)

    var openaiApiKey: String
        get() = getProviderKey(PROVIDER_OPENAI)
        set(value) = setProviderKey(PROVIDER_OPENAI, value)

    /** Returns or sets the API key belonging ONLY to the currently selected STT provider. */
    var sttApiKey: String
        get() = getProviderKey(providerForEndpoint(sttEndpoint))
        set(value) = setProviderKey(providerForEndpoint(sttEndpoint), value)

    fun getProviderKey(provider: String): String {
        migrateLegacyKeyIfNeeded()
        val keyName = keyPrefForProvider(provider)
        return prefs.getString(keyName, "") ?: ""
    }

    fun setProviderKey(provider: String, value: String) {
        migrateLegacyKeyIfNeeded()
        val cleaned = value.trim()
        val keyName = keyPrefForProvider(provider)
        prefs.edit().putString(keyName, cleaned).apply()
    }

    private fun migrateLegacyKeyIfNeeded() {
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) return
        val legacy = (prefs.getString(KEY_STT_API_KEY, "") ?: "").trim()
        val editor = prefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true)
        if (legacy.isNotEmpty()) {
            val targetPref = when {
                legacy.startsWith("AIza") -> KEY_GEMINI_API_KEY
                legacy.startsWith("gsk_") -> KEY_GROQ_API_KEY
                legacy.startsWith("sk-") -> KEY_OPENAI_API_KEY
                else -> keyPrefForProvider(providerForEndpoint(sttEndpoint))
            }
            if ((prefs.getString(targetPref, "") ?: "").isEmpty()) {
                editor.putString(targetPref, legacy)
            }
        }
        editor.apply()
    }

    private fun keyPrefForProvider(provider: String): String = when (provider) {
        PROVIDER_GEMINI -> KEY_GEMINI_API_KEY
        PROVIDER_OPENAI -> KEY_OPENAI_API_KEY
        else -> KEY_GROQ_API_KEY
    }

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

    /** Returns an explicit LLM key, or the matching provider's key (never sends a Gemini key to Groq/OpenAI). */
    val effectiveLlmApiKey: String
        get() {
            if (llmApiKey.isNotEmpty()) return llmApiKey
            val llmProvider = providerForEndpoint(llmEndpoint)
            return if (llmProvider == PROVIDER_GEMINI) "" else getProviderKey(llmProvider)
        }

    companion object {
        const val ENGINE_MLKIT = "mlkit"
        const val ENGINE_LLM = "llm"

        const val PROVIDER_GEMINI = "gemini"
        const val PROVIDER_GROQ = "groq"
        const val PROVIDER_OPENAI = "openai"

        fun providerForEndpoint(endpoint: String): String = when {
            endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true) -> PROVIDER_GEMINI
            endpoint.contains("api.openai.com", ignoreCase = true) -> PROVIDER_OPENAI
            else -> PROVIDER_GROQ
        }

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
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_OPENAI_API_KEY = "openai_api_key"
        private const val KEY_LEGACY_MIGRATED = "stt_keys_migrated_v2"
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
