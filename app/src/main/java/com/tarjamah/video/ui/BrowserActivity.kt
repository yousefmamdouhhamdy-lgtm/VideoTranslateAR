package com.tarjamah.video.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tarjamah.video.browser.CaptionExtractorJs
import com.tarjamah.video.data.AppPreferences
import com.tarjamah.video.databinding.ActivityBrowserBinding
import com.tarjamah.video.translate.TranslationRouter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class BrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserBinding
    private lateinit var prefs: AppPreferences
    private lateinit var translator: TranslationRouter

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    @Volatile
    private var lastEnglishLine = ""
    private val captionSeq = AtomicLong(0L)
    private var activeTranslateJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        translator = TranslationRouter(prefs)

        setupWebView()
        setupControls()

        val sharedUrl = extractSharedUrl(intent)
        val initialUrl = sharedUrl ?: "https://m.youtube.com"
        loadUrl(initialUrl)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideFullscreenView()
                    binding.webView.canGoBack() -> binding.webView.goBack()
                    else -> finish()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        // Keep screen on during video playback
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Rely on Activity-level hardware acceleration instead of forcing LAYER_TYPE_HARDWARE
        // directly on WebView (which can stall/pause HTML5 video surfaces on Adreno GPUs).
        val ws = binding.webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.mediaPlaybackRequiresUserGesture = false
        ws.loadWithOverviewMode = true
        ws.useWideViewPort = true
        ws.setSupportMultipleWindows(false)
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        ws.builtInZoomControls = true
        ws.displayZoomControls = false
        ws.safeBrowsingEnabled = true

        binding.webView.addJavascriptInterface(CaptionBridge(), "TarjamahBridge")

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri: Uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                // Prevent intent://, vnd.youtube://, market:// redirects from stalling video loading
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                binding.etUrl.setText(url.orEmpty())
                binding.progressBar.visibility = View.VISIBLE
                resetCaptionState()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.progressBar.visibility = View.GONE
                view?.evaluateJavascript(CaptionExtractorJs.SCRIPT, null)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    binding.etUrl.setText(url)
                }
                // Handle SPA video switches (e.g. clicking a new YouTube video without full reload)
                resetCaptionState()
                view?.evaluateJavascript("if (window.__tarjamahReset) window.__tarjamahReset();", null)
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                if (newProgress >= 100) {
                    binding.progressBar.visibility = View.GONE
                    view?.evaluateJavascript(CaptionExtractorJs.SCRIPT, null)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                binding.fullscreenContainer.addView(view)
                binding.fullscreenContainer.visibility = View.VISIBLE
                binding.browserSubtitleBar.bringToFront()
            }

            override fun onHideCustomView() {
                hideFullscreenView()
            }
        }
    }

    private fun resetCaptionState() {
        lastEnglishLine = ""
        captionSeq.incrementAndGet()
        activeTranslateJob?.cancel()
        activeTranslateJob = null
        translator.clearContext()
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnGo.setOnClickListener { loadUrl(binding.etUrl.text.toString()) }
        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadUrl(binding.etUrl.text.toString())
                true
            } else false
        }

        binding.chipYoutube.setOnClickListener { loadUrl("https://m.youtube.com") }
        binding.chipTed.setOnClickListener { loadUrl("https://www.ted.com/talks") }
        binding.chipKhan.setOnClickListener { loadUrl("https://www.khanacademy.org") }
        binding.chipBbc.setOnClickListener { loadUrl("https://www.bbc.com/news/video_and_audio/headlines") }
        binding.chipVimeo.setOnClickListener { loadUrl("https://vimeo.com/watch") }

        applyEnToggleUi()
        binding.btnBrowserToggleEn.setOnClickListener {
            prefs.showOriginalEnglish = !prefs.showOriginalEnglish
            applyEnToggleUi()
        }
    }

    private fun applyEnToggleUi() {
        val show = prefs.showOriginalEnglish
        binding.btnBrowserToggleEn.alpha = if (show) 1.0f else 0.45f
        binding.tvBrowserEnglish.visibility = if (show && lastEnglishLine.isNotBlank()) View.VISIBLE else View.GONE
        binding.tvBrowserArabic.textSize = prefs.overlayFontSizeSp
    }

    private fun loadUrl(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val normalized = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=" + Uri.encode(trimmed)
        }
        binding.etUrl.setText(normalized)
        binding.webView.loadUrl(normalized)
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        val regex = Regex("https?://\\S+")
        return regex.find(sharedText)?.value
    }

    private fun hideFullscreenView() {
        customView?.let { binding.fullscreenContainer.removeView(it) }
        customView = null
        binding.fullscreenContainer.visibility = View.GONE
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
    }

    inner class CaptionBridge {
        @JavascriptInterface
        fun onCaption(englishText: String) {
            val cleaned = TranslationRouter.normalizeEnglish(englishText)
            if (cleaned.isEmpty() || cleaned == lastEnglishLine) return
            lastEnglishLine = cleaned
            val seq = captionSeq.incrementAndGet()

            // Show original English immediately if enabled, and cancel any stale translation
            runOnUiThread {
                if (prefs.showOriginalEnglish && seq == captionSeq.get()) {
                    binding.tvBrowserEnglish.text = cleaned
                    binding.tvBrowserEnglish.visibility = View.VISIBLE
                }
            }

            activeTranslateJob?.cancel()
            activeTranslateJob = lifecycleScope.launch {
                val arabic = translator.translate(cleaned)
                // Only update UI if this is still the latest caption (prevents out-of-order stale overwrites)
                if (seq != captionSeq.get()) return@launch
                runOnUiThread {
                    if (seq != captionSeq.get()) return@runOnUiThread
                    binding.tvBrowserArabic.text = arabic.ifBlank { "جارٍ تنزيل نموذج الترجمة العربي…" }
                    if (prefs.showOriginalEnglish) {
                        binding.tvBrowserEnglish.text = cleaned
                        binding.tvBrowserEnglish.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        binding.webView.onResume()
    }

    override fun onStop() {
        if (!isInMultiWindowMode) {
            binding.webView.onPause()
        }
        super.onStop()
    }

    override fun onDestroy() {
        activeTranslateJob?.cancel()
        binding.webView.removeJavascriptInterface("TarjamahBridge")
        binding.webView.stopLoading()
        binding.webView.destroy()
        translator.close()
        super.onDestroy()
    }
}
