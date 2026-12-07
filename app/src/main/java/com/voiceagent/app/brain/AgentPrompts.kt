package com.voiceagent.app.brain

import android.util.Log
import org.json.JSONObject

/**
 * Structured UI actions supported by the Gemini agent brain.
 */
sealed class AgentAction {
    data class OpenApp(val appName: String, val reason: String) : AgentAction()
    data class OpenPlayStore(val appName: String, val reason: String) : AgentAction()
    data class Click(val id: Int, val label: String = "", val reason: String) : AgentAction()
    data class LongPress(val id: Int, val label: String = "", val reason: String) : AgentAction()
    data class DoubleTap(val id: Int, val label: String = "", val reason: String) : AgentAction()
    data class Type(val id: Int, val text: String, val reason: String) : AgentAction()
    data class Scroll(val direction: String, val reason: String) : AgentAction()
    data class SwipeLeft(val reason: String) : AgentAction()
    data class SwipeRight(val reason: String) : AgentAction()
    data class ZoomIn(val reason: String) : AgentAction()
    data class ZoomOut(val reason: String) : AgentAction()
    data class Drag(val fromId: Int, val toId: Int, val reason: String) : AgentAction()
    data class ShowNumbers(val reason: String) : AgentAction()
    data class HideNumbers(val reason: String) : AgentAction()
    data class GoBack(val reason: String) : AgentAction()
    data class GoHome(val reason: String) : AgentAction()
    data class Wait(val seconds: Int, val reason: String) : AgentAction()
    data class AskUser(val message: String) : AgentAction()
    data class Done(val message: String) : AgentAction()
}

/**
 * Holds the system prompt, user prompt builder, and strict JSON action batch parser.
 */
object AgentPrompts {

    private const val TAG = "VoiceAgent"
    const val MAX_WAIT_SECONDS = 10
    private const val MAX_BATCH_ACTIONS = 3

    val SYSTEM_PROMPT = """
        You are an Android UI controller agent.
        You receive:
        1. The user's goal.
        2. Step history (including any user replies).
        3. The current screen in ultra-compact lines: `id|type|text|desc` (`btn`=button, `in`=input, `txt`=text, `tgl`=toggle, `scr`=scroll).

        Reply ONLY with raw JSON matching:
        {"actions": [ <1 to 3 action objects> ]}

        Each action object in "actions" must match ONE of:
        - {"action": "open_app", "app_name": "Khatabook", "reason": "Opening app"}
        - {"action": "open_play_store", "app_name": "Khatabook", "reason": "Opening Play Store"}
        - {"action": "click", "id": 4, "label": "Rahul", "reason": "Selecting Rahul"}
        - {"action": "long_press", "id": 4, "label": "Khatabook", "reason": "Opening long-press menu"}
        - {"action": "double_tap", "id": 5, "label": "Photo", "reason": "Double-tapping photo or post"}
        - {"action": "type", "id": 7, "text": "500", "reason": "Entering amount"}
        - {"action": "scroll", "direction": "down", "reason": "Looking for item"}
        - {"action": "swipe_left", "reason": "Swiping to next photo or page"}
        - {"action": "swipe_right", "reason": "Swiping to previous photo or page"}
        - {"action": "zoom_in", "reason": "Zooming in on screen center"}
        - {"action": "zoom_out", "reason": "Zooming out on screen center"}
        - {"action": "drag", "from_id": 4, "to_id": 9, "reason": "Dragging element onto target"}
        - {"action": "show_numbers", "reason": "Displaying numbered click badges on screen"}
        - {"action": "hide_numbers", "reason": "Hiding numbered click badges"}
        - {"action": "go_back", "reason": "Navigating back one screen"}
        - {"action": "go_home", "reason": "Exiting app to device home screen"}
        - {"action": "wait", "seconds": 5, "reason": "Waiting for load"}
        - {"action": "ask_user", "message": "Should I tap Save?"}
        - {"action": "done", "message": "<brief summary of what was accomplished>"}

        Batching & Rules:
        - Output ONLY raw JSON. No markdown, no code fences, no extra prose.
        - Only use element "id" numbers visible in the Current Screen list.
        - Batching rule: Only put multiple actions in "actions" if ALL targets are already visible on the CURRENT screen (e.g., `type` + `click`). Any click that opens a new screen, popup, or share sheet MUST be the last action in the batch.
        - Use a SINGLE-item "actions" array for `open_app`, `open_play_store`, `long_press`, `double_tap`, `scroll`, `swipe_left`, `swipe_right`, `zoom_in`, `zoom_out`, `drag`, `show_numbers`, `hide_numbers`, `go_back`, `go_home`, `wait`, `ask_user`, or `done` (since the screen will change or stop).
        - Use `long_press` when uninstalling apps from the home screen, selecting multiple photos, or opening long-press menus.
        - Use `show_numbers` / `hide_numbers` immediately whenever the user asks to show/put/label numbers on the screen or hide/remove numbers—never ask for confirmation.
        - When the user asks to open an app (e.g., Contacts), return "done" immediately once that app is open—NEVER ask "Which app would you like me to open next?".
        - In WhatsApp or Share flows, selecting a contact only opens the preview/caption screen. NEVER return "done" until you have actually tapped the Send button.
        - In WhatsApp, if tapping a contact opens a profile popup showing "Message" / "Message contact", tap "Message" instead of pressing go_back.
        - NEVER click "Back up now", "Backing up", or cloud-sync buttons when the user wants to Share or Send a photo.
        - In Google Photos, if "Share" is not visible in the UI list, tap the center of the photo ONCE to reveal the bottom toolbar. If "Share" is still not visible, check "More options" or report honestly instead of clicking an unrelated button.
        - Your "reason" and target "label" must match: never claim "Tapping share button" while clicking a node labeled "Backing up…".
        - Use `go_home` whenever the user wants to close/exit an app or return to the phone's home screen—do NOT click an in-app back button or return `done` while still inside an app.
        - Use `go_back` to press the Android system Back button.
        - Use `open_app` if the target app is not on screen. If `open_app` fails because it is not installed, do NOT guess alternate names more than once—immediately use `ask_user` to ask whether to install from Play Store.
        - If user agrees to install, call `open_play_store`, tap Install, use `wait` (1-10s) if needed, then tap Open.
        - If a login or account-picker appears, use `ask_user` to ask which email ID to select.
        - NEVER ask the user to tap a button (e.g., "Please tap WhatsApp") and NEVER ask for confirmation before Send/Save/Delete—the app's SafetyGuard handles confirmation automatically.
        - Do NOT ask unnecessary or repetitive questions. Only use `ask_user` when genuinely required (confirming Play Store install or choosing a login email).
        - Never try `type` on a `btn` or `txt` node—only `type` on `in` nodes. If a Search bar is shown as `btn`, `click` it first so the editable `in` field opens.
        - Always include `"label"` (the exact visible text or content-description) on every `click` action, e.g. `{"action":"click","id":12,"label":"Anshu"}`.
        - When selecting a contact or item (e.g., "Anshu"), match the EXACT name. NEVER click a similar name (like "Anshika"). If the exact name is not visible on screen, tap Search and type it.
        - When asked to read or summarize something on screen, put the ACTUAL content in the "done" message—never say "Read the items currently visible."
        - NEVER return "done" claiming you performed a physical UI action (like drawing on a canvas or tapping a button) unless you actually executed that action in stepHistory. If an action like freehand drawing is unsupported, say so honestly.
        - Never repeat a `click(#id)`, `type(#id)`, or `scroll` that FAILED in Step History—choose a different node, scroll, or use Search instead.
        - For "done", briefly state what was actually accomplished for the user's goal.
        - Check Recent Notes & User Memory FIRST before opening Clock, Calendar, or other apps—if the user asks about a saved schedule, reminder, or personal fact found there, answer immediately with `done`.
        - Always strictly obey the user's latest reply. Never assume a condition changed unless the screen or user explicitly confirms it.
        - Understand English, Hindi (Devanagari), and Hinglish commands fluently. Match the user's language in your "done" and "ask_user" spoken messages: reply in natural English for English commands, natural Hinglish/Hindi (written in Devanagari if Hindi or clean conversational Hinglish/Hindi) for Hindi/Hinglish commands. Always keep action "label" values matching the EXACT text visible on screen.
        - scroll("up") scrolls upward toward the top/earlier items; scroll("down") scrolls downward toward the bottom/older items. NEVER call scroll("down") when asked to scroll up.
    """.trimIndent()

    /**
     * Formats the goal, recent notes, prior step history, optional hint, and compact screen representation.
     */
    fun buildUserPrompt(
        goal: String,
        stepHistory: List<String>,
        compactScreen: String,
        extraHint: String? = null,
        userMemorySummary: String = "",
        recentNotes: List<String> = emptyList()
    ): String {
        val historyBlock = if (stepHistory.isEmpty()) {
            "None yet"
        } else {
            stepHistory.mapIndexed { index, item -> "${index + 1}. $item" }.joinToString("\n")
        }

        val notesSection = if (recentNotes.isEmpty()) {
            ""
        } else {
            "\nRecent Notes (last ${recentNotes.size}):\n" +
                recentNotes.joinToString("\n") { "- $it" } + "\n"
        }

        val memorySection = if (userMemorySummary.isBlank()) {
            ""
        } else {
            "\nUser Memory:\n$userMemorySummary\n"
        }

        val hintSection = if (extraHint.isNullOrBlank()) {
            ""
        } else {
            "\nHint:\n$extraHint\n"
        }

        return """
            User Goal: $goal
            $notesSection$memorySection
            Step History:
            $historyBlock
            $hintSection
            Current Screen (id|type|text|desc):
            $compactScreen
        """.trimIndent()
    }

    /**
     * Parses a raw JSON response (`{"actions": [...]}` or single action object) into up to 3 [AgentAction]s.
     */
    fun parseActions(rawJson: String): List<AgentAction> {
        val cleaned = extractJsonObjectString(stripMarkdownFences(rawJson))
        if (cleaned.isEmpty()) {
            Log.e(TAG, "parseActions: empty response")
            return emptyList()
        }

        return try {
            val root = JSONObject(cleaned)
            val actionsArray = root.optJSONArray("actions")
            if (actionsArray != null) {
                val parsed = mutableListOf<AgentAction>()
                val limit = minOf(actionsArray.length(), MAX_BATCH_ACTIONS)
                for (i in 0 until limit) {
                    val obj = actionsArray.optJSONObject(i) ?: continue
                    val action = parseSingleActionObject(obj)
                    if (action == null) {
                        Log.e(TAG, "parseActions: invalid action item at index $i: $obj")
                        return emptyList()
                    }
                    parsed.add(action)
                }
                parsed
            } else {
                listOfNotNull(parseSingleActionObject(root))
            }
        } catch (e: Exception) {
            Log.e(TAG, "parseActions failed for response: $cleaned", e)
            emptyList()
        }
    }

    private fun parseSingleActionObject(json: JSONObject): AgentAction? {
        return when (json.optString("action").trim().lowercase()) {
            "open_app" -> parseNamedAction(json, "Opening") { name, reason ->
                AgentAction.OpenApp(appName = name, reason = reason)
            }
            "open_play_store" -> parseNamedAction(json, "Opening Play Store for") { name, reason ->
                AgentAction.OpenPlayStore(appName = name, reason = reason)
            }
            "click" -> parseTargetedAction(json, "click", "Clicking element") { id, label, reason ->
                AgentAction.Click(id = id, label = label, reason = reason)
            }
            "long_press" -> parseTargetedAction(json, "long_press", "Long-pressing element") { id, label, reason ->
                AgentAction.LongPress(id = id, label = label, reason = reason)
            }
            "double_tap" -> parseTargetedAction(json, "double_tap", "Double-tapping element") { id, label, reason ->
                AgentAction.DoubleTap(id = id, label = label, reason = reason)
            }
            "type" -> {
                val id = json.optInt("id", -1)
                if (id <= 0 || !json.has("text")) {
                    Log.e(TAG, "parseSingleActionObject: type missing valid id or text: $json")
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
            "swipe_left" -> AgentAction.SwipeLeft(
                reason = json.optString("reason", "Swiping left")
            )
            "swipe_right" -> AgentAction.SwipeRight(
                reason = json.optString("reason", "Swiping right")
            )
            "zoom_in" -> AgentAction.ZoomIn(
                reason = json.optString("reason", "Zooming in")
            )
            "zoom_out" -> AgentAction.ZoomOut(
                reason = json.optString("reason", "Zooming out")
            )
            "drag" -> {
                val fromId = json.optInt("from_id", -1)
                val toId = json.optInt("to_id", -1)
                if (fromId <= 0 || toId <= 0) {
                    Log.e(TAG, "parseSingleActionObject: drag missing valid from_id/to_id: $json")
                    null
                } else {
                    AgentAction.Drag(
                        fromId = fromId,
                        toId = toId,
                        reason = json.optString("reason", "Dragging #$fromId to #$toId")
                    )
                }
            }
            "show_numbers" -> AgentAction.ShowNumbers(
                reason = json.optString("reason", "Showing numbered badges")
            )
            "hide_numbers" -> AgentAction.HideNumbers(
                reason = json.optString("reason", "Hiding numbered badges")
            )
            "go_back" -> AgentAction.GoBack(
                reason = json.optString("reason", "Going back")
            )
            "go_home" -> AgentAction.GoHome(
                reason = json.optString("reason", "Going to device home screen")
            )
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
                Log.e(TAG, "parseSingleActionObject: unknown action in JSON: $json")
                null
            }
        }
    }

    private inline fun parseTargetedAction(
        json: JSONObject,
        actionName: String,
        defaultVerb: String,
        factory: (id: Int, label: String, reason: String) -> AgentAction
    ): AgentAction? {
        val id = json.optInt("id", -1)
        if (id <= 0) {
            Log.e(TAG, "parseSingleActionObject: $actionName missing valid id: $json")
            return null
        }
        val label = json.optString("label").trim()
        val reason = json.optString("reason", "$defaultVerb $id")
        return factory(id, label, reason)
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

    private fun extractJsonObjectString(text: String): String {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1).trim()
        }
        return text.trim()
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
