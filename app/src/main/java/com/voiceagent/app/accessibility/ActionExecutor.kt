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
import kotlinx.coroutines.delay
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

    @Volatile
    private var lastTypeNodeNotFound: Boolean = false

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
     * Resolves an installed launchable package name for [appName], or null if not installed.
     */
    fun findPackageNameForApp(appName: String): String? {
        val clean = appName.trim().lowercase()
        if (clean.isEmpty()) return null
        KNOWN_APP_PACKAGE_HINTS[clean]?.let { hintedPkg ->
            val launchIntent = try {
                service.packageManager.getLaunchIntentForPackage(hintedPkg)
            } catch (_: Exception) {
                null
            }
            if (launchIntent != null) return hintedPkg
        }
        return try {
            val pm = service.packageManager
            val apps = queryLauncherApps(pm)
            findBestPackageMatch(pm, apps, clean)
        } catch (e: Exception) {
            Log.e(TAG, "Failed resolving package name for '$appName'", e)
            null
        }
    }

    /**
     * Finds and taps a verified node matching [targetLabel] cleanly (deprioritizing profile avatars
     * and enforcing whole-word matching when [exactWord] is true).
     */
    fun findAndTapVerified(
        targetLabel: String,
        exactWord: Boolean = true,
        actionReason: String? = null
    ): Boolean {
        val query = targetLabel.trim()
        if (query.isEmpty()) return false
        val root = service.getActiveRootSafe() ?: return false
        val node = if (exactWord) {
            findFreshMatchForLabel(query, allowAvatarFallback = true)
        } else {
            val fallbackId = findNodeIdByLabel(query) ?: return false
            return clickById(fallbackId, query, actionReason)
        } ?: return false
        return try {
            performClickOrCoordinateTap(node, id = 0)
        } catch (e: Exception) {
            Log.e(TAG, "findAndTapVerified('$targetLabel') failed", e)
            false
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
            var exactAvatarId: Int? = null
            var containsNonAvatarId: Int? = null
            var containsAvatarId: Int? = null

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                if (id <= 0) continue

                val text = obj.optString("text").trim()
                val desc = obj.optString("desc").trim()
                val liveNode = treeParser.getNode(id)
                val isAvatar = (liveNode != null && isAvatarLikeNode(liveNode)) ||
                    (text.isEmpty() && desc.isNotEmpty() && obj.optString("type") == "button")

                if (text.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true)) {
                    if (!isAvatar) {
                        return id
                    }
                    if (exactAvatarId == null) {
                        exactAvatarId = id
                    }
                } else if (query.length >= 2 &&
                    (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true))
                ) {
                    if (!isAvatar && containsNonAvatarId == null) {
                        containsNonAvatarId = id
                    } else if (isAvatar && containsAvatarId == null) {
                        containsAvatarId = id
                    }
                }
            }
            containsNonAvatarId ?: exactAvatarId ?: containsAvatarId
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
    fun clickById(id: Int, expectedLabel: String? = null, actionReason: String? = null): Boolean {
        val node = resolveTargetNode(id, expectedLabel, actionVerb = "Click") ?: return false
        val actualLabel = describeNodeActualText(node)
        val labelToCheck = expectedLabel?.takeIf { it.isNotBlank() } ?: actualLabel
        if (isMismatchedBackupTap(actualLabel, actionReason) ||
            isMismatchedBackupTap(labelToCheck, actionReason)
        ) {
            val badLabel = actualLabel.takeIf { it.isNotBlank() && it != "<empty>" } ?: labelToCheck
            lastClickFailureDetail =
                "Refused to click '$badLabel' because it is a backup button, not Share/Send. Tap the photo once to reveal the Share bar."
            Log.w(TAG, lastClickFailureDetail)
            return false
        }
        if (isMismatchedMediaTapForInput(actualLabel, actionReason) ||
            isMismatchedMediaTapForInput(labelToCheck, actionReason)
        ) {
            val badLabel = actualLabel.takeIf { it.isNotBlank() && it != "<empty>" } ?: labelToCheck
            lastClickFailureDetail =
                "Refused to click media element '$badLabel' when aiming for a message input box. Use 'type' on the visible EditText instead."
            Log.w(TAG, lastClickFailureDetail)
            return false
        }
        return try {
            performClickOrCoordinateTap(node, id)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to click node $id", e)
            false
        }
    }

    /**
     * Long-presses the node mapped to [id] (trying [AccessibilityNodeInfo.ACTION_LONG_CLICK]
     * first, then falling back to a 700ms physical long-press gesture at the node's center).
     */
    fun longPressById(id: Int, expectedLabel: String? = null): Boolean {
        val node = resolveTargetNode(id, expectedLabel, actionVerb = "Long-press") ?: return false
        return try {
            val longTarget = findTargetInAncestorsOrSelf(node) { it.isLongClickable }
            if (longTarget != null && longTarget.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                return true
            }
            val center = getNodeCenterOrNull(node, id, "longPressById") ?: return false
            longPressAt(center.first, center.second)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to long-press node $id", e)
            false
        }
    }

    /**
     * Double-taps the node mapped to [id] using two rapid physical taps at the node's bounds center.
     */
    fun doubleTapById(id: Int, expectedLabel: String? = null): Boolean {
        val node = resolveTargetNode(id, expectedLabel, actionVerb = "Double-tap") ?: return false
        return try {
            val center = getNodeCenterOrNull(node, id, "doubleTapById") ?: return false
            doubleTapAt(center.first, center.second)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to double-tap node $id", e)
            false
        }
    }

    /**
     * Dispatches a brief physical single tap at screen coordinates ([x], [y]).
     */
    fun tapAt(x: Float, y: Float): Boolean {
        if (!isValidCoordinate(x, y)) return false
        return dispatchPointStroke(x, y, TAP_GESTURE_DURATION_MS, "tapAt")
    }

    /**
     * Dispatches a 700ms physical long-press gesture at screen coordinates ([x], [y]).
     */
    fun longPressAt(x: Float, y: Float): Boolean {
        if (!isValidCoordinate(x, y)) return false
        return dispatchPointStroke(x, y, LONG_PRESS_GESTURE_DURATION_MS, "longPressAt")
    }

    /**
     * Dispatches two rapid 25ms taps separated by an 80ms gap at ([x], [y]).
     */
    fun doubleTapAt(x: Float, y: Float): Boolean {
        if (!isValidCoordinate(x, y)) return false
        return try {
            val firstStroke = GestureDescription.StrokeDescription(
                Path().apply { moveTo(x, y) },
                0L,
                DOUBLE_TAP_DURATION_MS
            )
            val secondStartMs = DOUBLE_TAP_DURATION_MS + DOUBLE_TAP_GAP_MS
            val secondStroke = GestureDescription.StrokeDescription(
                Path().apply { moveTo(x, y) },
                secondStartMs,
                DOUBLE_TAP_DURATION_MS
            )
            val gesture = GestureDescription.Builder()
                .addStroke(firstStroke)
                .addStroke(secondStroke)
                .build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(TAG, "doubleTapAt(${x.toInt()},${y.toInt()}) -> dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "doubleTapAt(${x.toInt()},${y.toInt()}) failed", e)
            false
        }
    }

    /**
     * Performs a two-finger pinch gesture around the screen center (`zoomIn = true` spreads fingers apart;
     * `zoomIn = false` pinches fingers together).
     */
    fun pinchZoom(zoomIn: Boolean): Boolean {
        return try {
            val metrics = service.resources.displayMetrics
            val width = metrics.widthPixels.toFloat()
            val height = metrics.heightPixels.toFloat()
            if (width <= 0f || height <= 0f) {
                Log.w(TAG, "pinchZoom: invalid screen metrics ${metrics.widthPixels}x${metrics.heightPixels}")
                return false
            }

            val midY = height * 0.5f
            val (f1StartX, f1EndX, f2StartX, f2EndX) = if (zoomIn) {
                QuadFloat(width * 0.40f, width * 0.15f, width * 0.60f, width * 0.85f)
            } else {
                QuadFloat(width * 0.15f, width * 0.40f, width * 0.85f, width * 0.60f)
            }

            val stroke1 = GestureDescription.StrokeDescription(
                Path().apply {
                    moveTo(f1StartX, midY)
                    lineTo(f1EndX, midY)
                },
                0L,
                PINCH_GESTURE_DURATION_MS
            )
            val stroke2 = GestureDescription.StrokeDescription(
                Path().apply {
                    moveTo(f2StartX, midY)
                    lineTo(f2EndX, midY)
                },
                0L,
                PINCH_GESTURE_DURATION_MS
            )

            val gesture = GestureDescription.Builder()
                .addStroke(stroke1)
                .addStroke(stroke2)
                .build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(TAG, "pinchZoom(zoomIn=$zoomIn) -> dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "pinchZoom(zoomIn=$zoomIn) failed", e)
            false
        }
    }

    /**
     * Drags from the center bounds of cached node [fromId] to cached node [toId] over 400ms.
     */
    fun drag(fromId: Int, toId: Int): Boolean {
        val fromNode = treeParser.getNode(fromId)
        val toNode = treeParser.getNode(toId)
        if (fromNode == null || toNode == null) {
            Log.w(TAG, "drag: missing node (fromId=$fromId found=${fromNode != null}, toId=$toId found=${toNode != null})")
            return false
        }

        return try {
            val fromCenter = getNodeCenterOrNull(fromNode, fromId, "drag(from)") ?: return false
            val toCenter = getNodeCenterOrNull(toNode, toId, "drag(to)") ?: return false
            val path = Path().apply {
                moveTo(fromCenter.first, fromCenter.second)
                lineTo(toCenter.first, toCenter.second)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, DRAG_GESTURE_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(
                TAG,
                "drag(#$fromId -> #$toId: ${fromCenter.first.toInt()},${fromCenter.second.toInt()} -> " +
                    "${toCenter.first.toInt()},${toCenter.second.toInt()}) -> dispatched=$dispatched"
            )
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "drag(#$fromId -> #$toId) failed", e)
            false
        }
    }

    private fun resolveTargetNode(
        id: Int,
        expectedLabel: String?,
        actionVerb: String
    ): AccessibilityNodeInfo? {
        lastClickFailureDetail = ""
        val cleanExpected = expectedLabel?.trim().orEmpty()
        val node = treeParser.getNode(id)

        if (node == null) {
            if (cleanExpected.isNotEmpty()) {
                val freshMatch = findFreshMatchForLabel(cleanExpected)
                if (freshMatch != null) {
                    Log.i(
                        TAG,
                        "$actionVerb auto-corrected: requested #$id but matched '$cleanExpected'"
                    )
                    return freshMatch
                }
                lastClickFailureDetail =
                    "Target '$cleanExpected' not found on current screen (node #$id was '<unavailable>'). Use Search or scroll."
                Log.w(TAG, lastClickFailureDetail)
                return null
            }
            Log.w(TAG, "$actionVerb: node $id not found in current tree")
            return null
        }

        return try {
            if (cleanExpected.isNotEmpty() && isAvatarLikeNode(node)) {
                val nonAvatarMatch = findFreshMatchForLabel(cleanExpected, allowAvatarFallback = false)
                if (nonAvatarMatch != null && nonAvatarMatch != node) {
                    Log.i(
                        TAG,
                        "$actionVerb avoided avatar node #$id; targeting row/text node for '$cleanExpected'"
                    )
                    return nonAvatarMatch
                }
            }
            if (cleanExpected.isNotEmpty() && !nodeMatchesExpectedLabel(node, cleanExpected)) {
                val actualText = describeNodeActualText(node)
                val freshMatch = findFreshMatchForLabel(cleanExpected)
                if (freshMatch != null) {
                    Log.i(
                        TAG,
                        "$actionVerb auto-corrected: requested #$id but matched '$cleanExpected'"
                    )
                    return freshMatch
                }
                lastClickFailureDetail =
                    "Target '$cleanExpected' not found on current screen (node #$id was '$actualText'). Use Search or scroll."
                Log.w(TAG, lastClickFailureDetail)
                return null
            }
            node
        } catch (e: Exception) {
            Log.e(TAG, "$actionVerb resolution failed for node $id", e)
            null
        }
    }

    private fun getNodeCenterOrNull(
        node: AccessibilityNodeInfo,
        id: Int,
        caller: String
    ): Pair<Float, Float>? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty || rect.centerX() < 0 || rect.centerY() < 0) {
            Log.w(TAG, "$caller skipped for node $id: empty bounds $rect")
            return null
        }
        return rect.centerX().toFloat() to rect.centerY().toFloat()
    }

    private fun isValidCoordinate(x: Float, y: Float): Boolean {
        return x.isFinite() && y.isFinite() && x >= 0f && y >= 0f
    }

    private fun dispatchPointStroke(
        x: Float,
        y: Float,
        durationMs: Long,
        caller: String
    ): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i(TAG, "$caller(${x.toInt()},${y.toInt()}, ${durationMs}ms) -> dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.e(TAG, "$caller failed at (${x.toInt()},${y.toInt()})", e)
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

    private fun isAvatarLikeNode(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        val isImageClass = className.contains("ImageView", ignoreCase = true) ||
            className.contains("ImageButton", ignoreCase = true)
        if (!isImageClass) return false
        val hasText = !node.text.isNullOrBlank()
        val hasDesc = !node.contentDescription.isNullOrBlank()
        return !hasText && hasDesc
    }

    private fun findFreshMatchForLabel(
        expected: String,
        allowAvatarFallback: Boolean = true
    ): AccessibilityNodeInfo? {
        val root = service.getActiveRootSafe() ?: return null
        var exactAvatar: AccessibilityNodeInfo? = null
        var wordNonAvatar: AccessibilityNodeInfo? = null
        var wordAvatar: AccessibilityNodeInfo? = null

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH) return null
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val isAvatar = isAvatarLikeNode(node)
                if (text.equals(expected, ignoreCase = true) || desc.equals(expected, ignoreCase = true)) {
                    if (!isAvatar) {
                        return node
                    }
                    if (exactAvatar == null) {
                        exactAvatar = node
                    }
                } else if (matchesWholePhrase(text, expected) || matchesWholePhrase(desc, expected)) {
                    if (!isAvatar && wordNonAvatar == null) {
                        wordNonAvatar = node
                    } else if (isAvatar && wordAvatar == null) {
                        wordAvatar = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val exactNonAvatar = search(node.getChild(i), depth + 1)
                if (exactNonAvatar != null) return exactNonAvatar
            }
            return null
        }

        val exactNonAvatar = search(root, depth = 0)
        return exactNonAvatar
            ?: wordNonAvatar
            ?: if (allowAvatarFallback) exactAvatar ?: wordAvatar else null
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
            val center = getNodeCenterOrNull(node, id, "Coordinate tap fallback") ?: return false
            tapAt(center.first, center.second)
        } catch (e: Exception) {
            Log.e(TAG, "Coordinate tap fallback failed for node $id", e)
            false
        }
    }

    /**
     * Focuses the node mapped to [id] and sets its text to [text].
     */
    fun typeText(id: Int, text: String): Boolean {
        lastTypeNodeNotFound = false
        val node = treeParser.getNode(id)
        if (node == null) {
            lastTypeNodeNotFound = true
            Log.w(TAG, "typeText: node $id not found in current tree")
            return false
        }

        val target = findEditableTarget(node) ?: node
        return performSetTextOnNode(target, text, id)
    }

    /**
     * Attempts [typeText], and if [id] was stale (`"node <id> not found in current tree"`), waits
     * `350ms`, refreshes `rootInActiveWindow`, and types into the best matching visible `EditText`.
     */
    suspend fun typeTextWithRecovery(id: Int, text: String): Boolean {
        if (typeText(id, text)) {
            return true
        }
        if (!lastTypeNodeNotFound) {
            return false
        }

        delay(TYPE_RECOVERY_DELAY_MS)
        service.invalidateUiCache()
        val root = service.getActiveRootSafe() ?: return false
        val recoveredTarget = findBestVisibleEditableNode(root) ?: return false
        Log.i(TAG, "typeTextWithRecovery: recovered visible EditText after stale node #$id")
        return performSetTextOnNode(recoveredTarget, text, id)
    }

    private fun performSetTextOnNode(node: AccessibilityNodeInfo, text: String, logId: Int): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to type text into node $logId", e)
            false
        }
    }

    private fun findBestVisibleEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val candidates = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH || !node.isVisibleToUser) return
            val className = node.className?.toString().orEmpty()
            if (node.isEditable || className.contains("EditText", ignoreCase = true)) {
                val hintText = buildString {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        append(node.hintText?.toString().orEmpty()).append(' ')
                    }
                    append(node.contentDescription?.toString().orEmpty()).append(' ')
                    append(node.text?.toString().orEmpty())
                }.lowercase()
                val score = when {
                    hintText.contains("message") || hintText.contains("type") -> 3
                    hintText.contains("search") -> 2
                    else -> 1
                }
                candidates.add(score to node)
            }
            for (i in 0 until node.childCount) {
                scan(node.getChild(i), depth + 1)
            }
        }
        scan(root, 0)
        return candidates.maxByOrNull { it.first }?.second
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
     * Selects the Nth visible media/grid item (`"1"`, `"2"`, ..., `"last"`) in galleries/lists,
     * falling back to physical tap if needed.
     */
    fun selectGridItem(ordinalToken: String): Boolean {
        val root = service.getActiveRootSafe() ?: return false
        val normalized = ordinalToken.trim().lowercase()
        val metrics = service.resources.displayMetrics
        val minSizePx = (44f * metrics.density).toInt()
        val topToolbarCutoff = (metrics.heightPixels * 0.12f).toInt()
        val bottomBarCutoff = (metrics.heightPixels * 0.92f).toInt()

        val candidates = mutableListOf<Pair<Rect, AccessibilityNodeInfo>>()
        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_SCROLL_SEARCH_DEPTH) return
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val desc = node.contentDescription?.toString().orEmpty()
                val text = node.text?.toString().orEmpty()
                val className = node.className?.toString().orEmpty()
                val isMediaDesc = MEDIA_ITEM_DESC_REGEX.containsMatchIn(desc) ||
                    MEDIA_ITEM_DESC_REGEX.containsMatchIn(text)
                val isGridCellBounds = rect.width() >= minSizePx &&
                    rect.height() >= minSizePx &&
                    rect.top >= topToolbarCutoff &&
                    rect.bottom <= bottomBarCutoff &&
                    (node.isClickable || className.contains("ImageView", ignoreCase = true)) &&
                    rect.width() < (metrics.widthPixels * 0.9f)
                if (isMediaDesc || isGridCellBounds) {
                    val alreadyCovered = candidates.any { (existingRect, _) ->
                        existingRect.contains(rect) || rect.contains(existingRect)
                    }
                    if (!alreadyCovered) {
                        candidates.add(rect to node)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                scan(node.getChild(i), depth + 1)
            }
        }

        return try {
            scan(root, depth = 0)
            if (candidates.isEmpty()) {
                Log.w(TAG, "selectGridItem('$ordinalToken'): no grid/media items found")
                return false
            }
            candidates.sortWith(compareBy<Pair<Rect, AccessibilityNodeInfo>>({ it.first.top / 40 }, { it.first.left }))
            val targetIndex = when (normalized) {
                "last" -> candidates.lastIndex
                "latest", "first", "1st" -> 0
                else -> (normalized.toIntOrNull()?.minus(1)) ?: 0
            }
            if (targetIndex !in candidates.indices) {
                Log.w(TAG, "selectGridItem('$ordinalToken'): index $targetIndex out of bounds (${candidates.size} items)")
                return false
            }
            val (rect, node) = candidates[targetIndex]
            val clickable = findClickableTarget(node) ?: findClickableDescendant(node, 0)
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        } catch (e: Exception) {
            Log.e(TAG, "selectGridItem('$ordinalToken') failed", e)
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
        return findTargetInAncestorsOrSelf(node) { it.isClickable }
    }

    private inline fun findTargetInAncestorsOrSelf(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops <= MAX_PARENT_HOPS) {
            if (predicate(current)) {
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

    private data class QuadFloat(
        val a: Float,
        val b: Float,
        val c: Float,
        val d: Float
    )

    companion object {
        private const val TAG = "VoiceAgent"
        private const val MAX_PARENT_HOPS = 6
        private const val MAX_SCROLL_SEARCH_DEPTH = 30
        private const val TAP_GESTURE_DURATION_MS = 15L
        private const val LONG_PRESS_GESTURE_DURATION_MS = 700L
        private const val DOUBLE_TAP_DURATION_MS = 25L
        private const val DOUBLE_TAP_GAP_MS = 80L
        private const val PINCH_GESTURE_DURATION_MS = 300L
        private const val DRAG_GESTURE_DURATION_MS = 400L
        private const val SWIPE_GESTURE_DURATION_MS = 220L
        private const val TYPE_RECOVERY_DELAY_MS = 350L
        private val LEADING_CONNECTOR_REGEX = Regex("^(?:and|then)\\b\\s*|^,\\s*", RegexOption.IGNORE_CASE)
        private val MEDIA_ITEM_DESC_REGEX = Regex(
            "(?:photo|image|video|screenshot)\\s+(?:taken|created|from)|^img[_-]|^vid[_-]",
            RegexOption.IGNORE_CASE
        )
        private val BACKUP_BUTTON_LABEL_REGEX = Regex(
            "\\b(?:back\\s*up(?:\\s+now)?|backing\\s+up)\\b",
            RegexOption.IGNORE_CASE
        )
        private val SHARE_OR_SEND_REASON_REGEX = Regex(
            "\\b(?:share|send)\\b",
            RegexOption.IGNORE_CASE
        )
        private val INPUT_BOX_REASON_REGEX = Regex(
            "\\b(?:message\\s+input|input\\s+box|type\\s+message|text\\s+field)\\b",
            RegexOption.IGNORE_CASE
        )
        private val MEDIA_ATTACHMENT_LABEL_REGEX = Regex(
            "\\b(?:enlarge\\s+photo|photo|image|video)\\b",
            RegexOption.IGNORE_CASE
        )
        private val KNOWN_APP_PACKAGE_HINTS = mapOf(
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "gmail" to "com.google.android.gm",
            "messages" to "com.google.android.apps.messaging",
            "instagram" to "com.instagram.android"
        )

        /**
         * Rejects tapping cloud-backup UI buttons when the agent's stated intent is Share or Send.
         */
        internal fun isMismatchedBackupTap(targetLabel: String?, actionReason: String?): Boolean {
            if (targetLabel.isNullOrBlank() || actionReason.isNullOrBlank()) return false
            return BACKUP_BUTTON_LABEL_REGEX.containsMatchIn(targetLabel.trim()) &&
                SHARE_OR_SEND_REASON_REGEX.containsMatchIn(actionReason.trim())
        }

        /**
         * Rejects tapping media preview elements (`Enlarge photo`, `Photo`, `Image`, `Video`) when
         * the stated reason intends to interact with a message input box / text field.
         */
        internal fun isMismatchedMediaTapForInput(targetLabel: String?, actionReason: String?): Boolean {
            if (targetLabel.isNullOrBlank() || actionReason.isNullOrBlank()) return false
            return INPUT_BOX_REASON_REGEX.containsMatchIn(actionReason.trim()) &&
                MEDIA_ATTACHMENT_LABEL_REGEX.containsMatchIn(targetLabel.trim())
        }
    }
}
