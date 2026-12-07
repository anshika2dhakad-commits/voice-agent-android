package com.voiceagent.app.brain

/**
 * Supported subtask primitives produced by 0-API regex splitting.
 */
enum class SubTaskType(val wireName: String) {
    OPEN_APP("open_app"),
    SELECT_ITEM("select_item"),
    SHARE_TO("share_to"),
    SEARCH_AND_SELECT("search_and_select"),
    SCREENSHOT_AND_SHARE("screenshot_and_share"),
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
 * Parsed compound screenshot-and-share request.
 */
data class ScreenshotShareRequest(
    val contact: String,
    val appName: String = "WhatsApp"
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

        parseScreenshotAndShareCommand(clean)?.let { req ->
            return DecompositionOutcome.RegexSplit(
                listOf(
                    SubTask(
                        type = SubTaskType.SCREENSHOT_AND_SHARE,
                        target = req.contact,
                        query = req.appName,
                        text = req.appName
                    )
                )
            )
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

        private val SCREENSHOT_AND_SHARE_EN_REGEX = Regex(
            "^take\\s+(?:a\\s+)?screenshot\\s+(?:and\\s+)?(?:share|send)(?:\\s+(?:it|this|that))?\\s+(?:to|with)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SCREENSHOT_DIRECT_SHARE_REGEX = Regex(
            "^(?:share|send)\\s+(?:a\\s+|the\\s+|this\\s+)?screenshot\\s+(?:with|to)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SCREENSHOT_HINGLISH_REGEX = Regex(
            "^screenshot\\s+(?:lekar|le\\s+kar|lo\\s+aur)\\s+(.+?)\\s+ko\\s+(?:send|share|bhej|bhejo)(?:\\s+(?:kar|karo|kr|kro))?(?:\\s+(?:on|via)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        )
        private val APP_SUFFIX_REGEX = Regex("\\s+(?:on|via)\\s+([A-Za-z0-9\\s]+)$", RegexOption.IGNORE_CASE)

        /**
         * Matches English and Hinglish screenshot+share commands (e.g.
         * `"take screenshot and share it to Anshika"`, `"take screenshot and send to Anshu on Telegram"`,
         * `"screenshot lekar Anshika ko bhejo"`).
         */
        fun parseScreenshotAndShareCommand(rawCommand: String): ScreenshotShareRequest? {
            val cleaned = LocalCommandRouter.normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!', ',')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty()) return null

            SCREENSHOT_HINGLISH_REGEX.matchEntire(cleaned)?.let { match ->
                val contact = match.groupValues[1].trim()
                val app = match.groupValues.getOrNull(2)?.trim().orEmpty().ifEmpty { "WhatsApp" }
                if (contact.isNotEmpty()) {
                    return ScreenshotShareRequest(contact = contact, appName = app)
                }
            }

            val tailMatch = SCREENSHOT_AND_SHARE_EN_REGEX.matchEntire(cleaned)
                ?: SCREENSHOT_DIRECT_SHARE_REGEX.matchEntire(cleaned)
                ?: return null
            var targetAndApp = tailMatch.groupValues[1].trim()
            var appName = "WhatsApp"
            val appSuffixMatch = APP_SUFFIX_REGEX.find(targetAndApp)
            if (appSuffixMatch != null) {
                val parsedApp = appSuffixMatch.groupValues[1].trim()
                if (parsedApp.isNotEmpty()) {
                    appName = parsedApp
                }
                targetAndApp = targetAndApp.substring(0, appSuffixMatch.range.first).trim()
            }
            if (targetAndApp.isEmpty()) return null
            return ScreenshotShareRequest(contact = targetAndApp, appName = appName)
        }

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
