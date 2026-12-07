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

        parseDirectShareOrMessageCommand(clean)?.let { subTasks ->
            return DecompositionOutcome.RegexSplit(subTasks)
        }

        val regexTasks = parseRegexSplit(clean)
        return if (!regexTasks.isNullOrEmpty()) {
            DecompositionOutcome.RegexSplit(regexTasks)
        } else {
            DecompositionOutcome.FallbackToCloud
        }
    }

    companion object {
        private val CONNECTOR_REGEX = Regex("\\s+(?:and\\s+then|then|and|aur|और|phir|fir|फिर)\\s+", RegexOption.IGNORE_CASE)
        private val OPEN_APP_CLAUSE_REGEX = Regex("^(?:open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val OPEN_APP_HINGLISH_CLAUSE_REGEX = Regex(
            "^(.+?)\\s+(?:open\\s+karo|chalu\\s+karo|kholo|खोलो)$",
            RegexOption.IGNORE_CASE
        )
        private val SEARCH_CLAUSE_REGEX = Regex("^(?:search(?:\\s+for)?|find)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val SEARCH_HINGLISH_CLAUSE_REGEX = Regex(
            "^(.+?)\\s+(?:search|find)\\s+(?:karo|करो)$",
            RegexOption.IGNORE_CASE
        )
        private val CALL_CLAUSE_REGEX = Regex(
            "^(?:call|dial|make\\s+(?:a\\s+)?call\\s+to|phone|ring)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val CALL_HINGLISH_CLAUSE_REGEX = Regex(
            "^(.+?)\\s+(?:ko|को)\\s+(?:call\\s+(?:karo|lagao)|phone\\s+(?:lagao|karo)|कॉल\\s+(?:करो|लगाओ)|फोन\\s+(?:लगाओ|करो))$",
            RegexOption.IGNORE_CASE
        )
        private val SHARE_TO_CLAUSE_REGEX = Regex(
            "^(?:share|send)(?:\\s+(?:it|this|that))?\\s+(?:to|on|with)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SHARE_PHOTO_HINGLISH_REGEX = Regex(
            "^(?:(?:is|इस)\\s+)?(\\S+)\\s+(?:photo|फोटो)(?:\\s+(?:ko|को))?\\s+(.+?)\\s+(?:ko|को)\\s+(?:send|share|bhej|bhejo|भेज|भेजो)(?:\\s+(?:kar|karo|do|दो|करो))?$",
            RegexOption.IGNORE_CASE
        )
        private val DIRECT_THIS_PHOTO_HINGLISH_REGEX = Regex(
            "^(?:is|इस)\\s+(?:photo|फोटो)\\s+(?:ko|को)\\s+(.+?)\\s+(?:ko|को)\\s+(?:send|share|bhej|bhejo|भेज|भेजो)(?:\\s+(?:kar|karo|do|दो|करो))?$",
            RegexOption.IGNORE_CASE
        )
        private val DIRECT_MESSAGE_HINGLISH_REGEX = Regex(
            "^(.+?)\\s+(?:ko|को)\\s+(.+?)\\s+(?:message|मैसेज)\\s+(?:send|bhej|bhejo|भेज|भेजो)(?:\\s+(?:karo|do|दो|करो))?$",
            RegexOption.IGNORE_CASE
        )
        private val SCROLL_CLAUSE_REGEX = Regex("^(?:scroll\\s+)?(up|down)$", RegexOption.IGNORE_CASE)
        private val SCROLL_HINGLISH_CLAUSE_REGEX = Regex(
            "^(niche|neeche|upar|नीचे|ऊपर)(?:\\s+(?:scroll|स्क्रॉल))?(?:\\s+(?:karo|करो))?$",
            RegexOption.IGNORE_CASE
        )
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
            "^screenshot\\s+(?:lekar|le\\s+kar|lo\\s+aur|le\\s+lo\\s+aur)\\s+(.+?)\\s+ko\\s+(?:send|share|bhej|bhejo)(?:\\s+(?:kar|karo|kr|kro|do))?(?:\\s+(?:on|via)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        )
        private val SCREENSHOT_HINDI_REGEX = Regex(
            "^स्क्रीनशॉट\\s+(?:लेकर|ले\\s+कर|लो\\s+और|ले\\s+लो\\s+और)\\s+(.+?)\\s+को\\s+(?:भेजो|भेज\\s+दो|सेन्ड\\s+करो|शेयर\\s+करो|send|share)(?:\\s+(?:on|via|पर)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        )
        private val APP_SUFFIX_REGEX = Regex("\\s+(?:on|via)\\s+([A-Za-z0-9\\s]+)$", RegexOption.IGNORE_CASE)

        /**
         * Matches English, Hinglish, and Devanagari screenshot+share commands (e.g.
         * `"take screenshot and share it to Anshika"`, `"screenshot lekar Anshika ko bhejo"`,
         * `"स्क्रीनशॉट लेकर Anshika को भेजो"`).
         */
        fun parseScreenshotAndShareCommand(rawCommand: String): ScreenshotShareRequest? {
            val cleaned = LocalCommandRouter.normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!', ',', '।')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty()) return null

            val hinglishOrHindi = SCREENSHOT_HINGLISH_REGEX.matchEntire(cleaned)
                ?: SCREENSHOT_HINDI_REGEX.matchEntire(cleaned)
            if (hinglishOrHindi != null) {
                val contact = hinglishOrHindi.groupValues[1].trim()
                val app = hinglishOrHindi.groupValues.getOrNull(2)?.trim().orEmpty().ifEmpty { "WhatsApp" }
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

        private fun parseDirectShareOrMessageCommand(rawCommand: String): List<SubTask>? {
            val cleaned = LocalCommandRouter.normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!', ',', '।')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty()) return null

            DIRECT_THIS_PHOTO_HINGLISH_REGEX.matchEntire(cleaned)?.let { match ->
                val contact = match.groupValues[1].trim()
                if (contact.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SHARE_TO, target = contact, text = "photo"))
                }
            }
            DIRECT_MESSAGE_HINGLISH_REGEX.matchEntire(cleaned)?.let { match ->
                val contact = match.groupValues[1].trim()
                val msg = match.groupValues[2].trim()
                if (contact.isNotEmpty() && msg.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SHARE_TO, target = contact, text = msg))
                }
            }
            return null
        }

        /**
         * Deterministic 0ms regex splitter for clear multi-step clauses joined by `and` / `then` / `aur`.
         */
        fun parseRegexSplit(rawCommand: String): List<SubTask>? {
            val cleaned = LocalCommandRouter.normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!', '।')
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
                val parsedList = parseSingleOrDualClause(clause, isFirstClause = index == 0) ?: return null
                out.addAll(parsedList)
            }
            return out.takeIf { it.size >= 2 }
        }

        private fun parseSingleOrDualClause(clause: String, isFirstClause: Boolean): List<SubTask>? {
            SHARE_PHOTO_HINGLISH_REGEX.matchEntire(clause)?.let { match ->
                val ordinalRaw = match.groupValues[1].trim()
                val contact = match.groupValues[2].trim()
                val ord = MultilingualNormalizer.normalizeOrdinalToken(ordinalRaw)
                if (contact.isNotEmpty() && ord.isNotEmpty()) {
                    return listOf(
                        SubTask(type = SubTaskType.SELECT_ITEM, target = ord),
                        SubTask(type = SubTaskType.SHARE_TO, target = contact)
                    )
                }
            }
            if (isFirstClause) {
                OPEN_APP_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                    val app = match.groupValues[1].trim()
                    if (app.isNotEmpty()) {
                        return listOf(SubTask(type = SubTaskType.OPEN_APP, target = app))
                    }
                }
                OPEN_APP_HINGLISH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                    val app = match.groupValues[1].trim()
                    if (app.isNotEmpty()) {
                        return listOf(SubTask(type = SubTaskType.OPEN_APP, target = app))
                    }
                }
            }
            SEARCH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SEARCH_AND_SELECT, target = q, query = q))
                }
            }
            SEARCH_HINGLISH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SEARCH_AND_SELECT, target = q, query = q))
                }
            }
            SHARE_TO_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val dest = match.groupValues[1].trim()
                if (dest.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SHARE_TO, target = dest))
                }
            }
            CALL_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val contact = match.groupValues[1].trim()
                if (contact.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.CALL, target = contact))
                }
            }
            CALL_HINGLISH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val contact = match.groupValues[1].trim()
                if (contact.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.CALL, target = contact))
                }
            }
            SCROLL_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val dir = match.groupValues[1].lowercase()
                return listOf(SubTask(type = SubTaskType.SCROLL, target = dir))
            }
            SCROLL_HINGLISH_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val dirWord = match.groupValues[1].lowercase()
                val dir = if (dirWord == "upar" || dirWord == "ऊपर") "up" else "down"
                return listOf(SubTask(type = SubTaskType.SCROLL, target = dir))
            }
            SELECT_CLAUSE_REGEX.matchEntire(clause)?.let { match ->
                val item = match.groupValues[1].trim()
                if (item.isNotEmpty()) {
                    return listOf(SubTask(type = SubTaskType.SELECT_ITEM, target = item))
                }
            }
            return null
        }
    }
}
