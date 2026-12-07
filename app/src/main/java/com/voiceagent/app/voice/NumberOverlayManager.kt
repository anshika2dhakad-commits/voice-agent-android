package com.voiceagent.app.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.safety.SafetyGuard
import java.util.concurrent.ConcurrentHashMap

/**
 * Represents a numbered clickable/long-clickable/editable UI target captured for voice selection.
 */
data class NumberedTarget(
    val id: Int,
    val rect: Rect,
    val label: String
)

/**
 * Draws Google Voice Access-style numbered circular badges over live interactive screen elements
 * using a non-blocking, touch-passthrough [WindowManager] overlay.
 */
object NumberOverlayManager {

    private const val TAG = "VoiceAgent"
    private const val MAX_OVERLAY_BADGES = 60
    private const val MAX_TRAVERSAL_DEPTH = 30

    private val mainHandler = Handler(Looper.getMainLooper())
    private val targets = ConcurrentHashMap<Int, NumberedTarget>()

    @Volatile
    private var activeOverlayView: NumberBadgesOverlayView? = null

    @Volatile
    private var activeWindowManager: WindowManager? = null

    /**
     * Scans the live accessibility tree, displays numbered badges over interactive elements,
     * and returns the count of numbered targets (0 on blocked screens, missing permission, or failure).
     */
    fun showNumbers(): Int {
        val service = AgentAccessibilityService.instance ?: run {
            Log.w(TAG, "showNumbers: AgentAccessibilityService is unavailable")
            return 0
        }
        return showNumbers(service)
    }

    /**
     * Scans [service]'s active window, shows numbered badges over visible interactive targets,
     * and returns the count shown.
     */
    fun showNumbers(service: AgentAccessibilityService): Int {
        if (!Settings.canDrawOverlays(service)) {
            Log.w(TAG, "showNumbers: SYSTEM_ALERT_WINDOW permission not granted")
            hideNumbers()
            return 0
        }

        val root = service.getActiveRootSafe()
        val packageName = root?.packageName?.toString()
        if (root == null || SafetyGuard.isBlockedPackage(packageName) || service.isBlockedScreen()) {
            Log.w(TAG, "showNumbers skipped (null root or blocked package: $packageName)")
            hideNumbers()
            return 0
        }

        val metrics = service.resources.displayMetrics
        val screenRect = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val collected = mutableListOf<NumberedTarget>()
        val seenCenters = HashSet<Long>()

        try {
            collectInteractiveTargets(
                node = root,
                depth = 0,
                screenRect = screenRect,
                seenCenters = seenCenters,
                out = collected
            )
        } catch (e: Exception) {
            Log.e(TAG, "showNumbers: failed to traverse UI tree", e)
            hideNumbers()
            return 0
        }

        targets.clear()
        if (collected.isEmpty()) {
            removeOverlayViewOnly()
            return 0
        }

        for (target in collected) {
            targets[target.id] = target
        }

        val snapshot = collected.toList()
        val appContext = service.applicationContext ?: service
        runOnMainThread {
            attachOrUpdateOverlay(appContext, snapshot)
        }
        Log.i(TAG, "showNumbers: displaying ${snapshot.size} numbered targets")
        return snapshot.size
    }

    /**
     * Removes the numbered badges overlay and clears the active target map.
     */
    fun hideNumbers() {
        targets.clear()
        removeOverlayViewOnly()
    }

    /**
     * Returns the numbered target matching [number], or null if not active.
     */
    fun getTarget(number: Int): NumberedTarget? = targets[number]

    /**
     * Returns true when numbered targets are currently active on screen.
     */
    fun isShowing(): Boolean = targets.isNotEmpty() || activeOverlayView != null

    /**
     * Alias for [isShowing] indicating numbered badges are currently visible on screen.
     */
    fun isVisible(): Boolean = isShowing()

    private fun collectInteractiveTargets(
        node: AccessibilityNodeInfo?,
        depth: Int,
        screenRect: Rect,
        seenCenters: MutableSet<Long>,
        out: MutableList<NumberedTarget>
    ) {
        if (node == null || depth > MAX_TRAVERSAL_DEPTH || out.size >= MAX_OVERLAY_BADGES) {
            return
        }
        if (!node.isVisibleToUser) {
            return
        }

        val isTargetable = node.isClickable || node.isLongClickable || node.isEditable
        if (isTargetable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty &&
                rect.width() >= 12 &&
                rect.height() >= 12 &&
                Rect.intersects(screenRect, rect)
            ) {
                // Bucket nearby centers (within 8px) so nested wrapper views don't stack duplicate badges.
                val bucketKey = ((rect.centerX() / 8).toLong() shl 20) or (rect.centerY() / 8).toLong()
                if (seenCenters.add(bucketKey)) {
                    val label = extractReadableLabel(node, depth = 0)
                    val id = out.size + 1
                    out.add(NumberedTarget(id = id, rect = rect, label = label))
                }
            }
        }

        for (i in 0 until node.childCount) {
            if (out.size >= MAX_OVERLAY_BADGES) {
                break
            }
            val child = node.getChild(i) ?: continue
            collectInteractiveTargets(child, depth + 1, screenRect, seenCenters, out)
        }
    }

    private fun extractReadableLabel(node: AccessibilityNodeInfo, depth: Int): String {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) return text
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc
        val hint = node.hintText?.toString()?.trim().orEmpty()
        if (hint.isNotEmpty()) return hint
        if (depth >= 2) return ""

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childLabel = extractReadableLabel(child, depth + 1)
            if (childLabel.isNotEmpty()) {
                return childLabel
            }
        }
        return ""
    }

    private fun attachOrUpdateOverlay(context: Context, items: List<NumberedTarget>) {
        try {
            val existingView = activeOverlayView
            if (existingView != null && existingView.isAttachedToWindow) {
                existingView.updateTargets(items)
                return
            }

            val wm = (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return
            val overlayView = NumberBadgesOverlayView(context).apply {
                updateTargets(items)
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            wm.addView(overlayView, params)
            activeWindowManager = wm
            activeOverlayView = overlayView
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach NumberOverlayManager view", e)
            activeOverlayView = null
            activeWindowManager = null
        }
    }

    private fun removeOverlayViewOnly() {
        runOnMainThread {
            val view = activeOverlayView ?: return@runOnMainThread
            val wm = activeWindowManager
            activeOverlayView = null
            activeWindowManager = null
            try {
                if (wm != null && view.isAttachedToWindow) {
                    wm.removeViewImmediate(view)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove NumberOverlayManager view", e)
            }
        }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Full-screen transparent overlay view that draws numbered high-contrast badges over targets.
     */
    private class NumberBadgesOverlayView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val badgeRadiusPx = 12f * density
        private val borderWidthPx = 1.5f * density
        private val locationOnScreen = IntArray(2)

        private val circleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(232, 21, 101, 192) // High-contrast Cobalt Blue
            style = Paint.Style.FILL
        }
        private val circleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = borderWidthPx
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 11.5f * density
            isFakeBoldText = true
        }
        private val targetBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 21, 101, 192)
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }

        private var items: List<NumberedTarget> = emptyList()

        fun updateTargets(newItems: List<NumberedTarget>) {
            items = newItems
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (items.isEmpty() || width <= 0 || height <= 0) {
                return
            }

            getLocationOnScreen(locationOnScreen)
            val offsetX = locationOnScreen[0].toFloat()
            val offsetY = locationOnScreen[1].toFloat()
            val fontMetrics = textPaint.fontMetrics
            val textVerticalOffset = -((fontMetrics.ascent + fontMetrics.descent) / 2f)

            for (item in items) {
                val left = item.rect.left - offsetX
                val top = item.rect.top - offsetY
                val right = item.rect.right - offsetX
                val bottom = item.rect.bottom - offsetY

                canvas.drawRect(left, top, right, bottom, targetBoxPaint)

                val cx = (left + badgeRadiusPx * 0.7f).coerceIn(
                    badgeRadiusPx + borderWidthPx,
                    width.toFloat() - badgeRadiusPx - borderWidthPx
                )
                val cy = (top + badgeRadiusPx * 0.7f).coerceIn(
                    badgeRadiusPx + borderWidthPx,
                    height.toFloat() - badgeRadiusPx - borderWidthPx
                )

                canvas.drawCircle(cx, cy, badgeRadiusPx, circleFillPaint)
                canvas.drawCircle(cx, cy, badgeRadiusPx, circleBorderPaint)
                canvas.drawText(item.id.toString(), cx, cy + textVerticalOffset, textPaint)
            }
        }
    }
}
