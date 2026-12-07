package com.voiceagent.app.accessibility

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.utils.FileLogger
import com.voiceagent.app.voice.AssistantBarOverlay
import com.voiceagent.app.voice.FloatingOverlayService
import com.voiceagent.app.voice.NumberOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Core Android AccessibilityService providing 0ms pre-parsed UI snapshots and UI action execution.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val uiTreeParser = UiTreeParser()
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val cachedCompactUi = AtomicReference("")
    private val cachedPackageName = AtomicReference("")
    private val cachedTimestampMs = AtomicLong(0L)
    private var debounceJob: Job? = null

    val actionExecutor: ActionExecutor by lazy {
        ActionExecutor(service = this, treeParser = uiTreeParser)
    }

    @Volatile
    var lastUiChangeTimestamp: Long = 0L
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastUiChangeTimestamp = SystemClock.elapsedRealtime()
        Log.i(TAG, "AgentAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = SystemClock.elapsedRealtime()
        lastUiChangeTimestamp = now

        val eventType = event?.eventType ?: return
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        debounceJob?.cancel()
        debounceJob = cacheScope.launch {
            delay(CACHE_DEBOUNCE_MS)
            refreshLiveCache()
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AgentAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearAllCaches()
        NumberOverlayManager.hideNumbers()
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "AgentAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearAllCaches()
        cacheScope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Returns the foreground window root node, falling back to active/focused application windows
     * during transient activity transitions when [rootInActiveWindow] is briefly null.
     */
    fun getActiveRootSafe(): AccessibilityNodeInfo? {
        return try {
            rootInActiveWindow ?: windows
                ?.firstOrNull { window ->
                    window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        (window.isActive || window.isFocused) &&
                        window.root != null
                }
                ?.root
                ?: windows?.firstOrNull { window ->
                    window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.root != null
                }?.root
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read active root window", e)
            null
        }
    }

    /**
     * Returns the foreground window package name, or null if unavailable.
     */
    fun getForegroundPackage(): String? {
        return try {
            getActiveRootSafe()?.packageName?.toString()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read foreground package", e)
            null
        }
    }

    /**
     * Returns true if the foreground app is a blocked financial, UPI, or password-manager screen.
     */
    fun isBlockedScreen(): Boolean = SafetyGuard.isBlockedPackage(getForegroundPackage())

    /**
     * Returns the pre-parsed compact UI immediately (0ms) when fresher than 1500ms
     * and still on the same unblocked package; otherwise performs a fresh compact parse.
     */
    fun getFastScreenSnapshot(): String {
        if (isBlockedScreen()) {
            clearLiveSnapshot()
            uiTreeParser.clear()
            return ""
        }

        val snapshot = cachedCompactUi.get()
        val ageMs = SystemClock.elapsedRealtime() - cachedTimestampMs.get()
        val currentPkg = getForegroundPackage().orEmpty()
        if (snapshot.isNotEmpty() && ageMs in 0 until CACHE_FRESH_TTL_MS && cachedPackageName.get() == currentPkg) {
            return snapshot
        }

        return captureCompactScreen()
    }

    /**
     * Captures the currently active window UI hierarchy in ultra-compact `id|type|text|desc` format.
     * Refuses to scrape if the active package is blocked by [SafetyGuard].
     */
    fun captureCompactScreen(): String {
        return try {
            val root = getActiveRootSafe()
            if (root == null) {
                uiTreeParser.clear()
                clearLiveSnapshot()
                Log.w(TAG, "captureCompactScreen: rootInActiveWindow is null")
                ""
            } else {
                val pkg = root.packageName?.toString().orEmpty()
                if (SafetyGuard.isBlockedPackage(pkg)) {
                    uiTreeParser.clear()
                    clearLiveSnapshot()
                    Log.w(TAG, "captureCompactScreen blocked for sensitive package: $pkg")
                    ""
                } else {
                    val compact = uiTreeParser.parseCompact(root)
                    cachedCompactUi.set(compact)
                    cachedPackageName.set(pkg)
                    cachedTimestampMs.set(SystemClock.elapsedRealtime())
                    compact
                }
            }
        } catch (e: Exception) {
            uiTreeParser.clear()
            clearLiveSnapshot()
            Log.e(TAG, "captureCompactScreen failed", e)
            ""
        }
    }

    /**
     * Captures the currently active window UI hierarchy as a compact JSON array string.
     * Refuses to scrape if the active package is blocked by [SafetyGuard].
     */
    fun captureScreenJson(): String {
        return try {
            val root = getActiveRootSafe()
            if (root == null) {
                uiTreeParser.clear()
                Log.w(TAG, "captureScreenJson: rootInActiveWindow is null")
                "[]"
            } else if (SafetyGuard.isBlockedPackage(root.packageName?.toString())) {
                uiTreeParser.clear()
                clearLiveSnapshot()
                Log.w(TAG, "captureScreenJson blocked for sensitive package: ${root.packageName}")
                "[]"
            } else {
                uiTreeParser.parse(root)
            }
        } catch (e: Exception) {
            uiTreeParser.clear()
            Log.e(TAG, "captureScreenJson failed", e)
            "[]"
        }
    }

    /**
     * Executes [block] via [ActionExecutor] inside a safe wrapper.
     */
    fun executeAction(block: ActionExecutor.() -> Boolean): Boolean {
        return try {
            actionExecutor.block()
        } catch (e: Exception) {
            Log.e(TAG, "executeAction failed", e)
            false
        }
    }

    /**
     * Structured result of [captureScreenshotForShare] covering direct URI capture and
     * Android's system screenshot overlay Share fallback.
     */
    sealed class ScreenshotCaptureOutcome {
        data class UriReady(val uri: Uri) : ScreenshotCaptureOutcome()
        object SystemShareOverlayClicked : ScreenshotCaptureOutcome()
        object Blocked : ScreenshotCaptureOutcome()
        object Failed : ScreenshotCaptureOutcome()
    }

    /**
     * Captures the current screen cleanly (excluding banking/UPI screens and hiding assistant overlays)
     * and returns a FileProvider or MediaStore [Uri] ready for `Intent.ACTION_SEND`, or `null` on failure.
     */
    suspend fun captureScreenshotUri(context: Context): Uri? {
        return when (val outcome = captureScreenshotForShare(context)) {
            is ScreenshotCaptureOutcome.UriReady -> outcome.uri
            else -> null
        }
    }

    /**
     * Captures the current screen for sharing using:
     * 1) API 30+ `AccessibilityService.takeScreenshot()` -> local cache FileProvider URI
     * 2) `GLOBAL_ACTION_TAKE_SCREENSHOT` -> seconds-based MediaStore polling (`IS_PENDING = 0`)
     * 3) Live Accessibility tree check for Android's `"Share"` / `"Share screenshot"` overlay button.
     */
    suspend fun captureScreenshotForShare(context: Context): ScreenshotCaptureOutcome {
        if (isBlockedScreen()) {
            Log.w(TAG, "captureScreenshotForShare refused on blocked banking/password screen")
            return ScreenshotCaptureOutcome.Blocked
        }

        val appCtx = context.applicationContext
        AssistantBarOverlay.setTemporarilyHidden(true)
        FloatingOverlayService.setTemporarilyHidden(true)
        try {
            delay(OVERLAY_HIDE_SETTLE_MS)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val api30Uri = captureViaTakeScreenshotApi30(appCtx)
                if (api30Uri != null) {
                    return ScreenshotCaptureOutcome.UriReady(api30Uri)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val captureStartTimeMs = System.currentTimeMillis()
                val triggered = try {
                    performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                } catch (e: Exception) {
                    Log.e(TAG, "GLOBAL_ACTION_TAKE_SCREENSHOT failed", e)
                    false
                }
                if (triggered) {
                    return pollMediaStoreOrClickSystemShare(appCtx, captureStartTimeMs)
                }
            }
            return ScreenshotCaptureOutcome.Failed
        } finally {
            FloatingOverlayService.setTemporarilyHidden(false)
            AssistantBarOverlay.setTemporarilyHidden(false)
        }
    }

    private suspend fun pollMediaStoreOrClickSystemShare(
        context: Context,
        captureStartTimeMs: Long
    ): ScreenshotCaptureOutcome {
        val hasPermission = hasMediaImagesPermission(context)
        delay(SYSTEM_SHARE_OVERLAY_WAIT_MS)

        var elapsedMs = SYSTEM_SHARE_OVERLAY_WAIT_MS
        while (elapsedMs <= MEDIASTORE_POLL_TIMEOUT_MS) {
            val uri = withContext(Dispatchers.IO) {
                queryRecentMediaStoreScreenshot(context, captureStartTimeMs, hasPermission)
            }
            if (uri != null) {
                return ScreenshotCaptureOutcome.UriReady(uri)
            }

            // If media read permission isn't granted, MediaStore won't reveal SystemUI screenshots;
            // tap the live system screenshot "Share" / "Share screenshot" button while still visible.
            if (!hasPermission && clickSystemScreenshotShareButton()) {
                return ScreenshotCaptureOutcome.SystemShareOverlayClicked
            }

            delay(MEDIASTORE_POLL_INTERVAL_MS)
            elapsedMs += MEDIASTORE_POLL_INTERVAL_MS
        }

        val finalUri = withContext(Dispatchers.IO) {
            queryRecentMediaStoreScreenshot(context, captureStartTimeMs, hasPermission)
        }
        if (finalUri != null) {
            return ScreenshotCaptureOutcome.UriReady(finalUri)
        }
        if (clickSystemScreenshotShareButton()) {
            return ScreenshotCaptureOutcome.SystemShareOverlayClicked
        }
        return ScreenshotCaptureOutcome.Failed
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureViaTakeScreenshotApi30(context: Context): Uri? {
        val result = suspendCancellableCoroutine<ScreenshotResult?> { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            if (cont.isActive) cont.resume(screenshot)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed with errorCode=$errorCode; falling back to MediaStore")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: SecurityException) {
                val hint = "Accessibility capability cache stale: toggle Accessibility OFF/ON once to enable fast takeScreenshot()"
                Log.w(TAG, hint, e)
                FileLogger.w(TAG, hint)
                if (cont.isActive) cont.resume(null)
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot threw exception", e)
                if (cont.isActive) cont.resume(null)
            }
        } ?: return null

        return withContext(Dispatchers.IO) {
            val buffer = result.hardwareBuffer
            var hardwareBitmap: Bitmap? = null
            var softwareBitmap: Bitmap? = null
            try {
                hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    ?: return@withContext null
                softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: return@withContext null

                val dir = File(context.cacheDir, SHARED_SCREENSHOTS_DIR)
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                cleanupOldScreenshots(dir)
                val outFile = File(dir, "screenshot_${System.currentTimeMillis()}.png")
                FileOutputStream(outFile).use { out ->
                    softwareBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    outFile
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed saving Accessibility screenshot bitmap", e)
                null
            } finally {
                try {
                    buffer.close()
                } catch (_: Exception) {
                }
                hardwareBitmap?.recycle()
                softwareBitmap?.recycle()
            }
        }
    }

    private fun cleanupOldScreenshots(dir: File) {
        val cutoffMs = System.currentTimeMillis() - SCREENSHOT_RETENTION_MS
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.lastModified() < cutoffMs) {
                file.delete()
            }
        }
    }

    private fun queryRecentMediaStoreScreenshot(
        context: Context,
        captureStartTimeMs: Long,
        hasPermission: Boolean
    ): Uri? {
        val spec = buildMediaStoreScreenshotQuerySpec(
            captureStartTimeMs = captureStartTimeMs,
            sdkInt = Build.VERSION.SDK_INT
        )
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED
        )

        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                spec.selection,
                spec.selectionArgs,
                spec.sortOrder
            )?.use { cursor ->
                val rowCount = cursor.count
                FileLogger.d(
                    TAG,
                    "MediaStore screenshot poll: rows=$rowCount minEpochSec=${spec.minEpochSec} mediaPermission=$hasPermission"
                )
                val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                if (idIdx >= 0 && cursor.moveToFirst()) {
                    val id = cursor.getLong(idIdx)
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed querying MediaStore for recent screenshot (mediaPermission=$hasPermission)", e)
            null
        }
    }

    /**
     * Checks all active system and app windows for Android's floating screenshot overlay button
     * labeled `"Share"` or `"Share screenshot"` and taps it when found.
     */
    internal fun clickSystemScreenshotShareButton(): Boolean {
        return try {
            val candidateRoots = buildList {
                windows?.forEach { window ->
                    if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@forEach
                    val r = window.root ?: return@forEach
                    val pkg = r.packageName?.toString().orEmpty()
                    if (pkg != packageName && !SafetyGuard.isBlockedPackage(pkg)) {
                        add(r)
                    }
                }
                rootInActiveWindow?.let { activeRoot ->
                    val pkg = activeRoot.packageName?.toString().orEmpty()
                    if (pkg != packageName && !SafetyGuard.isBlockedPackage(pkg)) {
                        add(activeRoot)
                    }
                }
            }

            for (root in candidateRoots) {
                val shareNode = findSystemShareButtonNode(root, depth = 0) ?: continue
                val clickable = findClickableAncestorOrSelf(shareNode) ?: shareNode
                if (clickable.isEnabled && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    FileLogger.i(TAG, "Tapped system screenshot overlay button: '${shareNode.text ?: shareNode.contentDescription}'")
                    invalidateUiCache()
                    return true
                }
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed checking system screenshot Share overlay", e)
            false
        }
    }

    private fun findSystemShareButtonNode(
        node: AccessibilityNodeInfo?,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 18) return null
        if (node.isVisibleToUser) {
            val labelText = node.text?.toString()?.trim().orEmpty()
            val labelDesc = node.contentDescription?.toString()?.trim().orEmpty()
            if (isSystemScreenshotShareLabel(labelText) || isSystemScreenshotShareLabel(labelDesc)) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val found = findSystemShareButtonNode(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findClickableAncestorOrSelf(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        var steps = 0
        while (current != null && steps < 5) {
            if (current.isClickable && current.isEnabled) {
                return current
            }
            current = current.parent
            steps++
        }
        return null
    }

    private fun refreshLiveCache() {
        try {
            val root = getActiveRootSafe()
            if (root == null) {
                clearLiveSnapshot()
                return
            }
            val pkg = root.packageName?.toString().orEmpty()
            if (SafetyGuard.isBlockedPackage(pkg)) {
                clearLiveSnapshot()
                uiTreeParser.clear()
                return
            }
            val compact = uiTreeParser.parseCompact(root)
            cachedCompactUi.set(compact)
            cachedPackageName.set(pkg)
            cachedTimestampMs.set(SystemClock.elapsedRealtime())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Background UI cache refresh skipped: ${e.message}")
        }
    }

    /**
     * Clears the pre-parsed live UI cache immediately (call after state-changing UI actions).
     */
    fun invalidateUiCache() {
        debounceJob?.cancel()
        debounceJob = null
        clearLiveSnapshot()
    }

    private fun clearLiveSnapshot() {
        cachedCompactUi.set("")
        cachedPackageName.set("")
        cachedTimestampMs.set(0L)
    }

    private fun clearAllCaches() {
        debounceJob?.cancel()
        debounceJob = null
        clearLiveSnapshot()
        uiTreeParser.clear()
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val CACHE_DEBOUNCE_MS = 120L
        private const val CACHE_FRESH_TTL_MS = 500L
        private const val OVERLAY_HIDE_SETTLE_MS = 150L
        private const val SYSTEM_SHARE_OVERLAY_WAIT_MS = 700L
        private const val MEDIASTORE_POLL_INTERVAL_MS = 300L
        private const val MEDIASTORE_POLL_TIMEOUT_MS = 3500L
        private const val SCREENSHOT_LOOKBACK_SECONDS = 5L
        private const val SCREENSHOT_RETENTION_MS = 10 * 60_000L
        private const val SHARED_SCREENSHOTS_DIR = "shared_screenshots"

        data class MediaStoreScreenshotQuerySpec(
            val minEpochSec: Long,
            val selection: String,
            val selectionArgs: Array<String>,
            val sortOrder: String
        )

        /**
         * Builds the seconds-based [MediaStore] screenshot query (checking both `DATE_ADDED` and
         * `DATE_MODIFIED`, and excluding `IS_PENDING != 0` writes on API 29+).
         */
        fun buildMediaStoreScreenshotQuerySpec(
            captureStartTimeMs: Long,
            sdkInt: Int = Build.VERSION.SDK_INT
        ): MediaStoreScreenshotQuerySpec {
            val minEpochSec = (captureStartTimeMs / 1000L) - SCREENSHOT_LOOKBACK_SECONDS
            val dateClause = "(${MediaStore.Images.Media.DATE_ADDED} >= ? OR ${MediaStore.Images.Media.DATE_MODIFIED} >= ?)"
            val selection = if (sdkInt >= Build.VERSION_CODES.Q) {
                "$dateClause AND ${MediaStore.Images.Media.IS_PENDING} = 0"
            } else {
                dateClause
            }
            val minSecStr = minEpochSec.toString()
            return MediaStoreScreenshotQuerySpec(
                minEpochSec = minEpochSec,
                selection = selection,
                selectionArgs = arrayOf(minSecStr, minSecStr),
                sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )
        }

        /**
         * Returns true when a node label matches Android's system screenshot overlay Share action.
         */
        fun isSystemScreenshotShareLabel(rawLabel: String): Boolean {
            val normalized = rawLabel.trim()
                .lowercase()
                .replace(Regex("\\s+"), " ")
            return normalized == "share" || normalized == "share screenshot"
        }

        /**
         * Returns true when the runtime media/storage permission needed to query [MediaStore]
         * screenshots is granted.
         */
        fun hasMediaImagesPermission(context: Context): Boolean {
            val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set
    }
}
