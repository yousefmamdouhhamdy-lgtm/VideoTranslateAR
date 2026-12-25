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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        loadValues()
        setupListeners()
    }

    private fun loadValues() {
        binding.etSttApiKey.setText(prefs.sttApiKey)
        binding.etSttEndpoint.setText(prefs.sttEndpoint)
        binding.etSttModel.setText(prefs.sttModel)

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
        updateModelQuickButtons()
        binding.tvChunkLabel.text = formatChunkLabel(chunkProgress + 2)
    }

    private fun isGeminiSelected(): Boolean =
        binding.etSttEndpoint.text.toString().contains("generativelanguage.googleapis.com", ignoreCase = true)

    private fun isGroqSelected(): Boolean =
        binding.etSttEndpoint.text.toString().contains("api.groq.com", ignoreCase = true)

    private fun updateModelQuickButtons() {
        if (isGeminiSelected()) {
            binding.btnModelTurbo.text = "gemini-helium (الأحدث)"
            binding.btnModelLargeV3.visibility = View.GONE
        } else {
            binding.btnModelTurbo.text = "v3-turbo (أسرع)"
            binding.btnModelLargeV3.text = "large-v3 (بديل)"
            binding.btnModelLargeV3.visibility = View.VISIBLE
        }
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
            binding.etSttEndpoint.setText(AppPreferences.DEFAULT_GEMINI_STT_ENDPOINT)
            binding.etSttModel.setText(AppPreferences.DEFAULT_GEMINI_STT_MODEL)
            updateModelQuickButtons()
            binding.tvChunkLabel.text = formatChunkLabel(binding.sbChunkSeconds.progress + 2)
            Toast.makeText(this, "تم ضبط Gemini (${AppPreferences.DEFAULT_GEMINI_STT_MODEL})", Toast.LENGTH_SHORT).show()
        }

        binding.btnPresetGroq.setOnClickListener {
            binding.etSttEndpoint.setText(AppPreferences.DEFAULT_GROQ_STT_ENDPOINT)
            binding.etSttModel.setText(AppPreferences.DEFAULT_GROQ_STT_MODEL)
            binding.etLlmEndpoint.setText(AppPreferences.DEFAULT_GROQ_LLM_ENDPOINT)
            binding.etLlmModel.setText(AppPreferences.DEFAULT_GROQ_LLM_MODEL)
            updateModelQuickButtons()
            binding.tvChunkLabel.text = formatChunkLabel(binding.sbChunkSeconds.progress + 2)
            Toast.makeText(this, "تم ضبط إعدادات Groq", Toast.LENGTH_SHORT).show()
        }

        binding.btnPresetOpenAi.setOnClickListener {
            binding.etSttEndpoint.setText(AppPreferences.DEFAULT_OPENAI_STT_ENDPOINT)
            binding.etSttModel.setText(AppPreferences.DEFAULT_OPENAI_STT_MODEL)
            binding.etLlmEndpoint.setText("https://api.openai.com/v1/chat/completions")
            binding.etLlmModel.setText("gpt-4o-mini")
            updateModelQuickButtons()
            binding.tvChunkLabel.text = formatChunkLabel(binding.sbChunkSeconds.progress + 2)
            Toast.makeText(this, "تم ضبط إعدادات OpenAI", Toast.LENGTH_SHORT).show()
        }

        binding.btnModelTurbo.setOnClickListener {
            val model = if (isGeminiSelected()) {
                AppPreferences.DEFAULT_GEMINI_STT_MODEL
            } else {
                AppPreferences.DEFAULT_GROQ_STT_MODEL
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
        prefs.sttApiKey = binding.etSttApiKey.text.toString()
        prefs.sttEndpoint = binding.etSttEndpoint.text.toString()
        prefs.sttModel = binding.etSttModel.text.toString()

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
            prefs.sttApiKey
        )
        if (mismatch != null && prefs.sttApiKey.isNotBlank()) {
            Toast.makeText(this, "تم الحفظ — تنبيه: $mismatch", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "تم حفظ الإعدادات", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
