package com.tarjamah.video.stt

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Free, zero-API-key continuous English speech recognition using Android's built-in SpeechRecognizer.
 * Used in Microphone mode and as a fallback when no Whisper API key is configured.
 */
class MicSpeechRecognizer(
    private val context: Context,
    private val onTranscript: (text: String, isFinal: Boolean) -> Unit,
    private val onErrorStatus: (message: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var isRunning = false
    private var isPaused = false
    private var lastPartial = ""

    fun start() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onErrorStatus("خدمة التعرف على الصوت غير متاحة على هذا الجهاز")
                return@post
            }
            isRunning = true
            isPaused = false
            createAndStartRecognizer()
        }
    }

    fun setPaused(paused: Boolean) {
        mainHandler.post {
            isPaused = paused
            if (paused) {
                recognizer?.stopListening()
            } else if (isRunning) {
                startListeningInternal()
            }
        }
    }

    fun stop() {
        mainHandler.post {
            isRunning = false
            isPaused = false
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
        }
    }

    private fun createAndStartRecognizer() {
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(listener)
        }
        startListeningInternal()
    }

    private fun startListeningInternal() {
        if (!isRunning || isPaused) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            onErrorStatus("تعذر تشغيل الميكروفون: ${e.message}")
        }
    }

    private fun scheduleRestart(delayMs: Long = 1000L) {
        mainHandler.postDelayed({
            if (isRunning && !isPaused) {
                startListeningInternal()
            }
        }, delayMs)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() { lastPartial = "" }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(900L)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRestart(1500L)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    onErrorStatus("يرجى منح صلاحية الميكروفون")
                    isRunning = false
                }
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    onErrorStatus("مشكلة في الاتصال بخدمة التعرف الصوتي، جارٍ إعادة المحاولة…")
                    scheduleRestart(2500L)
                }
                else -> scheduleRestart(1200L)
            }
        }

        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                onTranscript(text, true)
            }
            lastPartial = ""
            scheduleRestart(750L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty() && text != lastPartial) {
                lastPartial = text
                onTranscript(text, false)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
