package com.voiceagent.app.brain

import android.os.SystemClock
import android.util.Log
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.safety.SafetyGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One-shot events emitted by [AgentController] for voice/overlay feedback.
 */
sealed class AgentEvent {
    data class Speak(val text: String) : AgentEvent()
    data class AskUser(val question: String) : AgentEvent()
    data class Done(val message: String) : AgentEvent()
    data class Error(val message: String) : AgentEvent()
}

/**
 * UI-observable state for the active agent loop.
 */
data class AgentUiState(
    val isRunning: Boolean = false,
    val awaitingUserReply: Boolean = false,
    val pendingQuestion: String = "",
    val statusText: String = "Idle",
    val shortStatus: String = "Idle",
    val logs: List<String> = emptyList()
)

/**
 * Orchestrates the Observe -> Think -> Act loop on [Dispatchers.IO] with
 * multi-action batching and event-driven UI settle detection.
 */
class AgentController(
    private val geminiClient: GeminiClient = GeminiClient(),
    private val localRouter: LocalCommandRouter = LocalCommandRouter()
) {

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val stepHistory = mutableListOf<String>()
    private var currentApiKey: String = ""
    private var currentGoal: String = ""
    private var lastAskedQuestion: String = ""
    private var stepsExecutedInTask: Int = 0
    private var confirmedNodeId: Int? = null
    private var pendingConfirmClick: PendingClick? = null
    private var activeJob: Job? = null

    private data class PendingClick(
        val step: Int,
        val modelUsed: String,
        val action: AgentAction.Click
    )

    private data class ActionExecutionOutcome(
        val flow: StepOutcome,
        val succeeded: Boolean
    )

    /**
     * Starts a fresh Observe -> Think -> Act loop for [goal] using [apiKey].
     */
    fun start(apiKey: String, goal: String) {
        val trimmedKey = apiKey.trim()
        val trimmedGoal = goal.trim()

        if (trimmedGoal.isEmpty()) {
            setIdleError("Enter a command to run.")
            return
        }
        if (AgentAccessibilityService.instance == null) {
            setIdleError("Accessibility Service is disabled. Enable it first.")
            return
        }

        activeJob?.cancel()
        resetTaskState()
        currentApiKey = trimmedKey
        currentGoal = trimmedGoal

        _uiState.value = AgentUiState(
            isRunning = true,
            awaitingUserReply = false,
            pendingQuestion = "",
            statusText = "Starting: $trimmedGoal",
            shortStatus = "Starting...",
            logs = listOf("Goal: $trimmedGoal")
        )

        activeJob = controllerScope.launch {
            runCommand(apiKey = trimmedKey, goal = trimmedGoal)
        }
    }

    /**
     * Resumes a paused [AgentAction.AskUser] loop by appending the Q&A to [stepHistory],
     * executing any confirmed sensitive tap, or cancelling immediately on refusal.
     */
    fun submitReply(reply: String) {
        val trimmedReply = reply.trim()
        if (trimmedReply.isEmpty()) {
            setIdleError("Enter a reply before resuming.")
            return
        }
        if (currentGoal.isEmpty() || currentApiKey.isEmpty()) {
            setIdleError("No paused task to resume.")
            return
        }

        val question = lastAskedQuestion.ifEmpty {
            _uiState.value.pendingQuestion.ifEmpty { "Question" }
        }
        val qaEntry = "Agent asked: $question | User replied: $trimmedReply"
        stepHistory.add(qaEntry)
        appendLog(qaEntry)

        if (isRefusalReply(trimmedReply)) {
            activeJob?.cancel()
            activeJob = null
            pendingConfirmClick = null
            confirmedNodeId = null
            lastAskedQuestion = ""
            Log.i(TAG, "Loop cancelled on user refusal: $trimmedReply")
            appendLog("Done: Cancelled as requested.")
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = "",
                    statusText = "Cancelled as requested.",
                    shortStatus = "Cancelled"
                )
            }
            _events.tryEmit(AgentEvent.Done("Cancelled as requested."))
            return
        }

        val service = AgentAccessibilityService.instance
        if (service == null) {
            setIdleError("Accessibility Service is disabled. Enable it first.")
            return
        }

        val confirmedPending = pendingConfirmClick
        pendingConfirmClick = null
        lastAskedQuestion = ""
        activeJob?.cancel()

        _uiState.update {
            it.copy(
                isRunning = true,
                awaitingUserReply = false,
                pendingQuestion = "",
                statusText = "Resuming with reply...",
                shortStatus = "Resuming..."
            )
        }

        activeJob = controllerScope.launch {
            if (confirmedPending != null && isAffirmativeReply(trimmedReply)) {
                confirmedNodeId = confirmedPending.action.id
                val outcome = executeClickAction(
                    step = confirmedPending.step,
                    modelUsed = confirmedPending.modelUsed,
                    action = confirmedPending.action,
                    service = service
                )
                confirmedNodeId = null
                when (outcome.flow) {
                    StepOutcome.STOP -> return@launch
                    StepOutcome.SETTLE_OPEN -> waitForUiSettle(service, minWaitMs = 450L, maxWaitMs = 1200L)
                    StepOutcome.SETTLE_ACTION -> waitForUiSettle(service, minWaitMs = 250L, maxWaitMs = 900L)
                    StepOutcome.NO_DELAY -> Unit
                }
            } else {
                confirmedNodeId = null
            }

            if (isActive) {
                runLoop(apiKey = currentApiKey, goal = currentGoal)
            }
        }
    }

    /**
     * Immediately cancels the running agent loop and resets task state.
     */
    fun stop() {
        val wasRunning = activeJob?.isActive == true
        activeJob?.cancel()
        activeJob = null
        resetTaskState()
        if (wasRunning) {
            appendLog("Stopped by user.")
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = "",
                    statusText = "Stopped by user.",
                    shortStatus = "Stopped"
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = ""
                )
            }
        }
    }

    private fun resetTaskState() {
        stepHistory.clear()
        stepsExecutedInTask = 0
        lastAskedQuestion = ""
        confirmedNodeId = null
        pendingConfirmClick = null
    }

    private suspend fun CoroutineScope.runCommand(apiKey: String, goal: String) {
        val routeResult = try {
            localRouter.route(goal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "LocalCommandRouter failed for '$goal'", e)
            RouteResult.NotHandled
        }

        if (!isActive) return

        when (routeResult) {
            is RouteResult.Handled -> {
                val line = "Step 0 [local] [OK]: ${routeResult.message}"
                Log.i(TAG, line)
                appendLog(line)
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        statusText = routeResult.message,
                        shortStatus = routeResult.message
                    )
                }
                _events.tryEmit(AgentEvent.Done(routeResult.message))
            }
            is RouteResult.PreExecutedAndContinue -> {
                val line = "Step 0 [local] [OK]: ${routeResult.completedAction}"
                Log.i(TAG, line)
                stepHistory.add("${routeResult.completedAction} -> OK")
                appendLog(line)
                if (apiKey.isEmpty()) {
                    finishWithError("Enter and save your Gemini API key first.")
                    return
                }
                _events.tryEmit(AgentEvent.Speak(routeResult.completedAction.removeSuffix(" locally")))
                currentGoal = routeResult.remainingGoal
                runLoop(apiKey = apiKey, goal = routeResult.remainingGoal)
            }
            RouteResult.NotHandled -> {
                if (apiKey.isEmpty()) {
                    finishWithError("Enter and save your Gemini API key first.")
                    return
                }
                runLoop(apiKey = apiKey, goal = goal)
            }
        }
    }

    private suspend fun CoroutineScope.runLoop(apiKey: String, goal: String) {
        var lastCompactScreen: String? = null
        var sameScreenCount = 0

        try {
            while (isActive && stepsExecutedInTask < MAX_STEPS) {
                val service = AgentAccessibilityService.instance
                if (service == null) {
                    finishWithError("Accessibility Service disconnected.")
                    return
                }

                if (service.isBlockedScreen()) {
                    stopForSafetyNotice(PRIVACY_PAUSE_MESSAGE, "Paused for privacy")
                    return
                }

                stepsExecutedInTask++
                val step = stepsExecutedInTask

                updateStatus("Step $step/$MAX_STEPS: Reading screen...", "Reading screen...")
                val compactScreen = service.captureCompactScreen()

                if (service.isBlockedScreen()) {
                    stopForSafetyNotice(PRIVACY_PAUSE_MESSAGE, "Paused for privacy")
                    return
                }

                if (compactScreen.isBlank()) {
                    stopForSafetyNotice(EMPTY_TREE_MESSAGE, "Can't read screen")
                    return
                }

                if (compactScreen == lastCompactScreen) {
                    sameScreenCount++
                } else {
                    lastCompactScreen = compactScreen
                    sameScreenCount = 1
                }

                val isStuck = sameScreenCount >= 2
                val modelsToUse = if (isStuck) {
                    appendLog("Step $step/$MAX_STEPS: Screen unchanged for 2 steps -> escalating to gemini-3.8-flash")
                    GeminiClient.ESCALATED_FALLBACK_MODELS
                } else {
                    GeminiClient.DEFAULT_FALLBACK_MODELS
                }

                val extraHint = if (isStuck) {
                    "The previous action did not change the screen (UI unchanged for 2 consecutive steps). Try a different element, scroll, wait, or ask_user."
                } else {
                    null
                }

                val userPrompt = AgentPrompts.buildUserPrompt(
                    goal = goal,
                    stepHistory = stepHistory,
                    compactScreen = compactScreen,
                    extraHint = extraHint
                )

                updateStatus("Step $step/$MAX_STEPS: Thinking...", "Thinking...")
                val result = geminiClient.generateAction(
                    apiKey = apiKey,
                    systemPrompt = AgentPrompts.SYSTEM_PROMPT,
                    userPrompt = userPrompt,
                    models = modelsToUse
                )

                if (!isActive) break

                when (result) {
                    is GeminiResult.Error -> {
                        finishWithError(result.message)
                        return
                    }
                    is GeminiResult.Success -> {
                        val actions = AgentPrompts.parseActions(result.rawJson)
                        if (actions.isEmpty()) {
                            finishWithError("[${result.modelUsed}] Invalid JSON actions returned.")
                            return
                        }

                        val batchFlow = executeActionBatch(
                            step = step,
                            modelUsed = result.modelUsed,
                            actions = actions,
                            service = service
                        )
                        when (batchFlow) {
                            StepOutcome.STOP -> return
                            StepOutcome.NO_DELAY -> continue
                            StepOutcome.SETTLE_OPEN -> {
                                if (stepsExecutedInTask < MAX_STEPS && isActive) {
                                    waitForUiSettle(service, minWaitMs = 450L, maxWaitMs = 1200L)
                                }
                            }
                            StepOutcome.SETTLE_ACTION -> {
                                if (stepsExecutedInTask < MAX_STEPS && isActive) {
                                    waitForUiSettle(service, minWaitMs = 250L, maxWaitMs = 900L)
                                }
                            }
                        }
                    }
                }
            }

            if (isActive && stepsExecutedInTask >= MAX_STEPS) {
                appendLog("Reached maximum limit of $MAX_STEPS steps.")
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        statusText = "Stopped after $MAX_STEPS steps.",
                        shortStatus = "Max steps reached"
                    )
                }
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "Agent loop cancelled")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Agent loop crashed unexpectedly", e)
            finishWithError("Unexpected error: ${e.message ?: "unknown"}")
        } finally {
            if (_uiState.value.isRunning) {
                _uiState.update { it.copy(isRunning = false) }
            }
        }
    }

    private suspend fun executeActionBatch(
        step: Int,
        modelUsed: String,
        actions: List<AgentAction>,
        service: AgentAccessibilityService
    ): StepOutcome {
        var lastOutcome = StepOutcome.SETTLE_ACTION

        for ((index, action) in actions.withIndex()) {
            currentCoroutineContext().ensureActive()

            val result = handleAction(step, modelUsed, action, service)
            lastOutcome = result.flow

            if (result.flow == StepOutcome.STOP) {
                return StepOutcome.STOP
            }
            if (!result.succeeded) {
                Log.w(TAG, "Batch halted at item ${index + 1}/${actions.size} due to action failure")
                return result.flow
            }
            if (index < actions.lastIndex) {
                delay(INTRA_BATCH_DELAY_MS)
            }
        }

        return lastOutcome
    }

    private suspend fun handleAction(
        step: Int,
        modelUsed: String,
        action: AgentAction,
        service: AgentAccessibilityService
    ): ActionExecutionOutcome {
        return when (action) {
            is AgentAction.Done -> {
                val msg = "Step $step/$MAX_STEPS [$modelUsed] Done: ${action.message}"
                Log.i(TAG, msg)
                appendLog(msg)
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        awaitingUserReply = false,
                        pendingQuestion = "",
                        statusText = action.message,
                        shortStatus = action.message
                    )
                }
                _events.tryEmit(AgentEvent.Done(action.message))
                ActionExecutionOutcome(StepOutcome.STOP, succeeded = true)
            }
            is AgentAction.AskUser -> {
                val msg = "Step $step/$MAX_STEPS [$modelUsed] Ask user: ${action.message}"
                Log.i(TAG, msg)
                lastAskedQuestion = action.message
                appendLog(msg)
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        awaitingUserReply = true,
                        pendingQuestion = action.message,
                        statusText = "Waiting for reply: ${action.message}",
                        shortStatus = action.message
                    )
                }
                _events.tryEmit(AgentEvent.AskUser(action.message))
                ActionExecutionOutcome(StepOutcome.STOP, succeeded = true)
            }
            is AgentAction.Wait -> {
                val seconds = action.seconds.coerceIn(1, AgentPrompts.MAX_WAIT_SECONDS)
                val summary = "wait(${seconds}s) — ${action.reason}"
                recordStep(step, modelUsed, summary, action.reason, success = true)
                updateStatus("Waiting ${seconds}s: ${action.reason}", "Waiting ${seconds}s...")
                delay(seconds * 1000L)
                ActionExecutionOutcome(StepOutcome.NO_DELAY, succeeded = true)
            }
            is AgentAction.OpenApp -> {
                val success = service.executeAction { openApp(action.appName) }
                recordStep(step, modelUsed, "open_app(${action.appName}) — ${action.reason}", action.reason, success)
                if (success) {
                    _events.tryEmit(AgentEvent.Speak("Opening ${action.appName}"))
                }
                ActionExecutionOutcome(StepOutcome.SETTLE_OPEN, succeeded = success)
            }
            is AgentAction.OpenPlayStore -> {
                val success = service.executeAction { openPlayStore(action.appName) }
                recordStep(step, modelUsed, "open_play_store(${action.appName}) — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_OPEN, succeeded = success)
            }
            is AgentAction.Click -> executeClickAction(step, modelUsed, action, service)
            is AgentAction.Type -> {
                val success = service.executeAction { typeText(action.id, action.text) }
                recordStep(step, modelUsed, "type(#${action.id}, \"${action.text}\") — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.Scroll -> {
                val success = service.executeAction { scroll(action.direction) }
                recordStep(step, modelUsed, "scroll(${action.direction}) — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
        }
    }

    private suspend fun executeClickAction(
        step: Int,
        modelUsed: String,
        action: AgentAction.Click,
        service: AgentAccessibilityService
    ): ActionExecutionOutcome {
        val clickedLabel = try {
            service.actionExecutor.getNodeLabel(action.id)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to inspect label for node ${action.id}", e)
            ""
        }

        if (SafetyGuard.isSensitiveAction(clickedLabel) && confirmedNodeId != action.id) {
            val question = "Should I tap $clickedLabel?"
            pendingConfirmClick = PendingClick(step = step, modelUsed = modelUsed, action = action)
            lastAskedQuestion = question
            val logLine = "Step $step/$MAX_STEPS [safety]: Sensitive action '$clickedLabel' — asking confirmation."
            Log.i(TAG, logLine)
            appendLog(logLine)
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = true,
                    pendingQuestion = question,
                    statusText = "Confirm: $question",
                    shortStatus = question
                )
            }
            _events.tryEmit(AgentEvent.AskUser(question))
            return ActionExecutionOutcome(StepOutcome.STOP, succeeded = false)
        }

        if (confirmedNodeId == action.id) {
            confirmedNodeId = null
        }

        val inPlayStore = service.executeAction { isForegroundPackage(PLAY_STORE_PACKAGE) }
        val isInstallClick = inPlayStore && clickedLabel.equals("install", ignoreCase = true)

        val success = service.executeAction { clickById(action.id) }
        recordStep(step, modelUsed, "click(#${action.id}) — ${action.reason}", action.reason, success)
        return if (success && isInstallClick) {
            ActionExecutionOutcome(watchPlayStoreInstall(), succeeded = true)
        } else {
            ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
        }
    }

    private suspend fun waitForUiSettle(
        service: AgentAccessibilityService,
        minWaitMs: Long = 250L,
        maxWaitMs: Long = 900L
    ) {
        val startMs = SystemClock.elapsedRealtime()
        delay(minWaitMs)

        while (true) {
            currentCoroutineContext().ensureActive()
            val now = SystemClock.elapsedRealtime()
            val totalElapsed = now - startMs
            val quietForMs = now - service.lastUiChangeTimestamp
            if (totalElapsed >= maxWaitMs || quietForMs >= minWaitMs) {
                return
            }
            delay(UI_SETTLE_POLL_MS)
        }
    }

    private suspend fun watchPlayStoreInstall(): StepOutcome {
        val maxAttempts = (PLAY_STORE_TIMEOUT_MS / PLAY_STORE_POLL_MS).toInt()
        appendLog("Step [local]: Watching Play Store install (up to 90s)...")

        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            delay(PLAY_STORE_POLL_MS)
            currentCoroutineContext().ensureActive()

            val elapsedSec = (attempt * PLAY_STORE_POLL_MS) / 1000L
            updateStatus("Installing app in Play Store... (${elapsedSec}s/90s)", "Installing (${elapsedSec}s)...")

            val activeService = AgentAccessibilityService.instance
            if (activeService == null) {
                finishWithError("Accessibility Service disconnected.")
                return StepOutcome.STOP
            }

            val opened = activeService.executeAction {
                clickEnabledButtonByText(PLAY_STORE_OPEN_LABELS)
            }
            if (opened) {
                delay(PLAY_STORE_LAUNCH_SETTLE_MS)
                val line = "Step [local] [OK]: App installed and opened."
                Log.i(TAG, line)
                stepHistory.add("App installed and opened.")
                appendLog(line)
                updateStatus("App installed and opened.", "Opened app")
                return StepOutcome.NO_DELAY
            }
        }

        finishWithError("Timed out after 90s waiting for Play Store install to finish.")
        return StepOutcome.STOP
    }

    private fun stopForSafetyNotice(message: String, short: String) {
        Log.w(TAG, message)
        appendLog("Safety: $message")
        _uiState.update {
            it.copy(
                isRunning = false,
                awaitingUserReply = false,
                pendingQuestion = "",
                statusText = message,
                shortStatus = short
            )
        }
        _events.tryEmit(AgentEvent.Done(message))
    }

    private fun recordStep(
        step: Int,
        modelUsed: String,
        summary: String,
        shortReason: String,
        success: Boolean
    ) {
        val outcome = if (success) "OK" else "FAILED"
        val line = "Step $step/$MAX_STEPS [$modelUsed] [$outcome]: $summary"
        Log.d(TAG, line)
        stepHistory.add("$summary -> $outcome")
        appendLog(line)
        updateStatus(
            status = "Step $step/$MAX_STEPS ($modelUsed): $summary",
            short = shortReason.ifBlank { summary }
        )
    }

    private fun isRefusalReply(reply: String): Boolean {
        val normalized = reply.trim().lowercase().replace(Regex("[.!?,]+$"), "").trim()
        if (normalized in REFUSAL_PHRASES) {
            return true
        }
        return REFUSAL_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
    }

    private fun isAffirmativeReply(reply: String): Boolean {
        val normalized = reply.trim().lowercase().replace(Regex("[.!?,]+$"), "").trim()
        if (normalized in AFFIRMATIVE_PHRASES) {
            return true
        }
        return AFFIRMATIVE_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
    }

    private fun setIdleError(message: String) {
        Log.w(TAG, message)
        _uiState.update {
            it.copy(
                isRunning = false,
                statusText = message,
                shortStatus = "Error",
                logs = it.logs + "Error: $message"
            )
        }
    }

    private fun finishWithError(message: String) {
        Log.e(TAG, "Agent stopped with error: $message")
        appendLog("Error: $message")
        _uiState.update {
            it.copy(
                isRunning = false,
                awaitingUserReply = false,
                pendingQuestion = "",
                statusText = "Error: $message",
                shortStatus = "Error"
            )
        }
        _events.tryEmit(AgentEvent.Error(message))
    }

    private fun updateStatus(status: String, short: String = status) {
        _uiState.update { it.copy(statusText = status, shortStatus = short) }
    }

    private fun appendLog(entry: String) {
        _uiState.update { it.copy(logs = it.logs + entry) }
    }

    private enum class StepOutcome {
        STOP,
        SETTLE_OPEN,
        SETTLE_ACTION,
        NO_DELAY
    }

    companion object {
        val instance: AgentController by lazy { AgentController() }

        private const val TAG = "VoiceAgent"
        private const val MAX_STEPS = 12
        private const val INTRA_BATCH_DELAY_MS = 150L
        private const val UI_SETTLE_POLL_MS = 50L
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val PLAY_STORE_POLL_MS = 2500L
        private const val PLAY_STORE_TIMEOUT_MS = 90_000L
        private const val PLAY_STORE_LAUNCH_SETTLE_MS = 2000L
        private const val PRIVACY_PAUSE_MESSAGE =
            "Paused for privacy on this banking or password screen."
        private const val EMPTY_TREE_MESSAGE = "I can't read this screen."

        private val PLAY_STORE_OPEN_LABELS = setOf("open", "play")

        private val REFUSAL_PHRASES = setOf(
            "no",
            "no thanks",
            "no thank you",
            "nope",
            "cancel",
            "stop",
            "don't",
            "dont",
            "don't do it",
            "dont do it",
            "never mind",
            "nevermind"
        )

        private val REFUSAL_PREFIXES = listOf(
            "no,",
            "no ",
            "nope,",
            "nope ",
            "cancel ",
            "stop ",
            "don't ",
            "dont ",
            "never mind"
        )

        private val AFFIRMATIVE_PHRASES = setOf(
            "yes",
            "yeah",
            "yep",
            "yup",
            "ok",
            "okay",
            "confirm",
            "go ahead",
            "sure",
            "do it",
            "tap it",
            "proceed"
        )

        private val AFFIRMATIVE_PREFIXES = listOf(
            "yes,",
            "yes ",
            "yeah ",
            "ok,",
            "ok ",
            "okay,",
            "okay ",
            "confirm ",
            "go ahead"
        )
    }
}
