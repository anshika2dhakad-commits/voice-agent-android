package com.voiceagent.app.brain

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import android.util.Log
import com.voiceagent.app.accessibility.AgentAccessibilityService
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * Outcome of attempting to handle a user command locally before calling Gemini.
 */
sealed class RouteResult {
    data class Handled(val message: String) : RouteResult()
    data class PreExecutedAndContinue(
        val completedAction: String,
        val remainingGoal: String
    ) : RouteResult()
    object NotHandled : RouteResult()
}

/**
 * Zero-API-cost local router for single-step system intents (Layer 1),
 * direct on-screen actions (Layer 2), and multi-step app-open pre-execution.
 */
class LocalCommandRouter {

    /**
     * Routes [command] locally when safe and unambiguous; otherwise returns [RouteResult.NotHandled]
     * or [RouteResult.PreExecutedAndContinue].
     */
    suspend fun route(
        command: String,
        service: AgentAccessibilityService? = AgentAccessibilityService.instance
    ): RouteResult {
        val trimmed = command.trim()
        if (trimmed.isEmpty() || service == null) {
            return RouteResult.NotHandled
        }

        val lower = trimmed.lowercase().replace(Regex("\\s+"), " ")
        val isMultiStep = lower.contains(" and ") || lower.contains(" then ") || lower.contains(",")

        if (!isMultiStep) {
            handleLayer1(trimmed, lower, service)?.let { return it }
            handleLayer2(trimmed, lower, service)?.let { return it }
        }

        return handleMultiStepPreExecution(trimmed, service)
    }

    private fun handleLayer1(
        original: String,
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        handleNavigation(lower, service)?.let { return it }
        handleSettings(lower, service)?.let { return it }
        handleFlashlight(lower, service)?.let { return it }
        handleVolume(lower, service)?.let { return it }
        handleAlarm(lower, service)?.let { return it }
        handleTimer(lower, service)?.let { return it }
        handleDial(lower, service)?.let { return it }
        handleSingleOpenApp(original, service)?.let { return it }
        return null
    }

    private fun handleNavigation(
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        return when (lower) {
            "go back", "back" ->
                if (service.executeAction { pressBack() }) RouteResult.Handled("Navigated back.") else RouteResult.NotHandled
            "go home", "home" ->
                if (service.executeAction { pressHome() }) RouteResult.Handled("Navigated home.") else RouteResult.NotHandled
            "recent apps", "recents", "open recent apps", "show recent apps" ->
                if (service.executeAction { openRecents() }) RouteResult.Handled("Opened recent apps.") else RouteResult.NotHandled
            "notifications", "open notifications", "show notifications" ->
                if (service.executeAction { openNotifications() }) RouteResult.Handled("Opened notifications.") else RouteResult.NotHandled
            else -> null
        }
    }

    private fun handleSettings(
        lower: String,
        context: Context
    ): RouteResult? {
        val (action, message) = when (lower) {
            "open settings", "settings" ->
                Settings.ACTION_SETTINGS to "Opened Settings."
            "wifi settings", "open wifi settings", "wi-fi settings", "open wi-fi settings" ->
                Settings.ACTION_WIFI_SETTINGS to "Opened Wi-Fi Settings."
            "bluetooth settings", "open bluetooth settings" ->
                Settings.ACTION_BLUETOOTH_SETTINGS to "Opened Bluetooth Settings."
            else -> return null
        }

        return try {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            RouteResult.Handled(message)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open settings for '$lower'", e)
            RouteResult.NotHandled
        }
    }

    private fun handleFlashlight(
        lower: String,
        context: Context
    ): RouteResult? {
        val hasTorchWord = FLASHLIGHT_WORD_REGEX.containsMatchIn(lower)
        if (!hasTorchWord) return null

        val hasOn = ON_WORD_REGEX.containsMatchIn(lower)
        val hasOff = OFF_WORD_REGEX.containsMatchIn(lower)
        if (hasOn == hasOff) {
            return null
        }

        val enable = hasOn
        val toggled = setTorchMode(context, enable)
        return if (toggled) {
            RouteResult.Handled(if (enable) "Turned flashlight on." else "Turned flashlight off.")
        } else {
            RouteResult.NotHandled
        }
    }

    private fun setTorchMode(context: Context, enable: Boolean): Boolean {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return false
            val cameraId = findFlashCameraId(cameraManager) ?: return false
            cameraManager.setTorchMode(cameraId, enable)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to toggle flashlight ($enable)", e)
            false
        }
    }

    private fun findFlashCameraId(cameraManager: CameraManager): String? {
        var fallbackFlashId: String? = null
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
            if (fallbackFlashId == null) {
                fallbackFlashId = id
            }
        }
        return fallbackFlashId
    }

    private fun handleVolume(
        lower: String,
        context: Context
    ): RouteResult? {
        val (adjustment, message) = when (lower) {
            "volume up", "increase volume" -> AudioManager.ADJUST_RAISE to "Increased volume."
            "volume down", "decrease volume" -> AudioManager.ADJUST_LOWER to "Decreased volume."
            "mute", "mute volume" -> AudioManager.ADJUST_MUTE to "Muted media volume."
            else -> return null
        }

        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return RouteResult.NotHandled
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                adjustment,
                AudioManager.FLAG_SHOW_UI
            )
            RouteResult.Handled(message)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to adjust volume ($lower)", e)
            RouteResult.NotHandled
        }
    }

    private fun handleAlarm(
        lower: String,
        context: Context
    ): RouteResult? {
        val match = ALARM_REGEX.matchEntire(lower) ?: return null
        val rawHour = match.groupValues[1].toIntOrNull() ?: return null
        val minutes = match.groupValues[2].toIntOrNull() ?: 0
        val meridiem = match.groupValues[3].replace(".", "").lowercase()

        if (minutes !in 0..59) {
            return RouteResult.NotHandled
        }

        val hour = when {
            meridiem == "am" -> {
                if (rawHour !in 1..12) return RouteResult.NotHandled
                if (rawHour == 12) 0 else rawHour
            }
            meridiem == "pm" -> {
                if (rawHour !in 1..12) return RouteResult.NotHandled
                if (rawHour == 12) 12 else rawHour + 12
            }
            else -> {
                if (rawHour !in 0..23) return RouteResult.NotHandled
                rawHour
            }
        }

        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minutes)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val paddedMin = minutes.toString().padStart(2, '0')
            val suffix = if (meridiem.isNotEmpty()) " ${meridiem.uppercase()}" else ""
            RouteResult.Handled("Set alarm for $rawHour:$paddedMin$suffix.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set alarm for '$lower'", e)
            RouteResult.NotHandled
        }
    }

    private fun handleTimer(
        lower: String,
        context: Context
    ): RouteResult? {
        val match = TIMER_REGEX.matchEntire(lower) ?: return null
        val amount = match.groupValues[1].toIntOrNull() ?: return null
        val unit = match.groupValues[2].lowercase()
        if (amount <= 0) {
            return RouteResult.NotHandled
        }

        val lengthSeconds = when {
            unit.startsWith("h") -> amount * 3600
            unit.startsWith("m") -> amount * 60
            else -> amount
        }

        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, lengthSeconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            RouteResult.Handled("Started timer for $amount $unit.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set timer for '$lower'", e)
            RouteResult.NotHandled
        }
    }

    private fun handleDial(
        lower: String,
        context: Context
    ): RouteResult? {
        val match = DIAL_REGEX.matchEntire(lower) ?: return null
        val rawNumber = match.groupValues[1].trim()
        val sanitized = rawNumber.filterIndexed { index, ch ->
            ch.isDigit() || (index == 0 && ch == '+')
        }
        val digitCount = sanitized.count { it.isDigit() }
        if (digitCount < 3) {
            return null
        }

        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$sanitized")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            RouteResult.Handled("Opened dialer for $sanitized.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open dialer for '$sanitized'", e)
            RouteResult.NotHandled
        }
    }

    private fun handleSingleOpenApp(
        original: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        val match = OPEN_APP_REGEX.matchEntire(original.trim()) ?: return null
        val appName = match.groupValues[1].trim()
        if (appName.isEmpty()) {
            return null
        }
        val opened = service.executeAction { openApp(appName) }
        return if (opened) {
            RouteResult.Handled("Opened $appName.")
        } else {
            RouteResult.NotHandled
        }
    }

    private fun handleLayer2(
        original: String,
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        if (lower == "scroll down" || lower == "scroll up") {
            val direction = if (lower.endsWith("up")) "up" else "down"
            val ok = service.executeAction { scroll(direction) }
            return if (ok) {
                RouteResult.Handled("Scrolled $direction.")
            } else {
                RouteResult.NotHandled
            }
        }

        val tapMatch = TAP_REGEX.matchEntire(original.trim())
        if (tapMatch != null) {
            val label = tapMatch.groupValues[1].trim()
            if (label.isEmpty()) return RouteResult.NotHandled
            val nodeId = findMatchingNodeId(service.captureScreenJson(), label)
                ?: return RouteResult.NotHandled
            return if (service.executeAction { clickById(nodeId) }) {
                RouteResult.Handled("Tapped $label.")
            } else {
                RouteResult.NotHandled
            }
        }

        val typeMatch = TYPE_REGEX.matchEntire(original.trim())
        if (typeMatch != null) {
            val textToType = typeMatch.groupValues[1].trim()
            if (textToType.isEmpty()) return RouteResult.NotHandled
            val inputId = findFirstInputNodeId(service.captureScreenJson())
                ?: return RouteResult.NotHandled
            return if (service.executeAction { typeText(inputId, textToType) }) {
                RouteResult.Handled("Typed text.")
            } else {
                RouteResult.NotHandled
            }
        }

        return null
    }

    private suspend fun handleMultiStepPreExecution(
        original: String,
        service: AgentAccessibilityService
    ): RouteResult {
        val match = MULTI_OPEN_REGEX.matchEntire(original.trim()) ?: return RouteResult.NotHandled
        val appName = match.groupValues[1].trim()
        val rest = match.groupValues[2].trim()
        if (appName.isEmpty() || rest.isEmpty()) {
            return RouteResult.NotHandled
        }

        val opened = service.executeAction { openApp(appName) }
        if (!opened) {
            return RouteResult.NotHandled
        }

        delay(APP_LAUNCH_SETTLE_MS)
        return RouteResult.PreExecutedAndContinue(
            completedAction = "Opened $appName locally",
            remainingGoal = rest
        )
    }

    private fun findMatchingNodeId(screenJson: String, label: String): Int? {
        val query = label.trim()
        if (query.isEmpty()) return null

        return try {
            val array = JSONArray(screenJson)
            var containsMatchId: Int? = null

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                if (id <= 0) continue

                val text = obj.optString("text").trim()
                val desc = obj.optString("desc").trim()

                if (text.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true)) {
                    return id
                }

                if (containsMatchId == null && query.length >= 2 && isStrongContains(text, desc, query, obj)) {
                    containsMatchId = id
                }
            }
            containsMatchId
        } catch (e: Exception) {
            Log.e(TAG, "Failed to search parsed screen JSON for '$label'", e)
            null
        }
    }

    private fun isStrongContains(
        text: String,
        desc: String,
        query: String,
        obj: JSONObject
    ): Boolean {
        val matched = text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)
        if (!matched) return false
        val isInteractive = obj.optString("type") == "button" ||
            obj.optBoolean("clickable", false) ||
            obj.optString("type") == "toggle"
        return isInteractive || text.length <= query.length * 3 || desc.length <= query.length * 3
    }

    private fun findFirstInputNodeId(screenJson: String): Int? {
        return try {
            val array = JSONArray(screenJson)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (obj.optString("type") == "input") {
                    val id = obj.optInt("id", -1)
                    if (id > 0) return id
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to find input node in screen JSON", e)
            null
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val APP_LAUNCH_SETTLE_MS = 1500L

        private val FLASHLIGHT_WORD_REGEX = Regex("\\b(flashlight|torch)\\b")
        private val ON_WORD_REGEX = Regex("\\bon\\b")
        private val OFF_WORD_REGEX = Regex("\\boff\\b")

        private val ALARM_REGEX = Regex(
            "^(?:set\\s+(?:an\\s+)?alarm(?:\\s+for)?|alarm(?:\\s+for)?)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?$"
        )
        private val TIMER_REGEX = Regex(
            "^(?:set\\s+(?:a\\s+)?timer(?:\\s+for)?|timer(?:\\s+for)?)\\s+(\\d+)\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)$"
        )
        private val DIAL_REGEX = Regex("^(?:call|dial)\\s+([+\\d][\\d\\s\\-()]{2,})$")
        private val OPEN_APP_REGEX = Regex("^(?:open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TAP_REGEX = Regex("^(?:tap|click|press)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TYPE_REGEX = Regex("^(?:type|write)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val MULTI_OPEN_REGEX = Regex(
            "^(?:open|launch)\\s+(.+?)(?:\\s+and\\s+|\\s+then\\s+|\\s*,\\s*)(.+)$",
            RegexOption.IGNORE_CASE
        )
    }
}
