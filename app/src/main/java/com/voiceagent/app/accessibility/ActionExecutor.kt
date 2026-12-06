package com.voiceagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.voiceagent.app.safety.SafetyGuard
import org.json.JSONArray

/**
 * Result of matching the longest installed app name at the beginning of a spoken command.
 */
data class AppPrefixMatch(
    val appName: String,
    val remainingCommand: String
)

/**
 * Executes UI and navigation actions on behalf of the accessibility service.
 */
class ActionExecutor(
    private val service: AgentAccessibilityService,
    private val treeParser: UiTreeParser
) {

    var lastClickFailureDetail: String = ""
        private set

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
            val apps = queryLauncherApps(pm)
            val matchedPackage = findBestPackageMatch(pm, apps, query)
            if (matchedPackage == null) {
                Log.w(TAG, "No installed app matched '$appName'")
                return false
            }
            launchPackage(pm, matchedPackage)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open app '$appName'", e)
            false
        }
    }

    /**
     * Finds the longest installed launchable app label matching the start of [rawTextAfterOpen],
     * launches that app, and returns the matched label plus any remaining command text.
     */
    fun openAppByPrefix(rawTextAfterOpen: String): AppPrefixMatch? {
        val trimmed = rawTextAfterOpen.trim()
        if (trimmed.isEmpty()) {
            return null
        }

        return try {
            val pm = service.packageManager
            val apps = queryLauncherApps(pm)

            var bestPackage: String? = null
            var bestLabel = ""
            var bestRemaining = ""

            for (info in apps) {
                val packageName = info.activityInfo?.packageName ?: continue
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.length < 2) continue

                val labelWords = label.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (labelWords.isEmpty()) continue

                val prefixRegex = Regex(
                    "^(" + labelWords.joinToString("\\s+") { Regex.escape(it) } + ")(?:(?:\\s*,\\s*|\\s+)(.*))?$",
                    RegexOption.IGNORE_CASE
                )
                val match = prefixRegex.matchEntire(trimmed) ?: continue
                if (label.length > bestLabel.length) {
                    bestPackage = packageName
                    bestLabel = label
                    bestRemaining = match.groupValues.getOrNull(2).orEmpty()
                }
            }

            val matchedPkg = bestPackage ?: return null
            if (!launchPackage(pm, matchedPkg)) {
                return null
            }

            val cleanedRemaining = bestRemaining
                .trim()
                .replaceFirst(LEADING_CONNECTOR_REGEX, "")
                .trim()

            AppPrefixMatch(appName = bestLabel, remainingCommand = cleanedRemaining)
        } catch (e: Exception) {
            Log.e(TAG, "Failed prefix app match for '$rawTextAfterOpen'", e)
            null
        }
    }

    /**
     * Opens Google Play Store search results for [appName].
     */
    fun openPlayStore(appName: String): Boolean {
        val query = appName.trim()
        if (query.isEmpty()) {
            Log.w(TAG, "openPlayStore called with blank app name")
            return false
        }

        return try {
            val uri = Uri.parse("https://play.google.com/store/search?q=${Uri.encode(query)}&c=apps")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.android.vending")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            service.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Play Store for '$appName'", e)
            false
        }
    }

    /**
     * Returns true if the active window belongs to [packageName].
     */
    fun isForegroundPackage(packageName: String): Boolean {
        return try {
            service.getActiveRootSafe()?.packageName?.toString() == packageName
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check foreground package", e)
            false
        }
    }

    /**
     * Returns a short visible label (text or contentDescription) for the cached node [id].
     */
    fun getNodeLabel(id: Int): String {
        val node = treeParser.getNode(id) ?: return ""
        return try {
            extractNodeLabel(node, depth = 0)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read label for node $id", e)
            ""
        }
    }

    /**
     * Returns the hint, contentDescription, or text of an input node [id].
     */
    fun getInputHintOrLabel(id: Int): String {
        val node = treeParser.getNode(id) ?: return ""
        return try {
            val hint = node.hintText?.toString()?.trim().orEmpty()
            if (hint.isNotEmpty()) hint else extractNodeLabel(node, depth = 0)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read input hint for node $id", e)
            ""
        }
    }

    /**
     * Refreshes the active UI tree and finds a node ID matching [targetLabel] by text or desc.
     */
    fun findNodeIdByLabel(targetLabel: String): Int? {
        val query = targetLabel.trim()
        if (query.isEmpty()) return null

        return try {
            val array = JSONArray(service.captureScreenJson())
            var containsMatchId: Int? = null
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                if (id <= 0) continue

                val text = obj.optString("text").trim()
                val desc = obj.optString("desc").trim()
                if (text.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true)) {
                    return id
                }
                if (containsMatchId == null && query.length >= 2 &&
                    (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true))
                ) {
                    containsMatchId = id
                }
            }
            containsMatchId
        } catch (e: Exception) {
            Log.e(TAG, "Failed to find node ID by label '$targetLabel'", e)
            null
        }
    }

    /**
     * Refreshes the active UI tree and finds an editable input node ID matching [targetLabel]
     * (or the first visible input node if [targetLabel] is empty).
     */
    fun findInputNodeIdByLabel(targetLabel: String): Int? {
        val query = targetLabel.trim()
        return try {
            val array = JSONArray(service.captureScreenJson())
            var firstInputId: Int? = null
            var containsInputId: Int? = null

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (obj.optString("type") != "input") continue
                val id = obj.optInt("id", -1)
                if (id <= 0) continue

                if (firstInputId == null) {
                    firstInputId = id
                }
                if (query.isEmpty()) {
                    return id
                }

                val hint = obj.optString("hint").trim()
                val text = obj.optString("text").trim()
                val desc = obj.optString("desc").trim()
                if (hint.equals(query, ignoreCase = true) ||
                    desc.equals(query, ignoreCase = true) ||
                    text.equals(query, ignoreCase = true)
                ) {
                    return id
                }
                if (containsInputId == null &&
                    (hint.contains(query, ignoreCase = true) ||
                        desc.contains(query, ignoreCase = true) ||
                        text.contains(query, ignoreCase = true))
                ) {
                    containsInputId = id
                }
            }
            containsInputId ?: firstInputId
        } catch (e: Exception) {
            Log.e(TAG, "Failed to find input node ID by label '$targetLabel'", e)
            null
        }
    }

    /**
     * Finds an enabled, visible button/node matching any exact case-insensitive label in [targets]
     * from the current window and clicks it.
     */
    fun clickEnabledButtonByText(targets: Set<String>): Boolean {
        val root = service.getActiveRootSafe() ?: return false
        val normalizedTargets = targets.map { it.trim().lowercase() }.toSet()
        return try {
            val match = findEnabledNodeByExactText(root, normalizedTargets, depth = 0) ?: return false
            val clickable = findClickableTarget(match) ?: return false
            if (!clickable.isEnabled) {
                return false
            }
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to click enabled button by text", e)
            false
        }
    }

    /**
     * Clicks the node mapped to [id] after grounding against [expectedLabel].
     * If node [id] does not match [expectedLabel], scans the fresh UI tree for the exact-word
     * match and auto-corrects before tapping (or fails safely with [lastClickFailureDetail]).
     */
    fun clickById(id: Int, expectedLabel: String? = null): Boolean {
        lastClickFailureDetail = ""
        val cleanExpected = expectedLabel?.trim().orEmpty()
        val node = treeParser.getNode(id)

        if (node == null) {
            if (cleanExpected.isNotEmpty()) {
                val freshMatch = findFreshMatchForLabel(cleanExpected)
                if (freshMatch != null) {
                    Log.i(
                        TAG,
                        "Click auto-corrected: requested #$id but tapped verified match for '$cleanExpected'"
                    )
                    return performClickOrCoordinateTap(freshMatch, id)
                }
                lastClickFailureDetail =
                    "Target '$cleanExpected' not found on current screen (node #$id was '<unavailable>'). Use Search or scroll."
                Log.w(TAG, lastClickFailureDetail)
                return false
            }
            Log.w(TAG, "clickById: node $id not found in current tree")
            return false
        }

        return try {
            if (cleanExpected.isNotEmpty() && !nodeMatchesExpectedLabel(node, cleanExpected)) {
                val actualText = describeNodeActualText(node)
                val freshMatch = findFreshMatchForLabel(cleanExpected)
                if (freshMatch != null) {
                    Log.i(
                        TAG,
                        "Click auto-corrected: requested #$id but tapped verified match for '$cleanExpected'"
                    )
                    return performClickOrCoordinateTap(freshMatch, id)
                }
                lastClickFailureDetail =
                    "Target '$cleanExpected' not found on current screen (node #$id was '$actualText'). Use Search or scroll."
                Log.w(TAG, lastClickFailureDetail)
                return false
            }

            performClickOrCoordinateTap(node, id)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to click node $id", e)
            false
        }
    }

    private fun performClickOrCoordinateTap(node: AccessibilityNodeInfo, id: Int): Boolean {
        val target = findClickableTarget(node) ?: findClickableDescendant(node, depth = 0)
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        Log.w(TAG, "clickById: ACTION_CLICK failed/unavailable for node $id; trying coordinate tap")
        return performCoordinateTapFallback(node, id)
    }

    private fun nodeMatchesExpectedLabel(node: AccessibilityNodeInfo, expected: String): Boolean {
        val candidates = mutableListOf<String>()
        collectDirectAndChildTexts(node, depth = 0, maxDepth = 2, out = candidates)
        val parent = node.parent
        if (parent != null) {
            parent.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
            parent.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                candidates.add(it)
            }
        }
        return candidates.any { candidate -> matchesWholePhrase(candidate, expected) }
    }

    private fun describeNodeActualText(node: AccessibilityNodeInfo): String {
        val texts = mutableListOf<String>()
        collectDirectAndChildTexts(node, depth = 0, maxDepth = 2, out = texts)
        return texts.firstOrNull { it.isNotBlank() }?.take(60) ?: "<empty>"
    }

    private fun collectDirectAndChildTexts(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int,
        out: MutableList<String>
    ) {
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        if (depth >= maxDepth) return
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectDirectAndChildTexts(child, depth + 1, maxDepth, out)
        }
    }

    private fun findFreshMatchForLabel(expected: String): AccessibilityNodeInfo? {
        val root = service.getActiveRootSafe() ?: return null
        var wordMatch: AccessibilityNodeInfo? = null

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH) return null
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (text.equals(expected, ignoreCase = true) || desc.equals(expected, ignoreCase = true)) {
                    return node
                }
                if (wordMatch == null &&
                    (matchesWholePhrase(text, expected) || matchesWholePhrase(desc, expected))
                ) {
                    wordMatch = node
                }
            }
            for (i in 0 until node.childCount) {
                val exact = search(node.getChild(i), depth + 1)
                if (exact != null) return exact
            }
            return null
        }

        return search(root, depth = 0) ?: wordMatch
    }

    private fun matchesWholePhrase(candidate: String, expected: String): Boolean {
        val cleanCandidate = candidate.trim()
        val cleanExpected = expected.trim()
        if (cleanCandidate.isEmpty() || cleanExpected.isEmpty()) return false
        if (cleanCandidate.equals(cleanExpected, ignoreCase = true)) return true
        val regex = Regex(
            "(?<![A-Za-z0-9])${Regex.escape(cleanExpected)}(?![A-Za-z0-9])",
            RegexOption.IGNORE_CASE
        )
        return regex.containsMatchIn(cleanCandidate)
    }

    private fun performCoordinateTapFallback(node: AccessibilityNodeInfo, id: Int): Boolean {
        return try {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty || rect.centerX() < 0 || rect.centerY() < 0) {
                Log.w(TAG, "Coordinate tap fallback skipped for node $id: empty bounds $rect")
                return false
            }

            val tapX = rect.centerX().toFloat()
            val tapY = rect.centerY().toFloat()
            val path = Path().apply { moveTo(tapX, tapY) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_GESTURE_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(TAG, "Coordinate tap fallback for node $id at (${tapX.toInt()},${tapY.toInt()}) -> dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "Coordinate tap fallback failed for node $id", e)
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
     * Swipes horizontally across the vertical midpoint of the screen (`"left"` or `"right"`).
     */
    fun swipeHorizontal(direction: String): Boolean {
        return try {
            val metrics = service.resources.displayMetrics
            val width = metrics.widthPixels.toFloat()
            val height = metrics.heightPixels.toFloat()
            if (width <= 0f || height <= 0f) {
                Log.w(TAG, "swipeHorizontal: invalid screen metrics ${metrics.widthPixels}x${metrics.heightPixels}")
                return false
            }

            val midY = height * 0.5f
            val (startX, endX) = when (direction.trim().lowercase()) {
                "left" -> (width * 0.80f) to (width * 0.20f)
                "right" -> (width * 0.20f) to (width * 0.80f)
                else -> {
                    Log.w(TAG, "swipeHorizontal: unsupported direction '$direction'")
                    return false
                }
            }

            val path = Path().apply {
                moveTo(startX, midY)
                lineTo(endX, midY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, SWIPE_GESTURE_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(TAG, "swipeHorizontal($direction): (${startX.toInt()} -> ${endX.toInt()}, y=${midY.toInt()}) -> dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "swipeHorizontal('$direction') failed", e)
            false
        }
    }

    /**
     * Scrolls the first visible scrollable container in [direction] ("down"/"forward" or "up"/"backward").
     */
    fun scroll(direction: String): Boolean {
        val root = service.getActiveRootSafe()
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
    fun pressBack(): Boolean = performGlobal(AccessibilityService.GLOBAL_ACTION_BACK, "back")

    /**
     * Performs the system Home action.
     */
    fun pressHome(): Boolean = performGlobal(AccessibilityService.GLOBAL_ACTION_HOME, "home")

    /**
     * Opens the system Recent Apps overview.
     */
    fun openRecents(): Boolean = performGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents")

    /**
     * Expands the system Notifications shade.
     */
    fun openNotifications(): Boolean =
        performGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "notifications")

    /**
     * Expands the system Quick Settings panel.
     */
    fun openQuickSettings(): Boolean =
        performGlobal(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "quick_settings")

    /**
     * Captures a system screenshot on Android 9+ (API 28+).
     */
    fun takeScreenshot(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Log.w(TAG, "takeScreenshot requires Android 9 (API 28)+")
            return false
        }
        return performGlobal(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "take_screenshot")
    }

    /**
     * Locks the device screen on Android 9+ (API 28+).
     */
    fun lockScreen(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Log.w(TAG, "lockScreen requires Android 9 (API 28)+")
            return false
        }
        return performGlobal(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "lock_screen")
    }

    /**
     * Clears text in the currently focused editable field or the first visible input field.
     */
    fun clearFocusedOrFirstInputText(): Boolean {
        val root = service.getActiveRootSafe() ?: return false
        if (SafetyGuard.isBlockedPackage(root.packageName?.toString())) {
            Log.w(TAG, "clearFocusedOrFirstInputText blocked on sensitive package: ${root.packageName}")
            return false
        }

        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { it.isVisibleToUser && it.isEditable }
            val target = focused ?: findEditableTarget(root) ?: return false
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear input text", e)
            false
        }
    }

    private fun performGlobal(action: Int, label: String): Boolean {
        return try {
            service.performGlobalAction(action)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to perform global action '$label'", e)
            false
        }
    }

    private fun queryLauncherApps(pm: PackageManager): List<android.content.pm.ResolveInfo> {
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        return pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
    }

    private fun launchPackage(pm: PackageManager, packageName: String): Boolean {
        val launchIntent = pm.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent == null) {
            Log.w(TAG, "No launch intent for package '$packageName'")
            return false
        }
        service.startActivity(launchIntent)
        return true
    }

    private fun findBestPackageMatch(
        pm: PackageManager,
        apps: List<android.content.pm.ResolveInfo>,
        query: String
    ): String? {
        var startsWithMatch: String? = null
        var containsMatch: String? = null

        for (info in apps) {
            val packageName = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()
            if (label.isEmpty()) continue

            if (label == query) {
                return packageName
            }
            if (startsWithMatch == null && label.startsWith(query)) {
                startsWithMatch = packageName
            }
            if (containsMatch == null && label.contains(query)) {
                containsMatch = packageName
            }
        }

        return startsWithMatch ?: containsMatch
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

    private fun findClickableDescendant(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 2) return null
        if (node.isVisibleToUser && node.isClickable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findClickableDescendant(child, depth + 1)
            if (match != null) {
                return match
            }
        }
        return null
    }

    private fun findEditableTarget(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_SCROLL_SEARCH_DEPTH) {
            return null
        }
        if (node.isVisibleToUser && node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableTarget(child, depth + 1)
            if (match != null) {
                return match
            }
        }
        return null
    }

    private fun extractNodeLabel(node: AccessibilityNodeInfo, depth: Int): String {
        val direct = node.text?.toString()?.trim().orEmpty()
            .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
        if (direct.isNotEmpty() || depth >= 2) {
            return direct
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childLabel = extractNodeLabel(child, depth + 1)
            if (childLabel.isNotEmpty()) {
                return childLabel
            }
        }
        return ""
    }

    private fun findEnabledNodeByExactText(
        node: AccessibilityNodeInfo?,
        normalizedTargets: Set<String>,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH || !node.isVisibleToUser) {
            return null
        }

        val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        if (node.isEnabled && (text in normalizedTargets || desc in normalizedTargets)) {
            val clickable = findClickableTarget(node)
            if (clickable != null && clickable.isEnabled) {
                return clickable
            }
        }

        for (i in 0 until node.childCount) {
            val match = findEnabledNodeByExactText(node.getChild(i), normalizedTargets, depth + 1)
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
        private const val TAP_GESTURE_DURATION_MS = 15L
        private const val SWIPE_GESTURE_DURATION_MS = 220L
        private val LEADING_CONNECTOR_REGEX = Regex("^(?:and|then)\\b\\s*|^,\\s*", RegexOption.IGNORE_CASE)
    }
}
