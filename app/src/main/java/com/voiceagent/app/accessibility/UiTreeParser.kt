 package com.voiceagent.app.accessibility

import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.voiceagent.app.safety.SafetyGuard
import org.json.JSONArray
import org.json.JSONObject

/**
 * Traverses an AccessibilityNodeInfo hierarchy and produces compact JSON or line-based
 * representations while caching node references by temporary ID.
 */
class UiTreeParser {

    private data class ParsedCandidate(
        val id: Int,
        val isInteractive: Boolean,
        val typeCode: String,
        val shortType: String,
        val text: String,
        val desc: String,
        val hint: String,
        val isClickable: Boolean,
        val isScrollable: Boolean,
        val isCheckable: Boolean,
        val isChecked: Boolean
    )

    private val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
    private var nextId = 1

    /**
     * Parses [rootNode] into a compact JSON string (capped at 60 relevant nodes)
     * and updates the in-memory ID-to-node map.
     */
    @Synchronized
    fun parse(rootNode: AccessibilityNodeInfo?): String {
        val selected = collectSelectedCandidates(rootNode, maxNodes = MAX_JSON_NODES)
        if (selected.isEmpty()) {
            return "[]"
        }

        val items = JSONArray()
        for (candidate in selected) {
            items.put(candidate.toJsonObject())
        }
        return items.toString()
    }

    /**
     * Parses [rootNode] into ultra-compact lines (`id|type|text|desc`), capped at 50 nodes
     * and 60 chars per field for minimum Gemini latency.
     */
    @Synchronized
    fun parseCompact(rootNode: AccessibilityNodeInfo?): String {
        val selected = collectSelectedCandidates(rootNode, maxNodes = MAX_COMPACT_NODES)
        if (selected.isEmpty()) {
            return ""
        }

        return selected.joinToString("\n") { candidate ->
            candidate.toCompactLine()
        }
    }

    /**
     * Returns the cached [AccessibilityNodeInfo] for [id], or null if not found.
     */
    @Synchronized
    fun getNode(id: Int): AccessibilityNodeInfo? = nodeMap[id]

    /**
     * Clears and safely recycles cached node references before a new screen capture.
     */
    @Synchronized
    fun clear() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nodeMap.values.forEach { node -> recycleSafely(node) }
        }
        nodeMap.clear()
        nextId = 1
    }

    private fun collectSelectedCandidates(
        rootNode: AccessibilityNodeInfo?,
        maxNodes: Int
    ): List<ParsedCandidate> {
        clear()
        if (rootNode == null) {
            return emptyList()
        }

        val candidates = mutableListOf<ParsedCandidate>()
        try {
            traverse(rootNode, depth = 0, out = candidates)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse UI tree", e)
        }
        return selectTopRelevantNodes(candidates, maxNodes)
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

        val text = sanitizeField(node.text?.toString())
        val contentDesc = sanitizeField(node.contentDescription?.toString())
        val hint = sanitizeField(node.hintText?.toString())
        val isInteractive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
        val hasLabel = text.isNotEmpty() || contentDesc.isNotEmpty() || hint.isNotEmpty()

        var retained = false
        if (isInteractive || hasLabel) {
            val id = nextId++
            nodeMap[id] = node
            retained = true
            val (typeCode, shortType) = resolveElementTypes(node)
            out.add(
                ParsedCandidate(
                    id = id,
                    isInteractive = isInteractive,
                    typeCode = typeCode,
                    shortType = shortType,
                    text = text,
                    desc = contentDesc,
                    hint = hint,
                    isClickable = node.isClickable,
                    isScrollable = node.isScrollable,
                    isCheckable = node.isCheckable,
                    isChecked = node.isChecked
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

    private fun selectTopRelevantNodes(
        candidates: List<ParsedCandidate>,
        maxNodes: Int
    ): List<ParsedCandidate> {
        if (candidates.size <= maxNodes) {
            return candidates
        }

        val keptIds = candidates
            .asSequence()
            .filter { it.isInteractive }
            .take(maxNodes)
            .map { it.id }
            .toMutableSet()

        if (keptIds.size < maxNodes) {
            val remainingSlots = maxNodes - keptIds.size
            candidates
                .asSequence()
                .filter { !it.isInteractive }
                .take(remainingSlots)
                .forEach { keptIds.add(it.id) }
        }

        val kept = ArrayList<ParsedCandidate>(maxNodes)
        for (candidate in candidates) {
            if (candidate.id in keptIds) {
                kept.add(candidate)
            } else {
                nodeMap.remove(candidate.id)?.let { recycleSafely(it) }
            }
        }
        return kept
    }

    private fun ParsedCandidate.toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("type", typeCode)
            if (text.isNotEmpty()) {
                put("text", text.take(MAX_JSON_TEXT_LENGTH))
            }
            if (desc.isNotEmpty() && desc != text) {
                put("desc", desc.take(MAX_JSON_TEXT_LENGTH))
            }
            if (hint.isNotEmpty() && hint != text) {
                put("hint", hint.take(MAX_JSON_TEXT_LENGTH))
            }
            if (isClickable && typeCode != "button") {
                put("clickable", true)
            }
            if (isScrollable && typeCode != "scroll") {
                put("scrollable", true)
            }
            if (isCheckable) {
                put("checked", isChecked)
            }
        }
    }

    private fun ParsedCandidate.toCompactLine(): String {
        val primary = text.ifEmpty { hint }.take(MAX_COMPACT_TEXT_LENGTH)
        val secondary = if (desc.isNotEmpty() && desc != primary) {
            desc.take(MAX_COMPACT_TEXT_LENGTH)
        } else {
            ""
        }
        return buildString {
            append(id)
            append('|')
            append(shortType)
            if (primary.isNotEmpty() || secondary.isNotEmpty()) {
                append('|')
                append(primary)
            }
            if (secondary.isNotEmpty()) {
                append('|')
                append(secondary)
            }
        }
    }

    private fun sanitizeField(raw: String?): String {
        val cleaned = raw.orEmpty()
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('|', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return if (cleaned.isEmpty()) "" else SafetyGuard.redactSensitiveText(cleaned)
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

    private fun resolveElementTypes(node: AccessibilityNodeInfo): Pair<String, String> {
        val className = node.className?.toString().orEmpty()
        return when {
            node.isEditable || className.endsWith("EditText") -> "input" to "in"
            className.endsWith("CheckBox") ||
                className.endsWith("Switch") ||
                className.endsWith("ToggleButton") ||
                node.isCheckable -> "toggle" to "tgl"
            className.endsWith("Button") ||
                className.endsWith("ImageButton") ||
                node.isClickable -> "button" to "btn"
            node.isScrollable -> "scroll" to "scr"
            else -> "text" to "txt"
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val MAX_DEPTH = 50
        private const val MAX_SCAN_NODES = 160
        private const val MAX_JSON_NODES = 60
        private const val MAX_JSON_TEXT_LENGTH = 80
        private const val MAX_COMPACT_NODES = 50
        private const val MAX_COMPACT_TEXT_LENGTH = 60
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
