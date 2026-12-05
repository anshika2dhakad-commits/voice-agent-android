package com.voiceagent.app.memory

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/**
 * Lightweight key-value store (`filesDir/personal_memory.json`) for personal aliases and facts.
 */
object PersonalMemory {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "personal_memory.json"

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
                        val value = json.optString(key).trim()
                        if (key.isNotBlank() && value.isNotEmpty()) {
                            out[key] = value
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
     * Formats all personal memories as a compact 1-line summary for Gemini prompts.
     */
    fun buildPromptSummary(context: Context): String {
        val memories = loadAll(context)
        if (memories.isEmpty()) return ""
        return memories.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    }

    private fun writeAll(context: Context, memories: Map<String, String>) {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        try {
            val json = JSONObject()
            for ((k, v) in memories) {
                json.put(k, v)
            }
            file.writeText(json.toString(2), Charsets.UTF_8)
            _memoryFlow.value = memories.toMap()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $FILE_NAME", e)
        }
    }
}
