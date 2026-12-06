package com.voiceagent.app.memory

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Single replayable UI step inside a [LearnedSkill].
 */
data class SkillStep(
    val action: String,
    val targetLabel: String,
    val valueTemplate: String = ""
)

/**
 * Persisted multi-step workflow compiled from a successful Gemini execution.
 */
data class LearnedSkill(
    val id: String,
    val pattern: String,
    val appName: String,
    val steps: List<SkillStep>,
    val useCount: Int = 0
)

/**
 * Result of matching a user command against a saved [LearnedSkill].
 * Supports multiple variables (`{var1}`, `{var2}`, ...).
 */
data class SkillMatch(
    val skill: LearnedSkill,
    val variables: Map<String, String> = emptyMap(),
    val extractedVar1: String = variables["{var1}"].orEmpty()
) {
    /**
     * Replaces every saved placeholder (`{var1}`, `{var2}`, ...) in [template] with its extracted value.
     */
    fun resolveTemplate(template: String): String {
        if (template.isEmpty() || variables.isEmpty()) return template
        var resolved = template
        for ((placeholder, value) in variables) {
            resolved = resolved.replace(placeholder, value)
        }
        return resolved
    }
}

/**
 * Lightweight JSON store (`filesDir/learned_skills.json`) for compile-once, replay-forever skills.
 */
object SkillCache {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "learned_skills.json"

    private val lock = Any()
    private val _skillsFlow = MutableStateFlow<List<LearnedSkill>>(emptyList())
    val skillsFlow: StateFlow<List<LearnedSkill>> = _skillsFlow.asStateFlow()

    /**
     * Loads all saved skills from disk and updates [skillsFlow].
     */
    fun loadSkills(context: Context): List<LearnedSkill> {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (!file.exists()) {
                _skillsFlow.value = emptyList()
                return emptyList()
            }

            val parsed = try {
                val raw = file.readText(Charsets.UTF_8)
                parseSkillsJson(raw)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read $FILE_NAME", e)
                emptyList()
            }
            val cleaned = filterCorruptSkills(parsed)
            if (cleaned.size != parsed.size) {
                Log.i(TAG, "Pruned ${parsed.size - cleaned.size} corrupt skill(s) on load")
                writeSkills(context, cleaned)
            }
            _skillsFlow.value = cleaned
            return cleaned
        }
    }

    /**
     * Finds a saved [LearnedSkill] matching [command] (tolerating punctuation & filler words)
     * and extracts `{var1}`, `{var2}`, ... if present.
     */
    fun findMatch(context: Context, command: String): SkillMatch? {
        val normalizedCmd = normalizeCommand(command)
        if (normalizedCmd.isEmpty()) return null

        val skills = loadSkills(context)
        var bestMatch: SkillMatch? = null
        var bestScore = -1

        for (skill in skills) {
            val placeholders = PLACEHOLDER_REGEX.findAll(skill.pattern).map { it.value }.toList()
            if (placeholders.isEmpty()) {
                val cleanPattern = stripFillerWords(normalizeCommand(skill.pattern))
                val cleanCommand = stripFillerWords(normalizedCmd)
                if (cleanPattern.isNotEmpty() && cleanPattern == cleanCommand) {
                    val score = cleanPattern.length + 100
                    if (score > bestScore) {
                        bestScore = score
                        bestMatch = SkillMatch(skill = skill, variables = emptyMap())
                    }
                }
                continue
            }

            val extractedVars = extractVariables(skill.pattern, placeholders, normalizedCmd) ?: continue
            val staticLength = PLACEHOLDER_REGEX.replace(skill.pattern, "").trim().length
            val score = staticLength + placeholders.size
            if (score > bestScore) {
                bestScore = score
                bestMatch = SkillMatch(skill = skill, variables = extractedVars)
            }
        }

        return bestMatch
    }

    /**
     * Compiles and persists a multi-variable [LearnedSkill] from [goal] and [steps]
     * (requires at least 2 real UI actions: click/type/open_app).
     */
    fun learnFromExecution(
        context: Context,
        goal: String,
        steps: List<SkillStep>,
        visitedPackages: Collection<String> = emptyList()
    ): LearnedSkill? {
        val realUiActionCount = steps.count {
            it.action == ACTION_OPEN_APP ||
                it.action == ACTION_CLICK_LABEL ||
                it.action == ACTION_TYPE_INPUT
        }
        if (steps.size < 2 || realUiActionCount < 2) {
            return null
        }
        if (hasRepeatedClickInARow(steps)) {
            Log.w(TAG, "Skipping skill save: repeated click on identical label 3+ times")
            return null
        }
        if (neverLeftAssistantApp(visitedPackages)) {
            Log.w(TAG, "Skipping skill save: workflow never left $ASSISTANT_PACKAGE")
            return null
        }

        val normalizedGoal = normalizeCommand(goal)
        if (normalizedGoal.isEmpty() || NOTIFICATION_SKILL_REGEX.containsMatchIn(normalizedGoal)) {
            return null
        }

        val appName = steps
            .firstOrNull { it.action == ACTION_OPEN_APP }
            ?.targetLabel
            .orEmpty()
        val normalizedAppName = normalizeCommand(appName)

        // Gather distinct variable values (typed inputs or non-generic clicked targets) appearing in the goal.
        val candidateValues = collectCandidateVariables(steps, normalizedGoal, normalizedAppName)
        val matchedSpans = findNonOverlappingGoalSpans(normalizedGoal, candidateValues)

        val valueToPlaceholder = linkedMapOf<String, String>()
        val finalSpans = mutableListOf<GoalVariableSpan>()
        matchedSpans.forEachIndexed { index, span ->
            val placeholder = "{var${index + 1}}"
            valueToPlaceholder[span.normalizedValue] = placeholder
            finalSpans.add(span.copy(placeholder = placeholder))
        }

        // Replace spans right-to-left so character indices stay valid.
        val patternBuilder = StringBuilder(normalizedGoal)
        for (span in finalSpans.sortedByDescending { it.start }) {
            patternBuilder.replace(span.start, span.end, span.placeholder)
        }
        val pattern = patternBuilder.toString().replace(WHITESPACE_REGEX, " ").trim()
        if (pattern.isBlank()) {
            return null
        }

        val normalizedSteps = steps.map { step ->
            when (step.action) {
                ACTION_TYPE_INPUT -> {
                    val normTyped = normalizeCommand(step.valueTemplate)
                    val placeholder = valueToPlaceholder[normTyped]
                    if (placeholder != null) {
                        step.copy(valueTemplate = placeholder)
                    } else {
                        step
                    }
                }
                ACTION_CLICK_LABEL -> {
                    val normClicked = normalizeCommand(step.targetLabel)
                    val placeholder = valueToPlaceholder[normClicked]
                    if (placeholder != null) {
                        step.copy(targetLabel = placeholder)
                    } else {
                        step
                    }
                }
                else -> step
            }
        }

        return synchronized(lock) {
            val existing = loadSkills(context).toMutableList()
            val existingIdx = existing.indexOfFirst { it.pattern == pattern }
            val savedSkill = if (existingIdx >= 0) {
                val prev = existing[existingIdx]
                val updated = prev.copy(
                    appName = appName.ifEmpty { prev.appName },
                    steps = normalizedSteps
                )
                existing[existingIdx] = updated
                updated
            } else {
                val created = LearnedSkill(
                    id = UUID.randomUUID().toString().take(8),
                    pattern = pattern,
                    appName = appName,
                    steps = normalizedSteps,
                    useCount = 1
                )
                existing.add(0, created)
                created
            }
            writeSkills(context, existing)
            savedSkill
        }
    }

    /**
     * Increments [LearnedSkill.useCount] after a successful replay.
     */
    fun incrementUseCount(context: Context, skillId: String) {
        synchronized(lock) {
            val updated = loadSkills(context).map { skill ->
                if (skill.id == skillId) skill.copy(useCount = skill.useCount + 1) else skill
            }
            writeSkills(context, updated)
        }
    }

    /**
     * Removes a learned skill by [skillId].
     */
    fun deleteSkill(context: Context, skillId: String) {
        synchronized(lock) {
            val filtered = loadSkills(context).filterNot { it.id == skillId }
            writeSkills(context, filtered)
        }
    }

    private data class GoalVariableSpan(
        val normalizedValue: String,
        val start: Int,
        val end: Int,
        val placeholder: String = ""
    )

    private fun collectCandidateVariables(
        steps: List<SkillStep>,
        normalizedGoal: String,
        normalizedAppName: String
    ): List<String> {
        val unique = linkedSetOf<String>()
        for (step in steps) {
            when (step.action) {
                ACTION_TYPE_INPUT -> {
                    val candidate = normalizeCommand(step.valueTemplate)
                    if (isValidVariableCandidate(candidate, normalizedGoal, normalizedAppName, allowShortWord = true)) {
                        unique.add(candidate)
                    }
                }
                ACTION_CLICK_LABEL -> {
                    val candidate = normalizeCommand(step.targetLabel)
                    if (candidate !in GENERIC_UI_LABELS &&
                        isValidVariableCandidate(candidate, normalizedGoal, normalizedAppName, allowShortWord = false)
                    ) {
                        unique.add(candidate)
                    }
                }
            }
        }
        return unique.toList()
    }

    private fun isValidVariableCandidate(
        candidate: String,
        normalizedGoal: String,
        normalizedAppName: String,
        allowShortWord: Boolean
    ): Boolean {
        if (candidate.isEmpty()) return false
        if (candidate == normalizedAppName) return false
        if (candidate in FILLER_WORDS) return false
        val isDigits = candidate.all { it.isDigit() }
        if (!isDigits && !allowShortWord && candidate.length < 2) return false
        if (!isDigits && candidate.length < 2) return false
        return findWholePhraseRange(normalizedGoal, candidate) != null
    }

    private fun findNonOverlappingGoalSpans(
        normalizedGoal: String,
        candidates: List<String>
    ): List<GoalVariableSpan> {
        val rawMatches = mutableListOf<GoalVariableSpan>()
        for (candidate in candidates) {
            val range = findWholePhraseRange(normalizedGoal, candidate) ?: continue
            rawMatches.add(
                GoalVariableSpan(
                    normalizedValue = candidate,
                    start = range.first,
                    end = range.last + 1
                )
            )
        }

        // Order left-to-right by appearance in the user's command; prefer longer match on tie.
        val sorted = rawMatches.sortedWith(
            compareBy<GoalVariableSpan>({ it.start }, { -(it.end - it.start) })
        )

        val accepted = mutableListOf<GoalVariableSpan>()
        var lastEnd = -1
        for (span in sorted) {
            if (span.start >= lastEnd) {
                accepted.add(span)
                lastEnd = span.end
            }
        }
        return accepted
    }

    private fun findWholePhraseRange(haystack: String, needle: String): IntRange? {
        val regex = Regex("(?:^|\\s)(${Regex.escape(needle)})(?=\\s|$)")
        val match = regex.find(haystack) ?: return null
        val group = match.groups[1] ?: return null
        return group.range
    }

    private fun extractVariables(
        pattern: String,
        placeholders: List<String>,
        normalizedCommand: String
    ): Map<String, String>? {
        val staticSegments = pattern.split(PLACEHOLDER_REGEX)
        if (staticSegments.size != placeholders.size + 1) {
            return null
        }

        val regexBuilder = StringBuilder("^")
        regexBuilder.append(OPTIONAL_FILLER_PREFIX_REGEX)

        for (i in placeholders.indices) {
            val segRegex = buildFlexibleStaticRegex(staticSegments[i])
            if (segRegex.isNotEmpty()) {
                regexBuilder.append(segRegex)
                regexBuilder.append("(?:\\s+|\\b)")
                regexBuilder.append(OPTIONAL_FILLER_PREFIX_REGEX)
            }
            regexBuilder.append("(.+?)")
            if (i < placeholders.lastIndex || staticSegments[i + 1].trim().isNotEmpty()) {
                regexBuilder.append("(?:\\s+(?:please|kindly|rupees|rupee|rs|inr))*\\s+")
            } else {
                regexBuilder.append("(?:\\s+(?:please|kindly|rupees|rupee|rs|inr))*")
            }
        }

        val tailRegex = buildFlexibleStaticRegex(staticSegments.last())
        if (tailRegex.isNotEmpty()) {
            regexBuilder.append(tailRegex)
        }
        regexBuilder.append(OPTIONAL_FILLER_SUFFIX_REGEX)
        regexBuilder.append("$")

        val compiled = try {
            Regex(regexBuilder.toString(), RegexOption.IGNORE_CASE)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compile skill regex for pattern '$pattern'", e)
            return null
        }

        val match = compiled.matchEntire(normalizedCommand) ?: return null
        val extracted = linkedMapOf<String, String>()
        for (i in placeholders.indices) {
            val rawVal = match.groupValues.getOrNull(i + 1)?.trim().orEmpty()
            val cleanedVal = cleanCapturedVariable(rawVal)
            if (cleanedVal.isEmpty()) return null
            extracted[placeholders[i]] = cleanedVal
        }
        return extracted
    }

    private fun buildFlexibleStaticRegex(segment: String): String {
        val words = normalizeCommand(segment)
            .split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""

        val mandatory = words.filter { it !in FILLER_WORDS }
        if (mandatory.isEmpty()) {
            return "(?:" + words.joinToString("\\s+") { Regex.escape(it) } + ")?"
        }

        val parts = mutableListOf<String>()
        for (word in words) {
            val escaped = Regex.escape(word)
            if (word in FILLER_WORDS) {
                if (parts.isNotEmpty()) {
                    parts.add("(?:\\s+$escaped)?")
                } else {
                    parts.add("(?:$escaped\\s+)?")
                }
            } else {
                if (parts.isNotEmpty()) {
                    parts.add("\\s+")
                }
                parts.add(escaped)
            }
        }
        return parts.joinToString("")
            .replace("\\s+(?:\\s+", "(?:\\s+")
    }

    private fun cleanCapturedVariable(raw: String): String {
        val words = raw.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }.toMutableList()
        while (words.isNotEmpty() && words.last() in TRAILING_UNIT_WORDS) {
            words.removeAt(words.lastIndex)
        }
        return words.joinToString(" ").trim()
    }

    private fun stripFillerWords(normalized: String): String {
        return normalized
            .split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() && it !in FILLER_WORDS }
            .joinToString(" ")
    }

    private fun normalizeCommand(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace(Regex("[,\\.!?;:\"'₹]+"), " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun writeSkills(context: Context, skills: List<LearnedSkill>) {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        try {
            val array = JSONArray()
            for (skill in skills) {
                val stepsArray = JSONArray()
                for (step in skill.steps) {
                    stepsArray.put(
                        JSONObject()
                            .put("action", step.action)
                            .put("targetLabel", step.targetLabel)
                            .put("valueTemplate", step.valueTemplate)
                    )
                }
                array.put(
                    JSONObject()
                        .put("id", skill.id)
                        .put("pattern", skill.pattern)
                        .put("appName", skill.appName)
                        .put("useCount", skill.useCount)
                        .put("steps", stepsArray)
                )
            }
            file.writeText(array.toString(2), Charsets.UTF_8)
            _skillsFlow.value = skills
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $FILE_NAME", e)
        }
    }

    private fun parseSkillsJson(raw: String): List<LearnedSkill> {
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        val out = mutableListOf<LearnedSkill>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val stepsArray = obj.optJSONArray("steps") ?: JSONArray()
            val steps = mutableListOf<SkillStep>()
            for (j in 0 until stepsArray.length()) {
                val sObj = stepsArray.optJSONObject(j) ?: continue
                val action = sObj.optString("action").trim()
                if (action.isEmpty()) continue
                steps.add(
                    SkillStep(
                        action = action,
                        targetLabel = sObj.optString("targetLabel"),
                        valueTemplate = sObj.optString("valueTemplate")
                    )
                )
            }
            val pattern = obj.optString("pattern").trim()
            if (pattern.isEmpty() || steps.isEmpty()) continue
            out.add(
                LearnedSkill(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                    pattern = pattern,
                    appName = obj.optString("appName"),
                    steps = steps,
                    useCount = obj.optInt("useCount", 0)
                )
            )
        }
        return out
    }

    /**
     * Returns true when [steps] clicks the exact same non-empty label [minRunLength]+ times in a row.
     */
    internal fun hasRepeatedClickInARow(
        steps: List<SkillStep>,
        minRunLength: Int = 3
    ): Boolean {
        var lastLabel = ""
        var consecutiveCount = 0
        for (step in steps) {
            if (step.action == ACTION_CLICK_LABEL) {
                val normalized = normalizeCommand(step.targetLabel)
                if (normalized.isNotEmpty() && normalized == lastLabel) {
                    consecutiveCount++
                    if (consecutiveCount >= minRunLength) {
                        return true
                    }
                } else {
                    lastLabel = normalized
                    consecutiveCount = if (normalized.isNotEmpty()) 1 else 0
                }
            } else {
                lastLabel = ""
                consecutiveCount = 0
            }
        }
        return false
    }

    /**
     * Returns true when [visitedPackages] was recorded and never left [ASSISTANT_PACKAGE].
     */
    internal fun neverLeftAssistantApp(visitedPackages: Collection<String>): Boolean {
        if (visitedPackages.isEmpty()) return false
        return visitedPackages.all { it.trim().equals(ASSISTANT_PACKAGE, ignoreCase = true) }
    }

    /**
     * Filters out corrupt notification skills or 3+ identical repeated-click loops.
     */
    internal fun filterCorruptSkills(skills: List<LearnedSkill>): List<LearnedSkill> {
        return skills.filterNot { skill ->
            NOTIFICATION_SKILL_REGEX.containsMatchIn(skill.pattern) ||
                hasRepeatedClickInARow(skill.steps)
        }
    }

    const val ASSISTANT_PACKAGE = "com.voiceagent.app"
    const val ACTION_OPEN_APP = "open_app"
    const val ACTION_CLICK_LABEL = "click_label"
    const val ACTION_TYPE_INPUT = "type_input"
    const val ACTION_SCROLL = "scroll"

    private val NOTIFICATION_SKILL_REGEX = Regex("\\bnotifications?\\b", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PLACEHOLDER_REGEX = Regex("\\{var\\d+\\}")
    private const val OPTIONAL_FILLER_PREFIX_REGEX =
        "(?:(?:please|kindly|just|for|the|a|an|rupees|rupee|rs|inr)\\s+)*"
    private const val OPTIONAL_FILLER_SUFFIX_REGEX =
        "(?:\\s+(?:please|kindly|rupees|rupee|rs|inr))*"

    private val FILLER_WORDS = setOf(
        "please", "kindly", "just", "rupees", "rupee", "rs", "inr", "for", "the", "a", "an"
    )
    private val TRAILING_UNIT_WORDS = setOf(
        "please", "kindly", "rupees", "rupee", "rs", "inr"
    )
    private val GENERIC_UI_LABELS = setOf(
        "save", "send", "pay", "delete", "confirm", "cancel", "ok", "next", "done",
        "search", "add", "new", "create", "note", "notes", "back", "close", "open",
        "edit", "select", "continue", "allow", "yes", "no", "skip", "submit", "apply",
        "you gave", "you got", "add customer", "new note", "save note"
    )
}
