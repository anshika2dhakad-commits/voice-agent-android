package com.voiceagent.app.brain

import android.Manifest
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.memory.PersonalMemory
import com.voiceagent.app.memory.RoutineManager
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
 * Zero-API-cost local router for single-step system intents, Power Pack shortcuts (Layer 1),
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
        val localResult = routeLocalOnly(command, service)
        if (localResult !is RouteResult.NotHandled) {
            return localResult
        }
        return tryPreExecuteOpen(command, service)
    }

    /**
     * Routes memory teaching, custom routines, and single-step Layer 1/2 commands in 0 API calls,
     * without running multi-step app-open pre-execution (so [SkillCache] can match full workflows first).
     */
    suspend fun routeLocalOnly(
        command: String,
        service: AgentAccessibilityService? = AgentAccessibilityService.instance
    ): RouteResult {
        val trimmed = command.trim()
        if (trimmed.isEmpty() || service == null) {
            return RouteResult.NotHandled
        }

        handleRemember(trimmed, service)?.let { return it }
        handleRoutine(trimmed, service)?.let { return it }

        val resolved = PersonalMemory.resolveAliases(service, trimmed)
        return routeSingleStep(resolved, service)
    }

    /**
     * Attempts smart prefix app-launch pre-execution for multi-step commands.
     */
    suspend fun tryPreExecuteOpen(
        command: String,
        service: AgentAccessibilityService? = AgentAccessibilityService.instance
    ): RouteResult {
        val trimmed = command.trim()
        if (trimmed.isEmpty() || service == null) {
            return RouteResult.NotHandled
        }
        val resolved = PersonalMemory.resolveAliases(service, trimmed)
        return handleMultiStepPreExecution(resolved, service)
    }

    private fun routeSingleStep(
        command: String,
        service: AgentAccessibilityService
    ): RouteResult {
        val lower = command.lowercase().replace(Regex("\\s+"), " ")
        val isMultiStep = lower.contains(" and ") || lower.contains(" then ") || lower.contains(",")

        if (!isMultiStep) {
            handleLayer1(command, lower, service)?.let { return it }
            handleLayer2(command, lower, service)?.let { return it }
        }
        return RouteResult.NotHandled
    }

    private fun handleRemember(
        original: String,
        context: Context
    ): RouteResult? {
        val match = REMEMBER_REGEX.matchEntire(original) ?: return null
        val key = match.groupValues[1].trim()
        val value = match.groupValues[2].trim().trimEnd('.', '!', '?')
        if (key.isEmpty() || value.isEmpty()) {
            return null
        }
        PersonalMemory.remember(context, key, value)
        return RouteResult.Handled("Got it, I'll remember that $key is $value.")
    }

    private suspend fun handleRoutine(
        original: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        val routine = RoutineManager.findMatch(service, original) ?: return null
        for ((index, subCommand) in routine.commands.withIndex()) {
            val resolvedSub = PersonalMemory.resolveAliases(service, subCommand)
            routeSingleStep(resolvedSub, service)
            if (index < routine.commands.lastIndex) {
                delay(ROUTINE_STEP_DELAY_MS)
            }
        }
        return RouteResult.Handled("Ran routine: ${routine.triggerPhrase}.")
    }

    private fun handleLayer1(
        original: String,
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        handleNavigationAndScreen(lower, service)?.let { return it }
        handleSettings(lower, service)?.let { return it }
        handleOfflineInfo(lower, service)?.let { return it }
        handleMediaControls(lower, service)?.let { return it }
        handleDeepLinks(original, lower, service)?.let { return it }
        handleFlashlight(lower, service)?.let { return it }
        handleVolume(lower, service)?.let { return it }
        handleAlarm(lower, service)?.let { return it }
        handleTimer(lower, service)?.let { return it }
        handleDial(lower, service)?.let { return it }
        handleCallContact(original, service)?.let { return it }
        handleSingleOpenApp(original, service)?.let { return it }
        return null
    }

    private fun handleNavigationAndScreen(
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        if (BACK_PHRASES.contains(lower)) {
            return if (service.executeAction { pressBack() }) {
                RouteResult.Handled("Navigated back.")
            } else {
                RouteResult.NotHandled
            }
        }

        if (isGoHomeCommand(lower)) {
            return if (service.executeAction { pressHome() }) {
                RouteResult.Handled("Returned to home screen.")
            } else {
                RouteResult.NotHandled
            }
        }

        return when (lower) {
            "recent apps", "recents", "open recent apps", "show recent apps" ->
                if (service.executeAction { openRecents() }) RouteResult.Handled("Opened recent apps.") else RouteResult.NotHandled
            "notifications", "open notifications", "show notifications" ->
                if (service.executeAction { openNotifications() }) RouteResult.Handled("Opened notifications.") else RouteResult.NotHandled
            "quick settings", "open quick settings", "show quick settings" ->
                if (service.executeAction { openQuickSettings() }) RouteResult.Handled("Opened quick settings.") else RouteResult.NotHandled
            "take screenshot", "take a screenshot", "screenshot" ->
                if (service.executeAction { takeScreenshot() }) RouteResult.Handled("Took screenshot.") else RouteResult.NotHandled
            "lock screen", "lock the screen", "lock phone", "lock the phone" ->
                if (service.executeAction { lockScreen() }) RouteResult.Handled("Locked screen.") else RouteResult.NotHandled
            else -> null
        }
    }

    private fun isGoHomeCommand(lower: String): Boolean {
        if (HOME_REGEX.matches(lower)) {
            return true
        }
        val closeMatch = CLOSE_APP_REGEX.matchEntire(lower) ?: return false
        val target = closeMatch.groupValues[1].trim()
        if (target.isEmpty()) return false
        return target !in IN_APP_CLOSE_NOUNS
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

        return launchIntent(context, Intent(action), message, "open settings for '$lower'")
    }

    private fun handleOfflineInfo(
        lower: String,
        context: Context
    ): RouteResult? {
        when (lower) {
            "what time is it", "current time", "what is the time", "tell me the time" -> {
                val formatted = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                return RouteResult.Handled("It is $formatted.")
            }
            "what is the date", "today's date", "todays date", "what date is it", "what's the date" -> {
                val formatted = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
                return RouteResult.Handled("Today is $formatted.")
            }
            "battery level", "battery percentage", "what is the battery level",
            "what's the battery percentage", "what is my battery level", "check battery" -> {
                return readBatteryLevel(context)
            }
        }

        return evaluateArithmetic(lower)
    }

    private fun readBatteryLevel(context: Context): RouteResult {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                ?: return RouteResult.NotHandled
            val capacity = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (capacity in 0..100) {
                RouteResult.Handled("Battery is at $capacity percent.")
            } else {
                RouteResult.NotHandled
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read battery level", e)
            RouteResult.NotHandled
        }
    }

    private fun evaluateArithmetic(lower: String): RouteResult? {
        val match = ARITHMETIC_REGEX.matchEntire(lower) ?: return null
        val left = match.groupValues[1].toDoubleOrNull() ?: return null
        val op = match.groupValues[2].trim()
        val right = match.groupValues[3].toDoubleOrNull() ?: return null

        val answer = when {
            op == "+" || op == "plus" || op == "add" -> left + right
            op == "-" || op == "minus" || op == "subtract" -> left - right
            op == "*" || op == "x" || op == "times" || op == "multiplied by" -> left * right
            op == "/" || op == "over" || op == "divided by" || op == "divide by" -> {
                if (right == 0.0) {
                    return RouteResult.Handled("Cannot divide by zero.")
                }
                left / right
            }
            else -> return null
        }

        if (answer.isNaN() || answer.isInfinite()) {
            return RouteResult.NotHandled
        }

        val formatted = formatNumber(answer)
        return RouteResult.Handled("The answer is $formatted.")
    }

    private fun formatNumber(value: Double): String {
        val rounded = BigDecimal.valueOf(value)
            .setScale(6, RoundingMode.HALF_UP)
            .stripTrailingZeros()
        return rounded.toPlainString()
    }

    private fun handleMediaControls(
        lower: String,
        context: Context
    ): RouteResult? {
        val (keyCode, message) = when (lower) {
            "pause music", "play music", "resume music",
            "pause song", "play song", "resume song",
            "pause audio", "resume audio" ->
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "Toggled music playback."
            "next song", "next track", "skip song", "skip track" ->
                KeyEvent.KEYCODE_MEDIA_NEXT to "Skipped to next track."
            "previous song", "previous track", "last song" ->
                KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Went to previous track."
            else -> return null
        }

        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return RouteResult.NotHandled
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            RouteResult.Handled(message)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dispatch media key $keyCode", e)
            RouteResult.NotHandled
        }
    }

    private fun handleDeepLinks(
        original: String,
        lower: String,
        context: Context
    ): RouteResult? {
        if (lower == "open camera" || lower == "take a photo" || lower == "take photo") {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            return launchIntent(context, intent, "Opened camera.", "open camera")
        }

        val googleMatch = GOOGLE_SEARCH_REGEX.matchEntire(original.trim())
        if (googleMatch != null) {
            val query = googleMatch.groupValues[1].trim()
            if (query.isNotEmpty()) {
                val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra(SearchManager.QUERY, query)
                }
                return launchIntent(context, intent, "Searching Google for $query.", "Google search")
            }
        }

        val ytMatch = YOUTUBE_SEARCH_REGEX.matchEntire(original.trim())
            ?: YOUTUBE_PLAY_REGEX.matchEntire(original.trim())
        if (ytMatch != null) {
            val query = ytMatch.groupValues[1].trim()
            if (query.isNotEmpty()) {
                val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                val intent = Intent(Intent.ACTION_VIEW, uri)
                return launchIntent(context, intent, "Searching YouTube for $query.", "YouTube search")
            }
        }

        val navMatch = NAVIGATION_REGEX.matchEntire(original.trim())
        if (navMatch != null) {
            val place = navMatch.groupValues[1].trim()
            if (place.isNotEmpty()) {
                val uri = Uri.parse("google.navigation:q=${Uri.encode(place)}")
                val intent = Intent(Intent.ACTION_VIEW, uri)
                return launchIntent(context, intent, "Navigating to $place.", "Maps navigation")
            }
        }

        return null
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

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minutes)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        val paddedMin = minutes.toString().padStart(2, '0')
        val suffix = if (meridiem.isNotEmpty()) " ${meridiem.uppercase()}" else ""
        return launchIntent(context, intent, "Set alarm for $rawHour:$paddedMin$suffix.", "set alarm")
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

        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, lengthSeconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        return launchIntent(context, intent, "Started timer for $amount $unit.", "set timer")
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
        if (sanitized.count { it.isDigit() } < 3) {
            return null
        }

        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$sanitized"))
        return launchIntent(context, intent, "Opened dialer for $sanitized.", "dial number")
    }

    private fun handleCallContact(
        original: String,
        context: Context
    ): RouteResult? {
        val match = CALL_NAME_REGEX.matchEntire(original.trim()) ?: return null
        val nameQuery = match.groupValues[1].trim()
        if (nameQuery.isEmpty()) {
            return null
        }

        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasContactsPermission) {
            Log.d(TAG, "READ_CONTACTS missing; falling back to Gemini for '$original'")
            return RouteResult.NotHandled
        }

        val contact = lookupUniqueContact(context, nameQuery) ?: return RouteResult.NotHandled
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(contact.number)}"))
        return launchIntent(context, intent, "Dialing ${contact.displayName}.", "dial contact")
    }

    private data class ContactMatch(
        val contactId: Long,
        val displayName: String,
        val number: String
    )

    private fun lookupUniqueContact(context: Context, nameQuery: String): ContactMatch? {
        val exactMatches = mutableListOf<ContactMatch>()
        val partialMatches = mutableListOf<ContactMatch>()

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%$nameQuery%")

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (idIdx < 0 || nameIdx < 0 || numIdx < 0) return null

                while (cursor.moveToNext()) {
                    val contactId = cursor.getLong(idIdx)
                    val displayName = cursor.getString(nameIdx)?.trim().orEmpty()
                    val number = cursor.getString(numIdx)?.trim().orEmpty()
                    if (displayName.isEmpty() || number.isEmpty()) continue

                    val entry = ContactMatch(contactId, displayName, number)
                    if (displayName.equals(nameQuery, ignoreCase = true)) {
                        exactMatches.add(entry)
                    } else if (displayName.contains(nameQuery, ignoreCase = true)) {
                        partialMatches.add(entry)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Contact lookup failed for '$nameQuery'", e)
            return null
        }

        val exactContactIds = exactMatches.map { it.contactId }.distinct()
        if (exactContactIds.size == 1) {
            return exactMatches.firstOrNull()
        }
        if (exactContactIds.size > 1) {
            Log.d(TAG, "Multiple exact contacts matched '$nameQuery'; falling back to Gemini")
            return null
        }

        val partialContactIds = partialMatches.map { it.contactId }.distinct()
        if (partialContactIds.size == 1) {
            return partialMatches.firstOrNull()
        }

        return null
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
        if (lower == "clear text" || lower == "delete text" || lower == "clear input") {
            return if (service.executeAction { clearFocusedOrFirstInputText() }) {
                RouteResult.Handled("Cleared text.")
            } else {
                RouteResult.NotHandled
            }
        }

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
        val openMatch = OPEN_APP_REGEX.matchEntire(original.trim()) ?: return RouteResult.NotHandled
        val afterOpen = openMatch.groupValues[1].trim()
        if (afterOpen.isEmpty()) {
            return RouteResult.NotHandled
        }

        val prefixMatch = service.actionExecutor.openAppByPrefix(afterOpen)
            ?: return RouteResult.NotHandled

        if (prefixMatch.remainingCommand.isEmpty()) {
            return RouteResult.Handled("Opened ${prefixMatch.appName}.")
        }

        delay(APP_LAUNCH_SETTLE_MS)
        return RouteResult.PreExecutedAndContinue(
            completedAction = "Opened ${prefixMatch.appName} locally",
            remainingGoal = prefixMatch.remainingCommand
        )
    }

    private fun launchIntent(
        context: Context,
        intent: Intent,
        successMessage: String,
        actionLabel: String
    ): RouteResult {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            RouteResult.Handled(successMessage)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to $actionLabel", e)
            RouteResult.NotHandled
        }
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
        private const val APP_LAUNCH_SETTLE_MS = 1200L
        private const val ROUTINE_STEP_DELAY_MS = 250L

        private val REMEMBER_REGEX = Regex(
            "^(?:remember\\s+that|remember)\\s+(.+?)\\s+is\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )

        private val FLASHLIGHT_WORD_REGEX = Regex("\\b(flashlight|torch)\\b")
        private val ON_WORD_REGEX = Regex("\\bon\\b")
        private val OFF_WORD_REGEX = Regex("\\boff\\b")

        private val ARITHMETIC_REGEX = Regex(
            "^(?:(?:what\\s+is|what's|calculate|compute)\\s+)?(-?\\d+(?:\\.\\d+)?)\\s*(?:\\s+|(?=[+\\-*/]))(plus|\\+|add|minus|-|subtract|times|multiplied\\s+by|\\*|x|divided\\s+by|divide\\s+by|over|/)(?:\\s+|(?<=[+\\-*/]))(-?\\d+(?:\\.\\d+)?)$"
        )
        private val GOOGLE_SEARCH_REGEX = Regex("^(?:search\\s+google\\s+for|google)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val YOUTUBE_SEARCH_REGEX = Regex("^search\\s+youtube\\s+for\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val YOUTUBE_PLAY_REGEX = Regex("^play\\s+(.+?)\\s+on\\s+youtube$", RegexOption.IGNORE_CASE)
        private val NAVIGATION_REGEX = Regex("^(?:navigate|directions)\\s+to\\s+(.+)$", RegexOption.IGNORE_CASE)

        private val ALARM_REGEX = Regex(
            "^(?:set\\s+(?:an\\s+)?alarm(?:\\s+for)?|alarm(?:\\s+for)?)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?$"
        )
        private val TIMER_REGEX = Regex(
            "^(?:set\\s+(?:a\\s+)?timer(?:\\s+for)?|timer(?:\\s+for)?)\\s+(\\d+)\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)$"
        )
        private val DIAL_REGEX = Regex("^(?:call|dial)\\s+([+\\d][\\d\\s\\-()]{2,})$")
        private val CALL_NAME_REGEX = Regex("^(?:call|dial)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val OPEN_APP_REGEX = Regex("^(?:open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TAP_REGEX = Regex("^(?:tap|click|press)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TYPE_REGEX = Regex("^(?:type|write)\\s+(.+)$", RegexOption.IGNORE_CASE)

        private val BACK_PHRASES = setOf(
            "back",
            "go back",
            "navigate back",
            "previous screen"
        )

        private val HOME_REGEX = Regex(
            "^(?:(?:i\\s+want\\s+you\\s+to\\s+|please\\s+)?(?:go|go\\s+back|return|take\\s+me|back)\\s+to\\s+(?:my\\s+|the\\s+)?(?:(?:mobile|phone|device)\\s+)?home(?:\\s+screen)?|go\\s+home|home|home\\s+screen|mobile\\s+home\\s+screen|device\\s+home)$"
        )

        private val CLOSE_APP_REGEX = Regex("^(?:close|exit|minimize|leave)\\s+(?:the\\s+)?(.+)$")

        private val IN_APP_CLOSE_NOUNS = setOf(
            "tab", "tabs", "popup", "pop-up", "dialog", "ad", "ads",
            "menu", "keyboard", "drawer", "chat", "message", "note",
            "window", "panel", "sheet", "search", "notification", "notifications"
        )
    }
}
