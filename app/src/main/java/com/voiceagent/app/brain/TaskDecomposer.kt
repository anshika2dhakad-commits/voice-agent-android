package com.voiceagent.app.brain

/**
 * Supported subtask primitives produced by 0-API regex splitting.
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
 * Outcome of [TaskDecomposer.decompose]:
 * 1) fast regex 0-API split, or 2) cloud planner fallback (Groq / Gemini).
 */
sealed class DecompositionOutcome {
    data class RegexSplit(val subTasks: List<SubTask>) : DecompositionOutcome()
    object FallbackToCloud : DecompositionOutcome()
}

/**
 * Zero-API deterministic task decomposer that splits clear multi-step commands
 * and falls back cleanly to the active cloud brain (Groq / Gemini).
 */
class TaskDecomposer {

    fun decompose(command: String): DecompositionOutcome {
        val clean = command.trim()
        if (clean.isEmpty()) {
            return DecompositionOutcome.FallbackToCloud
        }
        val regexTasks = parseRegexSplit(clean)
        return if (!regexTasks.isNullOrEmpty()) {
            DecompositionOutcome.RegexSplit(regexTasks)
        } else {
            DecompositionOutcome.FallbackToCloud
        }
    }

    companion object {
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
    }
}
