package com.voiceagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.voiceagent.app.safety.SafetyGuard

/**
 * Core Android AccessibilityService providing screen inspection and UI action execution.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val uiTreeParser = UiTreeParser()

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
        lastUiChangeTimestamp = SystemClock.elapsedRealtime()
    }

    override fun onInterrupt() {
        Log.w(TAG, "AgentAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        uiTreeParser.clear()
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "AgentAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        uiTreeParser.clear()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Returns the foreground window package name, or null if unavailable.
     */
    fun getForegroundPackage(): String? {
        return try {
            rootInActiveWindow?.packageName?.toString()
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
     * Captures the currently active window UI hierarchy in ultra-compact `id|type|text|desc` format.
     * Refuses to scrape if the active package is blocked by [SafetyGuard].
     */
    fun captureCompactScreen(): String {
        return try {
            val root = rootInActiveWindow
            if (root == null) {
                uiTreeParser.clear()
                Log.w(TAG, "captureCompactScreen: rootInActiveWindow is null")
                ""
            } else if (SafetyGuard.isBlockedPackage(root.packageName?.toString())) {
                uiTreeParser.clear()
                Log.w(TAG, "captureCompactScreen blocked for sensitive package: ${root.packageName}")
                ""
            } else {
                uiTreeParser.parseCompact(root)
            }
        } catch (e: Exception) {
            uiTreeParser.clear()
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
            val root = rootInActiveWindow
            if (root == null) {
                uiTreeParser.clear()
                Log.w(TAG, "captureScreenJson: rootInActiveWindow is null")
                "[]"
            } else if (SafetyGuard.isBlockedPackage(root.packageName?.toString())) {
                uiTreeParser.clear()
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

    companion object {
        private const val TAG = "VoiceAgent"

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set
    }
}
