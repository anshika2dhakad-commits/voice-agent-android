package com.voiceagent.app.brain

import android.Manifest
import android.app.NotificationManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.voiceagent.app.MainActivity
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.knowledge.DocumentVault
import com.voiceagent.app.knowledge.FileOpenOutcome
import com.voiceagent.app.knowledge.FileSearchManager
import com.voiceagent.app.memory.PersonalMemory
import com.voiceagent.app.memory.RoutineManager
import com.voiceagent.app.memory.SkillCache
import com.voiceagent.app.notifications.AgentNotificationListener
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.utils.FileLogger
import com.voiceagent.app.voice.FloatingOverlayService
import com.voiceagent.app.voice.NumberOverlayManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
 * Pure classification result for 0-API visual numbered overlay and gesture commands.
 */
sealed class LocalOverlayOrGestureAction {
    object ShowNumbers : LocalOverlayOrGestureAction()
    object HideNumbers : LocalOverlayOrGestureAction()
    data class TapNumber(val number: Int) : LocalOverlayOrGestureAction()
    data class LongPressNumber(val number: Int) : LocalOverlayOrGestureAction()
    data class DoubleTapNumber(val number: Int) : LocalOverlayOrGestureAction()
    object ZoomIn : LocalOverlayOrGestureAction()
    object ZoomOut : LocalOverlayOrGestureAction()
}

/**
 * Pure classification result for 0-API voice calling and dial commands.
 */
data class ParsedCallCommand(
    val target: String,
    val enableSpeaker: Boolean
)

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
        val trimmed = normalizeIncomingCommand(command)
        if (trimmed.isEmpty() || service == null) {
            return RouteResult.NotHandled
        }

        val cleaned = trimmed

        handleRecallOrRepeat(cleaned, service)?.let { return it }
        handleRemember(cleaned, service)?.let { return it }
        handleRoutine(cleaned, service)?.let { return it }
        handleConversationalIdentity(cleaned, service)?.let { return it }

        val resolved = PersonalMemory.resolveAliases(service, cleaned)
        val singleResult = routeSingleStep(resolved, service)
        if (singleResult !is RouteResult.NotHandled) {
            return singleResult
        }

        if (isCacheableReadOnlyQuery(resolved) && !wantsFreshRefresh(resolved)) {
            PersonalMemory.findCachedAnswer(service, resolved)?.let { cached ->
                return RouteResult.Handled(cached)
            }
        }
        return RouteResult.NotHandled
    }

    /**
     * Attempts smart prefix app-launch pre-execution for multi-step commands.
     */
    suspend fun tryPreExecuteOpen(
        command: String,
        service: AgentAccessibilityService? = AgentAccessibilityService.instance
    ): RouteResult {
        val cleaned = normalizeIncomingCommand(command)
        if (cleaned.isEmpty() || service == null) {
            return RouteResult.NotHandled
        }
        val resolved = PersonalMemory.resolveAliases(service, cleaned)
        return handleMultiStepPreExecution(resolved, service)
    }

    private suspend fun routeSingleStep(
        command: String,
        service: AgentAccessibilityService
    ): RouteResult {
        val lower = command.lowercase().replace(Regex("\\s+"), " ")
        handlePlayStoreSearch(command, service)?.let { return it }
        handleFileSearch(command, service)?.let { return it }
        handleDoNotDisturb(lower, service)?.let { return it }
        handleOfflineInfo(lower, service)?.let { return it }

        val isMultiStep = lower.contains(" and ") ||
            lower.contains(" then ") ||
            lower.contains(" aur ") ||
            lower.contains(" और ") ||
            lower.contains(",")

        if (!isMultiStep) {
            handleLayer1(command, lower, service)?.let { return it }
            handleLayer2(command, lower, service)?.let { return it }
        } else {
            parseSingleScrollDirection(lower)?.let { direction ->
                val ok = service.executeAction { scroll(direction) }
                return if (ok) {
                    service.invalidateUiCache()
                    RouteResult.Handled("Scrolled $direction.")
                } else {
                    RouteResult.NotHandled
                }
            }
        }
        return RouteResult.NotHandled
    }

    private suspend fun handleFileSearch(
        command: String,
        context: Context
    ): RouteResult? {
        val query = FileSearchManager.parseFileSearchCommand(command) ?: return null
        return when (val outcome = FileSearchManager.searchAndOpen(context, query)) {
            is FileOpenOutcome.Opened -> RouteResult.Handled("Opened ${outcome.file.displayName}.")
            is FileOpenOutcome.NotFound -> RouteResult.Handled(outcome.reason)
        }
    }

    private fun handleDoNotDisturb(
        lower: String,
        context: Context
    ): RouteResult? {
        val enableDnd = classifyDndCommand(lower) ?: return null
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return RouteResult.Handled("Notification service is unavailable on this device.")
            if (!nm.isNotificationPolicyAccessGranted) {
                launchIntent(
                    context = context,
                    intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                    successMessage = "Please enable Do Not Disturb access for me first.",
                    actionLabel = "open DND policy access settings"
                )
            } else {
                val filter = if (enableDnd) {
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
                nm.setInterruptionFilter(filter)
                RouteResult.Handled(
                    if (enableDnd) "Turned on Do Not Disturb." else "Turned off Do Not Disturb."
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update Do Not Disturb state", e)
            RouteResult.Handled("Could not change Do Not Disturb on this device.")
        }
    }

    private fun handleRecallOrRepeat(
        command: String,
        context: Context
    ): RouteResult? {
        val lower = command.lowercase().replace(Regex("\\s+"), " ").trimEnd('.', '?', '!')

        if (lower in REPEAT_ANSWER_PHRASES) {
            val lastAnswer = PersonalMemory.getLastAnswer(context)
            return if (!lastAnswer.isNullOrBlank()) {
                RouteResult.Handled(lastAnswer)
            } else {
                RouteResult.Handled("I haven't answered anything yet.")
            }
        }

        if (lower in LAST_USER_SAID_PHRASES) {
            val lastQuery = PersonalMemory.getLastUserQuery(context)
            val latestNote = PersonalMemory.loadNotes(context).firstOrNull()?.text
            val recalled = latestNote ?: lastQuery
            return if (!recalled.isNullOrBlank()) {
                RouteResult.Handled("You said: $recalled.")
            } else {
                RouteResult.Handled("I don't have anything recorded from earlier yet.")
            }
        }

        if (RECALL_QUERY_REGEX.containsMatchIn(lower)) {
            if (isDocumentVaultQuery(command) && DocumentVault.searchChunks(context, command, 1).isNotEmpty()) {
                return null
            }
            val allNotes = PersonalMemory.loadNotes(context)
            if (lower in LIST_NOTES_PHRASES) {
                if (allNotes.isNotEmpty()) {
                    val summary = allNotes.take(3).joinToString(". ") { it.text }
                    return RouteResult.Handled("Here is what you saved: $summary.")
                }
            } else {
                val matches = PersonalMemory.findRelevantNotes(context, command)
                if (matches.isNotEmpty()) {
                    return RouteResult.Handled("You noted: ${matches.first().text}.")
                }
            }
        }
        return null
    }

    private fun handleRemember(
        original: String,
        context: Context
    ): RouteResult? {
        val kvMatch = REMEMBER_REGEX.matchEntire(original)
        if (kvMatch != null) {
            val key = kvMatch.groupValues[1].trim()
            val value = kvMatch.groupValues[2].trim().trimEnd('.', '!', '?')
            if (key.isNotEmpty() && value.isNotEmpty()) {
                PersonalMemory.remember(context, key, value)
                PersonalMemory.saveNote(context, "$key is $value")
                return RouteResult.Handled("Got it, I'll remember that $key is $value.")
            }
        }

        val noteMatch = REMEMBER_NOTE_REGEX.matchEntire(original)
        if (noteMatch != null) {
            val noteText = noteMatch.groupValues[1].trim().trimEnd('.', '!', '?')
            if (noteText.length >= 3) {
                PersonalMemory.saveNote(context, noteText)
                return RouteResult.Handled("Got it, I saved that: $noteText.")
            }
        }

        if (SCHEDULE_STATEMENT_REGEX.matchEntire(original.trim()) != null &&
            !original.contains("alarm", ignoreCase = true) &&
            !original.contains("open ", ignoreCase = true)
        ) {
            val cleanNote = original.trim().trimEnd('.', '!', '?')
            PersonalMemory.saveNote(context, cleanNote)
            return RouteResult.Handled("Got it, I'll remember: $cleanNote.")
        }

        return null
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

    private fun handleConversationalIdentity(
        command: String,
        context: Context
    ): RouteResult? {
        val normalized = command.trim()
            .lowercase()
            .replace(Regex("[,\\.!?;:]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isEmpty()) return null

        return when (normalized) {
            in IDENTITY_PHRASES -> {
                val assistantName = loadAssistantName(context)
                RouteResult.Handled("I'm $assistantName, your personal Android voice assistant.")
            }
            in CAPABILITY_PHRASES -> {
                RouteResult.Handled(
                    "I can open apps, make calls, set alarms, control your screen, and handle multi-step tasks like Keep Notes or Khatabook by voice."
                )
            }
            in LEARNED_SKILLS_PHRASES -> {
                val count = SkillCache.loadSkills(context).size
                RouteResult.Handled("I have learned $count workflows that I can replay instantly.")
            }
            in GREETING_PHRASES -> {
                RouteResult.Handled("Hello! How can I help you?")
            }
            in GRATITUDE_PHRASES -> {
                RouteResult.Handled("You're welcome!")
            }
            else -> null
        }
    }

    private fun loadAssistantName(context: Context): String {
        return try {
            val rawWake = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CUSTOM_WAKE_WORD, DEFAULT_WAKE_WORD)
                .orEmpty()
                .trim()
            val stripped = rawWake
                .replace(Regex("^(?:hey|ok|hi)\\s+", RegexOption.IGNORE_CASE), "")
                .trim()
            val clean = stripped.ifEmpty { "Nova" }
            clean.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.getDefault()) else ch.toString()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read custom wake word name: ${e.message}")
            "Nova"
        }
    }

    private fun handlePlayStoreSearch(
        original: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        val match = PLAY_STORE_SEARCH_REGEX.matchEntire(original.trim().trimEnd('.', '!', '?')) ?: return null
        val query = match.groupValues[1].trim()
        if (query.isEmpty()) return null
        val opened = service.executeAction { openPlayStore(query) }
        return if (opened) {
            RouteResult.Handled("Searching Play Store for $query.")
        } else {
            RouteResult.NotHandled
        }
    }

    private suspend fun handleLayer1(
        original: String,
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        handleStopAssistant(lower, service)?.let { return it }
        handleNotificationRead(lower, service)?.let { return it }
        handleNavigationAndScreen(lower, service)?.let { return it }
        handleOverlayOrGesture(lower, service)?.let { return it }
        handleSettings(lower, service)?.let { return it }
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

    private fun handleStopAssistant(
        lower: String,
        context: Context
    ): RouteResult? {
        if (!isStopAssistantCommand(lower)) {
            return null
        }
        FloatingOverlayService.requestStopAssistant(context)
        return RouteResult.Handled("Stopping assistant.")
    }

    private fun handleNotificationRead(
        lower: String,
        context: Context
    ): RouteResult? {
        if (!isNotificationReadCommand(lower)) {
            return null
        }

        val listener = AgentNotificationListener.instance
        if (listener == null) {
            try {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open Notification Listener Settings", e)
            }
            return RouteResult.Handled(
                "Please enable Notification Access for me so I can read your notifications."
            )
        }

        val list = listener.getReadableNotifications(5)
        if (list.isEmpty()) {
            return RouteResult.Handled("You have no new notifications.")
        }
        return RouteResult.Handled("You have ${list.size} notifications. ${list.joinToString(". ")}")
    }

    private fun handleNavigationAndScreen(
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        if (isBackCommand(lower)) {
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

        if (isStandaloneScreenshotCommand(lower)) {
            return if (service.executeAction { takeScreenshot() }) {
                RouteResult.Handled("Took screenshot.")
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
            "lock screen", "lock the screen", "lock phone", "lock the phone" ->
                if (service.executeAction { lockScreen() }) RouteResult.Handled("Locked screen.") else RouteResult.NotHandled
            else -> null
        }
    }

    private fun handleOverlayOrGesture(
        lower: String,
        service: AgentAccessibilityService
    ): RouteResult? {
        return when (val parsed = parseOverlayOrGestureCommand(lower)) {
            null -> null
            is LocalOverlayOrGestureAction.ShowNumbers -> {
                if (service.isBlockedScreen()) {
                    RouteResult.Handled("Cannot show numbers on protected banking or password screens.")
                } else if (!Settings.canDrawOverlays(service)) {
                    RouteResult.Handled("Please enable Display over other apps permission to show numbers.")
                } else {
                    val count = NumberOverlayManager.showNumbers(service)
                    if (count > 0) {
                        RouteResult.Handled(
                            "Showing $count numbered items. Say click or long press followed by a number."
                        )
                    } else {
                        RouteResult.Handled("No clickable items found on screen.")
                    }
                }
            }
            is LocalOverlayOrGestureAction.HideNumbers -> {
                NumberOverlayManager.hideNumbers()
                RouteResult.Handled("Hid numbered items.")
            }
            is LocalOverlayOrGestureAction.TapNumber -> {
                executeNumberedOverlayAction(
                    number = parsed.number,
                    verb = "Tapped",
                    service = service
                ) { x, y -> tapAt(x, y) }
            }
            is LocalOverlayOrGestureAction.LongPressNumber -> {
                executeNumberedOverlayAction(
                    number = parsed.number,
                    verb = "Long pressed",
                    service = service
                ) { x, y -> longPressAt(x, y) }
            }
            is LocalOverlayOrGestureAction.DoubleTapNumber -> {
                executeNumberedOverlayAction(
                    number = parsed.number,
                    verb = "Double tapped",
                    service = service
                ) { x, y -> doubleTapAt(x, y) }
            }
            is LocalOverlayOrGestureAction.ZoomIn -> {
                if (service.executeAction { pinchZoom(zoomIn = true) }) {
                    service.invalidateUiCache()
                    RouteResult.Handled("Zoomed in.")
                } else {
                    RouteResult.NotHandled
                }
            }
            is LocalOverlayOrGestureAction.ZoomOut -> {
                if (service.executeAction { pinchZoom(zoomIn = false) }) {
                    service.invalidateUiCache()
                    RouteResult.Handled("Zoomed out.")
                } else {
                    RouteResult.NotHandled
                }
            }
        }
    }

    private fun executeNumberedOverlayAction(
        number: Int,
        verb: String,
        service: AgentAccessibilityService,
        gestureBlock: com.voiceagent.app.accessibility.ActionExecutor.(Float, Float) -> Boolean
    ): RouteResult? {
        if (!NumberOverlayManager.isShowing()) {
            return null
        }
        val target = NumberOverlayManager.getTarget(number)
            ?: return RouteResult.Handled("Number $number is not on screen.")

        if (SafetyGuard.isSensitiveAction(target.label)) {
            NumberOverlayManager.hideNumbers()
            return RouteResult.Handled(
                "Blocked automatic action on sensitive button ${target.label}. Please confirm or tap it manually."
            )
        }

        val cx = target.rect.centerX().toFloat()
        val cy = target.rect.centerY().toFloat()
        val ok = service.executeAction { gestureBlock(cx, cy) }
        NumberOverlayManager.hideNumbers()

        return if (ok) {
            service.invalidateUiCache()
            val suffix = target.label.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            RouteResult.Handled("$verb number $number$suffix.")
        } else {
            RouteResult.NotHandled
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
        val (action, message) = classifySystemSettingAction(lower) ?: return null
        val intent = Intent(action)
        if (action == ACTION_TETHER_SETTINGS && intent.resolveActivity(context.packageManager) == null) {
            return launchIntent(
                context,
                Intent(Settings.ACTION_WIRELESS_SETTINGS),
                message,
                "open wireless settings fallback for '$lower'"
            )
        }
        return launchIntent(context, intent, message, "open settings for '$lower'")
    }

    private fun handleOfflineInfo(
        lower: String,
        context: Context
    ): RouteResult? {
        val cleanLower = lower.trimEnd('.', '?', '!')
        when (cleanLower) {
            "what time is it", "current time", "what is the time", "tell me the time" -> {
                val formatted = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                return RouteResult.Handled("It is $formatted.")
            }
            "what is the date", "today's date", "todays date", "what date is it", "what's the date" -> {
                val formatted = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
                return RouteResult.Handled("Today is $formatted.")
            }
            "battery level", "battery percentage", "what is the battery level",
            "what's the battery percentage", "what is my battery level", "check battery",
            "how much battery is left", "how much battery remaining" -> {
                return readBatteryLevel(context)
            }
        }

        if (isStorageQuery(cleanLower) && !cleanLower.contains("settings")) {
            return readDeviceStorage()
        }

        return evaluateArithmetic(cleanLower)
    }

    private fun readDeviceStorage(): RouteResult {
        return try {
            val stats = StatFs(Environment.getDataDirectory().path)
            val totalBytes = stats.totalBytes
            val freeBytes = stats.availableBytes
            val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
            if (totalBytes <= 0L) {
                return RouteResult.NotHandled
            }
            val totalGb = formatGb(totalBytes)
            val usedGb = formatGb(usedBytes)
            val freeGb = formatGb(freeBytes)
            RouteResult.Handled(
                "You have $usedGb GB used out of $totalGb GB total, with $freeGb GB remaining."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read device storage", e)
            RouteResult.NotHandled
        }
    }

    private fun formatGb(bytes: Long): String {
        val gb = bytes.toDouble() / (1000.0 * 1000.0 * 1000.0)
        return BigDecimal.valueOf(gb).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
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

    private suspend fun handleDial(
        lower: String,
        context: Context
    ): RouteResult? {
        if (isOpenDialerCommand(lower)) {
            val intent = Intent(Intent.ACTION_DIAL)
            return launchIntent(context, intent, "Opened dialer.", "open dialer")
        }

        val parsed = parseCallCommand(lower) ?: return null
        if (!DIAL_NUMBER_ONLY_REGEX.matches(parsed.target)) {
            return null
        }
        val sanitized = parsed.target.filterIndexed { index, ch ->
            ch.isDigit() || (index == 0 && ch == '+')
        }
        if (sanitized.count { it.isDigit() } < 3) {
            return null
        }

        return placePhoneCall(
            context = context,
            rawNumber = sanitized,
            displayName = sanitized,
            enableSpeaker = parsed.enableSpeaker
        )
    }

    private suspend fun handleCallContact(
        original: String,
        context: Context
    ): RouteResult? {
        val parsed = parseCallCommand(original) ?: return null
        if (DIAL_NUMBER_ONLY_REGEX.matches(parsed.target)) {
            return null
        }

        val hasContactsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasContactsPermission) {
            FileLogger.d(TAG, "READ_CONTACTS missing; falling back to LLM for '$original'")
            return RouteResult.NotHandled
        }

        val contact = lookupUniqueContact(context, parsed.target) ?: return RouteResult.NotHandled
        return placePhoneCall(
            context = context,
            rawNumber = contact.number,
            displayName = contact.displayName,
            enableSpeaker = parsed.enableSpeaker
        )
    }

    private suspend fun placePhoneCall(
        context: Context,
        rawNumber: String,
        displayName: String,
        enableSpeaker: Boolean
    ): RouteResult {
        val cleanedNumber = rawNumber.filterIndexed { index, ch ->
            ch.isDigit() || (index == 0 && ch == '+')
        }.ifEmpty { rawNumber.trim() }

        val telecomManager = try {
            context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        } catch (e: Exception) {
            FileLogger.w(TAG, "TelecomManager unavailable: ${e.message}")
            null
        }
        val defaultDialer = try {
            telecomManager?.defaultDialerPackage
        } catch (e: Exception) {
            FileLogger.w(TAG, "Unable to read defaultDialerPackage: ${e.message}")
            null
        }

        val hasCallPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val spokenMessage = when {
            hasCallPermission && enableSpeaker -> "Calling $displayName on speaker."
            hasCallPermission -> "Calling $displayName."
            enableSpeaker -> "Opened dialer for $displayName (enable Speaker after tapping Call)."
            else -> "Dialing $displayName."
        }

        if (hasCallPermission) {
            val placedDirect = if (telecomManager != null) {
                try {
                    telecomManager.placeCall(Uri.fromParts("tel", cleanedNumber, null), Bundle())
                    FileLogger.i(TAG, "Placed direct call via TelecomManager.placeCall for $displayName")
                    true
                } catch (e: Exception) {
                    FileLogger.w(TAG, "TelecomManager.placeCall failed; falling back to Intent: ${e.message}")
                    false
                }
            } else {
                false
            }

            if (placedDirect) {
                if (enableSpeaker) {
                    enableSpeakerphoneAfterCallStart(context)
                }
                return RouteResult.Handled(spokenMessage)
            }

            val fallbackIntent = Intent(
                Intent.ACTION_CALL,
                Uri.parse("tel:${Uri.encode(cleanedNumber)}")
            ).apply {
                if (!defaultDialer.isNullOrBlank()) {
                    setPackage(defaultDialer)
                }
            }
            val launchedFallback = launchIntent(
                context = context,
                intent = fallbackIntent,
                successMessage = spokenMessage,
                actionLabel = "place call"
            )
            if (launchedFallback is RouteResult.Handled && enableSpeaker) {
                enableSpeakerphoneAfterCallStart(context)
            }
            return launchedFallback
        }

        val dialIntent = Intent(
            Intent.ACTION_DIAL,
            Uri.parse("tel:${Uri.encode(cleanedNumber)}")
        ).apply {
            if (!defaultDialer.isNullOrBlank()) {
                setPackage(defaultDialer)
            }
        }
        val launchedDial = launchIntent(
            context = context,
            intent = dialIntent,
            successMessage = spokenMessage,
            actionLabel = "dial contact"
        )
        if (launchedDial is RouteResult.Handled && enableSpeaker) {
            enableSpeakerphoneAfterCallStart(context)
        }
        return launchedDial
    }

    private suspend fun enableSpeakerphoneAfterCallStart(context: Context) {
        delay(SPEAKER_ACTIVATION_DELAY_MS)
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager == null) {
                FileLogger.w(TAG, "AudioManager unavailable for speakerphone")
                return
            }
            @Suppress("DEPRECATION")
            audioManager.mode = AudioManager.MODE_IN_CALL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speakerDevice = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speakerDevice != null) {
                    val ok = audioManager.setCommunicationDevice(speakerDevice)
                    FileLogger.i(TAG, "Speakerphone communication device set -> $ok")
                    if (ok) return
                }
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            FileLogger.i(TAG, "Speakerphone enabled via AudioManager.isSpeakerphoneOn = true")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to turn on speakerphone", e)
        }
    }

    private data class ContactMatch(
        val contactId: Long,
        val displayName: String,
        val number: String
    )

    private fun lookupUniqueContact(context: Context, nameQuery: String): ContactMatch? {
        val normalizedQuery = normalizeContactName(nameQuery)
        if (normalizedQuery.isEmpty()) return null

        val exactMatches = mutableListOf<ContactMatch>()
        val partialMatches = mutableListOf<ContactMatch>()

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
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

                    val normalizedDisplay = normalizeContactName(displayName)
                    if (normalizedDisplay.isEmpty()) continue

                    val entry = ContactMatch(contactId, displayName, number)
                    if (normalizedDisplay == normalizedQuery) {
                        exactMatches.add(entry)
                    } else if (normalizedDisplay.contains(normalizedQuery)) {
                        partialMatches.add(entry)
                    }
                }
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Contact lookup failed for '$nameQuery'", e)
            return null
        }

        val exactContactIds = exactMatches.map { it.contactId }.distinct()
        if (exactContactIds.size == 1) {
            return exactMatches.firstOrNull()
        }
        if (exactContactIds.size > 1) {
            FileLogger.d(TAG, "Multiple exact contacts matched '$nameQuery'; falling back to LLM")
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
        val appName = parseOpenAppTarget(original) ?: return null
        if (isSelfAssistantAlias(appName)) {
            val intent = Intent(service, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            return launchIntent(service, intent, "Opened Jarvis.", "open Jarvis")
        }
        val opened = service.executeAction { openApp(appName) }
        return if (opened) {
            RouteResult.Handled("Opened $appName.")
        } else {
            RouteResult.NotHandled
        }
    }

    private suspend fun handleLayer2(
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

        parseMultiSwipeCommand(lower)?.let { (direction, count) ->
            return executeRepeatedSwipe(
                direction = direction,
                count = count,
                service = service
            )
        }

        if (lower in SWIPE_LEFT_PHRASES) {
            return if (service.executeAction { swipeHorizontal("left") }) {
                service.invalidateUiCache()
                RouteResult.Handled("Swiped left.")
            } else {
                RouteResult.NotHandled
            }
        }

        if (lower in SWIPE_RIGHT_PHRASES) {
            return if (service.executeAction { swipeHorizontal("right") }) {
                service.invalidateUiCache()
                RouteResult.Handled("Swiped right.")
            } else {
                RouteResult.NotHandled
            }
        }

        val continuousDirection = parseContinuousScrollCommand(lower)
        if (continuousDirection != null) {
            return executeContinuousScroll(continuousDirection, service)
        }

        val scrollTuple = parseScrollCommand(lower)
        if (scrollTuple != null) {
            val (direction, count) = scrollTuple
            val successMsg = if (lower in GO_TO_TOP_PHRASES) {
                "Scrolled to the top."
            } else {
                "Scrolled $direction $count times."
            }
            return executeRepeatedScroll(
                direction = direction,
                count = count,
                service = service,
                successMessage = successMsg
            )
        }

        parseSingleScrollDirection(lower)?.let { direction ->
            val ok = service.executeAction { scroll(direction) }
            return if (ok) {
                service.invalidateUiCache()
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

    private suspend fun executeRepeatedSwipe(
        direction: String,
        count: Int,
        service: AgentAccessibilityService
    ): RouteResult {
        var anySucceeded = false
        for (i in 1..count) {
            if (service.executeAction { swipeHorizontal(direction) }) {
                anySucceeded = true
            }
            if (i < count) {
                delay(MULTI_SWIPE_DELAY_MS)
            }
        }
        return if (anySucceeded) {
            service.invalidateUiCache()
            RouteResult.Handled("Swiped $direction $count times.")
        } else {
            RouteResult.NotHandled
        }
    }

    private suspend fun executeRepeatedScroll(
        direction: String,
        count: Int,
        service: AgentAccessibilityService,
        successMessage: String
    ): RouteResult {
        var anySucceeded = false
        for (i in 1..count) {
            if (service.executeAction { scroll(direction) }) {
                anySucceeded = true
            }
            if (i < count) {
                delay(MULTI_SCROLL_DELAY_MS)
            }
        }
        return if (anySucceeded) {
            service.invalidateUiCache()
            RouteResult.Handled(successMessage)
        } else {
            RouteResult.NotHandled
        }
    }

    private suspend fun executeContinuousScroll(
        direction: String,
        service: AgentAccessibilityService
    ): RouteResult {
        continuousScrollStopRequested.set(false)
        _isContinuousScrolling.value = true
        var scrolledCount = 0
        var stoppedByUser = false
        try {
            FileLogger.i(TAG, "Starting continuous scroll $direction (max=$CONTINUOUS_SCROLL_MAX_STEPS)")
            for (i in 1..CONTINUOUS_SCROLL_MAX_STEPS) {
                if (!currentCoroutineContext().isActive ||
                    continuousScrollStopRequested.get() ||
                    service.isBlockedScreen()
                ) {
                    stoppedByUser = true
                    break
                }
                val scrolled = service.executeAction { scroll(direction) }
                if (!scrolled) {
                    break
                }
                scrolledCount++
                if (i < CONTINUOUS_SCROLL_MAX_STEPS) {
                    delay(CONTINUOUS_SCROLL_DELAY_MS)
                    if (!currentCoroutineContext().isActive || continuousScrollStopRequested.get()) {
                        stoppedByUser = true
                        break
                    }
                }
            }
        } finally {
            _isContinuousScrolling.value = false
            continuousScrollStopRequested.set(false)
            service.invalidateUiCache()
        }

        val msg = when {
            stoppedByUser -> "Stopped scrolling."
            scrolledCount > 0 -> "Finished scrolling $direction ($scrolledCount times)."
            else -> "Could not scroll $direction."
        }
        return if (scrolledCount > 0 || stoppedByUser) {
            RouteResult.Handled(msg)
        } else {
            RouteResult.NotHandled
        }
    }

    private suspend fun handleMultiStepPreExecution(
        original: String,
        service: AgentAccessibilityService
    ): RouteResult {
        val trimmed = original.trim()
        val hinglishMultiMatch = OPEN_APP_HINGLISH_MULTI_REGEX.matchEntire(trimmed)
        if (hinglishMultiMatch != null) {
            val appCandidate = stripTrailingAppPostposition(hinglishMultiMatch.groupValues[1])
            val rest = hinglishMultiMatch.groupValues[2].trim()
            if (appCandidate.isNotEmpty()) {
                val prefixMatch = service.actionExecutor.openAppByPrefix(appCandidate)
                    ?: return RouteResult.NotHandled
                val remainingGoal = if (prefixMatch.remainingCommand.isEmpty()) {
                    rest
                } else {
                    "${prefixMatch.remainingCommand} and $rest".trim()
                }
                if (remainingGoal.isEmpty()) {
                    return RouteResult.Handled("Opened ${prefixMatch.appName}.")
                }
                delay(APP_LAUNCH_SETTLE_MS)
                return RouteResult.PreExecutedAndContinue(
                    completedAction = "Opened ${prefixMatch.appName} locally",
                    remainingGoal = remainingGoal
                )
            }
        }

        val openMatch = OPEN_APP_REGEX.matchEntire(trimmed) ?: return RouteResult.NotHandled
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

    private fun normalizeIncomingCommand(raw: String): String {
        return normalizeCommandText(raw)
    }

    private fun wantsFreshRefresh(command: String): Boolean {
        val lower = command.lowercase()
        return lower.contains("refresh") ||
            lower.contains("update") ||
            lower.contains("check again")
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_CUSTOM_WAKE_WORD = "custom_wake_word"
        private const val DEFAULT_WAKE_WORD = "hey nova"
        private const val ACTION_TETHER_SETTINGS = "android.settings.TETHER_SETTINGS"
        private const val APP_LAUNCH_SETTLE_MS = 1200L
        private const val ROUTINE_STEP_DELAY_MS = 250L
        private const val MULTI_SCROLL_DELAY_MS = 400L
        private const val MULTI_SWIPE_DELAY_MS = 350L
        private const val CONTINUOUS_SCROLL_DELAY_MS = 900L
        private const val CONTINUOUS_SCROLL_MAX_STEPS = 15
        private const val SPEAKER_ACTIVATION_DELAY_MS = 1500L

        private val continuousScrollStopRequested = AtomicBoolean(false)
        private val _isContinuousScrolling = MutableStateFlow(false)
        val isContinuousScrollingFlow: StateFlow<Boolean> = _isContinuousScrolling.asStateFlow()

        /**
         * Returns true while a 0-API continuous scroll loop is active.
         */
        fun isContinuousScrolling(): Boolean = _isContinuousScrolling.value

        /**
         * Signals any active continuous scroll loop to stop immediately.
         */
        fun requestStopContinuousScroll() {
            continuousScrollStopRequested.set(true)
        }

        /**
         * Normalizes a voice command by trimming, removing trailing punctuation, and stripping wake prefixes.
         */
        fun normalizeCommandText(raw: String): String {
            val trimmed = raw.trim().replace(TRAILING_PUNCTUATION_REGEX, "").trim()
            if (trimmed.isEmpty()) return ""
            var current = trimmed
            while (true) {
                val next = POLITE_PREFIX_REGEX.replaceFirst(current, "").trim()
                if (next == current || next.isEmpty()) break
                current = next
            }
            return current.replace(TRAILING_PUNCTUATION_REGEX, "").trim()
        }

        /**
         * Classifies local system panel voice commands into `(SettingsAction, SpokenResponse)`.
         */
        fun classifySystemSettingAction(lower: String): Pair<String, String>? {
            val clean = lower.trim().trimEnd('.', ',', '?', '!').trim()
            return when (clean) {
                "open settings", "settings" ->
                    Settings.ACTION_SETTINGS to "Opened Settings."
                "wifi settings", "open wifi settings", "wi-fi settings", "open wi-fi settings", "show wifi settings" ->
                    Settings.ACTION_WIFI_SETTINGS to "Opened Wi-Fi Settings."
                "bluetooth settings", "open bluetooth settings", "show bluetooth settings" ->
                    Settings.ACTION_BLUETOOTH_SETTINGS to "Opened Bluetooth Settings."
                "hotspot settings", "open hotspot settings", "tethering settings",
                "open tethering settings", "mobile hotspot settings" ->
                    ACTION_TETHER_SETTINGS to "Opened Hotspot Settings."
                "display settings", "open display settings", "screen settings", "brightness settings" ->
                    Settings.ACTION_DISPLAY_SETTINGS to "Opened Display Settings."
                "sound settings", "open sound settings", "volume settings", "audio settings" ->
                    Settings.ACTION_SOUND_SETTINGS to "Opened Sound Settings."
                else -> null
            }
        }

        /**
         * Returns `true` to turn on Do Not Disturb, `false` to turn off, or `null` if unrelated.
         */
        fun classifyDndCommand(lower: String): Boolean? {
            return when (lower.trim().trimEnd('.', ',', '?', '!').trim()) {
                "turn on do not disturb", "enable do not disturb", "do not disturb on",
                "turn on dnd", "dnd on" -> true
                "turn off do not disturb", "disable do not disturb", "do not disturb off",
                "turn off dnd", "dnd off" -> false
                else -> null
            }
        }

        /**
         * Returns true when [command] asks for a 1-step summary of the current screen.
         */
        fun isScreenSummaryCommand(command: String): Boolean {
            val clean = normalizeCommandText(command).lowercase()
            return clean in setOf(
                "summarize this screen",
                "summarize the screen",
                "summarize screen",
                "what is on my screen",
                "what's on my screen",
                "whats on my screen",
                "read this screen",
                "describe this screen"
            )
        }

        /**
         * Returns true when [command] queries the local Document Vault.
         */
        fun isDocumentVaultQuery(command: String): Boolean {
            val clean = normalizeCommandText(command).lowercase()
            if (clean.isEmpty()) return false
            return VAULT_QUERY_REGEX.containsMatchIn(clean)
        }

        /**
         * Returns true when [command] asks to read or check notifications locally (0 API calls).
         */
        internal fun isNotificationReadCommand(command: String): Boolean {
            val clean = normalizeCommandText(command)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (clean.isEmpty()) return false
            return NOTIFICATION_WORD_REGEX.containsMatchIn(clean) &&
                NOTIFICATION_ACTION_REGEX.containsMatchIn(clean)
        }

        private fun parseScrollCount(rawToken: String): Int? {
            return MultilingualNormalizer.parseCardinalNumber(rawToken)?.takeIf { it in 2..10 }
        }

        /**
         * Returns true when [rawCommand] matches an offline Back navigation phrase across English/Hinglish/Hindi.
         */
        fun isBackCommand(rawCommand: String): Boolean {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            return lower in BACK_PHRASES
        }

        /**
         * Returns true when [rawCommand] asks to stop the voice assistant overlay/listening locally.
         */
        fun isStopAssistantCommand(rawCommand: String): Boolean {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            return lower in STOP_ASSISTANT_PHRASES
        }

        /**
         * Returns true when [appName] refers to this assistant app itself.
         */
        fun isSelfAssistantAlias(appName: String): Boolean {
            return appName.trim().lowercase(Locale.ROOT) in SELF_ASSISTANT_ALIASES
        }

        /**
         * Strips trailing Hinglish/Hindi postpositions (`ko`, `ka`, `ki`, `को`) from extracted app names.
         */
        private fun stripTrailingAppPostposition(rawApp: String): String {
            return TRAILING_APP_POSTPOSITION_REGEX.replace(rawApp.trim(), "").trim()
        }

        /**
         * Extracts the app name from `"open <app>"`, `"<app> kholo"`, `"<app> open karo"`, `"<app> खोलो"`,
         * stripping trailing Hindi postpositions such as `"ko"` in `"Jarvis ko open karo"`.
         */
        fun parseOpenAppTarget(rawCommand: String): String? {
            val trimmed = normalizeCommandText(rawCommand).trim()
            if (trimmed.isEmpty()) return null
            val openMatch = OPEN_APP_REGEX.matchEntire(trimmed)
            if (openMatch != null) {
                return stripTrailingAppPostposition(openMatch.groupValues[1]).ifEmpty { null }
            }
            val suffixMatch = OPEN_APP_SUFFIX_REGEX.matchEntire(trimmed) ?: return null
            return stripTrailingAppPostposition(suffixMatch.groupValues[1]).ifEmpty { null }
        }

        /**
         * Parses single-step English, Hinglish, and Hindi scroll commands into `"up"` or `"down"`.
         */
        fun parseSingleScrollDirection(lower: String): String? {
            val clean = lower.replace(Regex("[,\\.!?;:।]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            when (clean) {
                "scroll down", "niche scroll karo", "neeche scroll karo", "niche karo",
                "neeche karo", "niche jao", "neeche jao",
                "नीचे स्क्रॉल करो", "नीचे करो", "नीचे जाओ" -> return "down"
                "scroll up", "upar scroll karo", "upar karo", "upar jao",
                "ऊपर स्क्रॉल करो", "ऊपर करो", "ऊपर जाओ" -> return "up"
            }

            val hasScrollVerb = SCROLL_WORD_REGEX.containsMatchIn(clean)
            if (!hasScrollVerb || SCROLL_DISQUALIFIER_REGEX.containsMatchIn(clean)) {
                return null
            }
            val wantsUp = UP_DIRECTION_REGEX.containsMatchIn(clean)
            val wantsDown = DOWN_DIRECTION_REGEX.containsMatchIn(clean)
            if (wantsUp && !wantsDown) {
                return "up"
            }
            if (wantsDown && !wantsUp) {
                return "down"
            }
            return null
        }

        /**
         * Parses direction-first and count-first multi-swipe commands across English and Hinglish:
         * e.g., `"swipe left two times"`, `"2 bar right swipe karo"`.
         */
        fun parseMultiSwipeCommand(rawCommand: String): Pair<String, Int>? {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (lower.isEmpty()) return null

            MULTI_SWIPE_DIR_FIRST_REGEX.matchEntire(lower)?.let { match ->
                val direction = match.groupValues[1].lowercase()
                val count = MultilingualNormalizer.parseCardinalNumber(match.groupValues[2])
                    ?.takeIf { it in 1..10 }
                    ?: return null
                return direction to count
            }
            (MULTI_SWIPE_COUNT_FIRST_REGEX.matchEntire(lower)
                ?: MULTI_SWIPE_COUNT_SWIPE_DIR_REGEX.matchEntire(lower))?.let { match ->
                val count = MultilingualNormalizer.parseCardinalNumber(match.groupValues[1])
                    ?.takeIf { it in 1..10 }
                    ?: return null
                val direction = match.groupValues[2].lowercase()
                return direction to count
            }
            return null
        }

        private fun parseScrollDirectionToken(rawDir: String): String {
            return when (rawDir.trim().lowercase(Locale.ROOT)) {
                "up", "upar", "ऊपर" -> "up"
                else -> "down"
            }
        }

        /**
         * Parses shorthand multi-scroll (English, direction-first Hinglish/Hindi, count-first
         * `"teen bar niche scroll karo"`, `"do bar upar call karo"`) and top-scroll aliases.
         */
        fun parseScrollCommand(rawCommand: String): Pair<String, Int>? {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (lower.isEmpty()) return null

            if (lower in GO_TO_TOP_PHRASES) {
                return "up" to GO_TO_TOP_SCROLL_COUNT
            }
            MULTI_SCROLL_REGEX.matchEntire(lower)?.let { match ->
                val direction = match.groupValues[1].lowercase()
                val count = parseScrollCount(match.groupValues[2]) ?: return null
                return direction to count
            }
            MULTI_SCROLL_HINGLISH_DIR_FIRST_REGEX.matchEntire(lower)?.let { match ->
                val direction = parseScrollDirectionToken(match.groupValues[1])
                val count = parseScrollCount(match.groupValues[2]) ?: return null
                return direction to count
            }
            MULTI_SCROLL_HINGLISH_COUNT_FIRST_REGEX.matchEntire(lower)?.let { match ->
                val count = parseScrollCount(match.groupValues[1]) ?: return null
                val direction = parseScrollDirectionToken(match.groupValues[2])
                return direction to count
            }
            return null
        }

        /**
         * Returns true ONLY for standalone screenshot commands (never compound share/send phrases).
         */
        fun isStandaloneScreenshotCommand(rawCommand: String): Boolean {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (lower.isEmpty()) return false
            if (SCREENSHOT_COMPOUND_SHARE_REGEX.containsMatchIn(lower)) {
                return false
            }
            return lower in STANDALONE_SCREENSHOT_PHRASES
        }

        private val STANDALONE_SCREENSHOT_PHRASES = setOf(
            "take screenshot",
            "take a screenshot",
            "screenshot",
            "capture screenshot",
            "screenshot lo",
            "screenshot le lo",
            "स्क्रीनशॉट लो",
            "स्क्रीनशॉट ले लो"
        )
        private val SCREENSHOT_COMPOUND_SHARE_REGEX = Regex(
            "(?:\\bshare\\b|\\bsend\\b|\\bto\\s+|\\bbhej\\b|\\bbhejo\\b|\\bko\\b|भेज|भेजो|शेयर|को\\s+)",
            RegexOption.IGNORE_CASE
        )

        /**
         * Parses `"scroll (up|down) continuously"` and `"keep scrolling (up|down)"`.
         */
        fun parseContinuousScrollCommand(rawCommand: String): String? {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (lower.isEmpty()) return null
            val match = CONTINUOUS_SCROLL_REGEX.matchEntire(lower) ?: return null
            val dir = match.groupValues[1].ifEmpty { match.groupValues[2] }.lowercase()
            return dir.takeIf { it == "up" || it == "down" }
        }

        /**
         * Parses calling commands (English, Hinglish, Hindi) and detects speakerphone & phone-app phrases.
         */
        fun parseCallCommand(rawCommand: String): ParsedCallCommand? {
            if (parseScrollCommand(rawCommand) != null) return null
            var cleaned = normalizeCommandText(rawCommand)
                .trimEnd('.', '?', '!', ',', '।')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty()) return null

            var hasSpeaker = false
            while (true) {
                val before = cleaned
                if (SPEAKER_PREFIX_REGEX.containsMatchIn(cleaned)) {
                    hasSpeaker = true
                    cleaned = SPEAKER_PREFIX_REGEX.replaceFirst(cleaned, "").trim()
                }
                if (SPEAKER_SUFFIX_REGEX.containsMatchIn(cleaned)) {
                    hasSpeaker = true
                    cleaned = SPEAKER_SUFFIX_REGEX.replace(cleaned, "").trim()
                }
                if (PHONE_APP_SUFFIX_REGEX.containsMatchIn(cleaned)) {
                    cleaned = PHONE_APP_SUFFIX_REGEX.replace(cleaned, "").trim()
                }
                if (cleaned == before) break
            }

            val enMatch = CALL_NAME_REGEX.matchEntire(cleaned)
            val hiMatch = if (enMatch == null) CALL_HINGLISH_REGEX.matchEntire(cleaned) else null
            var target = (enMatch?.groupValues?.getOrNull(1) ?: hiMatch?.groupValues?.getOrNull(1))
                ?.trim()
                ?.trimEnd('.', '?', '!', ',', '।')
                ?.trim()
                ?: return null

            if (hiMatch != null && hiMatch.groupValues.getOrNull(2).orEmpty().isNotBlank()) {
                hasSpeaker = true
            }

            while (true) {
                val before = target
                if (SPEAKER_PREFIX_REGEX.containsMatchIn(target)) {
                    hasSpeaker = true
                    target = SPEAKER_PREFIX_REGEX.replaceFirst(target, "").trim()
                }
                if (SPEAKER_SUFFIX_REGEX.containsMatchIn(target)) {
                    hasSpeaker = true
                    target = SPEAKER_SUFFIX_REGEX.replace(target, "").trim()
                }
                if (PHONE_APP_SUFFIX_REGEX.containsMatchIn(target)) {
                    target = PHONE_APP_SUFFIX_REGEX.replace(target, "").trim()
                }
                if (target == before) break
            }
            target = target.replaceFirst(LEADING_TO_REGEX, "").trim()
            if (target.isEmpty()) return null
            return ParsedCallCommand(target = target, enableSpeaker = hasSpeaker)
        }

        /**
         * Normalizes contact display names and queries by stripping emojis and non-alphanumeric chars.
         */
        fun normalizeContactName(raw: String): String {
            return NON_ALPHANUMERIC_CONTACT_REGEX.replace(raw, " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .lowercase(Locale.ROOT)
        }

        /**
         * Returns true when [rawCommand] asks to open the system dialer directly.
         */
        fun isOpenDialerCommand(rawCommand: String): Boolean {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            return lower in OPEN_DIALER_PHRASES
        }

        private const val GO_TO_TOP_SCROLL_COUNT = 5

        private val GO_TO_TOP_PHRASES = setOf(
            "go to top",
            "go to the top",
            "scroll to top",
            "scroll to the top",
            "sabse upar jao",
            "sabse upar",
            "सबसे ऊपर जाओ",
            "सबसे ऊपर"
        )

        private val OPEN_DIALER_PHRASES = setOf(
            "dial a number",
            "dialer",
            "dialer number",
            "open dialer",
            "open phone dialer",
            "number dial karo",
            "dialer kholo",
            "फोन डायल करो",
            "नंबर डायल करो",
            "डायलर खोलो"
        )

        private val SWIPE_LEFT_PHRASES = setOf(
            "swipe left",
            "next photo",
            "next picture",
            "agla photo",
            "aage swipe karo",
            "left swipe karo",
            "अगला फोटो",
            "आगे स्वाइप करो"
        )
        private val SWIPE_RIGHT_PHRASES = setOf(
            "swipe right",
            "previous photo",
            "previous picture",
            "pichla photo",
            "piche swipe karo",
            "peeche swipe karo",
            "right swipe karo",
            "पिछला फोटो",
            "पीछे स्वाइप करो"
        )
        private val MULTI_SCROLL_REGEX = Regex(
            "^(?:scroll\\s+)?(up|down)\\s+(10|[2-9]|two|three|four|five|six|seven|eight|nine|ten)\\s+times?$",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SCROLL_HINGLISH_DIR_FIRST_REGEX = Regex(
            "^(?:scroll\\s+)?(niche|neeche|upar|down|up|नीचे|ऊपर)\\s+(\\S+)\\s+(?:baar|bar|बार|times?)(?:\\s+(?:scroll|call|स्क्रॉल)?\\s*(?:karo|करो)?)?$",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SCROLL_HINGLISH_COUNT_FIRST_REGEX = Regex(
            "^(\\S+)\\s+(?:baar|bar|बार|times?)\\s+(niche|neeche|upar|down|up|नीचे|ऊपर)(?:\\s+(?:scroll|call|स्क्रॉल)?\\s*(?:karo|करो)?)?$",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SWIPE_DIR_FIRST_REGEX = Regex(
            "^(?:swipe\\s+)?(left|right)\\s+(?:swipe\\s+)?(\\S+)\\s+(?:times?|baar|bar|बार)(?:\\s+karo)?$",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SWIPE_COUNT_FIRST_REGEX = Regex(
            "^(\\S+)\\s+(?:times?|baar|bar|बार)\\s+(left|right)\\s+swipe(?:\\s+karo)?$",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_SWIPE_COUNT_SWIPE_DIR_REGEX = Regex(
            "^(\\S+)\\s+(?:times?|baar|bar|बार)\\s+swipe\\s+(left|right)(?:\\s+karo)?$",
            RegexOption.IGNORE_CASE
        )

        private val NOTIFICATION_WORD_REGEX = Regex(
            "(?:\\bnotifications?\\b|नोटिफिकेशन्स?|नोटिफिकेशन)",
            RegexOption.IGNORE_CASE
        )
        private val NOTIFICATION_ACTION_REGEX = Regex(
            "(?:\\b(?:read|check|show|any|what|tell|padho|sunao|koi|hai|batao|dikhao)\\b|पढ़ो|सुनाओ|कोई|है|बताओ|दिखाओ)",
            RegexOption.IGNORE_CASE
        )

        private val IDENTITY_PHRASES = setOf(
            "who are you",
            "what is your name",
            "what's your name",
            "whats your name",
            "tell me your name",
            "introduce yourself"
        )
        private val CAPABILITY_PHRASES = setOf(
            "what can you do",
            "what can you do for me",
            "help",
            "what do you do",
            "how can you help",
            "how can you help me"
        )
        private val LEARNED_SKILLS_PHRASES = setOf(
            "what skills have you learned",
            "show learned skills",
            "how many skills have you learned",
            "list learned skills",
            "learned skills",
            "my skills"
        )
        private val GREETING_PHRASES = setOf(
            "hi",
            "hello",
            "hey",
            "hi there",
            "hello there",
            "hey there",
            "hey jarvis",
            "ok jarvis"
        )
        private val GRATITUDE_PHRASES = setOf(
            "thank you",
            "thanks",
            "thank u",
            "thanks a lot",
            "thank you very much"
        )

        private fun isStorageQuery(lower: String): Boolean {
            if (lower.contains("storage") || lower.contains("स्टोरेज")) {
                return true
            }
            if (!lower.contains("space")) {
                return false
            }
            return STORAGE_SPACE_QUALIFIERS.any { qualifier -> lower.contains(qualifier) }
        }

        fun isCacheableReadOnlyQuery(command: String): Boolean {
            val lower = command.trim().lowercase()
            if (lower.isEmpty()) return false
            if (lower.contains(" and ") || lower.contains(" then ") || lower.contains(" aur ") || lower.contains(" और ")) {
                return false
            }
            if (isStorageQuery(lower)) return false
            if (isScreenSummaryCommand(lower) || isDocumentVaultQuery(lower)) return false
            return READ_ONLY_QUERY_REGEX.containsMatchIn(lower)
        }

        /**
         * Pure classifier for 0-API visual overlay and gesture commands.
         */
        fun parseOverlayOrGestureCommand(rawCommand: String): LocalOverlayOrGestureAction? {
            val lower = normalizeCommandText(rawCommand)
                .lowercase()
                .replace(Regex("\\s+"), " ")
                .trim()
            if (lower.isEmpty()) return null

            if (lower in SHOW_NUMBERS_PHRASES) return LocalOverlayOrGestureAction.ShowNumbers
            if (lower in HIDE_NUMBERS_PHRASES) return LocalOverlayOrGestureAction.HideNumbers
            if (lower in ZOOM_IN_PHRASES) return LocalOverlayOrGestureAction.ZoomIn
            if (lower in ZOOM_OUT_PHRASES) return LocalOverlayOrGestureAction.ZoomOut

            LONG_PRESS_NUMBER_REGEX.matchEntire(lower)?.groupValues?.getOrNull(1)
                ?.let { parseOverlayNumberToken(it) }
                ?.let { return LocalOverlayOrGestureAction.LongPressNumber(it) }

            HINGLISH_LONG_PRESS_NUMBER_REGEX.matchEntire(lower)?.groupValues?.getOrNull(1)
                ?.let { parseOverlayNumberToken(it) }
                ?.let { return LocalOverlayOrGestureAction.LongPressNumber(it) }

            DOUBLE_TAP_NUMBER_REGEX.matchEntire(lower)?.groupValues?.getOrNull(1)
                ?.let { parseOverlayNumberToken(it) }
                ?.let { return LocalOverlayOrGestureAction.DoubleTapNumber(it) }

            TAP_NUMBER_REGEX.matchEntire(lower)?.groupValues?.getOrNull(1)
                ?.let { parseOverlayNumberToken(it) }
                ?.let { return LocalOverlayOrGestureAction.TapNumber(it) }

            HINGLISH_TAP_NUMBER_REGEX.matchEntire(lower)?.groupValues?.getOrNull(1)
                ?.let { parseOverlayNumberToken(it) }
                ?.let { return LocalOverlayOrGestureAction.TapNumber(it) }

            return null
        }

        private fun parseOverlayNumberToken(token: String): Int? {
            return when (token.trim().lowercase(Locale.ROOT)) {
                "to", "too", "super" -> 2
                "for" -> 4
                "won" -> 1
                else -> MultilingualNormalizer.parseCardinalNumber(token)?.takeIf { it > 0 }
            }
        }

        private val VAULT_QUERY_REGEX = Regex(
            "\\b(?:what\\s+did\\s+my\\s+(?:notes?|documents?|pdfs?)\\s+say|check\\s+my\\s+saved\\s+(?:document|doc|pdf|notes?)|in\\s+my\\s+(?:saved\\s+)?(?:pdf|document|doc|notes?)|from\\s+my\\s+(?:saved\\s+)?(?:pdf|document|vault|notes?)|document\\s+vault|my\\s+saved\\s+pdf)\\b",
            RegexOption.IGNORE_CASE
        )

        private val POLITE_PREFIX_REGEX = Regex(
            "^(?:hey\\s+jarvis|ok\\s+jarvis|jarvis(?!\\s+(?:ko|ka|ki|को|kholo|chalu|band|stop|खोलो|बंद|open\\s+karo)\\b)|please|can\\s+you|could\\s+you|would\\s+you|tell\\s+me)\\b[,:\\s]*",
            RegexOption.IGNORE_CASE
        )

        private val REMEMBER_REGEX = Regex(
            "^(?:remember\\s+that|remember)\\s+(.+?)\\s+is\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val REMEMBER_NOTE_REGEX = Regex(
            "^(?:remember(?:\\s+(?:that|this))?|note(?:\\s+(?:that|this))?|save\\s+(?:this\\s+)?note|don't\\s+forget(?:\\s+that)?|keep\\s+in\\s+mind(?:\\s+that)?)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val SCHEDULE_STATEMENT_REGEX = Regex(
            "^(?:i\\s+(?:have|got)\\s+(?:a|an)\\s+(?:meeting|appointment|call|interview|exam|class|flight|train|doctor|dentist|session)\\b.+|i\\s+(?:parked|kept|put|left)\\b.+|my\\s+(?:meeting|appointment|flight|train|car|bike|exam|interview)\\s+is\\b.+)$",
            RegexOption.IGNORE_CASE
        )
        private val RECALL_QUERY_REGEX = Regex(
            "\\b(?:what\\s+do\\s+i\\s+have|do\\s+i\\s+have\\s+anything|what\\s+did\\s+i\\s+tell|what\\s+did\\s+i\\s+ask\\s+you\\s+to\\s+remember|what\\s+did\\s+you\\s+remember|my\\s+notes|my\\s+reminders|my\\s+schedule)\\b",
            RegexOption.IGNORE_CASE
        )
        private val LIST_NOTES_PHRASES = setOf(
            "my notes", "what are my notes", "my reminders", "what are my reminders",
            "my schedule", "what is my schedule", "what did i ask you to remember"
        )
        private val REPEAT_ANSWER_PHRASES = setOf(
            "repeat that", "say that again", "what did you say", "repeat your answer", "repeat last answer"
        )
        private val LAST_USER_SAID_PHRASES = setOf(
            "what did i say", "what did i just say", "what did i tell you", "repeat what i said"
        )

        private val STORAGE_SPACE_QUALIFIERS = setOf(
            "how much", "remaining", "free", "left", "filled", "used",
            "kitna", "kitni", "bacha", "bachi", "कितना", "कितनी", "बचा", "बची"
        )
        private val LEADING_TO_REGEX = Regex("^to\\s+", RegexOption.IGNORE_CASE)
        private val READ_ONLY_QUERY_REGEX = Regex(
            "^(?:what|how\\s+much|how\\s+many|when|who|where|check|is\\s+there|do\\s+i)\\b",
            RegexOption.IGNORE_CASE
        )
        private val PLAY_STORE_SEARCH_REGEX = Regex(
            "^(?:in\\s+play\\s+store\\s+search(?:\\s+for)?|search\\s+(?:google\\s+)?play\\s+store\\s+for|open\\s+(?:google\\s+)?play\\s+store\\s+and\\s+search(?:\\s+for)?|play\\s+store\\s+search(?:\\s+for)?|find\\s+on\\s+play\\s+store)\\s+(.+)$",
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
        private val SPEAKER_PREFIX_REGEX = Regex(
            "^(?:(?:on|with)\\s+speaker|speaker\\s+(?:par|pe|on)|loudspeaker(?:\\s+(?:par|pe))?|स्पीकर\\s+पर)\\s+",
            RegexOption.IGNORE_CASE
        )
        private val SPEAKER_SUFFIX_REGEX = Regex(
            "\\s+(?:(?:on|with)\\s+speaker|speaker\\s+(?:par|pe|on)|on\\s+loudspeaker|loudspeaker(?:\\s+(?:par|pe))?|स्पीकर\\s+पर)$",
            RegexOption.IGNORE_CASE
        )
        private val PHONE_APP_SUFFIX_REGEX = Regex(
            "\\s+(?:using|on|via|by)\\s+(?:the\\s+)?phone$",
            RegexOption.IGNORE_CASE
        )
        private val NON_ALPHANUMERIC_CONTACT_REGEX = Regex("[^\\p{L}\\p{Nd}\\p{M}\\s]")
        private val DIAL_NUMBER_ONLY_REGEX = Regex("^[+\\d][\\d\\s\\-()]{2,}$")
        private val CALL_NAME_REGEX = Regex(
            "^(?:call|dial|make\\s+(?:a\\s+)?call\\s+to|call\\s+to|phone|ring)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val CALL_HINGLISH_REGEX = Regex(
            "^(.+?)\\s+(?:ko|को)\\s+(?:(speaker\\s+(?:par|pe|on)|on\\s+speaker|loudspeaker(?:\\s+(?:par|pe))?|स्पीकर\\s+पर)\\s+)?(?:call\\s+(?:karo|lagao)|phone\\s+(?:lagao|karo)|कॉल\\s+(?:करो|लगाओ)|फोन\\s+(?:लगाओ|करो))$",
            RegexOption.IGNORE_CASE
        )
        private val OPEN_APP_REGEX = Regex("^(?:open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val OPEN_APP_SUFFIX_REGEX = Regex(
            "^(.+?)\\s+(?:open\\s+karo|chalu\\s+karo|kholo|खोलो)$",
            RegexOption.IGNORE_CASE
        )
        private val OPEN_APP_HINGLISH_MULTI_REGEX = Regex(
            "^(.+?)\\s+(?:open\\s+karo|chalu\\s+karo|kholo|खोलो)\\s+(?:aur|and|then|और)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        private val TAP_REGEX = Regex("^(?:tap|click|press)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TYPE_REGEX = Regex("^(?:type|write)\\s+(.+)$", RegexOption.IGNORE_CASE)

        private val BACK_PHRASES = setOf(
            "back",
            "go back",
            "navigate back",
            "previous screen",
            "wapas jao",
            "piche jao",
            "peeche jao",
            "back jao",
            "back karo",
            "वापस जाओ",
            "पीछे जाओ"
        )

        private val HOME_REGEX = Regex(
            "^(?:(?:i\\s+want\\s+you\\s+to\\s+|please\\s+)?(?:go|go\\s+back|return|take\\s+me|back|exit)\\s+to\\s+(?:my\\s+|the\\s+)?(?:(?:mobile|phone|device)\\s+)?home(?:\\s+screen)?|go\\s+home|home|home\\s+screen|mobile\\s+home\\s+screen|device\\s+home|home\\s+(?:screen\\s+)?(?:par|pe)\\s+jao|होम\\s+(?:स्क्रीन\\s+)?पर\\s+जाओ)$"
        )

        private val TRAILING_PUNCTUATION_REGEX = Regex("[.,?!।]+$")

        private val CLOSE_APP_REGEX = Regex("^(?:close|exit|minimize|leave)\\s+(?:the\\s+)?(.+)$")

        private val IN_APP_CLOSE_NOUNS = setOf(
            "tab", "tabs", "popup", "pop-up", "dialog", "ad", "ads",
            "menu", "keyboard", "drawer", "chat", "message", "note",
            "window", "panel", "sheet", "search", "notification", "notifications"
        )

        private val SHOW_NUMBERS_PHRASES = setOf(
            "show numbers",
            "number items",
            "number the screen",
            "number screen",
            "numbers on screen",
            "numbers on the screen",
            "put numbers",
            "put numbers on screen",
            "put numbers on the screen",
            "label screen",
            "label the screen",
            "show clickable items",
            "show number overlay",
            "show numbers overlay",
            "numbers dikhao",
            "number dikhao",
            "screen par number lagao",
            "नंबर दिखाओ",
            "स्क्रीन पर नंबर लगाओ"
        )
        private val HIDE_NUMBERS_PHRASES = setOf(
            "hide numbers",
            "remove numbers",
            "clear numbers",
            "close numbers",
            "numbers hatao",
            "number hatao",
            "number band karo",
            "numbers band karo",
            "नंबर हटाओ",
            "नंबर बंद करो"
        )
        private val ZOOM_IN_PHRASES = setOf(
            "zoom in", "zoomin", "pinch out", "zoom in karo", "zoomin karo", "bada karo", "ज़ूम इन करो", "बड़ा करो"
        )
        private val ZOOM_OUT_PHRASES = setOf(
            "zoom out", "zoomout", "pinch in", "zoom out karo", "zoomout karo", "chhota karo", "chota karo", "ज़ूम आउट करो", "छोटा करो"
        )

        private val TAP_NUMBER_REGEX = Regex(
            "^(?:click|tap|open|select|number)\\s+(?:on\\s+)?(?:number\\s+)?(\\S+)$"
        )
        private val HINGLISH_TAP_NUMBER_REGEX = Regex(
            "^(?:(?:number|नंबर)\\s+)?(\\S+)\\s+(?:(?:par|per|pe|pay|ko|को|पर)\\s+)?(?:click(?:\\s+karo)?|tap(?:\\s+karo)?|dabao|daba|kholo|दबाओ|खोलो|क्लिक(?:\\s+करो)?|टैप(?:\\s+करो)?)$"
        )
        private val TRAILING_APP_POSTPOSITION_REGEX = Regex(
            "(?:\\s+(?:ko|ka|ki|को))+$",
            RegexOption.IGNORE_CASE
        )
        private val SELF_ASSISTANT_ALIASES = setOf("jarvis", "assistant", "voice agent")
        private val STOP_ASSISTANT_PHRASES = setOf(
            "stop assistant",
            "stop assistant karo",
            "assistant stop karo",
            "assistant band karo",
            "assistant ko band karo",
            "jarvis band karo",
            "jarvis ko band karo",
            "jarvis stop karo",
            "stop jarvis",
            "stop listening",
            "असिस्टेंट बंद करो",
            "जार्विस बंद करो"
        )
        private val SCROLL_WORD_REGEX = Regex("(?:\\bscroll\\b|स्क्रॉल)", RegexOption.IGNORE_CASE)
        private val UP_DIRECTION_REGEX = Regex("(?:\\b(?:upar|up)\\b|ऊपर)", RegexOption.IGNORE_CASE)
        private val DOWN_DIRECTION_REGEX = Regex("(?:\\b(?:niche|neeche|down)\\b|नीचे)", RegexOption.IGNORE_CASE)
        private val SCROLL_DISQUALIFIER_REGEX = Regex(
            "(?:\\b(?:open|kholo|click|tap|dabao|type|write|send|bhej|bhejo|share|call|search|find|continuously|keep|times?|baar|bar)\\b|खोलो|भेज|भेजो|दबाओ|बार)",
            RegexOption.IGNORE_CASE
        )
        private val LONG_PRESS_NUMBER_REGEX = Regex(
            "^(?:long\\s+press|long-press|hold|press\\s+and\\s+hold)\\s+(?:on\\s+)?(?:number\\s+)?(\\d+|to|too|for|won)$"
        )
        private val HINGLISH_LONG_PRESS_NUMBER_REGEX = Regex(
            "^(?:(?:number|नंबर)\\s+)?(\\S+)\\s+(?:ko|को)\\s+(?:long\\s+press\\s+karo|hold\\s+karo|लॉन्ग\\s+प्रेस\\s+करो|होल्ड\\s+करो)$"
        )
        private val DOUBLE_TAP_NUMBER_REGEX = Regex(
            "^(?:double\\s+tap|double\\s+click|double-tap|double-click)\\s+(?:on\\s+)?(?:number\\s+)?(\\d+|to|too|for|won)$"
        )
        private val CONTINUOUS_SCROLL_REGEX = Regex(
            "^(?:scroll\\s+(up|down)\\s+continuously|keep\\s+scrolling\\s+(up|down))$",
            RegexOption.IGNORE_CASE
        )
    }
}
