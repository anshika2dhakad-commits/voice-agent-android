package com.voiceagent.app.accessibility

import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Traverses an AccessibilityNodeInfo hierarchy and produces a compact JSON array
 * of interactive or readable UI elements while caching node references by temporary ID.
 */
class UiTreeParser {

    private data class ParsedCandidate(
        val id: Int,
        val isInteractive: Boolean,
        val json: JSONObject
    )

    private val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
    private var nextId = 1

    /**
     * Parses [rootNode] into a compact JSON string (capped at 60 relevant nodes)
     * and updates the in-memory ID-to-node map.
     */
    fun parse(rootNode: AccessibilityNodeInfo?): String {
        clear()
        if (rootNode == null) {
            return "[]"
        }

        val candidates = mutableListOf<ParsedCandidate>()
        try {
            traverse(rootNode, depth = 0, out = candidates)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse UI tree", e)
        }

        val selected = selectTopRelevantNodes(candidates)
        val items = JSONArray()
        for (candidate in selected) {
            items.put(candidate.json)
        }
        return items.toString()
    }

    /**
     * Returns the cached [AccessibilityNodeInfo] for [id], or null if not found.
     */
    fun getNode(id: Int): AccessibilityNodeInfo? = nodeMap[id]

    /**
     * Clears and safely recycles cached node references before a new screen capture.
     */
    fun clear() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nodeMap.values.forEach { node -> recycleSafely(node) }
        }
        nodeMap.clear()
        nextId = 1
    }

    private fun traverse(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<ParsedCandidate>
    ) {
        if (node == null || depth > MAX_DEPTH || out.size >= MAX_SCAN_NODES) {
            return
        }
        if (!node.isVisibleToUser) {
            return
        }

        val text = node.text?.toString()?.trim().orEmpty()
        val contentDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val isInteractive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
        val hasLabel = text.isNotEmpty() || contentDesc.isNotEmpty() || hint.isNotEmpty()

        var retained = false
        if (isInteractive || hasLabel) {
            val id = nextId++
            nodeMap[id] = node
            retained = true
            out.add(
                ParsedCandidate(
                    id = id,
                    isInteractive = isInteractive,
                    json = buildNodeJson(id, node, text, contentDesc, hint)
                )
            )
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_SCAN_NODES) {
                break
            }
            val child = node.getChild(i) ?: continue
            traverse(child, depth + 1, out)
        }

        if (!retained && depth > 0) {
            recycleSafely(node)
        }
    }

    private fun selectTopRelevantNodes(candidates: List<ParsedCandidate>): List<ParsedCandidate> {
        if (candidates.size <= MAX_OUTPUT_NODES) {
            return candidates
        }

        val interactiveIds = candidates
            .asSequence()
            .filter { it.isInteractive }
            .take(MAX_OUTPUT_NODES)
            .map { it.id }
            .toMutableSet()

        if (interactiveIds.size < MAX_OUTPUT_NODES) {
            val remainingSlots = MAX_OUTPUT_NODES - interactiveIds.size
            candidates
                .asSequence()
                .filter { !it.isInteractive }
                .take(remainingSlots)
                .forEach { interactiveIds.add(it.id) }
        }

        val kept = ArrayList<ParsedCandidate>(MAX_OUTPUT_NODES)
        for (candidate in candidates) {
            if (candidate.id in interactiveIds) {
                kept.add(candidate)
            } else {
                nodeMap.remove(candidate.id)?.let { recycleSafely(it) }
            }
        }
        return kept
    }

    private fun recycleSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return
        }
        try {
            @Suppress("DEPRECATION")
            node.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "Node recycle skipped: ${e.message}")
        }
    }

    private fun buildNodeJson(
        id: Int,
        node: AccessibilityNodeInfo,
        text: String,
        contentDesc: String,
        hint: String
    ): JSONObject {
        val type = resolveElementType(node)
        return JSONObject().apply {
            put("id", id)
            put("type", type)
            if (text.isNotEmpty()) {
                put("text", text.take(MAX_TEXT_LENGTH))
            }
            if (contentDesc.isNotEmpty() && contentDesc != text) {
                put("desc", contentDesc.take(MAX_TEXT_LENGTH))
            }
            if (hint.isNotEmpty() && hint != text) {
                put("hint", hint.take(MAX_HINT_LENGTH))
            }
            if (node.isClickable && type != "button") {
                put("clickable", true)
            }
            if (node.isScrollable && type != "scroll") {
                put("scrollable", true)
            }
            if (node.isCheckable) {
                put("checked", node.isChecked)
            }
        }
    }

    private fun resolveElementType(node: AccessibilityNodeInfo): String {
        val className = node.className?.toString().orEmpty()
        return when {
            node.isEditable || className.endsWith("EditText") -> "input"
            className.endsWith("CheckBox") ||
                className.endsWith("Switch") ||
                className.endsWith("ToggleButton") ||
                node.isCheckable -> "toggle"
            className.endsWith("Button") ||
                className.endsWith("ImageButton") ||
                node.isClickable -> "button"
            node.isScrollable -> "scroll"
            else -> "text"
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val MAX_DEPTH = 50
        private const val MAX_SCAN_NODES = 160
        private const val MAX_OUTPUT_NODES = 60
        private const val MAX_TEXT_LENGTH = 80
        private const val MAX_HINT_LENGTH = 80
    }
}
