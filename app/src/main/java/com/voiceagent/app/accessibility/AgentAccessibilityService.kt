package com.voiceagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.voice.NumberOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
     * Dispatches a UI action via [ActionExecutor] inside a safe wrapper.
     */
    fun executeAction(block: ActionExecutor.() -> Boolean): Boolean {
        return try {
            actionExecutor.block()
        } catch (e: Exception) {
            Log.e(TAG, "executeAction failed", e)
            false
        }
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

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set
    }
}
