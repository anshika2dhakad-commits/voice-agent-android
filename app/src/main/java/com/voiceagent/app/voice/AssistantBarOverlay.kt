package com.voiceagent.app.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.safety.SafetyGuard

/**
 * Gemini-style assistant overlay:
 * - Bottom glowing sheet for LISTENING, SPEAKING, ASK_USER, DONE, and PRIVACY_NOTICE.
 * - Compact slim TOP pill (just below the status bar) during PROCESSING / acting so bottom app
 *   controls (Google Photos Share bar, WhatsApp Send button, keyboard/nav) are never covered.
 */
object AssistantBarOverlay {

    private enum class BarMode {
        HIDDEN,
        LISTENING,
        PROCESSING,
        SPEAKING,
        PRIVACY_NOTICE
    }

    private const val TAG = "VoiceAgent"
    private const val AUTO_DISMISS_DELAY_MS = 2500L
    private const val PRIVACY_DISMISS_DELAY_MS = 2000L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var rootContainer: FrameLayout? = null
    private var cardContainer: LinearLayout? = null
    private var contentRowView: LinearLayout? = null
    private var glowBarView: View? = null
    private var transcriptView: TextView? = null
    private var statusView: TextView? = null
    private var stopButtonView: TextView? = null
    private var shimmerAnimator: ValueAnimator? = null
    private var currentMode: BarMode = BarMode.HIDDEN
    private var onStopRequested: (() -> Unit)? = null

    private val autoDismissRunnable = Runnable {
        fadeOutAndRemove()
    }

    fun setOnStopListener(listener: (() -> Unit)?) {
        onStopRequested = listener
    }

    /**
     * Shows the glowing bottom bar in LISTENING mode with live pulsing mic gradient.
     */
    fun showListening(context: Context, prompt: String = "Listening...") {
        mainHandler.post {
            if (isPrivacyBlocked()) {
                showPrivacyNoticeInternal(context.applicationContext, "Paused for privacy")
                return@post
            }
            cancelAutoDismiss()
            val ctx = context.applicationContext
            if (!ensureAttached(ctx)) return@post
            currentMode = BarMode.LISTENING
            applyCardVisibilityAndAlpha()
            morphLayoutForMode(ctx, isTopSlimPill = false)
            transcriptView?.text = prompt
            statusView?.text = "Speak your command..."
            statusView?.visibility = View.VISIBLE
            stopButtonView?.visibility = View.VISIBLE
            applyGlowGradient(BarMode.LISTENING, phase = 0.5f, audioLevel = 0.25f)
            startProcessingShimmerIfNeeded(BarMode.LISTENING)
        }
    }

    /**
     * Modulates the glowing listening bar smoothness based on real-time mic amplitude (`0f..1f`).
     */
    fun updateAudioLevel(level: Float) {
        mainHandler.post {
            if (currentMode != BarMode.LISTENING || glowBarView == null) return@post
            val clamped = level.coerceIn(0f, 1f)
            val glow = glowBarView ?: return@post
            glow.scaleY = 1f + clamped * 0.8f
            glow.alpha = 0.72f + clamped * 0.28f
            applyGlowGradient(BarMode.LISTENING, phase = 0.5f + clamped * 0.5f, audioLevel = clamped)
        }
    }

    /**
     * Updates the large crisp transcript text live as partial speech recognition results arrive.
     */
    fun updateLiveTranscript(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            if (currentMode == BarMode.HIDDEN || currentMode == BarMode.PRIVACY_NOTICE) return@post
            transcriptView?.text = clean
        }
    }

    /**
     * Morphs into a compact slim TOP pill below the status bar while the agent executes UI actions
     * so bottom app toolbars and Send buttons stay completely uncovered.
     */
    fun showProcessing(
        context: Context,
        transcript: String? = null,
        status: String = "Thinking..."
    ) {
        mainHandler.post {
            if (isPrivacyBlocked()) {
                showPrivacyNoticeInternal(context.applicationContext, "Paused for privacy")
                return@post
            }
            cancelAutoDismiss()
            val ctx = context.applicationContext
            if (!ensureAttached(ctx)) return@post
            currentMode = BarMode.PROCESSING
            applyCardVisibilityAndAlpha()
            if (!transcript.isNullOrBlank()) {
                transcriptView?.text = transcript.trim()
            }
            morphLayoutForMode(ctx, isTopSlimPill = true)
            statusView?.text = status.ifBlank { "Working..." }
            statusView?.visibility = View.VISIBLE
            stopButtonView?.visibility = View.VISIBLE
            glowBarView?.scaleY = 1f
            glowBarView?.alpha = 1f
            startProcessingShimmerIfNeeded(BarMode.PROCESSING)
        }
    }

    /**
     * Updates step progress text and keeps the overlay docked cleanly at the TOP while acting.
     */
    fun updateStatus(status: String) {
        val clean = status.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            if (currentMode == BarMode.HIDDEN) return@post
            val ctx = rootContainer?.context ?: return@post
            if (isPrivacyBlocked()) {
                showPrivacyNoticeInternal(ctx.applicationContext, "Paused for privacy")
                return@post
            }
            if (currentMode == BarMode.PROCESSING) {
                morphLayoutForMode(ctx.applicationContext, isTopSlimPill = true)
            }
            statusView?.text = clean
            statusView?.visibility = View.VISIBLE
        }
    }

    /**
     * Shows the bottom sheet in SPEAKING mode (soft teal glow) with optional auto-dismiss delay.
     */
    fun showSpeaking(
        context: Context,
        transcript: String? = null,
        status: String,
        autoHideDelayMs: Long? = null
    ) {
        mainHandler.post {
            if (isPrivacyBlocked()) {
                showPrivacyNoticeInternal(context.applicationContext, "Paused for privacy")
                return@post
            }
            cancelAutoDismiss()
            val ctx = context.applicationContext
            if (!ensureAttached(ctx)) return@post
            currentMode = BarMode.SPEAKING
            applyCardVisibilityAndAlpha()
            morphLayoutForMode(ctx, isTopSlimPill = false)
            if (!transcript.isNullOrBlank()) {
                transcriptView?.text = transcript.trim()
            }
            statusView?.text = status.trim().ifEmpty { "Done." }
            statusView?.visibility = View.VISIBLE
            stopButtonView?.visibility = View.VISIBLE
            glowBarView?.scaleY = 1f
            glowBarView?.alpha = 1f
            startProcessingShimmerIfNeeded(BarMode.SPEAKING)
            if (autoHideDelayMs != null) {
                mainHandler.postDelayed(autoDismissRunnable, autoHideDelayMs)
            }
        }
    }

    /**
     * Schedules smooth fade-out `2.5s` after speaking / idle completes.
     */
    fun scheduleAutoDismiss(delayMs: Long = AUTO_DISMISS_DELAY_MS) {
        mainHandler.post {
            cancelAutoDismiss()
            if (currentMode != BarMode.HIDDEN) {
                mainHandler.postDelayed(autoDismissRunnable, delayMs)
            }
        }
    }

    /**
     * Briefly displays a privacy notice on blocked banking/UPI apps before auto-dismissing.
     */
    fun showPrivacyNotice(context: Context, message: String = "Paused for privacy") {
        mainHandler.post {
            showPrivacyNoticeInternal(context.applicationContext, message)
        }
    }

    /**
     * Temporarily hides the overlay view visibility without detaching it (e.g. during screenshot capture).
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            rootContainer?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    /**
     * Immediately hides and detaches the overlay bar.
     */
    fun hideImmediate() {
        mainHandler.post {
            cancelAutoDismiss()
            removeWindow()
        }
    }

    private fun showPrivacyNoticeInternal(context: Context, message: String) {
        cancelAutoDismiss()
        if (!ensureAttached(context)) return
        currentMode = BarMode.PRIVACY_NOTICE
        applyCardVisibilityAndAlpha()
        morphLayoutForMode(context, isTopSlimPill = false)
        transcriptView?.text = "Privacy Protection Active"
        statusView?.text = message
        statusView?.visibility = View.VISIBLE
        stopButtonView?.visibility = View.GONE
        glowBarView?.scaleY = 1f
        glowBarView?.alpha = 1f
        applyGlowGradient(BarMode.PRIVACY_NOTICE, phase = 0.5f, audioLevel = 0f)
        mainHandler.postDelayed(autoDismissRunnable, PRIVACY_DISMISS_DELAY_MS)
    }

    private fun isPrivacyBlocked(): Boolean {
        return try {
            val service = AgentAccessibilityService.instance ?: return false
            service.isBlockedScreen() || SafetyGuard.isBlockedPackage(service.getForegroundPackage())
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureAttached(context: Context): Boolean {
        if (rootContainer != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        windowManager = wm

        val density = context.resources.displayMetrics.density
        val cornerRadiusPx = 22f * density
        val glowHeightPx = (4 * density).toInt()
        val sideMarginPx = (12 * density).toInt()
        val navHeightPx = readNavigationBarHeight(context) + (10 * density).toInt()

        val root = FrameLayout(context).apply {
            setPadding(sideMarginPx, 0, sideMarginPx, navHeightPx)
            alpha = 0f
        }

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.parseColor("#EB0F172A"))
            setStroke((1f * density).toInt(), Color.parseColor("#3394A3B8"))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            clipToOutline = true
            elevation = 10f * density
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val glowBar = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                glowHeightPx
            )
        }

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val hPad = (16 * density).toInt()
            val vPad = (12 * density).toInt()
            setPadding(hPad, vPad, (12 * density).toInt(), vPad)
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }

        val transcriptTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            text = "Listening..."
        }

        val statusTv = TextView(context).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (3 * density).toInt(), 0, 0)
        }

        textCol.addView(transcriptTv)
        textCol.addView(statusTv)

        val stopSizePx = (34 * density).toInt()
        val stopBtnBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#33EF4444"))
            setStroke((1f * density).toInt(), Color.parseColor("#88F87171"))
        }
        val stopBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = stopBtnBg
            contentDescription = "Stop assistant"
            layoutParams = LinearLayout.LayoutParams(stopSizePx, stopSizePx).apply {
                marginStart = (10 * density).toInt()
            }
            setOnClickListener {
                onStopRequested?.invoke()
            }
        }

        contentRow.addView(textCol)
        contentRow.addView(stopBtn)
        card.addView(glowBar)
        card.addView(contentRow)
        root.addView(card)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
        }

        return try {
            wm.addView(root, params)
            windowParams = params
            rootContainer = root
            cardContainer = card
            contentRowView = contentRow
            glowBarView = glowBar
            transcriptView = transcriptTv
            statusView = statusTv
            stopButtonView = stopBtn
            root.animate().alpha(1f).setDuration(180L).start()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed adding AssistantBarOverlay window", e)
            false
        }
    }

    private fun morphLayoutForMode(context: Context, isTopSlimPill: Boolean) {
        val root = rootContainer ?: return
        val params = windowParams ?: return
        val card = cardContainer ?: return
        val contentRow = contentRowView ?: return
        val glow = glowBarView ?: return
        val transcript = transcriptView ?: return
        val status = statusView ?: return
        val stopBtn = stopButtonView ?: return
        val density = context.resources.displayMetrics.density

        if (isTopSlimPill) {
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.width = WindowManager.LayoutParams.WRAP_CONTENT
            params.y = readStatusBarHeight(context) + (6 * density).toInt()
            val hPad = (16 * density).toInt()
            root.setPadding(hPad, 0, hPad, 0)
            card.layoutParams = (card.layoutParams as? FrameLayout.LayoutParams)?.apply {
                width = FrameLayout.LayoutParams.WRAP_CONTENT
            }
            glow.layoutParams = (glow.layoutParams as? LinearLayout.LayoutParams)?.apply {
                height = (3 * density).toInt()
            }
            contentRow.setPadding((14 * density).toInt(), (7 * density).toInt(), (10 * density).toInt(), (7 * density).toInt())
            transcript.visibility = View.GONE
            status.setTextColor(Color.WHITE)
            status.typeface = Typeface.DEFAULT_BOLD
            status.textSize = 13f
            status.maxLines = 1
            status.setPadding(0, 0, 0, 0)
            val slimStopPx = (26 * density).toInt()
            stopBtn.textSize = 12f
            stopBtn.layoutParams = (stopBtn.layoutParams as? LinearLayout.LayoutParams)?.apply {
                width = slimStopPx
                height = slimStopPx
                marginStart = (8 * density).toInt()
            }
        } else {
            params.gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.y = 0
            val sideMarginPx = (12 * density).toInt()
            val navHeightPx = readNavigationBarHeight(context) + (10 * density).toInt()
            root.setPadding(sideMarginPx, 0, sideMarginPx, navHeightPx)
            card.layoutParams = (card.layoutParams as? FrameLayout.LayoutParams)?.apply {
                width = FrameLayout.LayoutParams.MATCH_PARENT
            }
            glow.layoutParams = (glow.layoutParams as? LinearLayout.LayoutParams)?.apply {
                height = (4 * density).toInt()
            }
            contentRow.setPadding((16 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
            transcript.visibility = View.VISIBLE
            status.setTextColor(Color.parseColor("#CBD5E1"))
            status.typeface = Typeface.DEFAULT
            status.textSize = 13f
            status.maxLines = 2
            status.setPadding(0, (3 * density).toInt(), 0, 0)
            val fullStopPx = (34 * density).toInt()
            stopBtn.textSize = 15f
            stopBtn.layoutParams = (stopBtn.layoutParams as? LinearLayout.LayoutParams)?.apply {
                width = fullStopPx
                height = fullStopPx
                marginStart = (10 * density).toInt()
            }
        }

        try {
            windowManager?.updateViewLayout(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "Failed updating AssistantBarOverlay layout: ${e.message}")
        }
    }

    private fun readNavigationBarHeight(context: Context): Int {
        return try {
            val res = context.resources
            val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) res.getDimensionPixelSize(id) else 0
        } catch (_: Exception) {
            0
        }
    }

    private fun readStatusBarHeight(context: Context): Int {
        return try {
            val res = context.resources
            val id = res.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) res.getDimensionPixelSize(id) else (24 * context.resources.displayMetrics.density).toInt()
        } catch (_: Exception) {
            (24 * context.resources.displayMetrics.density).toInt()
        }
    }

    private fun applyCardVisibilityAndAlpha() {
        rootContainer?.animate()?.cancel()
        rootContainer?.alpha = 1f
        rootContainer?.visibility = View.VISIBLE
    }

    private fun startProcessingShimmerIfNeeded(mode: BarMode) {
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        if (mode != BarMode.PROCESSING && mode != BarMode.SPEAKING) {
            return
        }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                if (currentMode != mode) return@addUpdateListener
                val phase = animator.animatedValue as? Float ?: 0f
                applyGlowGradient(mode, phase, audioLevel = 0f)
            }
        }
        shimmerAnimator = anim
        anim.start()
    }

    private fun applyGlowGradient(mode: BarMode, phase: Float, audioLevel: Float) {
        val bar = glowBarView ?: return
        val colors = when (mode) {
            BarMode.LISTENING -> {
                if (audioLevel > 0.45f) {
                    intArrayOf(
                        Color.parseColor("#22D3EE"),
                        Color.parseColor("#60A5FA"),
                        Color.parseColor("#A78BFA")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#06B6D4"),
                        Color.parseColor("#3B82F6"),
                        Color.parseColor("#8B5CF6")
                    )
                }
            }
            BarMode.PROCESSING -> {
                if (phase < 0.5f) {
                    intArrayOf(
                        Color.parseColor("#F59E0B"),
                        Color.parseColor("#818CF8"),
                        Color.parseColor("#6366F1")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#6366F1"),
                        Color.parseColor("#F59E0B"),
                        Color.parseColor("#818CF8")
                    )
                }
            }
            BarMode.SPEAKING -> {
                if (phase < 0.5f) {
                    intArrayOf(
                        Color.parseColor("#14B8A6"),
                        Color.parseColor("#2DD4BF"),
                        Color.parseColor("#38BDF8")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#38BDF8"),
                        Color.parseColor("#2DD4BF"),
                        Color.parseColor("#14B8A6")
                    )
                }
            }
            BarMode.PRIVACY_NOTICE -> intArrayOf(
                Color.parseColor("#F59E0B"),
                Color.parseColor("#EF4444"),
                Color.parseColor("#F59E0B")
            )
            BarMode.HIDDEN -> intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        bar.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors)
    }

    private fun cancelAutoDismiss() {
        mainHandler.removeCallbacks(autoDismissRunnable)
    }

    private fun fadeOutAndRemove() {
        val root = rootContainer ?: return
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        currentMode = BarMode.HIDDEN
        root.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                if (currentMode == BarMode.HIDDEN) {
                    removeWindow()
                }
            }
            .start()
    }

    private fun removeWindow() {
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        currentMode = BarMode.HIDDEN
        val root = rootContainer ?: return
        try {
            windowManager?.removeView(root)
        } catch (e: Exception) {
            Log.w(TAG, "Failed removing AssistantBarOverlay window: ${e.message}")
        } finally {
            windowParams = null
            rootContainer = null
            cardContainer = null
            contentRowView = null
            glowBarView = null
            transcriptView = null
            statusView = null
            stopButtonView = null
            windowManager = null
        }
    }
}
