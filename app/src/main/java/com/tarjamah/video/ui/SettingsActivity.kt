package com.tarjamah.video.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tarjamah.video.data.AppPreferences
import com.tarjamah.video.databinding.ActivitySettingsBinding
import com.tarjamah.video.service.TranslationForegroundService

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPreferences
    private var activeProvider: String = AppPreferences.PROVIDER_GROQ

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        loadValues()
        setupListeners()
    }

    private fun loadValues() {
        val endpoint = prefs.sttEndpoint
        activeProvider = AppPreferences.providerForEndpoint(endpoint)
        binding.etSttEndpoint.setText(endpoint)
        binding.etSttModel.setText(prefs.sttModel)
        binding.etSttApiKey.setText(prefs.getProviderKey(activeProvider))

        binding.etLlmEndpoint.setText(prefs.llmEndpoint)
        binding.etLlmModel.setText(prefs.llmModel)
        binding.etLlmApiKey.setText(prefs.llmApiKey)

        if (prefs.translationEngine == AppPreferences.ENGINE_LLM) {
            binding.rbLlm.isChecked = true
            binding.layoutLlmFields.visibility = View.VISIBLE
        } else {
            binding.rbMlKit.isChecked = true
            binding.layoutLlmFields.visibility = View.GONE
        }

        binding.swShowEnglish.isChecked = prefs.showOriginalEnglish

        val fontProgress = (prefs.overlayFontSizeSp - 12f).toInt().coerceIn(0, 18)
        binding.sbFontSize.progress = fontProgress
        binding.tvFontSizeLabel.text = "حجم الخط العربي: ${fontProgress + 12}"

        val chunkProgress = (prefs.chunkMaxSeconds - 2).coerceIn(0, 13)
        binding.sbChunkSeconds.progress = chunkProgress
        updateProviderUi()
        binding.tvChunkLabel.text = formatChunkLabel(chunkProgress + 2)
    }

    private fun isGeminiSelected(): Boolean = activeProvider == AppPreferences.PROVIDER_GEMINI

    private fun isGroqSelected(): Boolean = activeProvider == AppPreferences.PROVIDER_GROQ

    private fun switchProvider(targetProvider: String, endpoint: String, model: String, toastText: String) {
        // Save the currently displayed key into the PREVIOUS provider's own slot only if it doesn't clearly belong to a different provider
        val currentTypedKey = binding.etSttApiKey.text.toString().trim()
        val keyOwner = when {
            currentTypedKey.startsWith("AIza") -> AppPreferences.PROVIDER_GEMINI
            currentTypedKey.startsWith("gsk_") -> AppPreferences.PROVIDER_GROQ
            currentTypedKey.startsWith("sk-") -> AppPreferences.PROVIDER_OPENAI
            else -> activeProvider
        }
        if (currentTypedKey.isNotEmpty()) {
            prefs.setProviderKey(keyOwner, currentTypedKey)
        } else {
            prefs.setProviderKey(activeProvider, "")
        }

        activeProvider = targetProvider
        binding.etSttEndpoint.setText(endpoint)
        binding.etSttModel.setText(model)
        binding.etSttApiKey.setText(prefs.getProviderKey(targetProvider))

        updateProviderUi()
        binding.tvChunkLabel.text = formatChunkLabel(binding.sbChunkSeconds.progress + 2)
        Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
    }

    private fun updateProviderUi() {
        when (activeProvider) {
            AppPreferences.PROVIDER_GEMINI -> {
                binding.tvSttKeyLabel.text = "مفتاح Google Gemini API (منفصل عن Groq وOpenAI)"
                binding.etSttApiKey.hint = "AIza..."
                binding.btnModelTurbo.text = "gemini-helium (الأحدث)"
                binding.btnModelLargeV3.visibility = View.GONE
            }
            AppPreferences.PROVIDER_OPENAI -> {
                binding.tvSttKeyLabel.text = "مفتاح OpenAI API (منفصل عن Gemini وGroq)"
                binding.etSttApiKey.hint = "sk-..."
                binding.btnModelTurbo.text = "whisper-1"
                binding.btnModelLargeV3.visibility = View.GONE
            }
            else -> {
                binding.tvSttKeyLabel.text = "مفتاح Groq API (منفصل عن Gemini وOpenAI)"
                binding.etSttApiKey.hint = "gsk_..."
                binding.btnModelTurbo.text = "v3-turbo (أسرع)"
                binding.btnModelLargeV3.text = "large-v3 (بديل)"
                binding.btnModelLargeV3.visibility = View.VISIBLE
            }
        }

        val gemMark = if (prefs.geminiApiKey.isNotBlank()) "✓" else "—"
        val groqMark = if (prefs.groqApiKey.isNotBlank()) "✓" else "—"
        val oaiMark = if (prefs.openaiApiKey.isNotBlank()) "✓" else "—"
        binding.tvSavedKeysStatus.text = "المفاتيح المحفوظة: Gemini $gemMark | Groq $groqMark | OpenAI $oaiMark"
    }

    private fun formatChunkLabel(seconds: Int): String = when {
        isGeminiSelected() -> "أقصى مدة للمقطع الصوتي: $seconds ثوانٍ (Gemini — تفريغ + ترجمة)"
        isGroqSelected() && seconds <= 5 -> "أقصى مدة للمقطع الصوتي: $seconds ثوانٍ (قد يتجاوز حد Groq 10/دقيقة)"
        isGroqSelected() && seconds in 7..10 -> "أقصى مدة للمقطع الصوتي: $seconds ثوانٍ (مناسب لـ Groq)"
        else -> "أقصى مدة للمقطع الصوتي: $seconds ثوانٍ"
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnPresetGemini.setOnClickListener {
            switchProvider(
                AppPreferences.PROVIDER_GEMINI,
                AppPreferences.DEFAULT_GEMINI_STT_ENDPOINT,
                AppPreferences.DEFAULT_GEMINI_STT_MODEL,
                "تم التبديل إلى Gemini (${AppPreferences.DEFAULT_GEMINI_STT_MODEL})"
            )
        }

        binding.btnPresetGroq.setOnClickListener {
            binding.etLlmEndpoint.setText(AppPreferences.DEFAULT_GROQ_LLM_ENDPOINT)
            binding.etLlmModel.setText(AppPreferences.DEFAULT_GROQ_LLM_MODEL)
            switchProvider(
                AppPreferences.PROVIDER_GROQ,
                AppPreferences.DEFAULT_GROQ_STT_ENDPOINT,
                AppPreferences.DEFAULT_GROQ_STT_MODEL,
                "تم التبديل إلى Groq"
            )
        }

        binding.btnPresetOpenAi.setOnClickListener {
            binding.etLlmEndpoint.setText("https://api.openai.com/v1/chat/completions")
            binding.etLlmModel.setText("gpt-4o-mini")
            switchProvider(
                AppPreferences.PROVIDER_OPENAI,
                AppPreferences.DEFAULT_OPENAI_STT_ENDPOINT,
                AppPreferences.DEFAULT_OPENAI_STT_MODEL,
                "تم التبديل إلى OpenAI"
            )
        }

        binding.btnModelTurbo.setOnClickListener {
            val model = when (activeProvider) {
                AppPreferences.PROVIDER_GEMINI -> AppPreferences.DEFAULT_GEMINI_STT_MODEL
                AppPreferences.PROVIDER_OPENAI -> AppPreferences.DEFAULT_OPENAI_STT_MODEL
                else -> AppPreferences.DEFAULT_GROQ_STT_MODEL
            }
            binding.etSttModel.setText(model)
            Toast.makeText(this, "تم اختيار $model", Toast.LENGTH_SHORT).show()
        }

        binding.btnModelLargeV3.setOnClickListener {
            val model = "whisper-large-v3"
            binding.etSttModel.setText(model)
            Toast.makeText(this, "تم اختيار $model", Toast.LENGTH_SHORT).show()
        }

        binding.rgTranslationEngine.setOnCheckedChangeListener { _, checkedId ->
            binding.layoutLlmFields.visibility =
                if (checkedId == binding.rbLlm.id) View.VISIBLE else View.GONE
        }

        binding.sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvFontSizeLabel.text = "حجم الخط العربي: ${progress + 12}"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.sbChunkSeconds.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvChunkLabel.text = formatChunkLabel(progress + 2)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnSave.setOnClickListener { saveAndFinish() }
    }

    private fun saveAndFinish() {
        val typedEndpoint = binding.etSttEndpoint.text.toString().trim()
        val typedKey = binding.etSttApiKey.text.toString().trim()
        val provider = AppPreferences.providerForEndpoint(typedEndpoint)

        prefs.sttEndpoint = typedEndpoint
        prefs.sttModel = binding.etSttModel.text.toString()
        prefs.setProviderKey(provider, typedKey)

        prefs.translationEngine = if (binding.rbLlm.isChecked) {
            AppPreferences.ENGINE_LLM
        } else {
            AppPreferences.ENGINE_MLKIT
        }
        prefs.llmEndpoint = binding.etLlmEndpoint.text.toString()
        prefs.llmModel = binding.etLlmModel.text.toString()
        prefs.llmApiKey = binding.etLlmApiKey.text.toString()

        prefs.showOriginalEnglish = binding.swShowEnglish.isChecked
        prefs.overlayFontSizeSp = (binding.sbFontSize.progress + 12).toFloat()
        prefs.chunkMaxSeconds = binding.sbChunkSeconds.progress + 2

        // Live-refresh floating overlay if service is currently running
        if (TranslationForegroundService.state.value.isRunning) {
            startService(Intent(this, TranslationForegroundService::class.java).apply {
                action = TranslationForegroundService.ACTION_REFRESH_OVERLAY
            })
        }

        val mismatch = com.tarjamah.video.stt.WhisperSttClient.detectKeyMismatchMessage(
            prefs.sttEndpoint,
            typedKey
        )
        if (mismatch != null && typedKey.isNotBlank()) {
            Toast.makeText(this, "تم الحفظ — تنبيه: $mismatch", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "تم حفظ الإعدادات ($provider)", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
