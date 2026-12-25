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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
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
    @Volatile
    private var activeMode = MODE_NONE
    @Volatile
    private var isDestroyed = false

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
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (mediaProjection === projection && !isDestroyed) {
                    stopSelfSafely()
                }
            }
        }
        mediaProjectionCallback = callback
        projection.registerCallback(callback, mainHandler)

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
        val chunkChannel = Channel<ShortArray>(
            capacity = 6,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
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

        var record: AudioRecord? = null
        for (source in intArrayOf(
            android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            android.media.MediaRecorder.AudioSource.MIC
        )) {
            val candidate = try {
                AudioRecord(source, sampleRate, channelConfig, encoding, minBuf * 2)
            } catch (_: Exception) {
                null
            }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                record = candidate
                break
            } else {
                candidate?.release()
            }
        }

        if (record == null) {
            overlay.updateSubtitles("تعذر تهيئة الميكروفون — تحقق من الصلاحية", "")
            return
        }

        audioRecord = record
        val chunkChannel = Channel<ShortArray>(
            capacity = 6,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        audioChunksChannel = chunkChannel

        val chunker = SpeechChunker(
            sampleRate = sampleRate,
            maxChunkDurationMs = prefs.chunkMaxSeconds * 1000L
        )

        record.startRecording()
        startCaptureLoops(record, chunkChannel, chunker, sampleRate)
    }

    private fun switchToRawMicFallback() {
        stopActivePipelines()
        activeMode = MODE_MICROPHONE
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("الميكروفون التلقائي (بدون إيقاف الفيديو)"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (_: Exception) {
            // Keep running if OEM restricts changing foreground service type mid-session
        }
        _state.value = _state.value.copy(
            mode = activeMode,
            statusMessage = "تم التحويل تلقائيًا للميكروفون (بدون إيقاف الفيديو)"
        )
        overlay.updateStatus("الميكروفون (تلقائي)", isPaused)
        beginRawMicCapture()
    }

    private fun startCaptureLoops(
        record: AudioRecord,
        chunkChannel: Channel<ShortArray>,
        chunker: SpeechChunker,
        sampleRate: Int
    ) {
        val sentChunks = java.util.concurrent.atomic.AtomicInteger(0)
        val hasTranslatedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val sttInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        val statusHoldUntilMs = java.util.concurrent.atomic.AtomicLong(0L)
        val maxMergedSamples = sampleRate * 18

        sttWorkerJob = serviceScope.launch {
            var lastRequestAtMs = 0L
            var lastConfiguredModel = prefs.sttModel
            var activeModelOverride: String? = null
            val modelCooldownUntil = HashMap<String, Long>()

            for (initialChunk in chunkChannel) {
                if (!isActive || isPaused) continue

                var pending: ShortArray? = initialChunk
                while (pending != null) {
                    // Drain any queued chunks immediately to reduce request count
                    while (true) {
                        val extra = chunkChannel.tryReceive().getOrNull() ?: break
                        pending = WhisperSttClient.mergeAudioChunks(pending!!, extra, maxMergedSamples)
                    }

                    val endpoint = prefs.sttEndpoint
                    val configuredModel = prefs.sttModel
                    if (configuredModel != lastConfiguredModel) {
                        lastConfiguredModel = configuredModel
                        activeModelOverride = null
                        modelCooldownUntil.clear()
                    }

                    val isGroq = WhisperSttClient.isGroqEndpoint(endpoint)
                    val isGemini = WhisperSttClient.isGeminiEndpoint(endpoint)
                    val providerName = when {
                        isGemini -> "Gemini"
                        isGroq -> "Groq"
                        else -> "OpenAI"
                    }
                    // Pace Groq requests to <= ~9.6 RPM so we stay under the 10 RPM free-tier cap;
                    // Gemini and OpenAI paid tiers run fast with minimal pacing.
                    val minIntervalMs = if (isGroq) 6_200L else 500L

                    val nowBeforePick = System.currentTimeMillis()
                    var chosenModel = activeModelOverride ?: configuredModel
                    if ((modelCooldownUntil[chosenModel] ?: 0L) > nowBeforePick) {
                        val fallback = WhisperSttClient.fallbackModel(endpoint, chosenModel)
                        if (fallback != null && (modelCooldownUntil[fallback] ?: 0L) <= nowBeforePick) {
                            chosenModel = fallback
                            activeModelOverride = fallback
                        }
                    }

                    val modelReadyAt = modelCooldownUntil[chosenModel] ?: 0L
                    val paceReadyAt = if (lastRequestAtMs > 0L) lastRequestAtMs + minIntervalMs else 0L
                    val waitUntil = maxOf(modelReadyAt, paceReadyAt)

                    // If all models are on a long cooldown (e.g., daily/hourly limit), avoid looping stale audio
                    val initialWaitMs = waitUntil - System.currentTimeMillis()
                    if (initialWaitMs > 120_000L) {
                        val waitText = WhisperSttClient.formatWaitAr(initialWaitMs)
                        statusHoldUntilMs.set(System.currentTimeMillis() + 10_000L)
                        overlay.updateStatus("حد الطلبات (429)", isPaused)
                        overlay.updateSubtitles(
                            "تم إيقاف الإرسال مؤقتًا بسبب حد $providerName — إعادة المحاولة بعد $waitText",
                            ""
                        )
                        break
                    }

                    // Wait for pacing / short rate-limit cooldown while merging incoming speech
                    var lastCountdownSec = -1L
                    while (isActive && !isPaused) {
                        val remainingMs = waitUntil - System.currentTimeMillis()
                        if (remainingMs <= 0L) break
                        if (modelReadyAt > paceReadyAt) {
                            val sec = (remainingMs + 999L) / 1000L
                            if (sec != lastCountdownSec) {
                                lastCountdownSec = sec
                                statusHoldUntilMs.set(System.currentTimeMillis() + 1_500L)
                                overlay.updateStatus("⏳ تهدئة حد $providerName (${sec}ث)…", isPaused)
                            }
                        }
                        val step = remainingMs.coerceAtMost(500L)
                        delay(step)
                        val extra = chunkChannel.tryReceive().getOrNull()
                        if (extra != null) {
                            pending = WhisperSttClient.mergeAudioChunks(pending!!, extra, maxMergedSamples)
                        }
                    }

                    if (!isActive || isPaused) break
                    val chunkToSend = pending ?: break
                    val n = sentChunks.incrementAndGet()
                    sttInFlight.set(true)
                    val sendStartMs = System.currentTimeMillis()
                    val chunkSec = chunkToSend.size / sampleRate.toFloat()
                    overlay.updateStatus("⏳ $providerName (#$n)…", isPaused)
                    if (!hasTranslatedOnce.get()) {
                        overlay.updateSubtitles(
                            "جارٍ إرسال الصوت (${String.format("%.1f", chunkSec)}ث) إلى $providerName ($chosenModel)…",
                            ""
                        )
                    }

                    val transcriptResult = whisperClient.transcribeAudio(
                        samples = chunkToSend,
                        endpoint = endpoint,
                        apiKey = prefs.sttApiKey,
                        model = chosenModel,
                        sampleRate = sampleRate
                    )
                    sttInFlight.set(false)
                    val elapsedMs = System.currentTimeMillis() - sendStartMs
                    lastRequestAtMs = System.currentTimeMillis()

                    var retryWithFallback = false
                    transcriptResult.onSuccess { transcript ->
                        val english = transcript.english
                        val directArabic = transcript.arabic
                        android.util.Log.i("TarjamahSTT", "$providerName/$chosenModel #$n ok in ${elapsedMs}ms len=${english.length}")
                        if (english.isNotBlank()) {
                            hasTranslatedOnce.set(true)
                            statusHoldUntilMs.set(System.currentTimeMillis() + 3_000L)
                            if (!directArabic.isNullOrBlank()) {
                                // Gemini returned both English and Arabic in one call — display immediately!
                                overlay.updateSubtitles(directArabic, english)
                                _state.value = _state.value.copy(
                                    lastEnglish = english,
                                    lastArabic = directArabic,
                                    statusMessage = "$providerName (نشط — ${elapsedMs}ms)"
                                )
                                overlay.updateStatus("$providerName (نشط)", isPaused)
                            } else {
                                // Whisper returned English only — show immediately and translate asynchronously
                                overlay.updateSubtitles("", english)
                                enqueueTranslate(english)
                            }
                        } else {
                            statusHoldUntilMs.set(System.currentTimeMillis() + 4_000L)
                            overlay.updateStatus("لم يُكتشف كلام (#$n — $providerName)", isPaused)
                            if (!hasTranslatedOnce.get()) {
                                overlay.updateSubtitles(
                                    "وصل الصوت لـ $providerName بنجاح (${elapsedMs}ms) لكن لم يُكتشف كلام إنجليزي في المقطع #$n",
                                    ""
                                )
                            }
                        }
                    }.onFailure { err ->
                        android.util.Log.w("TarjamahSTT", "$providerName/$chosenModel #$n failed in ${elapsedMs}ms: ${err.message}")
                        if (err is WhisperSttClient.SttRateLimitException) {
                            val now = System.currentTimeMillis()
                            modelCooldownUntil[chosenModel] = now + err.retryAfterMs
                            val fallback = WhisperSttClient.fallbackModel(endpoint, chosenModel)
                            val fallbackAvailable = fallback != null && (modelCooldownUntil[fallback] ?: 0L) <= now

                            if (fallbackAvailable) {
                                activeModelOverride = fallback
                                lastRequestAtMs = 0L
                                statusHoldUntilMs.set(System.currentTimeMillis() + 4_000L)
                                overlay.updateStatus("تبديل تلقائي للنموذج البديل", isPaused)
                                overlay.updateSubtitles(
                                    "${err.userMessageAr} — تم التبديل إلى $fallback",
                                    ""
                                )
                                delay(1_200L)
                                retryWithFallback = true
                            } else {
                                statusHoldUntilMs.set(System.currentTimeMillis() + 8_000L)
                                overlay.updateStatus("حد الطلبات (429)", isPaused)
                                overlay.updateSubtitles(err.userMessageAr, "")
                                if (err.scope == WhisperSttClient.RateLimitScope.MINUTE && err.retryAfterMs <= 90_000L) {
                                    // Keep current chunk and retry cleanly once the per-minute cooldown expires
                                    retryWithFallback = true
                                }
                            }
                        } else {
                            val shortErr = err.message?.take(180) ?: "فشل الاتصال"
                            statusHoldUntilMs.set(System.currentTimeMillis() + 8_000L)
                            overlay.updateStatus("خطأ $providerName", isPaused)
                            overlay.updateSubtitles("خطأ في التفريغ الصوتي: $shortErr", "")
                        }
                    }

                    if (!retryWithFallback) {
                        pending = null
                    }
                }
            }
        }

        captureJob = serviceScope.launch(Dispatchers.IO) {
            val frame = ShortArray(1600) // 100ms frames at 16kHz
            var silentFrames = 0
            var readErrorCount = 0
            var warnedSilence = false
            var lastMeterUpdate = 0L

            while (isActive) {
                val read = record.read(frame, 0, frame.size)
                if (read < 0) {
                    readErrorCount++
                    if (readErrorCount >= 5) {
                        statusHoldUntilMs.set(System.currentTimeMillis() + 10_000L)
                        overlay.updateStatus("توقف التقاط الصوت", isPaused)
                        overlay.updateSubtitles(
                            "توقف التقاط الصوت من النظام (خطأ $read) — أعد تشغيل الخدمة",
                            ""
                        )
                        break
                    }
                    delay(200L)
                    continue
                }
                readErrorCount = 0

                if (read > 0 && !isPaused) {
                    val rms = SpeechChunker.computeRms(frame, read)
                    val now = System.currentTimeMillis()

                    if (rms < 5.0) {
                        silentFrames++
                        if (silentFrames >= 40 && !warnedSilence && sentChunks.get() == 0) {
                            warnedSilence = true
                            if (activeMode == MODE_INTERNAL_AUDIO && prefs.sttApiKey.isNotBlank()) {
                                statusHoldUntilMs.set(System.currentTimeMillis() + 6_000L)
                                overlay.updateStatus("تحويل تلقائي للميكروفون…", isPaused)
                                overlay.updateSubtitles(
                                    "لا يصل صوت للنظام (DRM/تطبيق يمنع الالتقاط) — تم التحويل تلقائيًا للميكروفون بدون إيقاف الفيديو",
                                    ""
                                )
                                mainHandler.post {
                                    if (!isDestroyed && activeMode == MODE_INTERNAL_AUDIO && !isPaused) {
                                        switchToRawMicFallback()
                                    }
                                }
                                break
                            } else {
                                val msg = if (activeMode == MODE_INTERNAL_AUDIO) {
                                    "لا يصل صوت للنظام — اختر «الشاشة بالكامل» عند بدء الالتقاط أو ارفع الصوت أو جرّب وضع الميكروفون"
                                } else {
                                    "الميكروفون صامت — تأكد من رفع صوت الفيديو أو صلاحية المايك"
                                }
                                overlay.updateStatus("لا يوجد صوت مُلتقط", isPaused)
                                overlay.updateSubtitles(msg, "")
                            }
                        }
                    } else {
                        silentFrames = 0
                        warnedSilence = false
                        // Never overwrite active STT request progress or recent error/status messages
                        if (!sttInFlight.get() && now >= statusHoldUntilMs.get() && rms >= 95.0 && (now - lastMeterUpdate) > 2_000L) {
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
            activeMode == MODE_MICROPHONE && prefs.sttApiKey.isNotBlank() -> "الميكروفون (نشط)"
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

        val oldRecord = audioRecord
        audioRecord = null
        try {
            oldRecord?.stop()
            oldRecord?.release()
        } catch (_: Exception) {
        }

        val oldProjection = mediaProjection
        val oldCallback = mediaProjectionCallback
        mediaProjection = null
        mediaProjectionCallback = null
        try {
            if (oldCallback != null) {
                oldProjection?.unregisterCallback(oldCallback)
            }
            oldProjection?.stop()
        } catch (_: Exception) {
        }

        micRecognizer?.stop()
        micRecognizer = null
    }

    private fun stopSelfSafely() {
        mainHandler.removeCallbacksAndMessages(null)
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
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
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
