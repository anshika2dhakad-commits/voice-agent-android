package com.voiceagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Core Android AccessibilityService providing screen inspection and UI action execution.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val uiTreeParser = UiTreeParser()

    val actionExecutor: ActionExecutor by lazy {
        ActionExecutor(service = this, treeParser = uiTreeParser)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "AgentAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen parsing is triggered on demand via captureScreenJson() to avoid unnecessary work.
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
     * Captures the currently active window UI hierarchy as a compact JSON array string.
     */
    fun captureScreenJson(): String {
        return try {
            val root = rootInActiveWindow
            if (root == null) {
                uiTreeParser.clear()
                Log.w(TAG, "captureScreenJson: rootInActiveWindow is null")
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
