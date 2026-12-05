package com.voiceagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Executes UI and navigation actions on behalf of the accessibility service.
 */
class ActionExecutor(
    private val service: AgentAccessibilityService,
    private val treeParser: UiTreeParser
) {

    /**
     * Fuzzy-matches an installed launchable app by [appName] and starts its launcher activity.
     */
    fun openApp(appName: String): Boolean {
        val query = appName.trim().lowercase()
        if (query.isEmpty()) {
            Log.w(TAG, "openApp called with blank app name")
            return false
        }

        return try {
            val pm = service.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            val matchedPackage = findBestPackageMatch(pm, apps, query)
            if (matchedPackage == null) {
                Log.w(TAG, "No installed app matched '$appName'")
                return false
            }

            val launchIntent = pm.getLaunchIntentForPackage(matchedPackage)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchIntent == null) {
                Log.w(TAG, "No launch intent for package '$matchedPackage'")
                return false
            }

            service.startActivity(launchIntent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open app '$appName'", e)
            false
        }
    }

    /**
     * Clicks the node mapped to [id], walking up to the nearest clickable ancestor if needed.
     */
    fun clickById(id: Int): Boolean {
        val node = treeParser.getNode(id)
        if (node == null) {
            Log.w(TAG, "clickById: node $id not found in current tree")
            return false
        }

        return try {
            val target = findClickableTarget(node)
            if (target == null) {
                Log.w(TAG, "clickById: no clickable target for node $id")
                false
            } else {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to click node $id", e)
            false
        }
    }

    /**
     * Focuses the node mapped to [id] and sets its text to [text].
     */
    fun typeText(id: Int, text: String): Boolean {
        val node = treeParser.getNode(id)
        if (node == null) {
            Log.w(TAG, "typeText: node $id not found in current tree")
            return false
        }

        return try {
            val target = findEditableTarget(node) ?: node
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to type text into node $id", e)
            false
        }
    }

    /**
     * Scrolls the first visible scrollable container in [direction] ("down"/"forward" or "up"/"backward").
     */
    fun scroll(direction: String): Boolean {
        val root = service.rootInActiveWindow
        if (root == null) {
            Log.w(TAG, "scroll: rootInActiveWindow is null")
            return false
        }

        val action = when (direction.trim().lowercase()) {
            "up", "backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            "down", "forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else -> {
                Log.w(TAG, "scroll: unsupported direction '$direction'")
                return false
            }
        }

        return try {
            val scrollable = findFirstScrollable(root, depth = 0)
            if (scrollable == null) {
                Log.w(TAG, "scroll: no scrollable container found")
                false
            } else {
                scrollable.performAction(action)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to scroll '$direction'", e)
            false
        }
    }

    /**
     * Performs the system Back action.
     */
    fun pressBack(): Boolean {
        return try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to press back", e)
            false
        }
    }

    /**
     * Performs the system Home action.
     */
    fun pressHome(): Boolean {
        return try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to press home", e)
            false
        }
    }

    private fun findBestPackageMatch(
        pm: PackageManager,
        apps: List<android.content.pm.ResolveInfo>,
        query: String
    ): String? {
        var startsWithMatch: String? = null
        var containsMatch: String? = null
        var packageMatch: String? = null

        for (info in apps) {
            val packageName = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()

            if (label == query) {
                return packageName
            }
            if (startsWithMatch == null && label.startsWith(query)) {
                startsWithMatch = packageName
            }
            if (containsMatch == null && (label.contains(query) || query.contains(label) && label.isNotEmpty())) {
                containsMatch = packageName
            }
            if (packageMatch == null && packageName.lowercase().contains(query)) {
                packageMatch = packageName
            }
        }

        return startsWithMatch ?: containsMatch ?: packageMatch
    }

    private fun findClickableTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops <= MAX_PARENT_HOPS) {
            if (current.isClickable) {
                return current
            }
            current = current.parent
            hops++
        }
        return null
    }

    private fun findEditableTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableTarget(child)
            if (match != null) {
                return match
            }
        }
        return null
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH) {
            return null
        }
        if (node.isVisibleToUser && node.isScrollable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val match = findFirstScrollable(node.getChild(i), depth + 1)
            if (match != null) {
                return match
            }
        }
        return null
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val MAX_PARENT_HOPS = 6
        private const val MAX_SCROLL_SEARCH_DEPTH = 30
    }
}
