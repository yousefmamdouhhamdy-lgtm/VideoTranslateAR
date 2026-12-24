package com.tarjamah.video.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tarjamah.video.R
import com.tarjamah.video.TarjamahApp
import com.tarjamah.video.audio.SpeechChunker
import com.tarjamah.video.data.AppPreferences
import com.tarjamah.video.overlay.OverlayManager
import com.tarjamah.video.stt.MicSpeechRecognizer
import com.tarjamah.video.stt.WhisperSttClient
import com.tarjamah.video.translate.TranslationRouter
import com.tarjamah.video.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ServiceState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val mode: String = TranslationForegroundService.MODE_NONE,
    val lastEnglish: String = "",
    val lastArabic: String = "",
    val statusMessage: String = ""
)

class TranslationForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var prefs: AppPreferences
    private lateinit var translator: TranslationRouter
    private lateinit var overlay: OverlayManager
    private val whisperClient = WhisperSttClient()

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var sttWorkerJob: Job? = null
    private var micRecognizer: MicSpeechRecognizer? = null
    private var audioChunksChannel: Channel<ShortArray>? = null
    private val translateSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var activeTranslateJob: Job? = null
    private var micPartialDebounceJob: Job? = null

    @Volatile
    private var isPaused = false
    private var activeMode = MODE_NONE

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        translator = TranslationRouter(prefs)
        overlay = OverlayManager(
            context = this,
            prefs = prefs,
            onTogglePause = { togglePause() },
            onClose = { stopSelfSafely() }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_INTERNAL -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startInternalAudioMode(resultCode, resultData)
                } else {
                    stopSelfSafely()
                }
            }
            ACTION_START_MIC -> startMicrophoneMode()
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_STOP -> stopSelfSafely()
            ACTION_REFRESH_OVERLAY -> overlay.applyVisualPrefs()
        }
        return START_NOT_STICKY
    }

    private fun startInternalAudioMode(resultCode: Int, resultData: Intent) {
        stopActivePipelines()
        activeMode = MODE_INTERNAL_AUDIO
        isPaused = false

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("صوت النظام — جارٍ الترجمة"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        overlay.show("صوت النظام")
        _state.value = ServiceState(
            isRunning = true,
            isPaused = false,
            mode = activeMode,
            statusMessage = "جارٍ الاستماع لصوت النظام…"
        )

        if (prefs.sttApiKey.isBlank()) {
            overlay.updateSubtitles(
                arabic = getString(R.string.overlay_waiting_key),
                english = "Configure Whisper/Groq API key in Settings"
            )
            _state.value = _state.value.copy(
                statusMessage = "مطلوب مفتاح Whisper/Groq في الإعدادات لترجمة صوت النظام"
            )
            return
        }

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            overlay.updateSubtitles("تعذر بدء التقاط الصوت من النظام", "")
            stopSelfSafely()
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelfSafely()
            }
        }, Handler(Looper.getMainLooper()))

        beginAudioPlaybackCapture(projection)
    }

    @SuppressLint("MissingPermission")
    private fun beginAudioPlaybackCapture(projection: MediaProjection) {
        val sampleRate = 16_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(sampleRate / 2)

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (e: Exception) {
            overlay.updateSubtitles("تعذر تهيئة مسجل الصوت: ${e.message}", "")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            overlay.updateSubtitles("تعذر تهيئة التقاط صوت النظام — جرّب إعادة التشغيل أو وضع الميكروفون", "")
            return
        }

        audioRecord = record
        val chunkChannel = Channel<ShortArray>(capacity = 3)
        audioChunksChannel = chunkChannel

        val chunker = SpeechChunker(
            sampleRate = sampleRate,
            maxChunkDurationMs = prefs.chunkMaxSeconds * 1000L
        )

        record.startRecording()
        startCaptureLoops(record, chunkChannel, chunker, sampleRate)
    }

    @SuppressLint("MissingPermission")
    private fun startMicrophoneMode() {
        stopActivePipelines()
        activeMode = MODE_MICROPHONE
        isPaused = false

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("وضع الميكروفون"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        // When a Whisper/Groq API key is available, capture raw PCM via AudioRecord(MIC).
        // Unlike Android's SpeechRecognizer, AudioRecord does NOT steal audio focus or pause videos!
        if (prefs.sttApiKey.isNotBlank()) {
            overlay.show("الميكروفون (بدون إيقاف الفيديو)")
            overlay.updateSubtitles(getString(R.string.overlay_waiting), "")
            _state.value = ServiceState(
                isRunning = true,
                isPaused = false,
                mode = activeMode,
                statusMessage = "الميكروفون نشط (بدون إيقاف الفيديو)"
            )
            beginRawMicCapture()
            return
        }

        overlay.show("الميكروفون (مجاني)")
        overlay.updateSubtitles(
            "تنبيه: محرك جوجل الصوتي قد يوقف الفيديو تلقائيًا. أضف مفتاح Groq المجاني في الإعدادات لمنع التوقف.",
            ""
        )
        _state.value = ServiceState(
            isRunning = true,
            isPaused = false,
            mode = activeMode,
            statusMessage = "جارٍ الاستماع عبر الميكروفون…"
        )

        micRecognizer = MicSpeechRecognizer(
            context = this,
            onTranscript = { text, isFinal ->
                if (!isPaused) {
                    val cleaned = TranslationRouter.normalizeEnglish(text)
                    if (cleaned.isEmpty()) return@MicSpeechRecognizer
                    if (isFinal) {
                        micPartialDebounceJob?.cancel()
                        micPartialDebounceJob = null
                        enqueueTranslate(cleaned)
                    } else if (cleaned.split(' ').size >= 2) {
                        // Debounce partial mic results so we don't flood the translator every 100ms
                        micPartialDebounceJob?.cancel()
                        micPartialDebounceJob = serviceScope.launch {
                            kotlinx.coroutines.delay(350L)
                            if (!isPaused) {
                                translateAndDisplay(cleaned)
                            }
                        }
                    }
                }
            },
            onErrorStatus = { msg ->
                overlay.updateStatus(msg, isPaused)
            }
        ).also { it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun beginRawMicCapture() {
        val sampleRate = 16_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(sampleRate / 2)

        val record = try {
            AudioRecord(
                android.media.MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                encoding,
                minBuf * 2
            )
        } catch (e: Exception) {
            overlay.updateSubtitles("تعذر تشغيل الميكروفون: ${e.message}", "")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            overlay.updateSubtitles("تعذر تهيئة الميكروفون — تحقق من الصلاحية", "")
            return
        }

        audioRecord = record
        val chunkChannel = Channel<ShortArray>(capacity = 3)
        audioChunksChannel = chunkChannel

        val chunker = SpeechChunker(
            sampleRate = sampleRate,
            maxChunkDurationMs = prefs.chunkMaxSeconds * 1000L
        )

        record.startRecording()
        startCaptureLoops(record, chunkChannel, chunker, sampleRate)
    }

    private fun startCaptureLoops(
        record: AudioRecord,
        chunkChannel: Channel<ShortArray>,
        chunker: SpeechChunker,
        sampleRate: Int
    ) {
        val sentChunks = java.util.concurrent.atomic.AtomicInteger(0)

        sttWorkerJob = serviceScope.launch {
            for (chunk in chunkChannel) {
                if (!isActive || isPaused) continue
                val n = sentChunks.incrementAndGet()
                overlay.updateStatus("⏳ جارٍ التفريغ ($n)…", isPaused)
                val transcriptResult = whisperClient.transcribeEnglish(
                    samples = chunk,
                    endpoint = prefs.sttEndpoint,
                    apiKey = prefs.sttApiKey,
                    model = prefs.sttModel,
                    sampleRate = sampleRate
                )
                transcriptResult.onSuccess { english ->
                    if (english.isNotBlank()) {
                        // Show captured English immediately while Arabic translates
                        overlay.updateSubtitles("", english)
                        translateAndDisplay(english)
                    } else {
                        overlay.updateStatus("لم يُكتشف كلام إنجليزي (#$n)", isPaused)
                    }
                }.onFailure { err ->
                    val shortErr = err.message?.take(60) ?: "فشل الاتصال"
                    overlay.updateStatus("خطأ STT", isPaused)
                    overlay.updateSubtitles("خطأ في التفريغ الصوتي: $shortErr", "")
                }
            }
        }

        captureJob = serviceScope.launch(Dispatchers.IO) {
            val frame = ShortArray(1600) // 100ms frames at 16kHz
            var silentFrames = 0
            var warnedSilence = false
            var lastMeterUpdate = 0L

            while (isActive) {
                val read = record.read(frame, 0, frame.size)
                if (read > 0 && !isPaused) {
                    val rms = SpeechChunker.computeRms(frame, read)
                    val now = System.currentTimeMillis()

                    if (rms < 5.0) {
                        silentFrames++
                        if (silentFrames >= 40 && !warnedSilence && sentChunks.get() == 0) {
                            warnedSilence = true
                            val msg = if (activeMode == MODE_INTERNAL_AUDIO) {
                                "لا يصل صوت للنظام — ارفع الصوت أو جرّب وضع الميكروفون (بعض المواقع/DRM تمنع الالتقاط)"
                            } else {
                                "الميكروفون صامت — تأكد من رفع صوت الفيديو أو صلاحية المايك"
                            }
                            overlay.updateStatus("لا يوجد صوت مُلتقط", isPaused)
                            overlay.updateSubtitles(msg, "")
                        }
                    } else {
                        silentFrames = 0
                        warnedSilence = false
                        if (rms >= 90.0 && (now - lastMeterUpdate) > 1500L) {
                            lastMeterUpdate = now
                            overlay.updateStatus("🔊 يلتقط صوتًا (${rms.toInt()})…", isPaused)
                        }
                    }

                    val readyChunk = chunker.pushSamples(frame, read)
                    if (readyChunk != null) {
                        chunkChannel.trySend(readyChunk)
                    }
                }
            }
        }
    }

    private fun enqueueTranslate(englishText: String) {
        val seq = translateSeq.incrementAndGet()
        activeTranslateJob?.cancel()
        activeTranslateJob = serviceScope.launch {
            translateAndDisplayInternal(englishText, seq)
        }
    }

    private suspend fun translateAndDisplay(englishText: String) {
        val seq = translateSeq.incrementAndGet()
        translateAndDisplayInternal(englishText, seq)
    }

    private suspend fun translateAndDisplayInternal(englishText: String, seq: Long) {
        val arabic = translator.translate(englishText)
        if (seq != translateSeq.get()) return
        val displayArabic = arabic.ifBlank { "جارٍ تنزيل نموذج الترجمة العربي…" }
        overlay.updateSubtitles(displayArabic, englishText)
        _state.value = _state.value.copy(
            lastEnglish = englishText,
            lastArabic = displayArabic,
            statusMessage = if (activeMode == MODE_MICROPHONE) "الميكروفون (نشط)" else "صوت النظام (نشط)"
        )
    }

    private fun togglePause() {
        isPaused = !isPaused
        micRecognizer?.setPaused(isPaused)
        val label = when {
            isPaused -> getString(R.string.status_paused)
            activeMode == MODE_MICROPHONE -> "الميكروفون (مجاني)"
            else -> "صوت النظام"
        }
        overlay.updateStatus(label, isPaused)
        updateNotification(label)
        _state.value = _state.value.copy(isPaused = isPaused, statusMessage = label)
    }

    private fun stopActivePipelines() {
        captureJob?.cancel()
        captureJob = null
        sttWorkerJob?.cancel()
        sttWorkerJob = null
        activeTranslateJob?.cancel()
        activeTranslateJob = null
        micPartialDebounceJob?.cancel()
        micPartialDebounceJob = null
        translateSeq.incrementAndGet()
        audioChunksChannel?.close()
        audioChunksChannel = null
        translator.clearContext()

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        micRecognizer?.stop()
        micRecognizer = null
    }

    private fun stopSelfSafely() {
        stopActivePipelines()
        overlay.hide()
        activeMode = MODE_NONE
        isPaused = false
        _state.value = ServiceState(isRunning = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TranslationForegroundService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, TranslationForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseLabel = if (isPaused) getString(R.string.notif_resume) else getString(R.string.notif_pause)

        return NotificationCompat.Builder(this, TarjamahApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_subtitles)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(statusText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, pauseLabel, pauseIntent)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .build()
    }

    override fun onDestroy() {
        stopActivePipelines()
        overlay.hide()
        translator.close()
        serviceScope.cancel()
        _state.value = ServiceState(isRunning = false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START_INTERNAL = "com.tarjamah.video.action.START_INTERNAL"
        const val ACTION_START_MIC = "com.tarjamah.video.action.START_MIC"
        const val ACTION_TOGGLE_PAUSE = "com.tarjamah.video.action.TOGGLE_PAUSE"
        const val ACTION_STOP = "com.tarjamah.video.action.STOP"
        const val ACTION_REFRESH_OVERLAY = "com.tarjamah.video.action.REFRESH_OVERLAY"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        const val MODE_NONE = "none"
        const val MODE_INTERNAL_AUDIO = "internal_audio"
        const val MODE_MICROPHONE = "microphone"

        private const val NOTIFICATION_ID = 4102

        private val _state = MutableStateFlow(ServiceState())
        val state: StateFlow<ServiceState> = _state
    }
}
