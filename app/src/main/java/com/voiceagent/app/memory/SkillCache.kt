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
 */
data class SkillMatch(
    val skill: LearnedSkill,
    val extractedVar1: String
)

/**
 * Lightweight JSON store (`filesDir/learned_skills.json`) for compile-once, replay-forever skills.
 */
object SkillCache {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "learned_skills.json"
    private const val VAR_PLACEHOLDER = "{var1}"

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
            _skillsFlow.value = parsed
            return parsed
        }
    }

    /**
     * Finds a saved [LearnedSkill] matching [command] and extracts `{var1}` if present.
     */
    fun findMatch(context: Context, command: String): SkillMatch? {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return null

        val normalizedCommand = normalizeCommand(trimmed)
        val skills = loadSkills(context)
        var bestMatch: SkillMatch? = null

        for (skill in skills) {
            if (!skill.pattern.contains(VAR_PLACEHOLDER)) {
                if (normalizedCommand == skill.pattern) {
                    return SkillMatch(skill = skill, extractedVar1 = "")
                }
                continue
            }

            val varValue = extractVariableValue(skill.pattern, trimmed) ?: continue
            if (bestMatch == null || skill.pattern.length > bestMatch.skill.pattern.length) {
                bestMatch = SkillMatch(skill = skill, extractedVar1 = varValue)
            }
        }

        return bestMatch
    }

    /**
     * Compiles and persists a [LearnedSkill] from [goal] and [steps] (requires >= 2 steps).
     */
    fun learnFromExecution(
        context: Context,
        goal: String,
        steps: List<SkillStep>
    ): LearnedSkill? {
        if (steps.size < 2) {
            return null
        }

        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) {
            return null
        }

        var parameterized = false
        var pattern = normalizeCommand(trimmedGoal)
        val normalizedSteps = steps.map { step ->
            if (!parameterized && step.action == ACTION_TYPE_INPUT && step.valueTemplate.isNotBlank()) {
                val normalizedTyped = normalizeCommand(step.valueTemplate)
                if (normalizedTyped.isNotEmpty() && pattern.contains(normalizedTyped)) {
                    pattern = replaceFirstWordMatch(pattern, normalizedTyped, VAR_PLACEHOLDER)
                    parameterized = true
                    step.copy(valueTemplate = VAR_PLACEHOLDER)
                } else {
                    step
                }
            } else {
                step
            }
        }

        if (pattern.isBlank()) {
            return null
        }

        val appName = normalizedSteps
            .firstOrNull { it.action == ACTION_OPEN_APP }
            ?.targetLabel
            .orEmpty()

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

    private fun extractVariableValue(pattern: String, originalCommand: String): String? {
        val parts = pattern.split(VAR_PLACEHOLDER, limit = 2)
        if (parts.size != 2) return null

        val prefixWords = parts[0].trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val suffixWords = parts[1].trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }

        val prefixRegex = if (prefixWords.isEmpty()) {
            ""
        } else {
            prefixWords.joinToString("[\\s,]+") { Regex.escape(it) } + "[\\s,]+"
        }
        val suffixRegex = if (suffixWords.isEmpty()) {
            ""
        } else {
            "[\\s,]+" + suffixWords.joinToString("[\\s,]+") { Regex.escape(it) }
        }

        val fullRegex = Regex(
            "^$prefixRegex(.+?)$suffixRegex[.!?]*$",
            RegexOption.IGNORE_CASE
        )
        val match = fullRegex.matchEntire(originalCommand.trim()) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    private fun replaceFirstWordMatch(text: String, target: String, replacement: String): String {
        val idx = text.indexOf(target)
        if (idx < 0) return text
        return text.substring(0, idx) + replacement + text.substring(idx + target.length)
    }

    private fun normalizeCommand(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace(Regex("[,\\.!?;:]+"), " ")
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

    const val ACTION_OPEN_APP = "open_app"
    const val ACTION_CLICK_LABEL = "click_label"
    const val ACTION_TYPE_INPUT = "type_input"
    const val ACTION_SCROLL = "scroll"

    private val WHITESPACE_REGEX = Regex("\\s+")
}
