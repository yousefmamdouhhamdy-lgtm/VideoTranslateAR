package com.tarjamah.video.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.tarjamah.video.R
import com.tarjamah.video.data.AppPreferences
import com.tarjamah.video.databinding.OverlaySubtitlesBinding
import kotlin.math.abs

class OverlayManager(
    private val context: Context,
    private val prefs: AppPreferences,
    private val onTogglePause: () -> Unit,
    private val onClose: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var binding: OverlaySubtitlesBinding? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false
    private var isPaused = false
    private var isCollapsed = false

    @SuppressLint("ClickableViewAccessibility")
    fun show(modeLabel: String) {
        mainHandler.post {
            if (isShowing) {
                binding?.tvModeLabel?.text = modeLabel
                return@post
            }

            val b = OverlaySubtitlesBinding.inflate(LayoutInflater.from(context))
            binding = b

            val screenWidth = getScreenWidthPx()
            val desiredWidth = (screenWidth * 0.90f).toInt().coerceAtMost(dpToPx(420))
            b.overlayCard.layoutParams.width = desiredWidth

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dpToPx(110)
            }
            layoutParams = params

            b.tvModeLabel.text = modeLabel
            applyVisualPrefs()

            b.btnToggleEn.setOnClickListener {
                prefs.showOriginalEnglish = !prefs.showOriginalEnglish
                applyVisualPrefs()
            }
            b.btnFontUp.setOnClickListener {
                prefs.overlayFontSizeSp = prefs.overlayFontSizeSp + 2f
                applyVisualPrefs()
            }
            b.btnFontDown.setOnClickListener {
                prefs.overlayFontSizeSp = prefs.overlayFontSizeSp - 2f
                applyVisualPrefs()
            }
            b.btnPauseResume.setOnClickListener { onTogglePause() }
            b.btnCollapse.setOnClickListener { setCollapsed(true) }
            b.btnClose.setOnClickListener { onClose() }

            attachDragHandler(b.dragHandle, params)
            attachBubbleDragAndTap(b.overlayBubble, params)

            try {
                windowManager.addView(b.root, params)
                isShowing = true
            } catch (_: Exception) {
                binding = null
                layoutParams = null
            }
        }
    }

    fun updateSubtitles(arabic: String, english: String) {
        mainHandler.post {
            val b = binding ?: return@post
            if (arabic.isNotBlank() && b.tvArabicSubtitle.text?.toString() != arabic) {
                b.tvArabicSubtitle.text = arabic
            }
            if (english.isNotBlank() && prefs.showOriginalEnglish) {
                if (b.tvEnglishSubtitle.text?.toString() != english) {
                    b.tvEnglishSubtitle.text = english
                }
                if (b.tvEnglishSubtitle.visibility != View.VISIBLE) {
                    b.tvEnglishSubtitle.visibility = View.VISIBLE
                }
            } else if (!prefs.showOriginalEnglish && b.tvEnglishSubtitle.visibility != View.GONE) {
                b.tvEnglishSubtitle.visibility = View.GONE
            }
        }
    }

    fun updateStatus(text: String, paused: Boolean) {
        mainHandler.post {
            val pauseChanged = isPaused != paused
            isPaused = paused
            val b = binding ?: return@post
            if (b.tvModeLabel.text?.toString() != text) {
                b.tvModeLabel.text = text
            }
            if (pauseChanged) {
                b.statusDot.setBackgroundResource(
                    if (paused) R.drawable.bg_dot_idle else R.drawable.bg_dot_active
                )
                b.btnPauseResume.setImageResource(
                    if (paused) R.drawable.ic_play else R.drawable.ic_pause
                )
            }
        }
    }

    fun applyVisualPrefs() {
        mainHandler.post {
            val b = binding ?: return@post
            b.tvArabicSubtitle.textSize = prefs.overlayFontSizeSp
            b.tvEnglishSubtitle.textSize = (prefs.overlayFontSizeSp - 4.5f).coerceAtLeast(10f)
            b.overlayCard.alpha = prefs.overlayAlpha
            b.btnToggleEn.alpha = if (prefs.showOriginalEnglish) 1.0f else 0.45f
            if (!prefs.showOriginalEnglish) {
                b.tvEnglishSubtitle.visibility = View.GONE
            } else if (b.tvEnglishSubtitle.text.isNotBlank()) {
                b.tvEnglishSubtitle.visibility = View.VISIBLE
            }
        }
    }

    fun hide() {
        mainHandler.post {
            if (!isShowing) return@post
            try {
                binding?.root?.let { windowManager.removeView(it) }
            } catch (_: Exception) {
            }
            binding = null
            layoutParams = null
            isShowing = false
            isCollapsed = false
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        val b = binding ?: return
        isCollapsed = collapsed
        b.overlayCard.visibility = if (collapsed) View.GONE else View.VISIBLE
        b.overlayBubble.visibility = if (collapsed) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragHandler(handle: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - touchX).toInt()
                    params.y = (initialY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                    binding?.root?.let {
                        try {
                            windowManager.updateViewLayout(it, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBubbleDragAndTap(bubble: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = initialX + dx.toInt()
                    params.y = (initialY + dy.toInt()).coerceAtLeast(0)
                    binding?.root?.let {
                        try {
                            windowManager.updateViewLayout(it, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) setCollapsed(false)
                    true
                }
                else -> false
            }
        }
    }

    private fun getScreenWidthPx(): Int {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(metrics)
        return metrics.widthPixels
    }

    private fun dpToPx(dp: Int): Int = (dp * context.resources.displayMetrics.density).toInt()
}
