package com.voiceagent.app.brain

import android.util.Log
import org.json.JSONObject

/**
 * Structured UI actions supported by the Gemini agent brain.
 */
sealed class AgentAction {
    data class OpenApp(val appName: String, val reason: String) : AgentAction()
    data class OpenPlayStore(val appName: String, val reason: String) : AgentAction()
    data class Click(val id: Int, val reason: String) : AgentAction()
    data class Type(val id: Int, val text: String, val reason: String) : AgentAction()
    data class Scroll(val direction: String, val reason: String) : AgentAction()
    data class Wait(val seconds: Int, val reason: String) : AgentAction()
    data class AskUser(val message: String) : AgentAction()
    data class Done(val message: String) : AgentAction()
}

/**
 * Holds the system prompt, user prompt builder, and strict JSON action parser.
 */
object AgentPrompts {

    private const val TAG = "VoiceAgent"
    const val MAX_WAIT_SECONDS = 10

    val SYSTEM_PROMPT = """
        You are an Android UI controller agent.
        You receive:
        1. The user's goal.
        2. A history of steps already taken (including any user replies).
        3. A compact JSON array of visible UI elements on the current Android screen.

        Your job is to choose the SINGLE next best action and reply ONLY with a valid JSON object matching ONE of these exact schemas:
        - {"action": "open_app", "app_name": "Khatabook", "reason": "Opening app"}
        - {"action": "open_play_store", "app_name": "Khatabook", "reason": "Opening Play Store to install app"}
        - {"action": "click", "id": 4, "reason": "Selecting contact Rahul"}
        - {"action": "type", "id": 7, "text": "500", "reason": "Entering amount"}
        - {"action": "scroll", "direction": "down", "reason": "Looking for contact"}
        - {"action": "wait", "seconds": 5, "reason": "Waiting for download or screen to load"}
        - {"action": "ask_user", "message": "Ready to save. Should I tap Save?"}
        - {"action": "done", "message": "Entry added."}

        Rules:
        - Output ONLY raw JSON. No markdown, no code fences, no extra prose.
        - Only use element "id" values present in the Current Screen JSON.
        - Use "open_app" when the target app is not currently on screen.
        - If "open_app" fails because the app is not installed, do NOT guess alternate names more than once—immediately use "ask_user" to ask if the user wants to install it from the Play Store.
        - If the user agrees to install, call "open_play_store", tap Install (or open the app listing and tap Install), use "wait" (1 to 10 seconds) while downloading, then tap Open.
        - If a login or account-picker screen appears, use "ask_user" to ask which email ID to select before proceeding.
        - For "scroll", "direction" must be "down" or "up".
        - For "wait", "seconds" must be an integer between 1 and 10.
        - Use "type" only on input/editable nodes or fields that accept text.
        - Do not repeat actions that already completed the goal; return "done" as soon as the goal is complete.
        - Do NOT ask unnecessary or repetitive questions. Only use "ask_user" when genuinely required (confirming a Play Store install, choosing a login email/account, or confirming a sensitive action like Pay/Send/Delete/Save).
        - Always strictly obey the user's latest reply. Never assume a condition changed (like a call ending) unless the screen or user explicitly confirms it.
    """.trimIndent()

    /**
     * Formats the goal, prior step history, optional hint, and current screen JSON into a prompt.
     */
    fun buildUserPrompt(
        goal: String,
        stepHistory: List<String>,
        screenJson: String,
        extraHint: String? = null
    ): String {
        val historyBlock = if (stepHistory.isEmpty()) {
            "None yet"
        } else {
            stepHistory.mapIndexed { index, item -> "${index + 1}. $item" }.joinToString("\n")
        }

        val hintSection = if (extraHint.isNullOrBlank()) {
            ""
        } else {
            "\nHint:\n$extraHint\n"
        }

        return """
            User Goal: $goal

            Step History:
            $historyBlock
            $hintSection
            Current Screen UI JSON:
            $screenJson
        """.trimIndent()
    }

    /**
     * Parses a raw JSON response from Gemini into an [AgentAction], or returns null if invalid.
     */
    fun parseAction(rawJson: String): AgentAction? {
        val cleaned = stripMarkdownFences(rawJson)
        if (cleaned.isEmpty()) {
            Log.e(TAG, "parseAction: empty response")
            return null
        }

        return try {
            val json = JSONObject(cleaned)
            when (json.optString("action").trim().lowercase()) {
                "open_app" -> parseNamedAction(json, "Opening") { name, reason ->
                    AgentAction.OpenApp(appName = name, reason = reason)
                }
                "open_play_store" -> parseNamedAction(json, "Opening Play Store for") { name, reason ->
                    AgentAction.OpenPlayStore(appName = name, reason = reason)
                }
                "click" -> {
                    val id = json.optInt("id", -1)
                    if (id <= 0) {
                        Log.e(TAG, "parseAction: click missing valid id: $cleaned")
                        null
                    } else {
                        AgentAction.Click(
                            id = id,
                            reason = json.optString("reason", "Clicking element $id")
                        )
                    }
                }
                "type" -> {
                    val id = json.optInt("id", -1)
                    if (id <= 0 || !json.has("text")) {
                        Log.e(TAG, "parseAction: type missing valid id or text: $cleaned")
                        null
                    } else {
                        AgentAction.Type(
                            id = id,
                            text = json.optString("text"),
                            reason = json.optString("reason", "Typing into element $id")
                        )
                    }
                }
                "scroll" -> {
                    val direction = json.optString("direction", "down").trim().lowercase()
                    AgentAction.Scroll(
                        direction = if (direction == "up") "up" else "down",
                        reason = json.optString("reason", "Scrolling $direction")
                    )
                }
                "wait" -> {
                    val rawSeconds = json.optInt("seconds", 3)
                    val cappedSeconds = rawSeconds.coerceIn(1, MAX_WAIT_SECONDS)
                    AgentAction.Wait(
                        seconds = cappedSeconds,
                        reason = json.optString("reason", "Waiting ${cappedSeconds}s")
                    )
                }
                "ask_user" -> {
                    val message = json.optString("message").trim()
                        .ifEmpty { "Need your input to continue." }
                    AgentAction.AskUser(message = message)
                }
                "done" -> {
                    val message = json.optString("message").trim()
                        .ifEmpty { "Task completed." }
                    AgentAction.Done(message = message)
                }
                else -> {
                    Log.e(TAG, "parseAction: unknown action in JSON: $cleaned")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "parseAction failed for response: $cleaned", e)
            null
        }
    }

    private inline fun parseNamedAction(
        json: JSONObject,
        defaultVerb: String,
        factory: (name: String, reason: String) -> AgentAction
    ): AgentAction? {
        val appName = json.optString("app_name").trim()
        if (appName.isEmpty()) {
            Log.e(TAG, "parseNamedAction: missing app_name in $json")
            return null
        }
        return factory(appName, json.optString("reason", "$defaultVerb $appName"))
    }

    private fun stripMarkdownFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) {
            return trimmed
        }
        return trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
    }
}
