package com.voiceagent.app.memory

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Timestamped remembered note, event, or user statement stored locally.
 */
data class NoteEntry(
    val text: String,
    val timestampMs: Long
)

/**
 * Recent spoken command and assistant response stored for instant recall and repeat-query caching.
 */
data class QaEntry(
    val query: String,
    val answer: String,
    val timestampMs: Long,
    val cacheable: Boolean
)

/**
 * Lightweight store (`filesDir/personal_memory.json`, `notes_memory.json`, `recent_qa.json`)
 * for personal aliases, remembered user statements/schedules, and instant answer caching.
 */
object PersonalMemory {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "personal_memory.json"
    private const val NOTES_FILE_NAME = "notes_memory.json"
    private const val QA_FILE_NAME = "recent_qa.json"
    private const val KEY_RECENT_NOTES = "recentNotes"
    private const val MAX_RECENT_NOTES = 15
    private const val MAX_QA_ENTRIES = 25
    private const val DEFAULT_CACHE_TTL_MS = 5 * 60_000L

    private val lock = Any()
    private val _memoryFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val memoryFlow: StateFlow<Map<String, String>> = _memoryFlow.asStateFlow()

    /**
     * Loads all saved personal memories from disk and updates [memoryFlow].
     */
    fun loadAll(context: Context): Map<String, String> {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (!file.exists()) {
                _memoryFlow.value = emptyMap()
                return emptyMap()
            }

            val map = try {
                val raw = file.readText(Charsets.UTF_8)
                if (raw.isBlank()) {
                    emptyMap()
                } else {
                    val json = JSONObject(raw)
                    val out = linkedMapOf<String, String>()
                    val keys = json.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key == KEY_RECENT_NOTES) continue
                        val rawValue = json.opt(key)
                        if (rawValue is String) {
                            val value = rawValue.trim()
                            if (key.isNotBlank() && value.isNotEmpty()) {
                                out[key] = value
                            }
                        }
                    }
                    out
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read $FILE_NAME", e)
                emptyMap()
            }
            _memoryFlow.value = map
            return map
        }
    }

    /**
     * Persists a normalized [key] -> [value] personal fact.
     */
    fun remember(context: Context, key: String, value: String) {
        val cleanKey = key.trim().lowercase().replace(Regex("\\s+"), " ")
        val cleanValue = value.trim()
        if (cleanKey.isEmpty() || cleanValue.isEmpty()) return

        synchronized(lock) {
            val updated = loadAll(context).toMutableMap()
            updated[cleanKey] = cleanValue
            writeAll(context, updated)
        }
    }

    /**
     * Removes a stored personal fact by [key].
     */
    fun forget(context: Context, key: String) {
        synchronized(lock) {
            val updated = loadAll(context).toMutableMap()
            updated.remove(key)
            writeAll(context, updated)
        }
    }

    /**
     * Resolves remembered aliases inside [command] using whole-word case-insensitive matching.
     */
    fun resolveAliases(context: Context, command: String): String {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return trimmed

        val memories = loadAll(context)
        if (memories.isEmpty()) return trimmed

        var resolved = trimmed
        val sortedEntries = memories.entries.sortedByDescending { it.key.length }
        for ((key, value) in sortedEntries) {
            if (key.length < 2) continue
            val wordRegex = Regex("\\b${Regex.escape(key)}\\b", RegexOption.IGNORE_CASE)
            if (wordRegex.containsMatchIn(resolved)) {
                resolved = wordRegex.replace(resolved, Regex.escapeReplacement(value))
            }
        }
        return resolved
    }

    /**
     * Saves a free-form note, schedule, or statement into `recentNotes` in `personal_memory.json` (max 15).
     */
    fun saveNote(context: Context, noteText: String) {
        val cleaned = noteText.trim().replace(Regex("\\s+"), " ")
        if (cleaned.length < 3) return

        synchronized(lock) {
            val notes = loadNotesInternal(context)
                .filterNot { it.text.equals(cleaned, ignoreCase = true) }
                .toMutableList()
            notes.add(0, NoteEntry(text = cleaned, timestampMs = System.currentTimeMillis()))
            writeNotesInternal(context, notes.take(MAX_RECENT_NOTES))
        }
    }

    /**
     * Returns up to [limit] most recent spoken notes/schedules (newest first).
     */
    fun getRecentNotes(context: Context, limit: Int = 5): List<NoteEntry> {
        return synchronized(lock) {
            loadNotesInternal(context).take(limit.coerceAtLeast(1))
        }
    }

    /**
     * Loads all saved notes/statements from disk (most recent first).
     */
    fun loadNotes(context: Context): List<NoteEntry> {
        synchronized(lock) {
            return loadNotesInternal(context)
        }
    }

    /**
     * Returns saved notes matching keywords or times in [query], ordered by relevance then recency.
     */
    fun findRelevantNotes(context: Context, query: String): List<NoteEntry> {
        val notes = loadNotes(context)
        if (notes.isEmpty()) return emptyList()

        val queryTokens = extractSearchTokens(query)
        if (queryTokens.isEmpty()) {
            return notes.take(3)
        }

        return notes
            .map { entry ->
                val noteTokens = extractSearchTokens(entry.text)
                val overlap = queryTokens.count { it in noteTokens }
                val substringHits = queryTokens.count { token ->
                    normalizeForMatch(entry.text).contains(token)
                }
                entry to (overlap * 2 + substringHits)
            }
            .filter { (_, score) -> score > 0 }
            .sortedWith(compareByDescending<Pair<NoteEntry, Int>> { it.second }.thenByDescending { it.first.timestampMs })
            .map { it.first }
    }

    /**
     * Records the latest user query and Jarvis answer for instant repeat-command & recall support.
     */
    fun recordInteraction(
        context: Context,
        query: String,
        answer: String,
        cacheable: Boolean = false
    ) {
        val cleanQuery = query.trim().replace(Regex("\\s+"), " ")
        val cleanAnswer = answer.trim().replace(Regex("\\s+"), " ")
        if (cleanQuery.isEmpty() || cleanAnswer.isEmpty()) return

        synchronized(lock) {
            val entries = loadQaInternal(context)
                .filterNot {
                    normalizeForMatch(it.query) == normalizeForMatch(cleanQuery) &&
                        it.cacheable == cacheable
                }
                .toMutableList()
            entries.add(
                0,
                QaEntry(
                    query = cleanQuery,
                    answer = cleanAnswer,
                    timestampMs = System.currentTimeMillis(),
                    cacheable = cacheable
                )
            )
            writeQaInternal(context, entries.take(MAX_QA_ENTRIES))
        }
    }

    /**
     * Returns a recent cached answer if [query] repeats an earlier read-only query within [maxAgeMs].
     */
    fun findCachedAnswer(
        context: Context,
        query: String,
        maxAgeMs: Long = DEFAULT_CACHE_TTL_MS
    ): String? {
        val normalizedQuery = normalizeForMatch(query)
        val queryTokens = extractSearchTokens(query)
        if (normalizedQuery.isEmpty() || queryTokens.isEmpty()) return null

        val now = System.currentTimeMillis()
        val entries = synchronized(lock) { loadQaInternal(context) }

        for (entry in entries) {
            if (!entry.cacheable) continue
            if (now - entry.timestampMs > maxAgeMs) continue

            val entryNormalized = normalizeForMatch(entry.query)
            if (entryNormalized == normalizedQuery) {
                return entry.answer
            }

            val entryTokens = extractSearchTokens(entry.query)
            if (entryTokens.isNotEmpty()) {
                val intersection = queryTokens.count { it in entryTokens }
                val union = (queryTokens + entryTokens).size
                if (union > 0 && intersection.toDouble() / union >= 0.72) {
                    return entry.answer
                }
            }
        }
        return null
    }

    /**
     * Returns the most recent answer spoken/returned by Jarvis, if any.
     */
    fun getLastAnswer(context: Context): String? {
        return synchronized(lock) { loadQaInternal(context).firstOrNull()?.answer }
    }

    /**
     * Returns the most recent user command/statement recorded before the current recall question.
     */
    fun getLastUserQuery(context: Context): String? {
        return synchronized(lock) { loadQaInternal(context).firstOrNull()?.query }
    }

    /**
     * Formats personal aliases, recent notes/schedules, and recent conversation Q&As for prompts.
     */
    fun buildPromptSummary(context: Context): String {
        val memories = loadAll(context)
        val notes = getRecentNotes(context, limit = 5)
        val recentQa = synchronized(lock) { loadQaInternal(context).take(3) }

        val sections = mutableListOf<String>()
        if (memories.isNotEmpty()) {
            sections.add("Aliases: " + memories.entries.joinToString("; ") { (k, v) -> "$k=$v" })
        }
        if (notes.isNotEmpty()) {
            sections.add("Recent Spoken Notes/Schedules: " + notes.joinToString(" | ") { it.text })
        }
        if (recentQa.isNotEmpty()) {
            sections.add(
                "Recent Q&A: " + recentQa.joinToString(" | ") { "User: '${it.query}' -> Jarvis: '${it.answer}'" }
            )
        }
        return sections.joinToString("\n")
    }

    private fun loadNotesInternal(context: Context): List<NoteEntry> {
        val combined = mutableListOf<NoteEntry>()
        val mainFile = File(context.applicationContext.filesDir, FILE_NAME)
        if (mainFile.exists()) {
            try {
                val raw = mainFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) {
                    val notesArray = JSONObject(raw).optJSONArray(KEY_RECENT_NOTES)
                    if (notesArray != null) {
                        parseNotesArrayInto(notesArray, combined)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read $KEY_RECENT_NOTES from $FILE_NAME", e)
            }
        }

        // Preserve any legacy notes written to notes_memory.json before consolidation.
        val legacyFile = File(context.applicationContext.filesDir, NOTES_FILE_NAME)
        if (legacyFile.exists()) {
            try {
                val raw = legacyFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) {
                    parseNotesArrayInto(JSONArray(raw), combined)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skipped legacy $NOTES_FILE_NAME read: ${e.message}")
            }
        }

        return combined
            .sortedByDescending { it.timestampMs }
            .distinctBy { it.text.lowercase() }
            .take(MAX_RECENT_NOTES)
    }

    private fun parseNotesArrayInto(array: JSONArray, out: MutableList<NoteEntry>) {
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val text = obj.optString("text").trim()
            if (text.isNotEmpty()) {
                out.add(NoteEntry(text = text, timestampMs = obj.optLong("timestampMs", 0L)))
            }
        }
    }

    private fun writeNotesInternal(context: Context, notes: List<NoteEntry>) {
        val mainFile = File(context.applicationContext.filesDir, FILE_NAME)
        try {
            val root = if (mainFile.exists()) {
                val raw = mainFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) JSONObject(raw) else JSONObject()
            } else {
                JSONObject()
            }
            val array = JSONArray()
            for (note in notes.take(MAX_RECENT_NOTES)) {
                array.put(
                    JSONObject()
                        .put("text", note.text)
                        .put("timestampMs", note.timestampMs)
                )
            }
            root.put(KEY_RECENT_NOTES, array)
            mainFile.writeText(root.toString(2), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $KEY_RECENT_NOTES to $FILE_NAME", e)
        }
    }

    private fun loadQaInternal(context: Context): List<QaEntry> {
        val file = File(context.applicationContext.filesDir, QA_FILE_NAME)
        if (!file.exists()) return emptyList()
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            val array = JSONArray(raw)
            val out = mutableListOf<QaEntry>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val query = obj.optString("query").trim()
                val answer = obj.optString("answer").trim()
                if (query.isNotEmpty() && answer.isNotEmpty()) {
                    out.add(
                        QaEntry(
                            query = query,
                            answer = answer,
                            timestampMs = obj.optLong("timestampMs", 0L),
                            cacheable = obj.optBoolean("cacheable", false)
                        )
                    )
                }
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read $QA_FILE_NAME", e)
            emptyList()
        }
    }

    private fun writeQaInternal(context: Context, entries: List<QaEntry>) {
        val file = File(context.applicationContext.filesDir, QA_FILE_NAME)
        try {
            val array = JSONArray()
            for (entry in entries) {
                array.put(
                    JSONObject()
                        .put("query", entry.query)
                        .put("answer", entry.answer)
                        .put("timestampMs", entry.timestampMs)
                        .put("cacheable", entry.cacheable)
                )
            }
            file.writeText(array.toString(2), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $QA_FILE_NAME", e)
        }
    }

    private fun normalizeForMatch(raw: String): String {
        return raw.lowercase()
            .replace("p.m.", "pm")
            .replace("a.m.", "am")
            .replace(":00", "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun extractSearchTokens(raw: String): Set<String> {
        return normalizeForMatch(raw)
            .split(" ")
            .filter { it.isNotEmpty() && it !in STOP_WORDS }
            .toSet()
    }

    private val STOP_WORDS = setOf(
        "i", "me", "my", "you", "your", "do", "does", "did", "what", "when", "where",
        "who", "how", "is", "are", "was", "were", "have", "has", "had", "a", "an",
        "the", "to", "at", "in", "on", "for", "of", "and", "or", "that", "this",
        "it", "can", "could", "please", "tell", "say", "about", "remember", "jarvis",
        "hey", "ok", "mobile", "phone", "device", "app"
    )

    private fun writeAll(context: Context, memories: Map<String, String>) {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        try {
            val existingRecentNotes = if (file.exists()) {
                val raw = file.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) JSONObject(raw).optJSONArray(KEY_RECENT_NOTES) else null
            } else {
                null
            }
            val json = JSONObject()
            for ((k, v) in memories) {
                json.put(k, v)
            }
            if (existingRecentNotes != null) {
                json.put(KEY_RECENT_NOTES, existingRecentNotes)
            }
            file.writeText(json.toString(2), Charsets.UTF_8)
            _memoryFlow.value = memories.toMap()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $FILE_NAME", e)
        }
    }
}
