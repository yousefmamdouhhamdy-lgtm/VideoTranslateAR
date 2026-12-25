package com.tarjamah.video.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tarjamah.video.R
import com.tarjamah.video.data.AppPreferences
import com.tarjamah.video.databinding.ActivityMainBinding
import com.tarjamah.video.service.TranslationForegroundService
import com.tarjamah.video.translate.TranslationRouter
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var translator: TranslationRouter

    private val requestMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionsUi()
        if (!granted) {
            Toast.makeText(this, "صلاحية الميكروفون مطلوبة لالتقاط الصوت", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestNotifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { updatePermissionsUi() }

    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { updatePermissionsUi() }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, TranslationForegroundService::class.java).apply {
                action = TranslationForegroundService.ACTION_START_INTERNAL
                putExtra(TranslationForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(TranslationForegroundService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "تم تشغيل الترجمة العائمة — افتح أي موقع أو فيديو الآن", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "تم إلغاء إذن التقاط صوت النظام", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        translator = TranslationRouter(prefs)

        setupClicks()
        observeServiceState()
        checkOfflineModel()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionsUi()
        updateSttKeyBadge()
    }

    private fun setupClicks() {
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.cardBrowserMode.setOnClickListener {
            startActivity(Intent(this, BrowserActivity::class.java))
        }

        binding.cardInternalAudio.setOnClickListener {
            if (!ensureOverlayAndAudioPermissions()) return@setOnClickListener
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
        }

        binding.cardMicMode.setOnClickListener {
            if (!ensureOverlayAndAudioPermissions()) return@setOnClickListener
            if (prefs.sttApiKey.isBlank()) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("تنبيه حول إيقاف الفيديو")
                    .setMessage("محرك التعرف الصوتي المجاني من جوجل يستحوذ على تركيز الصوت في أندرويد مما قد يوقف الفيديو تلقائيًا.\n\nلتشغيل الترجمة بدون إيقاف الفيديو أبدًا، أضف مفتاح Groq المجاني في الإعدادات (سيدعم صوت النظام والميكروفون بدون إيقاف الفيديو).")
                    .setPositiveButton("تشغيل على أي حال") { _, _ -> startMicService() }
                    .setNegativeButton("فتح الإعدادات") { _, _ ->
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    .show()
            } else {
                startMicService()
            }
        }

        binding.btnStopService.setOnClickListener {
            startService(Intent(this, TranslationForegroundService::class.java).apply {
                action = TranslationForegroundService.ACTION_STOP
            })
        }

        binding.btnPermOverlay.setOnClickListener { requestOverlayPermission() }
        binding.btnPermMic.setOnClickListener {
            requestMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        binding.btnPermNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnDownloadModel.setOnClickListener { downloadOfflineModel() }
    }

    private fun startMicService() {
        val intent = Intent(this, TranslationForegroundService::class.java).apply {
            action = TranslationForegroundService.ACTION_START_MIC
        }
        ContextCompat.startForegroundService(this, intent)
        val msg = if (prefs.sttApiKey.isNotBlank()) {
            "تم تشغيل الميكروفون (بدون إيقاف الفيديو)"
        } else {
            "تم تشغيل وضع الميكروفون المجاني"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            TranslationForegroundService.state.collect { state ->
                binding.viewStatusDot.setBackgroundResource(
                    if (state.isRunning && !state.isPaused) R.drawable.bg_dot_active
                    else R.drawable.bg_dot_idle
                )
                binding.tvStatusText.text = when {
                    !state.isRunning -> getString(R.string.status_idle)
                    state.statusMessage.isNotBlank() -> state.statusMessage
                    state.isPaused -> getString(R.string.status_paused)
                    else -> getString(R.string.status_listening)
                }
                binding.btnStopService.visibility = if (state.isRunning) View.VISIBLE else View.GONE

                if (state.lastArabic.isNotBlank()) {
                    binding.tvLastArabic.text = state.lastArabic
                    binding.tvLastArabic.visibility = View.VISIBLE
                } else {
                    binding.tvLastArabic.visibility = View.GONE
                }
                if (state.lastEnglish.isNotBlank()) {
                    binding.tvLastEnglish.text = state.lastEnglish
                    binding.tvLastEnglish.visibility = View.VISIBLE
                } else {
                    binding.tvLastEnglish.visibility = View.GONE
                }
            }
        }
    }

    private fun checkOfflineModel() {
        lifecycleScope.launch {
            val ready = translator.isOfflineModelReady()
            if (ready) {
                binding.tvModelStatus.text = getString(R.string.model_ready)
                binding.tvModelStatus.setTextColor(getColor(R.color.accent_green))
                binding.btnDownloadModel.visibility = View.GONE
            } else {
                binding.tvModelStatus.text = "غير منزّل بعد (يعمل بدون إنترنت بعد التنزيل)"
                binding.tvModelStatus.setTextColor(getColor(R.color.text_secondary))
                binding.btnDownloadModel.visibility = View.VISIBLE
            }
        }
    }

    private fun downloadOfflineModel() {
        binding.btnDownloadModel.isEnabled = false
        binding.tvModelStatus.text = getString(R.string.model_downloading)
        lifecycleScope.launch {
            val result = translator.downloadOfflineModel()
            binding.btnDownloadModel.isEnabled = true
            result.onSuccess {
                checkOfflineModel()
                Toast.makeText(this@MainActivity, "تم تنزيل نموذج الترجمة بنجاح", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                binding.tvModelStatus.text = "فشل التنزيل: ${err.message}"
            }
        }
    }

    private fun ensureOverlayAndAudioPermissions(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "فعّل صلاحية الظهور فوق التطبيقات أولاً", Toast.LENGTH_LONG).show()
            requestOverlayPermission()
            return false
        }
        val micGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            requestMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                requestNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        return true
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlaySettingsLauncher.launch(intent)
    }

    private fun updatePermissionsUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.btnPermOverlay.text = if (overlayOk) getString(R.string.perm_granted) else getString(R.string.perm_grant)
        binding.btnPermOverlay.isEnabled = !overlayOk

        val micOk = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        binding.btnPermMic.text = if (micOk) getString(R.string.perm_granted) else getString(R.string.perm_grant)
        binding.btnPermMic.isEnabled = !micOk

        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        binding.btnPermNotif.text = if (notifOk) getString(R.string.perm_granted) else getString(R.string.perm_grant)
        binding.btnPermNotif.isEnabled = !notifOk
    }

    private fun updateSttKeyBadge() {
        if (prefs.sttApiKey.isNotBlank()) {
            binding.tvSttKeyBadge.text = "جاهز (${prefs.sttModel})"
            binding.tvSttKeyBadge.setTextColor(getColor(R.color.accent_green))
        } else {
            binding.tvSttKeyBadge.text = "يحتاج مفتاح Gemini أو Groq أو OpenAI من الإعدادات"
            binding.tvSttKeyBadge.setTextColor(getColor(R.color.accent_amber))
        }
    }

    override fun onDestroy() {
        translator.close()
        super.onDestroy()
    }
}
