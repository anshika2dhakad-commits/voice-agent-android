package com.voiceagent.app.brain

import android.content.Context
import com.voiceagent.app.utils.FileLogger

/**
 * Supported subtask primitives produced by regex splitting or optional offline LiteRT-LM parsing.
 */
enum class SubTaskType(val wireName: String) {
    OPEN_APP("open_app"),
    SELECT_ITEM("select_item"),
    SHARE_TO("share_to"),
    SEARCH_AND_SELECT("search_and_select"),
    CALL("call"),
    SCROLL("scroll"),
    CUSTOM("custom");

    companion object {
        fun fromWire(raw: String?): SubTaskType {
            val clean = raw.orEmpty().trim().lowercase().replace('-', '_')
            return entries.firstOrNull { it.wireName == clean } ?: CUSTOM
        }
    }
}

/**
 * Single logical step produced by task decomposition before cloud/UI execution.
 */
data class SubTask(
    val type: SubTaskType,
    val target: String = "",
    val query: String = "",
    val text: String = ""
)

/**
 * Outcome of [TaskDecomposer.decompose] reflecting priority order:
 * 1) fast regex 0-API split, 2) optional offline LiteRT-LM, 3) cloud planner fallback.
 */
sealed class DecompositionOutcome {
    data class RegexSplit(val subTasks: List<SubTask>) : DecompositionOutcome()
    data class OfflineLlm(
        val choice: OfflineModelChoice,
        val subTasks: List<SubTask>
    ) : DecompositionOutcome()
    object FallbackToCloud : DecompositionOutcome()
}

/**
 * Three-tier task decomposer preserving instant regex splitting, optional offline LiteRT-LM parsing,
 * and seamless fallback to Groq/Gemini for complex workflows and all screen-reading actions.
 */
class TaskDecomposer(
    private val selectedChoiceProvider: () -> OfflineModelChoice = {
        OfflineLlmManager.getSelectedChoice(null)
    },
    private val isModelDownloadedProvider: (OfflineModelChoice) -> Boolean = { false },
    private val offlineDecomposeCall: suspend (String) -> List<SubTask>? = { command ->
        OfflineLlmManager.decomposeOffline(command)
    }
) {

    /**
     * Convenience entry point using real Android [Context] with [OfflineLlmManager].
     */
    suspend fun decompose(context: Context, command: String): DecompositionOutcome {
        val clean = command.trim()
        if (clean.isEmpty()) {
            return DecompositionOutcome.FallbackToCloud
        }

        parseRegexSplit(clean)?.let { regexTasks ->
            return DecompositionOutcome.RegexSplit(regexTasks)
        }

        val choice = OfflineLlmManager.getSelectedChoice(context)
        if (choice == OfflineModelChoice.NONE || !OfflineLlmManager.isModelDownloaded(context, choice)) {
            return DecompositionOutcome.FallbackToCloud
        }

        val offlineTasks = try {
            OfflineLlmManager.decomposeOffline(clean, context)
        } catch (e: Exception) {
            FileLogger.w(TAG, "Offline decomposition failed; falling back to cloud: ${e.message}")
            null
        }
        return if (!offlineTasks.isNullOrEmpty()) {
            DecompositionOutcome.OfflineLlm(choice, offlineTasks)
        } else {
            DecompositionOutcome.FallbackToCloud
        }
    }

    /**
     * Pure/injectable decomposition path for unit tests and host-side verification.
     */
    suspend fun decompose(command: String): DecompositionOutcome {
        val clean = command.trim()
        if (clean.isEmpty()) {
            return DecompositionOutcome.FallbackToCloud
        }

        parseRegexSplit(clean)?.let { regexTasks ->
            return DecompositionOutcome.RegexSplit(regexTasks)
        }

        val choice = selectedChoiceProvider()
        if (choice == OfflineModelChoice.NONE || !isModelDownloadedProvider(choice)) {
            return DecompositionOutcome.FallbackToCloud
        }

        val offlineTasks = offlineDecomposeCall(clean)
        return if (!offlineTasks.isNullOrEmpty()) {
            DecompositionOutcome.OfflineLlm(choice, offlineTasks)
        } else {
            DecompositionOutcome.FallbackToCloud
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"

        private val CONNECTOR_REGEX = Regex("\\s+(?:and\\s+then|then|and)\\s+", RegexOption.IGNORE_CASE)
        private val OPEN_APP_CLAUSE_REGEX = Regex("^(?:open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val SEARCH_CLAUSE_REGEX = Regex("^(?:search(?:\\s+for)?|find)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val CALL_CLAUSE_REGEX = Regex(
            "^(?:call|dial|make\\s+(?:a\\s+)?call\\s+to|phone|ring)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SHARE_TO_CLAUSE_REGEX = Regex(
            "^(?:share|send)(?:\\s+(?:it|this|that))?\\s+(?:to|on|with)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SCROLL_CLAUSE_REGEX = Regex("^(?:scroll\\s+)?(up|down)$", RegexOption.IGNORE_CASE)
        private val SELECT_CLAUSE_REGEX = Regex("^(?:select|tap|click|open)\\s+(.+)$", RegexOption.IGNORE_CASE)

        /**
         * Deterministic 0ms regex splitter for clear multi-step clauses joined by `and` / `then`.
         */
        fun parseRegexSplit(rawCommand: String): List<SubTask>? {
            val cleaned = LocalCommandRouter.normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!')
                .trim()
            if (cleaned.isEmpty()) return null

            val clauses = cleaned.split(CONNECTOR_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (clauses.size < 2) {
                return null
            }

            val out = mutableListOf<SubTask>()
            for ((index, clause) in clauses.withIndex()) {
                val parsed = parseSingleClause(clause, isFirstClause = index == 0) ?: return null
                out.add(parsed)
            }
            return out.takeIf { it.size >= 2 }
        }

        private fun parseSingleClause(clause: String, isFirstClause: Boolean): SubTask? {
            if (isFirstClause) {
                OPEN_APP_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                    val app = match.groupValues[1].trim()
                    if (app.isNotEmpty()) {
                        return SubTask(type = SubTaskType.OPEN_APP, target = app)
                    }
                }
            }
            SEARCH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) {
                    return SubTask(type = SubTaskType.SEARCH_AND_SELECT, target = q, query = q)
                }
            }
            SHARE_TO_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val dest = match.groupValues[1].trim()
                if (dest.isNotEmpty()) {
                    return SubTask(type = SubTaskType.SHARE_TO, target = dest)
                }
            }
            CALL_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val contact = match.groupValues[1].trim()
                if (contact.isNotEmpty()) {
                    return SubTask(type = SubTaskType.CALL, target = contact)
                }
            }
            SCROLL_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val dir = match.groupValues[1].lowercase()
                return SubTask(type = SubTaskType.SCROLL, target = dir)
            }
            SELECT_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val item = match.groupValues[1].trim()
                if (item.isNotEmpty()) {
                    return SubTask(type = SubTaskType.SELECT_ITEM, target = item)
                }
            }
            return null
        }

        /**
         * Parses an offline model response into validated [SubTask] objects; returns `null` on invalid JSON.
         */
        fun parseSubTasksJson(rawOutput: String?): List<SubTask>? {
            val raw = rawOutput?.trim().orEmpty()
            if (raw.isEmpty()) return null

            val stripped = stripMarkdownFences(raw)
            val start = stripped.indexOf('[')
            val end = stripped.lastIndexOf(']')
            if (start < 0 || end <= start) {
                return null
            }
            val arrayBody = stripped.substring(start + 1, end)
            val objectSlices = splitTopLevelJsonObjects(arrayBody)
            if (objectSlices.isEmpty()) return null

            val out = mutableListOf<SubTask>()
            for (slice in objectSlices) {
                val fields = parseJsonStringFields(slice)
                val typeRaw = fields["type"]?.trim().orEmpty()
                if (typeRaw.isEmpty()) continue
                out.add(
                    SubTask(
                        type = SubTaskType.fromWire(typeRaw),
                        target = fields["target"]?.trim().orEmpty(),
                        query = fields["query"]?.trim().orEmpty(),
                        text = fields["text"]?.trim().orEmpty()
                    )
                )
            }
            return out.takeIf { it.isNotEmpty() }
        }

        private fun stripMarkdownFences(text: String): String {
            var cleaned = text.trim()
            if (cleaned.startsWith("```")) {
                cleaned = cleaned.removePrefix("```json")
                    .removePrefix("```JSON")
                    .removePrefix("```")
                    .trim()
            }
            if (cleaned.endsWith("```")) {
                cleaned = cleaned.removeSuffix("```").trim()
            }
            return cleaned
        }

        private fun splitTopLevelJsonObjects(arrayBody: String): List<String> {
            val out = mutableListOf<String>()
            var depth = 0
            var inString = false
            var escaped = false
            var objStart = -1

            for (i in arrayBody.indices) {
                val ch = arrayBody[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\' && inString) {
                    escaped = true
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    continue
                }
                if (inString) continue

                when (ch) {
                    '{' -> {
                        if (depth == 0) objStart = i
                        depth++
                    }
                    '}' -> {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            out.add(arrayBody.substring(objStart, i + 1))
                            objStart = -1
                        } else if (depth < 0) {
                            return emptyList()
                        }
                    }
                }
            }
            return out
        }

        private fun parseJsonStringFields(objText: String): Map<String, String> {
            val out = mutableMapOf<String, String>()
            for (match in JSON_STRING_KV_REGEX.findAll(objText)) {
                val key = unescapeJsonString(match.groupValues[1])
                val value = unescapeJsonString(match.groupValues[2])
                out[key] = value
            }
            return out
        }

        private fun unescapeJsonString(raw: String): String {
            if (!raw.contains('\\')) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\\' && i + 1 < raw.length) {
                    val next = raw[i + 1]
                    when (next) {
                        '"', '\\', '/' -> sb.append(next)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }

        private val JSON_STRING_KV_REGEX = Regex(
            "\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\""
        )
    }
}
