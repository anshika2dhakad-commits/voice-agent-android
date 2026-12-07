package com.voiceagent.app.memory

import android.content.Context
import android.util.Log
import com.voiceagent.app.brain.MultilingualNormalizer
import com.voiceagent.app.utils.FileLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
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
 * Persisted multi-step parameterized workflow compiled from a successful agent execution.
 */
data class LearnedSkill(
    val id: String,
    val pattern: String,
    val appName: String,
    val steps: List<SkillStep>,
    val useCount: Int = 0,
    val lastUsedAt: Long = 0L
)

/**
 * Result of matching a user command against a saved [LearnedSkill].
 * Supports `{ordinal}`, `{contact}`, `{query}`, `{text}`, `{app}` (and `{varN}`).
 */
data class SkillMatch(
    val skill: LearnedSkill,
    val variables: Map<String, String> = emptyMap(),
    val extractedVar1: String = variables["{contact}"]
        ?: variables["{query}"]
        ?: variables["{text}"]
        ?: variables["{var1}"].orEmpty()
) {
    /**
     * Replaces every saved placeholder in [template] with its extracted runtime value.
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
 * Persistent store (`filesDir/learned_skills.json`) for parameterized, reusable UI workflows.
 */
object SkillCache {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "learned_skills.json"
    private const val JACCARD_MATCH_THRESHOLD = 0.85

    private val lock = Any()
    private val _skillsFlow = MutableStateFlow<List<LearnedSkill>>(emptyList())
    val skillsFlow: StateFlow<List<LearnedSkill>> = _skillsFlow.asStateFlow()

    /**
     * Loads all saved skills from [context]'s files directory, prunes corrupt entries, and updates [skillsFlow].
     */
    fun loadSkills(context: Context): List<LearnedSkill> {
        return loadSkillsFromDir(context.applicationContext.filesDir)
    }

    internal fun loadSkillsFromDir(dir: File): List<LearnedSkill> {
        synchronized(lock) {
            val file = File(dir, FILE_NAME)
            if (!file.exists()) {
                _skillsFlow.value = emptyList()
                return emptyList()
            }
            val parsed = try {
                parseSkillsJson(file.readText(Charsets.UTF_8))
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed reading $FILE_NAME", e)
                emptyList()
            }
            val cleaned = filterCorruptSkills(parsed)
            if (cleaned.size != parsed.size) {
                FileLogger.i(TAG, "Pruned ${parsed.size - cleaned.size} corrupt skill(s) on load")
                writeSkillsToFile(file, cleaned)
            }
            _skillsFlow.value = cleaned
            return cleaned
        }
    }

    /**
     * Finds a matching [LearnedSkill] for [command] using normalized pattern matching and >=0.85
     * Jaccard similarity fallback, extracting live slot values.
     */
    fun findMatch(context: Context, command: String): SkillMatch? {
        val skills = loadSkills(context)
        return findMatch(command = command, skills = skills)
    }

    internal fun findMatchInDir(dir: File, command: String): SkillMatch? {
        return findMatch(command = command, skills = loadSkillsFromDir(dir))
    }

    fun findMatch(command: String, skills: List<LearnedSkill>): SkillMatch? {
        val normalizedCmd = normalizeCommand(command)
        if (normalizedCmd.isEmpty() || skills.isEmpty()) return null

        var bestMatch: SkillMatch? = null
        var bestScore = -1.0

        for (skill in skills) {
            val placeholders = PLACEHOLDER_REGEX.findAll(skill.pattern).map { it.value }.toList()
            if (placeholders.isEmpty()) {
                val patternNorm = normalizeCommand(skill.pattern)
                if (patternNorm == normalizedCmd) {
                    val score = patternNorm.length + 100.0
                    if (score > bestScore) {
                        bestScore = score
                        bestMatch = SkillMatch(skill = skill, variables = emptyMap())
                    }
                    continue
                }
                val sim = computeTokenJaccard(patternNorm, normalizedCmd)
                if (sim >= JACCARD_MATCH_THRESHOLD) {
                    val score = sim * 50.0 + patternNorm.length
                    if (score > bestScore) {
                        bestScore = score
                        bestMatch = SkillMatch(skill = skill, variables = emptyMap())
                    }
                }
                continue
            }

            val extractedVars = extractVariables(
                pattern = skill.pattern,
                placeholders = placeholders,
                normalizedCommand = normalizedCmd,
                originalCommand = command
            )
            if (extractedVars != null) {
                val staticLength = PLACEHOLDER_REGEX.replace(skill.pattern, "").trim().length
                val score = staticLength + placeholders.size * 10.0
                if (score > bestScore) {
                    bestScore = score
                    bestMatch = SkillMatch(skill = skill, variables = extractedVars)
                }
                continue
            }

            // Fuzzy fallback when extra optional words differ slightly but non-slot structure matches >= 0.85
            val fuzzyVars = extractVariablesFuzzy(
                pattern = skill.pattern,
                placeholders = placeholders,
                normalizedCommand = normalizedCmd,
                originalCommand = command
            )
            if (fuzzyVars != null) {
                val staticLength = PLACEHOLDER_REGEX.replace(skill.pattern, "").trim().length
                val score = staticLength + placeholders.size * 5.0
                if (score > bestScore) {
                    bestScore = score
                    bestMatch = SkillMatch(skill = skill, variables = fuzzyVars)
                }
            }
        }

        return bestMatch
    }

    /**
     * Compiles and persists a parameterized, deduplicated [LearnedSkill] from [goal] and [steps].
     */
    fun learnFromExecution(
        context: Context,
        goal: String,
        steps: List<SkillStep>,
        visitedPackages: Collection<String> = emptyList(),
        failedStepCount: Int = 0,
        wasCancelled: Boolean = false
    ): LearnedSkill? {
        return learnFromExecutionInDir(
            dir = context.applicationContext.filesDir,
            goal = goal,
            steps = steps,
            visitedPackages = visitedPackages,
            failedStepCount = failedStepCount,
            wasCancelled = wasCancelled
        )
    }

    internal fun learnFromExecutionInDir(
        dir: File,
        goal: String,
        steps: List<SkillStep>,
        visitedPackages: Collection<String> = emptyList(),
        failedStepCount: Int = 0,
        wasCancelled: Boolean = false
    ): LearnedSkill? {
        if (wasCancelled || failedStepCount >= 2) {
            return null
        }
        val realUiActionCount = steps.count {
            it.action == ACTION_OPEN_APP ||
                it.action == ACTION_CLICK_LABEL ||
                it.action == ACTION_TYPE_INPUT ||
                it.action == ACTION_SELECT_GRID_ITEM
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
        if (isNoisyOrGarbledGoal(goal)) {
            return null
        }

        val normalizedGoal = normalizeCommand(goal)
        if (normalizedGoal.isEmpty() || NOTIFICATION_SKILL_REGEX.containsMatchIn(normalizedGoal)) {
            return null
        }

        val compiled = parameterizeSkill(normalizedGoal, steps) ?: return null

        synchronized(lock) {
            val file = File(dir, FILE_NAME)
            val existing = loadSkillsFromDir(dir).toMutableList()
            val duplicateIdx = existing.indexOfFirst { prev ->
                prev.pattern == compiled.pattern ||
                    (PLACEHOLDER_REGEX.findAll(prev.pattern).map { it.value }.toList() ==
                        PLACEHOLDER_REGEX.findAll(compiled.pattern).map { it.value }.toList() &&
                        computeTokenJaccard(
                            PLACEHOLDER_REGEX.replace(prev.pattern, ""),
                            PLACEHOLDER_REGEX.replace(compiled.pattern, "")
                        ) >= 0.90)
            }
            val now = System.currentTimeMillis()
            val savedSkill = if (duplicateIdx >= 0) {
                val prev = existing[duplicateIdx]
                val updated = prev.copy(
                    pattern = compiled.pattern,
                    appName = compiled.appName.ifEmpty { prev.appName },
                    steps = compiled.steps,
                    useCount = maxOf(1, prev.useCount),
                    lastUsedAt = now
                )
                existing[duplicateIdx] = updated
                updated
            } else {
                val created = LearnedSkill(
                    id = UUID.randomUUID().toString().take(8),
                    pattern = compiled.pattern,
                    appName = compiled.appName,
                    steps = compiled.steps,
                    useCount = 1,
                    lastUsedAt = now
                )
                existing.add(0, created)
                created
            }
            writeSkillsToFile(file, existing)
            return savedSkill
        }
    }

    /**
     * Increments [LearnedSkill.useCount], updates `lastUsedAt`, and persists immediately.
     */
    fun incrementUseCount(context: Context, skillId: String): Int {
        return incrementUseCountInDir(context.applicationContext.filesDir, skillId)
    }

    internal fun incrementUseCountInDir(dir: File, skillId: String): Int {
        synchronized(lock) {
            val file = File(dir, FILE_NAME)
            var updatedCount = 1
            val now = System.currentTimeMillis()
            val updated = loadSkillsFromDir(dir).map { skill ->
                if (skill.id == skillId) {
                    val nextCount = skill.useCount + 1
                    updatedCount = nextCount
                    skill.copy(useCount = nextCount, lastUsedAt = now)
                } else {
                    skill
                }
            }
            writeSkillsToFile(file, updated)
            return updatedCount
        }
    }

    /**
     * Removes a learned skill by [skillId].
     */
    fun deleteSkill(context: Context, skillId: String) {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            val filtered = loadSkills(context).filterNot { it.id == skillId }
            writeSkillsToFile(file, filtered)
        }
    }

    /**
     * Removes all one-use skills (`useCount <= 1`) to keep [SkillCache] tidy.
     */
    fun clearOneUseSkills(context: Context): Int {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            val current = loadSkills(context)
            val kept = current.filter { it.useCount > 1 }
            writeSkillsToFile(file, kept)
            return current.size - kept.size
        }
    }

    private data class CompiledSkillDraft(
        val pattern: String,
        val appName: String,
        val steps: List<SkillStep>
    )

    private data class GoalSlotReplacement(
        val placeholder: String,
        val matchedValue: String,
        val start: Int,
        val end: Int
    )

    private fun parameterizeSkill(
        normalizedGoal: String,
        rawSteps: List<SkillStep>
    ): CompiledSkillDraft? {
        val rawAppName = rawSteps.firstOrNull { it.action == ACTION_OPEN_APP }?.targetLabel.orEmpty()
        val normalizedAppName = normalizeCommand(rawAppName)
        val replacements = mutableListOf<GoalSlotReplacement>()

        // 1) Detect {ordinal} (first/second/third/.../latest/last) in goal
        val ordinalMatch = ORDINAL_TOKEN_REGEX.find(normalizedGoal)
        if (ordinalMatch != null) {
            val group = ordinalMatch.groups[1]
            if (group != null) {
                replacements.add(
                    GoalSlotReplacement(
                        placeholder = SLOT_ORDINAL,
                        matchedValue = group.value,
                        start = group.range.first,
                        end = group.range.last + 1
                    )
                )
            }
        }

        // 2) Detect {contact} clicked after Share / WhatsApp / Phone / Messages / Contacts
        val contactCandidates = collectContactCandidates(rawSteps, normalizedGoal, normalizedAppName)
        for (contact in contactCandidates) {
            val range = findWholePhraseRange(normalizedGoal, contact) ?: continue
            replacements.add(
                GoalSlotReplacement(
                    placeholder = SLOT_CONTACT,
                    matchedValue = contact,
                    start = range.first,
                    end = range.last + 1
                )
            )
            break
        }

        // 3) Detect {query} or {text} from typed inputs
        val isSearchIntent = SEARCH_INTENT_REGEX.containsMatchIn(normalizedGoal)
        for (step in rawSteps) {
            if (step.action != ACTION_TYPE_INPUT) continue
            val candidate = normalizeCommand(step.valueTemplate)
            if (!isValidVariableCandidate(candidate, normalizedGoal, normalizedAppName)) continue
            if (replacements.any { it.matchedValue == candidate }) continue
            val range = findWholePhraseRange(normalizedGoal, candidate) ?: continue
            val hintLower = step.targetLabel.lowercase()
            val slot = if (isSearchIntent || hintLower.contains("search")) SLOT_QUERY else SLOT_TEXT
            if (replacements.none { it.placeholder == slot }) {
                replacements.add(
                    GoalSlotReplacement(
                        placeholder = slot,
                        matchedValue = candidate,
                        start = range.first,
                        end = range.last + 1
                    )
                )
            }
        }

        // 4) Generalize remaining non-generic clicked labels if not yet captured
        var fallbackVarCount = 1
        val hasOrdinalInGoal = replacements.any { it.placeholder == SLOT_ORDINAL }
        for (step in rawSteps) {
            if (step.action != ACTION_CLICK_LABEL) continue
            val candidate = normalizeCommand(stripContactDecorations(step.targetLabel))
            if (candidate in GENERIC_UI_LABELS || candidate in SHARE_APPS) continue
            if (hasOrdinalInGoal && !wasClickedAfterShareOrMessaging(rawSteps, step) && candidate in GRID_MEDIA_NOUNS) continue
            if (PHOTO_TIMESTAMP_REGEX.containsMatchIn(step.targetLabel)) continue
            if (!isValidVariableCandidate(candidate, normalizedGoal, normalizedAppName)) continue
            if (replacements.any { it.matchedValue == candidate }) continue
            val range = findWholePhraseRange(normalizedGoal, candidate) ?: continue
            val placeholder = if (replacements.none { it.placeholder == SLOT_CONTACT } &&
                wasClickedAfterShareOrMessaging(rawSteps, step)
            ) {
                SLOT_CONTACT
            } else {
                "{var${fallbackVarCount++}}"
            }
            replacements.add(
                GoalSlotReplacement(
                    placeholder = placeholder,
                    matchedValue = candidate,
                    start = range.first,
                    end = range.last + 1
                )
            )
        }

        // 5) Parameterize {app} when part of a generic search pattern (e.g., "open {app} and search for {query}")
        val hasQuerySlot = replacements.any { it.placeholder == SLOT_QUERY }
        val shouldGeneralizeApp = normalizedAppName.isNotEmpty() &&
            hasQuerySlot &&
            replacements.none { it.placeholder == SLOT_APP }
        if (shouldGeneralizeApp) {
            val range = findWholePhraseRange(normalizedGoal, normalizedAppName)
            if (range != null) {
                replacements.add(
                    GoalSlotReplacement(
                        placeholder = SLOT_APP,
                        matchedValue = normalizedAppName,
                        start = range.first,
                        end = range.last + 1
                    )
                )
            }
        }

        // Resolve non-overlapping spans sorted by start position
        val accepted = mutableListOf<GoalSlotReplacement>()
        var lastEnd = -1
        for (rep in replacements.sortedWith(compareBy<GoalSlotReplacement>({ it.start }, { -(it.end - it.start) }))) {
            if (rep.start >= lastEnd) {
                accepted.add(rep)
                lastEnd = rep.end
            }
        }

        val patternBuilder = StringBuilder(normalizedGoal)
        for (rep in accepted.sortedByDescending { it.start }) {
            patternBuilder.replace(rep.start, rep.end, rep.placeholder)
        }
        val pattern = patternBuilder.toString().replace(WHITESPACE_REGEX, " ").trim()
        if (pattern.isBlank()) return null

        val valueToSlot = accepted.associate { it.matchedValue to it.placeholder }
        val contactRawValue = accepted.firstOrNull { it.placeholder == SLOT_CONTACT }?.matchedValue
        val hasOrdinal = accepted.any { it.placeholder == SLOT_ORDINAL }
        var replacedOrdinalGrid = false

        val normalizedSteps = rawSteps.map { step ->
            when (step.action) {
                ACTION_OPEN_APP -> {
                    val normApp = normalizeCommand(step.targetLabel)
                    val appSlot = valueToSlot[normApp]
                    if (appSlot == SLOT_APP) step.copy(targetLabel = SLOT_APP) else step
                }
                ACTION_TYPE_INPUT -> {
                    var newValue = step.valueTemplate
                    val normTyped = normalizeCommand(step.valueTemplate)
                    val directSlot = valueToSlot[normTyped]
                    if (directSlot != null) {
                        newValue = directSlot
                    } else if (!contactRawValue.isNullOrEmpty()) {
                        newValue = replaceWholePhraseIgnoreCase(newValue, contactRawValue, SLOT_CONTACT)
                    }
                    step.copy(valueTemplate = newValue)
                }
                ACTION_CLICK_LABEL -> {
                    if (PHOTO_TIMESTAMP_REGEX.containsMatchIn(step.targetLabel)) {
                        replacedOrdinalGrid = true
                        SkillStep(ACTION_SELECT_GRID_ITEM, SLOT_ORDINAL, "")
                    } else {
                        val normLabel = normalizeCommand(stripContactDecorations(step.targetLabel))
                        val slot = valueToSlot[normLabel]
                        if (slot != null) {
                            step.copy(targetLabel = slot)
                        } else if (hasOrdinal &&
                            !replacedOrdinalGrid &&
                            normLabel !in GENERIC_UI_LABELS &&
                            normLabel !in SHARE_APPS &&
                            !wasClickedAfterShareOrMessaging(rawSteps, step)
                        ) {
                            replacedOrdinalGrid = true
                            SkillStep(ACTION_SELECT_GRID_ITEM, SLOT_ORDINAL, "")
                        } else if (!contactRawValue.isNullOrEmpty()) {
                            step.copy(
                                targetLabel = replaceWholePhraseIgnoreCase(
                                    step.targetLabel,
                                    contactRawValue,
                                    SLOT_CONTACT
                                )
                            )
                        } else {
                            step
                        }
                    }
                }
                ACTION_SELECT_GRID_ITEM -> step.copy(targetLabel = SLOT_ORDINAL)
                else -> step
            }
        }

        val finalAppName = if (accepted.any { it.placeholder == SLOT_APP }) "" else rawAppName
        return CompiledSkillDraft(pattern = pattern, appName = finalAppName, steps = normalizedSteps)
    }

    private fun collectContactCandidates(
        steps: List<SkillStep>,
        normalizedGoal: String,
        normalizedAppName: String
    ): List<String> {
        val out = linkedSetOf<String>()
        for (i in steps.indices) {
            val step = steps[i]
            if (step.action != ACTION_CLICK_LABEL) continue
            val candidate = normalizeCommand(stripContactDecorations(step.targetLabel))
            if (candidate in GENERIC_UI_LABELS || candidate in SHARE_APPS) continue
            if (PHOTO_TIMESTAMP_REGEX.containsMatchIn(step.targetLabel)) continue
            if (!isValidVariableCandidate(candidate, normalizedGoal, normalizedAppName)) continue
            if (wasClickedAfterShareOrMessaging(steps, step)) {
                out.add(candidate)
            }
        }
        return out.toList()
    }

    private fun stripContactDecorations(rawLabel: String): String {
        return NON_ALPHANUMERIC_CONTACT_REGEX.replace(rawLabel, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun wasClickedAfterShareOrMessaging(steps: List<SkillStep>, targetStep: SkillStep): Boolean {
        val idx = steps.indexOf(targetStep)
        if (idx <= 0) return false
        for (j in 0 until idx) {
            val prev = steps[j]
            val prevNorm = normalizeCommand(prev.targetLabel)
            if (prev.action == ACTION_OPEN_APP && prevNorm in MESSAGING_OR_SHARE_APPS) return true
            if (prev.action == ACTION_CLICK_LABEL && prevNorm in SHARE_OR_MESSAGING_TRIGGERS) return true
        }
        return false
    }

    private fun replaceWholePhraseIgnoreCase(source: String, phrase: String, replacement: String): String {
        if (source.isBlank() || phrase.isBlank()) return source
        val regex = Regex("(?<![A-Za-z0-9])${Regex.escape(phrase)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        return regex.replace(source, replacement)
    }

    private fun isValidVariableCandidate(
        candidate: String,
        normalizedGoal: String,
        normalizedAppName: String
    ): Boolean {
        if (candidate.isEmpty()) return false
        if (candidate == normalizedAppName) return false
        if (candidate in POLITE_AND_FILLER_WORDS) return false
        val isDigits = candidate.all { it.isDigit() }
        if (!isDigits && candidate.length < 2) return false
        return findWholePhraseRange(normalizedGoal, candidate) != null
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
        normalizedCommand: String,
        originalCommand: String
    ): Map<String, String>? {
        val staticSegments = pattern.split(PLACEHOLDER_REGEX)
        if (staticSegments.size != placeholders.size + 1) return null

        val regexBuilder = StringBuilder("^")
        regexBuilder.append(OPTIONAL_FILLER_PREFIX_REGEX)

        for (i in placeholders.indices) {
            val segRegex = buildFlexibleStaticRegex(staticSegments[i])
            if (segRegex.isNotEmpty()) {
                regexBuilder.append(segRegex)
                regexBuilder.append("(?:\\s+|\\b)")
                regexBuilder.append(OPTIONAL_FILLER_PREFIX_REGEX)
            }
            if (placeholders[i] == SLOT_ORDINAL) {
                regexBuilder.append("($ORDINAL_CAPTURE_GROUP)")
            } else {
                regexBuilder.append("(.+?)")
            }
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
            Log.e(TAG, "Failed compiling skill regex for '$pattern'", e)
            return null
        }

        val match = compiled.matchEntire(normalizedCommand) ?: return null
        val extracted = linkedMapOf<String, String>()
        for (i in placeholders.indices) {
            val slot = placeholders[i]
            val rawVal = match.groupValues.getOrNull(i + 1)?.trim().orEmpty()
            val cleanedVal = cleanCapturedVariable(rawVal)
            if (cleanedVal.isEmpty()) return null
            extracted[slot] = if (slot == SLOT_ORDINAL) {
                normalizeOrdinalToken(cleanedVal)
            } else {
                restoreOriginalCasing(cleanedVal, originalCommand)
            }
        }
        return extracted
    }

    private fun extractVariablesFuzzy(
        pattern: String,
        placeholders: List<String>,
        normalizedCommand: String,
        originalCommand: String
    ): Map<String, String>? {
        val patternWithoutSlots = PLACEHOLDER_REGEX.replace(pattern, " ")
        val reducedCommand = stripOptionalConnectorWords(normalizedCommand)
        val reducedPattern = PLACEHOLDER_REGEX.replace(pattern) { it.value }
            .split(WHITESPACE_REGEX)
            .filter { token -> token.startsWith("{") || token !in OPTIONAL_CONNECTOR_TOKENS }
            .joinToString(" ")
        val reducedMatch = extractVariables(
            pattern = reducedPattern,
            placeholders = placeholders,
            normalizedCommand = reducedCommand,
            originalCommand = originalCommand
        )
        if (reducedMatch != null) return reducedMatch

        // Fallback: require >= 0.85 Jaccard overlap on non-slot static tokens
        val sim = computeTokenJaccard(patternWithoutSlots, normalizedCommand)
        if (sim < JACCARD_MATCH_THRESHOLD) return null
        return if (placeholders.isEmpty()) emptyMap() else null
    }

    private fun stripOptionalConnectorWords(text: String): String {
        return text.split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() && it !in OPTIONAL_CONNECTOR_TOKENS }
            .joinToString(" ")
    }

    private fun restoreOriginalCasing(cleanedLower: String, originalCommand: String): String {
        val regex = Regex(
            "(?<![\\p{L}\\p{Nd}])${Regex.escape(cleanedLower)}(?![\\p{L}\\p{Nd}])",
            RegexOption.IGNORE_CASE
        )
        val match = regex.find(originalCommand)
        return match?.value?.trim()?.takeIf { it.isNotEmpty() } ?: cleanedLower
    }

    internal fun normalizeOrdinalToken(raw: String): String {
        return MultilingualNormalizer.normalizeOrdinalToken(raw)
    }

    internal fun computeTokenJaccard(a: String, b: String): Double {
        val tokensA = a.split(WHITESPACE_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in POLITE_AND_FILLER_WORDS && it !in OPTIONAL_CONNECTOR_TOKENS }
            .toSet()
        val tokensB = b.split(WHITESPACE_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in POLITE_AND_FILLER_WORDS && it !in OPTIONAL_CONNECTOR_TOKENS }
            .toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val intersection = tokensA.intersect(tokensB).size
        val union = tokensA.union(tokensB).size
        return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    private fun buildFlexibleStaticRegex(segment: String): String {
        val words = segment.trim()
            .lowercase()
            .split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""

        val mandatory = words.filter { it !in OPTIONAL_CONNECTOR_TOKENS }
        if (mandatory.isEmpty()) {
            return "(?:" + words.joinToString("\\s+") { Regex.escape(it) } + ")?"
        }

        val parts = mutableListOf<String>()
        for (word in words) {
            val escaped = Regex.escape(word)
            if (word in OPTIONAL_CONNECTOR_TOKENS) {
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

    /**
     * Normalizes commands across English, Hindi, and Hinglish: canonicalizes equivalent intent words,
     * lowercases, strips punctuation, removes polite/filler words, and collapses spaces.
     */
    internal fun normalizeCommand(raw: String): String {
        val canonical = MultilingualNormalizer.canonicalizeIntent(raw)
        var cleaned = canonical.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[,\\.!?;:\"'₹।]+"), " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        cleaned = POLITE_STRIP_REGEX.replace(cleaned, " ")
        return cleaned.split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() && it !in ARTICLE_FILLER_WORDS }
            .joinToString(" ")
            .trim()
    }

    private fun isNoisyOrGarbledGoal(goal: String): Boolean {
        val cleaned = normalizeCommand(goal)
        if (cleaned.length < 4) return true
        val words = cleaned.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (words.size < 2) return true
        if (words.any { it == "[unknown]" || it == "unknown" || it == "uhh" || it == "umm" }) return true
        if (words.all { it in GENERIC_UI_LABELS }) return true
        return false
    }

    private fun writeSkillsToFile(file: File, skills: List<LearnedSkill>) {
        try {
            file.parentFile?.mkdirs()
            val jsonText = serializeSkillsJson(skills)
            file.writeText(jsonText, Charsets.UTF_8)
            _skillsFlow.value = skills
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing $FILE_NAME", e)
        }
    }

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun serializeSkillsJson(skills: List<LearnedSkill>): String {
        val sb = StringBuilder("[\n")
        skills.forEachIndexed { skillIdx, skill ->
            sb.append("  {\n")
            sb.append("    \"id\": \"${escapeJson(skill.id)}\",\n")
            sb.append("    \"pattern\": \"${escapeJson(skill.pattern)}\",\n")
            sb.append("    \"appName\": \"${escapeJson(skill.appName)}\",\n")
            sb.append("    \"useCount\": ${skill.useCount},\n")
            sb.append("    \"lastUsedAt\": ${skill.lastUsedAt},\n")
            sb.append("    \"steps\": [")
            if (skill.steps.isNotEmpty()) sb.append("\n")
            skill.steps.forEachIndexed { stepIdx, step ->
                sb.append("      {\"action\": \"${escapeJson(step.action)}\", ")
                sb.append("\"targetLabel\": \"${escapeJson(step.targetLabel)}\", ")
                sb.append("\"valueTemplate\": \"${escapeJson(step.valueTemplate)}\"}")
                if (stepIdx < skill.steps.lastIndex) sb.append(",")
                if (skill.steps.isNotEmpty()) sb.append("\n")
            }
            sb.append(if (skill.steps.isNotEmpty()) "    ]\n" else "]\n")
            sb.append("  }")
            if (skillIdx < skills.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("]\n")
        return sb.toString()
    }

    private fun parseSkillsJson(raw: String): List<LearnedSkill> {
        if (raw.isBlank()) return emptyList()
        val arrayStart = raw.indexOf('[')
        val arrayEnd = raw.lastIndexOf(']')
        if (arrayStart < 0 || arrayEnd <= arrayStart) return emptyList()

        val outerObjects = splitTopLevelObjects(raw.substring(arrayStart + 1, arrayEnd))
        val out = mutableListOf<LearnedSkill>()
        for (objText in outerObjects) {
            val stepsSection = extractArraySection(objText, "steps")
            val topLevelOnly = if (stepsSection != null) {
                objText.replace(stepsSection.fullMatch, "")
            } else {
                objText
            }
            val stringFields = extractStringFields(topLevelOnly)
            val pattern = stringFields["pattern"]?.trim().orEmpty()
            if (pattern.isEmpty()) continue

            val steps = mutableListOf<SkillStep>()
            if (stepsSection != null) {
                for (stepSlice in splitTopLevelObjects(stepsSection.body)) {
                    val stepFields = extractStringFields(stepSlice)
                    val action = stepFields["action"]?.trim().orEmpty()
                    if (action.isEmpty()) continue
                    steps.add(
                        SkillStep(
                            action = action,
                            targetLabel = stepFields["targetLabel"].orEmpty(),
                            valueTemplate = stepFields["valueTemplate"].orEmpty()
                        )
                    )
                }
            }
            if (steps.isEmpty()) continue

            val useCount = INT_FIELD_REGEX.findAll(topLevelOnly)
                .firstOrNull { it.groupValues[1] == "useCount" }
                ?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val lastUsedAt = LONG_FIELD_REGEX.findAll(topLevelOnly)
                .firstOrNull { it.groupValues[1] == "lastUsedAt" }
                ?.groupValues?.getOrNull(2)?.toLongOrNull() ?: 0L

            out.add(
                LearnedSkill(
                    id = stringFields["id"]?.ifBlank { UUID.randomUUID().toString().take(8) }
                        ?: UUID.randomUUID().toString().take(8),
                    pattern = pattern,
                    appName = stringFields["appName"].orEmpty(),
                    steps = steps,
                    useCount = useCount,
                    lastUsedAt = lastUsedAt
                )
            )
        }
        return out
    }

    private data class ArraySlice(val fullMatch: String, val body: String)

    private fun extractArraySection(objText: String, key: String): ArraySlice? {
        val keyRegex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\\[")
        val match = keyRegex.find(objText) ?: return null
        val bracketOpen = objText.indexOf('[', match.range.first)
        if (bracketOpen < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in bracketOpen until objText.length) {
            val ch = objText[i]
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
            if (ch == '[') depth++
            else if (ch == ']') {
                depth--
                if (depth == 0) {
                    return ArraySlice(
                        fullMatch = objText.substring(match.range.first, i + 1),
                        body = objText.substring(bracketOpen + 1, i)
                    )
                }
            }
        }
        return null
    }

    private fun splitTopLevelObjects(body: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var start = -1
        for (i in body.indices) {
            val ch = body[i]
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
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        out.add(body.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return out
    }

    private fun extractStringFields(slice: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (m in STRING_KV_REGEX.findAll(slice)) {
            out[unescapeJson(m.groupValues[1])] = unescapeJson(m.groupValues[2])
        }
        return out
    }

    private fun unescapeJson(raw: String): String {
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
    const val ACTION_SELECT_GRID_ITEM = "select_grid_item"

    const val SLOT_ORDINAL = "{ordinal}"
    const val SLOT_CONTACT = "{contact}"
    const val SLOT_QUERY = "{query}"
    const val SLOT_TEXT = "{text}"
    const val SLOT_APP = "{app}"

    private val NOTIFICATION_SKILL_REGEX = Regex("\\bnotifications?\\b", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PLACEHOLDER_REGEX = Regex("\\{(?:ordinal|contact|query|text|app|var\\d+)\\}")
    private val ORDINAL_TOKEN_REGEX = Regex(
        "\\b(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|sixth|6th|seventh|7th|eighth|8th|ninth|9th|tenth|10th|latest|last)\\b",
        RegexOption.IGNORE_CASE
    )
    private const val ORDINAL_CAPTURE_GROUP =
        "(?:first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|sixth|6th|seventh|7th|eighth|8th|ninth|9th|tenth|10th|latest|last|\\d+)"
    private val PHOTO_TIMESTAMP_REGEX = Regex(
        "(?:photo|image|video|screenshot)\\s+(?:taken|created)\\s+on\\b|\\b\\d{1,2}[-/](?:[a-z]{3}|\\d{1,2})[-/]\\d{2,4}\\b",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_INTENT_REGEX = Regex("\\b(search|find|look\\s+up)\\b", RegexOption.IGNORE_CASE)
    private val POLITE_STRIP_REGEX = Regex(
        "\\b(?:please|can\\s+you|could\\s+you|would\\s+you|hey\\s+jarvis|ok\\s+jarvis|jarvis|hey|for\\s+me|kindly|kripaya|zara)\\b|कृपया|जरा",
        RegexOption.IGNORE_CASE
    )

    private const val OPTIONAL_FILLER_PREFIX_REGEX =
        "(?:(?:please|kindly|just|for|the|a|an|my|this|that|rupees|rupee|rs|inr|ko|को)\\s+)*"
    private const val OPTIONAL_FILLER_SUFFIX_REGEX =
        "(?:\\s+(?:please|kindly|rupees|rupee|rs|inr))*"

    private val ARTICLE_FILLER_WORDS = setOf("please", "kindly", "hey", "the", "a", "an", "my")
    private val OPTIONAL_CONNECTOR_TOKENS = setOf(
        "please", "kindly", "just", "for", "the", "a", "an", "my", "this", "that", "and", "then",
        "rupees", "rupee", "rs", "inr", "aur", "और"
    )
    private val POLITE_AND_FILLER_WORDS = setOf(
        "please", "kindly", "just", "rupees", "rupee", "rs", "inr", "for", "the", "a", "an", "my", "hey"
    )
    private val TRAILING_UNIT_WORDS = setOf(
        "please", "kindly", "rupees", "rupee", "rs", "inr"
    )
    private val SHARE_OR_MESSAGING_TRIGGERS = setOf(
        "share", "whatsapp", "phone", "dialer", "messages", "telegram", "gmail", "contacts"
    )
    private val MESSAGING_OR_SHARE_APPS = setOf(
        "whatsapp", "phone", "messages", "telegram", "contacts"
    )
    private val SHARE_APPS = setOf(
        "whatsapp", "gmail", "messages", "telegram", "instagram", "facebook", "drive", "bluetooth", "photos"
    )
    private val NON_ALPHANUMERIC_CONTACT_REGEX = Regex("[^\\p{L}\\p{Nd}\\p{M}\\s]")
    private val GRID_MEDIA_NOUNS = setOf("photo", "photos", "image", "images", "screenshot", "screenshots", "video", "videos")
    private val GENERIC_UI_LABELS = setOf(
        "save", "send", "pay", "delete", "confirm", "cancel", "ok", "next", "done",
        "search", "add", "new", "create", "note", "notes", "back", "close", "open",
        "edit", "select", "continue", "allow", "yes", "no", "skip", "submit", "apply",
        "share", "you gave", "you got", "add customer", "new note", "save note"
    )
    private val STRING_KV_REGEX = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val INT_FIELD_REGEX = Regex("\"(useCount)\"\\s*:\\s*(\\d+)")
    private val LONG_FIELD_REGEX = Regex("\"(lastUsedAt)\"\\s*:\\s*(\\d+)")
}
