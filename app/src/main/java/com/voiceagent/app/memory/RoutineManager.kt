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
 * Named offline voice routine mapped to a sequential list of local sub-commands.
 */
data class CustomRoutine(
    val triggerPhrase: String,
    val commands: List<String>
)

/**
 * Lightweight JSON store (`filesDir/routines.json`) for multi-command offline routines.
 */
object RoutineManager {

    private const val TAG = "VoiceAgent"
    private const val FILE_NAME = "routines.json"

    private val lock = Any()
    private val _routinesFlow = MutableStateFlow<List<CustomRoutine>>(emptyList())
    val routinesFlow: StateFlow<List<CustomRoutine>> = _routinesFlow.asStateFlow()

    /**
     * Loads all saved routines from disk and updates [routinesFlow].
     */
    fun loadRoutines(context: Context): List<CustomRoutine> {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (!file.exists()) {
                _routinesFlow.value = emptyList()
                return emptyList()
            }

            val parsed = try {
                val raw = file.readText(Charsets.UTF_8)
                parseRoutinesJson(raw)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read $FILE_NAME", e)
                emptyList()
            }
            _routinesFlow.value = parsed
            return parsed
        }
    }

    /**
     * Saves or updates a routine triggered by [triggerPhrase].
     */
    fun saveRoutine(context: Context, triggerPhrase: String, commands: List<String>) {
        val cleanTrigger = normalizePhrase(triggerPhrase)
        val cleanCommands = commands.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanTrigger.isEmpty() || cleanCommands.isEmpty()) return

        synchronized(lock) {
            val list = loadRoutines(context).toMutableList()
            val idx = list.indexOfFirst { normalizePhrase(it.triggerPhrase) == cleanTrigger }
            val routine = CustomRoutine(triggerPhrase = cleanTrigger, commands = cleanCommands)
            if (idx >= 0) {
                list[idx] = routine
            } else {
                list.add(0, routine)
            }
            writeRoutines(context, list)
        }
    }

    /**
     * Deletes a routine matching [triggerPhrase].
     */
    fun deleteRoutine(context: Context, triggerPhrase: String) {
        val normalized = normalizePhrase(triggerPhrase)
        synchronized(lock) {
            val filtered = loadRoutines(context).filterNot {
                normalizePhrase(it.triggerPhrase) == normalized
            }
            writeRoutines(context, filtered)
        }
    }

    /**
     * Returns a matching [CustomRoutine] if [command] equals a saved trigger phrase.
     */
    fun findMatch(context: Context, command: String): CustomRoutine? {
        val normalized = normalizePhrase(command)
        if (normalized.isEmpty()) return null
        return loadRoutines(context).firstOrNull {
            normalizePhrase(it.triggerPhrase) == normalized
        }
    }

    private fun normalizePhrase(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace(Regex("[,\\.!?;:]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun writeRoutines(context: Context, routines: List<CustomRoutine>) {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        try {
            val array = JSONArray()
            for (routine in routines) {
                val cmdArray = JSONArray()
                for (cmd in routine.commands) {
                    cmdArray.put(cmd)
                }
                array.put(
                    JSONObject()
                        .put("triggerPhrase", routine.triggerPhrase)
                        .put("commands", cmdArray)
                )
            }
            file.writeText(array.toString(2), Charsets.UTF_8)
            _routinesFlow.value = routines
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write $FILE_NAME", e)
        }
    }

    private fun parseRoutinesJson(raw: String): List<CustomRoutine> {
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        val out = mutableListOf<CustomRoutine>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val trigger = obj.optString("triggerPhrase").trim()
            val cmdArray = obj.optJSONArray("commands") ?: continue
            val cmds = mutableListOf<String>()
            for (j in 0 until cmdArray.length()) {
                val cmd = cmdArray.optString(j).trim()
                if (cmd.isNotEmpty()) {
                    cmds.add(cmd)
                }
            }
            if (trigger.isNotEmpty() && cmds.isNotEmpty()) {
                out.add(CustomRoutine(triggerPhrase = trigger, commands = cmds))
            }
        }
        return out
    }
}
