package com.tarjamah.video.translate

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Free, offline on-device English -> Arabic translator powered by Google ML Kit.
 * Uses a single-flight mutex around model download so concurrent captions never stall or duplicate downloads.
 */
class MlKitTranslator {

    private val options = TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.ENGLISH)
        .setTargetLanguage(TranslateLanguage.ARABIC)
        .build()

    private val translator: Translator = Translation.getClient(options)
    private val modelManager: RemoteModelManager = RemoteModelManager.getInstance()
    private val arabicModel = TranslateRemoteModel.Builder(TranslateLanguage.ARABIC).build()
    private val downloadMutex = Mutex()

    @Volatile
    private var modelReady = false

    suspend fun isModelDownloaded(): Boolean = suspendCancellableCoroutine { cont ->
        modelManager.isModelDownloaded(arabicModel)
            .addOnSuccessListener { downloaded ->
                modelReady = downloaded
                cont.resume(downloaded)
            }
            .addOnFailureListener {
                cont.resume(false)
            }
    }

    suspend fun ensureModelDownloaded(): Result<Unit> = downloadMutex.withLock {
        if (modelReady) return@withLock Result.success(Unit)
        runCatching {
            val conditions = DownloadConditions.Builder().build()
            withTimeout(DOWNLOAD_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    translator.downloadModelIfNeeded(conditions)
                        .addOnSuccessListener {
                            modelReady = true
                            cont.resume(Unit)
                        }
                        .addOnFailureListener { e ->
                            cont.resumeWithException(e)
                        }
                }
            }
        }
    }

    suspend fun translate(englishText: String): Result<String> = runCatching {
        if (englishText.isBlank()) return@runCatching ""
        if (!modelReady) {
            ensureModelDownloaded().getOrThrow()
        }
        withTimeout(TRANSLATE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                translator.translate(englishText)
                    .addOnSuccessListener { translated -> cont.resume(translated) }
                    .addOnFailureListener { e -> cont.resumeWithException(e) }
            }
        }
    }

    companion object {
        private const val DOWNLOAD_TIMEOUT_MS = 45_000L
        private const val TRANSLATE_TIMEOUT_MS = 8_000L
    }

    fun close() {
        translator.close()
    }
}
