package com.voiceagent.app.brain

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.knowledge.DocumentVault
import com.voiceagent.app.memory.PersonalMemory
import com.voiceagent.app.memory.SkillCache
import com.voiceagent.app.memory.SkillMatch
import com.voiceagent.app.memory.SkillStep
import com.voiceagent.app.safety.GuardrailMode
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.utils.FileLogger
import com.voiceagent.app.voice.NumberOverlayManager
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
 * Orchestrates local routing, 0-API [SkillCache] replay with Gemini self-healing,
 * and the Observe -> Think -> Act loop on [Dispatchers.IO].
 */
class AgentController(
    private val geminiClient: GeminiClient = GeminiClient(),
    private val groqClient: GroqClient = GroqClient(),
    private val localRouter: LocalCommandRouter = LocalCommandRouter()
) {

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val stepHistory = mutableListOf<String>()
    private val recordedSkillSteps = mutableListOf<SkillStep>()
    private val visitedPackages = linkedSetOf<String>()
    private val failedActionsForScreen = mutableSetOf<String>()
    private val recentUiSteps = mutableListOf<RecentUiStep>()
    private val taskDecomposer = TaskDecomposer()

    private data class RecentUiStep(
        val action: String,
        val nodeId: Int,
        val label: String
    )

    private var currentApiKey: String = ""
    private var currentGroqApiKey: String = ""
    private var currentGoal: String = ""
    private var originalGoalForLearning: String = ""
    private var lastAskedQuestion: String = ""
    private var stepsExecutedInTask: Int = 0
    private var failedStepsInTask: Int = 0
    private var currentScreenHash: Int = 0
    private var confirmedNodeId: Int? = null
    private var lastConfirmedSensitiveLabel: String = ""
    private var lastConfirmedSensitiveScreenHash: Int = 0
    private var isReplayingSkill: Boolean = false
    private var pendingSensitiveAction: PendingSensitiveAction? = null
    private var pendingSkillConfirm: PendingSkillClick? = null
    private var activeJob: Job? = null

    private data class PendingSensitiveAction(
        val step: Int,
        val goal: String,
        val modelUsed: String,
        val action: AgentAction,
        val label: String,
        val stepHistorySnapshot: List<String> = emptyList()
    )

    private data class PendingSkillClick(
        val match: SkillMatch,
        val stepIndex: Int,
        val nodeId: Int,
        val label: String,
        val resolvedGoal: String
    )

    private data class ActionExecutionOutcome(
        val flow: StepOutcome,
        val succeeded: Boolean
    )

    private sealed class BrainTurnResult {
        data class Success(
            val rawJson: String,
            val providerLabel: String
        ) : BrainTurnResult()

        data class Error(val message: String) : BrainTurnResult()
    }

    /**
     * Starts a fresh Observe -> Think -> Act loop for [goal] using [groqApiKey] (primary) and [apiKey] (Gemini fallback).
     */
    fun start(apiKey: String, goal: String, groqApiKey: String = "") {
        val trimmedKey = apiKey.trim()
        val trimmedGroqKey = groqApiKey.trim()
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
        currentGroqApiKey = trimmedGroqKey
        currentGoal = trimmedGoal
        originalGoalForLearning = trimmedGoal

        _uiState.value = AgentUiState(
            isRunning = true,
            awaitingUserReply = false,
            pendingQuestion = "",
            statusText = "Starting: $trimmedGoal",
            shortStatus = "Starting...",
            logs = listOf("Goal: $trimmedGoal")
        )

        activeJob = controllerScope.launch {
            runCommand(apiKey = trimmedKey, rawGoal = trimmedGoal)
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
        if (currentGoal.isEmpty() && pendingSensitiveAction == null && pendingSkillConfirm == null) {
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
            pendingSensitiveAction = null
            pendingSkillConfirm = null
            confirmedNodeId = null
            lastConfirmedSensitiveLabel = ""
            lastConfirmedSensitiveScreenHash = 0
            lastAskedQuestion = ""
            Log.i(TAG, "Loop cancelled on user refusal: $trimmedReply")
            appendLog("Done: Cancelled.")
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = "",
                    statusText = "Cancelled.",
                    shortStatus = "Cancelled"
                )
            }
            _events.tryEmit(AgentEvent.Done("Cancelled."))
            return
        }

        val service = AgentAccessibilityService.instance
        if (service == null) {
            setIdleError("Accessibility Service is disabled. Enable it first.")
            return
        }

        if (!isAffirmativeReply(trimmedReply) && trimmedReply.split(Regex("\\s+")).size >= 3) {
            PersonalMemory.saveNote(service, trimmedReply)
        }

        val confirmedPending = pendingSensitiveAction
        val skillPending = pendingSkillConfirm
        pendingSensitiveAction = null
        pendingSkillConfirm = null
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
                currentGoal = confirmedPending.goal.ifEmpty { currentGoal }
                if (stepHistory.isEmpty() && confirmedPending.stepHistorySnapshot.isNotEmpty()) {
                    stepHistory.addAll(confirmedPending.stepHistorySnapshot)
                }
                if (stepsExecutedInTask < confirmedPending.step) {
                    stepsExecutedInTask = confirmedPending.step
                }
                val targetId = when (val confirmedAction = confirmedPending.action) {
                    is AgentAction.Click -> confirmedAction.id
                    is AgentAction.LongPress -> confirmedAction.id
                    is AgentAction.DoubleTap -> confirmedAction.id
                    else -> null
                }
                confirmedNodeId = targetId
                val outcome = handleAction(
                    step = confirmedPending.step,
                    modelUsed = confirmedPending.modelUsed,
                    action = confirmedPending.action,
                    service = service,
                    bypassSafetyGuard = true
                )
                confirmedNodeId = null
                if (outcome.succeeded) {
                    val actionDesc = "${confirmedPending.action::class.simpleName}(${confirmedPending.label})"
                    val confirmLog = "Step [safety-confirmed] [OK]: $actionDesc"
                    appendLog(confirmLog)
                    if (isFinalConfirmedActionLabel(confirmedPending.label)) {
                        maybeLearnSkillFromExecution(service)
                        val doneMessage = "Done."
                        appendLog("Done: $doneMessage")
                        _uiState.update {
                            it.copy(
                                isRunning = false,
                                awaitingUserReply = false,
                                pendingQuestion = "",
                                statusText = doneMessage,
                                shortStatus = doneMessage
                            )
                        }
                        _events.tryEmit(AgentEvent.Done(doneMessage))
                        return@launch
                    }
                }
                when (outcome.flow) {
                    StepOutcome.STOP -> return@launch
                    StepOutcome.SETTLE_OPEN -> waitForUiSettle(service, minWaitMs = 450L, maxWaitMs = 1200L)
                    StepOutcome.SETTLE_ACTION -> waitForUiSettle(service, minWaitMs = 450L, maxWaitMs = 1200L)
                    StepOutcome.NO_DELAY -> Unit
                }
                if (isActive) {
                    if (!hasAnyApiKey()) {
                        finishWithError("Enter a Groq or Gemini API key first.")
                        return@launch
                    }
                    runLoop(
                        apiKey = currentApiKey,
                        goal = currentGoal,
                        startStep = confirmedPending.step + 1
                    )
                }
                return@launch
            }

            if (skillPending != null && isAffirmativeReply(trimmedReply)) {
                val clicked = service.executeAction { clickById(skillPending.nodeId) }
                if (clicked) {
                    val line = "Step [skill] [OK]: click(${skillPending.label})"
                    stepHistory.add("click(${skillPending.label}) -> OK")
                    recordedSkillSteps.add(SkillStep(SkillCache.ACTION_CLICK_LABEL, skillPending.label, ""))
                    appendLog(line)
                    waitForUiSettle(service, minWaitMs = 250L, maxWaitMs = 900L)
                    replaySkill(
                        apiKey = currentApiKey,
                        resolvedGoal = skillPending.resolvedGoal,
                        skillMatch = skillPending.match,
                        startIndex = skillPending.stepIndex + 1,
                        service = service
                    )
                } else {
                    handOffSkillToGemini(
                        apiKey = currentApiKey,
                        resolvedGoal = skillPending.resolvedGoal,
                        failedStep = skillPending.label,
                        completedStepCount = skillPending.stepIndex
                    )
                }
                return@launch
            }

            confirmedNodeId = null
            if (isActive) {
                if (!hasAnyApiKey()) {
                    finishWithError("Enter a Groq or Gemini API key first.")
                    return@launch
                }
                val resumeStartStep = confirmedPending?.let { it.step + 1 }
                runLoop(
                    apiKey = currentApiKey,
                    goal = currentGoal,
                    startStep = resumeStartStep
                )
            }
        }
    }

    /**
     * Clears any paused [AgentAction.AskUser] confirmation state back to idle without
     * emitting an error event.
     */
    fun cancelPendingQuestion(statusText: String = "Idle") {
        LocalCommandRouter.requestStopContinuousScroll()
        val hadPending = _uiState.value.awaitingUserReply ||
            pendingSensitiveAction != null ||
            pendingSkillConfirm != null ||
            lastAskedQuestion.isNotEmpty()
        activeJob?.cancel()
        activeJob = null
        resetTaskState()
        if (hadPending || _uiState.value.isRunning) {
            appendLog("Pending question cleared ($statusText).")
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = "",
                    statusText = statusText,
                    shortStatus = "Idle"
                )
            }
        }
    }

    /**
     * Immediately cancels the running agent loop and resets task state.
     */
    fun stop() {
        LocalCommandRouter.requestStopContinuousScroll()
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
        recordedSkillSteps.clear()
        visitedPackages.clear()
        failedActionsForScreen.clear()
        recentUiSteps.clear()
        stepsExecutedInTask = 0
        failedStepsInTask = 0
        currentScreenHash = 0
        lastAskedQuestion = ""
        originalGoalForLearning = ""
        confirmedNodeId = null
        lastConfirmedSensitiveLabel = ""
        lastConfirmedSensitiveScreenHash = 0
        isReplayingSkill = false
        pendingSensitiveAction = null
        pendingSkillConfirm = null
    }

    private suspend fun CoroutineScope.runCommand(apiKey: String, rawGoal: String) {
        FileLogger.i(TAG, "Command: $rawGoal")
        val service = AgentAccessibilityService.instance
        if (service == null) {
            finishWithError("Accessibility Service disconnected.")
            return
        }

        val localResult = try {
            localRouter.routeLocalOnly(rawGoal, service)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "LocalCommandRouter failed for '$rawGoal'", e)
            RouteResult.NotHandled
        }

        if (!isActive) return

        if (localResult is RouteResult.Handled) {
            finishHandledGoal(rawGoal, localResult.message, service, stepLabel = "Step 0 [local]")
            return
        }

        if (LocalCommandRouter.isDocumentVaultQuery(rawGoal)) {
            handleDocumentVaultQuestion(apiKey, rawGoal, service)
            return
        }

        if (LocalCommandRouter.isScreenSummaryCommand(rawGoal)) {
            handleRedactedScreenSummary(apiKey, service)
            return
        }

        val resolvedGoal = PersonalMemory.resolveAliases(service, rawGoal)
        originalGoalForLearning = resolvedGoal
        currentGoal = resolvedGoal

        val screenshotShareReq = TaskDecomposer.parseScreenshotAndShareCommand(resolvedGoal)
        if (screenshotShareReq != null) {
            handleScreenshotAndShareAtomic(
                apiKey = apiKey,
                rawGoal = rawGoal,
                resolvedGoal = resolvedGoal,
                request = screenshotShareReq,
                service = service
            )
            return
        }

        val skillMatch = try {
            SkillCache.findMatch(service, resolvedGoal)
        } catch (e: Exception) {
            Log.e(TAG, "SkillCache lookup failed", e)
            null
        }

        if (skillMatch != null) {
            replaySkill(
                apiKey = apiKey,
                resolvedGoal = resolvedGoal,
                skillMatch = skillMatch,
                startIndex = 0,
                service = service
            )
            return
        }

        val preExecResult = try {
            localRouter.tryPreExecuteOpen(resolvedGoal, service)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Smart pre-execution failed for '$resolvedGoal'", e)
            RouteResult.NotHandled
        }

        if (!isActive) return

        when (preExecResult) {
            is RouteResult.Handled -> {
                val line = "Step 0 [local] [OK]: ${preExecResult.message}"
                appendLog(line)
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        statusText = preExecResult.message,
                        shortStatus = preExecResult.message
                    )
                }
                _events.tryEmit(AgentEvent.Done(preExecResult.message))
            }
            is RouteResult.PreExecutedAndContinue -> {
                val line = "Step 0 [local] [OK]: ${preExecResult.completedAction}"
                stepHistory.add("${preExecResult.completedAction} -> OK")
                val openedName = preExecResult.completedAction
                    .removePrefix("Opened ")
                    .removeSuffix(" locally")
                    .trim()
                if (openedName.isNotEmpty()) {
                    recordedSkillSteps.add(SkillStep(SkillCache.ACTION_OPEN_APP, openedName, ""))
                }
                appendLog(line)
                if (!hasAnyApiKey()) {
                    finishWithError("Enter a Groq or Gemini API key first.")
                    return
                }
                _events.tryEmit(AgentEvent.Speak(preExecResult.completedAction.removeSuffix(" locally")))
                currentGoal = preExecResult.remainingGoal
                runLoop(apiKey = apiKey, goal = preExecResult.remainingGoal)
            }
            RouteResult.NotHandled -> {
                val handledOffline = tryHandlePureOfflineSubTasks(resolvedGoal, service)
                if (handledOffline) {
                    return
                }
                if (!hasAnyApiKey()) {
                    finishWithError("Enter a Groq or Gemini API key first.")
                    return
                }
                runLoop(apiKey = apiKey, goal = resolvedGoal)
            }
        }
    }

    private suspend fun CoroutineScope.handleScreenshotAndShareAtomic(
        apiKey: String,
        rawGoal: String,
        resolvedGoal: String,
        request: ScreenshotShareRequest,
        service: AgentAccessibilityService
    ) {
        updateStatus(
            status = "Capturing screenshot & sharing to ${request.contact}...",
            short = "Sharing screenshot..."
        )
        val result = AtomicSkills.takeScreenshotAndShare(
            context = service,
            contactName = request.contact,
            appName = request.appName,
            originalCommand = resolvedGoal
        )
        if (!isActive) return

        if (result.success) {
            finishHandledGoal(
                rawGoal = rawGoal,
                message = result.message,
                context = service,
                stepLabel = "Step 0 [atomic:screenshot_share]"
            )
            return
        }

        val sendNodeId = result.pendingSendNodeId
        if (sendNodeId != null) {
            val question = result.message
            pendingSensitiveAction = PendingSensitiveAction(
                step = 1,
                goal = resolvedGoal,
                modelUsed = "atomic",
                action = AgentAction.Click(sendNodeId, "Send", "Send screenshot to ${request.contact}"),
                label = "Send",
                stepHistorySnapshot = stepHistory.toList()
            )
            lastAskedQuestion = question
            appendLog("Step 1/$MAX_STEPS [safety]: Sensitive action 'Send' — asking confirmation.")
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
            return
        }

        if (result.needsMiniLoop) {
            appendLog("AtomicSkills [screenshot_share]: handing off to 3-step focused mini-loop.")
            if (!hasAnyApiKey()) {
                finishWithError("Need Groq/Gemini key to finish sharing: ${result.message}")
                return
            }
            val goalForLoop = result.miniLoopGoal.ifBlank { resolvedGoal }
            currentGoal = goalForLoop
            runLoop(apiKey = apiKey, goal = goalForLoop, maxStepsOverride = 3)
            return
        }

        if (result.message.contains("privacy", ignoreCase = true)) {
            stopForSafetyNotice(PRIVACY_PAUSE_MESSAGE, "Paused for privacy")
        } else {
            finishWithError(result.message)
        }
    }

    private suspend fun CoroutineScope.tryHandlePureOfflineSubTasks(
        resolvedGoal: String,
        service: AgentAccessibilityService
    ): Boolean {
        val decomposition = try {
            taskDecomposer.decompose(resolvedGoal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "TaskDecomposer error: ${e.message}")
            DecompositionOutcome.FallbackToCloud
        }

        val subTasks = when (decomposition) {
            is DecompositionOutcome.RegexSplit -> decomposition.subTasks
            DecompositionOutcome.FallbackToCloud -> return false
        }

        if (subTasks.isEmpty()) return false
        val planSummary = subTasks.joinToString(" -> ") { task ->
            val arg = task.target.ifEmpty { task.query.ifEmpty { task.text } }
            if (arg.isNotEmpty()) "${task.type.wireName}($arg)" else task.type.wireName
        }
        appendLog("Step 0 [decompose:regex]: $planSummary")

        val allPureLocal = subTasks.all {
            it.type == SubTaskType.OPEN_APP ||
                it.type == SubTaskType.CALL ||
                it.type == SubTaskType.SCROLL
        }
        if (!allPureLocal) {
            stepHistory.add("Planned steps (regex): $planSummary")
            return false
        }

        var executedAny = false
        for (sub in subTasks) {
            if (!isActive) return true
            val cmd = when (sub.type) {
                SubTaskType.OPEN_APP -> "open ${sub.target}"
                SubTaskType.CALL -> "call ${sub.target}"
                SubTaskType.SCROLL -> "scroll ${sub.target.ifBlank { "down" }}"
                else -> return false
            }
            val res = localRouter.routeLocalOnly(cmd, service)
            if (res !is RouteResult.Handled) {
                return false
            }
            executedAny = true
            stepHistory.add("$cmd -> OK")
            delay(500L)
        }
        if (executedAny) {
            finishHandledGoal(resolvedGoal, "Done.", service, stepLabel = "Step 0 [regex]")
            return true
        }
        return false
    }

    private suspend fun CoroutineScope.replaySkill(
        apiKey: String,
        resolvedGoal: String,
        skillMatch: SkillMatch,
        startIndex: Int,
        service: AgentAccessibilityService
    ) {
        isReplayingSkill = true
        val skill = skillMatch.skill
        if (startIndex == 0) {
            val startMsg = "Step [skill]: Replaying learned workflow (${skill.steps.size} steps, 0 API calls)..."
            appendLog(startMsg)
        }

        try {
            for (index in startIndex until skill.steps.size) {
                currentCoroutineContext().ensureActive()

                val activeService = AgentAccessibilityService.instance
                if (activeService == null) {
                    finishWithError("Accessibility Service disconnected.")
                    return
                }
                if (activeService.isBlockedScreen()) {
                    stopForSafetyNotice(PRIVACY_PAUSE_MESSAGE, "Paused for privacy")
                    return
                }

                val step = skill.steps[index]
                updateStatus("Replaying step ${index + 1}/${skill.steps.size}...", "Replaying skill...")

                when (step.action) {
                    SkillCache.ACTION_OPEN_APP -> {
                        val targetApp = skillMatch.resolveTemplate(step.targetLabel)
                        val opened = activeService.executeAction { openApp(targetApp) }
                        if (!opened) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "open_app($targetApp)", index)
                            return
                        }
                        activeService.invalidateUiCache()
                        recordSkillReplayStep("open_app($targetApp)", step.copy(targetLabel = targetApp))
                        _events.tryEmit(AgentEvent.Speak("Opening $targetApp"))
                        waitForUiSettle(activeService, minWaitMs = 450L, maxWaitMs = 1200L)
                    }
                    SkillCache.ACTION_SELECT_GRID_ITEM -> {
                        val ordinalToken = skillMatch.resolveTemplate(step.targetLabel)
                        val selected = activeService.executeAction { selectGridItem(ordinalToken) }
                        if (!selected) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "select_grid_item($ordinalToken)", index)
                            return
                        }
                        activeService.invalidateUiCache()
                        recordSkillReplayStep(
                            "select_grid_item($ordinalToken)",
                            step.copy(targetLabel = ordinalToken)
                        )
                        waitForUiSettle(activeService, minWaitMs = 250L, maxWaitMs = 900L)
                    }
                    SkillCache.ACTION_CLICK_LABEL -> {
                        val targetLabel = skillMatch.resolveTemplate(step.targetLabel)
                        val nodeId = activeService.actionExecutor.findNodeIdByLabel(targetLabel)
                        if (nodeId == null) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "click($targetLabel)", index)
                            return
                        }
                        val mode = SafetyGuard.getGuardrailModeEnum(activeService)
                        if (SafetyGuard.shouldConfirmAction(targetLabel, resolvedGoal, mode)) {
                            val question = "Should I tap $targetLabel?"
                            pendingSkillConfirm = PendingSkillClick(
                                match = skillMatch,
                                stepIndex = index,
                                nodeId = nodeId,
                                label = targetLabel,
                                resolvedGoal = resolvedGoal
                            )
                            lastAskedQuestion = question
                            val logLine = "Step [skill] [safety]: Sensitive action '$targetLabel' — asking confirmation."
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
                            return
                        }

                        val clicked = activeService.executeAction { clickById(nodeId, targetLabel) }
                        if (!clicked) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "click($targetLabel)", index)
                            return
                        }
                        activeService.invalidateUiCache()
                        recordSkillReplayStep("click($targetLabel)", step.copy(targetLabel = targetLabel))
                        waitForUiSettle(activeService, minWaitMs = 250L, maxWaitMs = 900L)
                    }
                    SkillCache.ACTION_TYPE_INPUT -> {
                        val inputLabel = skillMatch.resolveTemplate(step.targetLabel)
                        val valueToType = skillMatch.resolveTemplate(step.valueTemplate)
                        val inputId = activeService.actionExecutor.findInputNodeIdByLabel(inputLabel)
                        if (inputId == null) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "type($inputLabel)", index)
                            return
                        }
                        val typed = try {
                            activeService.actionExecutor.typeTextWithRecovery(inputId, valueToType)
                        } catch (e: Exception) {
                            Log.e(TAG, "Skill typeTextWithRecovery failed", e)
                            false
                        }
                        if (!typed) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "type($valueToType)", index)
                            return
                        }
                        recordSkillReplayStep(
                            "type(\"$valueToType\")",
                            step.copy(targetLabel = inputLabel, valueTemplate = valueToType)
                        )
                        waitForUiSettle(activeService, minWaitMs = 250L, maxWaitMs = 900L)
                    }
                    SkillCache.ACTION_SCROLL -> {
                        val direction = skillMatch.resolveTemplate(step.targetLabel)
                        val scrolled = activeService.executeAction { scroll(direction) }
                        if (!scrolled) {
                            handOffSkillToGemini(apiKey, resolvedGoal, "scroll($direction)", index)
                            return
                        }
                        activeService.invalidateUiCache()
                        recordSkillReplayStep("scroll($direction)", step.copy(targetLabel = direction))
                        waitForUiSettle(activeService, minWaitMs = 250L, maxWaitMs = 900L)
                    }
                    else -> {
                        handOffSkillToGemini(apiKey, resolvedGoal, step.action, index)
                        return
                    }
                }
            }

            val updatedUses = SkillCache.incrementUseCount(service, skill.id)
            val doneMsg = "Done (0-API skill replay, uses=$updatedUses)."
            val doneLog = "SkillCache [HIT, uses=$updatedUses]: replayed '${skill.pattern}' with vars=${skillMatch.variables}"
            appendLog(doneLog)
            _uiState.update {
                it.copy(
                    isRunning = false,
                    awaitingUserReply = false,
                    pendingQuestion = "",
                    statusText = doneMsg,
                    shortStatus = "Done"
                )
            }
            _events.tryEmit(AgentEvent.Done("Done."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Skill replay failed unexpectedly", e)
            handOffSkillToGemini(
                apiKey = apiKey,
                resolvedGoal = resolvedGoal,
                failedStep = e.message ?: "replay error",
                completedStepCount = stepHistory.size
            )
        } finally {
            isReplayingSkill = false
        }
    }

    private fun recordSkillReplayStep(summary: String, step: SkillStep) {
        val line = "Step [skill] [OK]: $summary"
        Log.d(TAG, line)
        stepHistory.add("$summary -> OK")
        recordedSkillSteps.add(step)
        appendLog(line)
    }

    private suspend fun CoroutineScope.handOffSkillToGemini(
        apiKey: String,
        resolvedGoal: String,
        failedStep: String,
        completedStepCount: Int = stepHistory.size
    ) {
        isReplayingSkill = false
        val line = "Step [skill] [HEAL]: Step ${completedStepCount + 1} ('$failedStep') failed after $completedStepCount completed steps — handing off to cloud brain."
        Log.w(TAG, line)
        stepHistory.add(
            "Partial skill replay completed steps 1..$completedStepCount. Step ${completedStepCount + 1} ('$failedStep') could not complete; continue from the current screen without repeating completed steps."
        )
        appendLog(line)
        if (!hasAnyApiKey()) {
            finishWithError("Skill step '$failedStep' failed and no API key is configured.")
            return
        }
        currentGoal = resolvedGoal
        runLoop(
            apiKey = apiKey,
            goal = resolvedGoal,
            startStep = completedStepCount + 1
        )
    }

    private suspend fun CoroutineScope.runLoop(
        apiKey: String,
        goal: String,
        startStep: Int? = null,
        maxStepsOverride: Int = MAX_STEPS
    ) {
        if (startStep != null && stepsExecutedInTask < startStep - 1) {
            stepsExecutedInTask = startStep - 1
        }
        var lastCompactScreen: String? = null
        var sameScreenCount = 0

        try {
            while (isActive && stepsExecutedInTask < maxStepsOverride) {
                val service = AgentAccessibilityService.instance
                if (service == null) {
                    finishWithError("Accessibility Service disconnected.")
                    return
                }

                if (service.isBlockedScreen()) {
                    stopForSafetyNotice(PRIVACY_PAUSE_MESSAGE, "Paused for privacy")
                    return
                }
                recordForegroundPackage(service)

                stepsExecutedInTask++
                val step = stepsExecutedInTask

                updateStatus("Step $step/$MAX_STEPS: Reading screen...", "Reading screen...")
                var compactScreen = service.getFastScreenSnapshot()
                if (compactScreen.isBlank() && !service.isBlockedScreen()) {
                    for (attempt in 1..2) {
                        delay(TRANSIENT_SCREEN_RETRY_MS)
                        currentCoroutineContext().ensureActive()
                        if (service.isBlockedScreen()) break
                        compactScreen = service.captureCompactScreen()
                        if (compactScreen.isNotBlank()) break
                    }
                }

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

                val screenHash = compactScreen.hashCode()
                if (screenHash != currentScreenHash) {
                    currentScreenHash = screenHash
                    failedActionsForScreen.clear()
                }

                val isStuck = sameScreenCount >= 2
                val escalatedModel = GeminiClient.ESCALATED_FALLBACK_MODELS.firstOrNull().orEmpty()
                val geminiKeyCount = maxOf(
                    1,
                    GeminiClient.parseApiKeys(apiKey)
                        .ifEmpty { GeminiClient.getConfiguredKeys(service) }
                        .size
                )
                val canEscalate = isStuck &&
                    escalatedModel.isNotEmpty() &&
                    !GeminiClient.isModelCoolingDown(escalatedModel, keyCount = geminiKeyCount)
                val modelsToUse = if (canEscalate) {
                    appendLog("Step $step/$MAX_STEPS: Screen unchanged for 2 steps -> escalating to $escalatedModel")
                    GeminiClient.ESCALATED_FALLBACK_MODELS
                } else {
                    GeminiClient.DEFAULT_FALLBACK_MODELS
                }

                val failedReminder = if (failedActionsForScreen.isNotEmpty()) {
                    "Already failed on this screen (do NOT repeat): ${failedActionsForScreen.joinToString(", ")}."
                } else {
                    ""
                }
                val stuckHint = if (isStuck) {
                    "The previous action did not change the screen (UI unchanged for 2 consecutive steps). Try a different element, scroll, wait, or ask_user."
                } else {
                    ""
                }
                val extraHint = listOf(stuckHint, failedReminder)
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .ifEmpty { null }

                val recentNotes = PersonalMemory.getRecentNotes(service, limit = 5).map { it.text }
                val memorySummary = PersonalMemory.buildPromptSummary(service)
                val rawPrompt = AgentPrompts.buildUserPrompt(
                    goal = goal,
                    stepHistory = stepHistory,
                    compactScreen = compactScreen,
                    extraHint = extraHint,
                    userMemorySummary = memorySummary,
                    recentNotes = recentNotes
                )
                val userPrompt = SafetyGuard.redactSensitiveText(rawPrompt, service)

                updateStatus("Step $step/$MAX_STEPS: Thinking...", "Thinking...")
                val brainMode = readBrainMode(service)
                val brainResult = requestNextBrainTurn(
                    geminiApiKey = apiKey,
                    userPrompt = userPrompt,
                    geminiModels = modelsToUse,
                    brainMode = brainMode
                )

                if (!isActive) break

                when (brainResult) {
                    is BrainTurnResult.Error -> {
                        finishWithError(brainResult.message)
                        return
                    }
                    is BrainTurnResult.Success -> {
                        val actions = AgentPrompts.parseActions(brainResult.rawJson)
                        if (actions.isEmpty()) {
                            finishWithError("[${brainResult.providerLabel}] Invalid JSON actions returned.")
                            return
                        }

                        val batchFlow = executeActionBatch(
                            step = step,
                            modelUsed = brainResult.providerLabel,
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

    private fun resolveGroqKey(): String {
        if (currentGroqApiKey.isNotEmpty()) {
            return currentGroqApiKey
        }
        val fromPrefs = try {
            AgentAccessibilityService.instance
                ?.applicationContext
                ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(KEY_GROQ_API_KEY, "")
                .orEmpty()
                .trim()
        } catch (_: Exception) {
            ""
        }
        if (fromPrefs.isNotEmpty()) {
            currentGroqApiKey = fromPrefs
        }
        return fromPrefs
    }

    private fun hasAnyApiKey(): Boolean =
        resolveGroqKey().isNotEmpty() || currentApiKey.isNotEmpty() ||
            AgentAccessibilityService.instance?.let { GeminiClient.getConfiguredKeys(it).isNotEmpty() } == true

    private fun readBrainMode(context: Context): String {
        return try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_BRAIN_MODE, BRAIN_MODE_ACCURATE)
                .orEmpty()
                .ifBlank { BRAIN_MODE_ACCURATE }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read brain_mode preference: ${e.message}")
            BRAIN_MODE_ACCURATE
        }
    }

    private fun finishHandledGoal(
        rawGoal: String,
        message: String,
        context: Context,
        stepLabel: String
    ) {
        val line = "$stepLabel [OK]: $message"
        appendLog(line)
        if (!isMetaRecallCommand(rawGoal)) {
            PersonalMemory.recordInteraction(
                context = context,
                query = rawGoal,
                answer = message,
                cacheable = false
            )
        }
        _uiState.update {
            it.copy(
                isRunning = false,
                statusText = message,
                shortStatus = message
            )
        }
        _events.tryEmit(AgentEvent.Done(message))
    }

    private suspend fun CoroutineScope.handleDocumentVaultQuestion(
        apiKey: String,
        rawGoal: String,
        service: AgentAccessibilityService
    ) {
        updateStatus("Searching Document Vault...", "Searching docs...")
        val snippets = DocumentVault.searchChunks(service, rawGoal, topK = 3)
        if (snippets.isEmpty()) {
            finishHandledGoal(
                rawGoal = rawGoal,
                message = "I couldn't find anything matching that in your saved documents.",
                context = service,
                stepLabel = "Step 0 [vault]"
            )
            return
        }

        val contextBlock = snippets.mapIndexed { idx, s ->
            "[Source ${idx + 1}: ${s.documentTitle} (${s.sourceType})]\n${s.text}"
        }.joinToString("\n\n")

        val safePrompt = SafetyGuard.redactSensitiveText(
            "Question: $rawGoal\n\nSaved Document Excerpts:\n$contextBlock",
            service
        )

        val brainMode = readBrainMode(service)
        updateStatus("Answering from Document Vault...", "Reading docs...")
        when (val result = requestNextBrainTurn(
            geminiApiKey = apiKey,
            userPrompt = safePrompt,
            geminiModels = GeminiClient.DEFAULT_FALLBACK_MODELS,
            brainMode = brainMode,
            systemPrompt = VAULT_QA_SYSTEM_PROMPT
        )) {
            is BrainTurnResult.Error -> finishWithError(result.message)
            is BrainTurnResult.Success -> {
                val doneAction = AgentPrompts.parseActions(result.rawJson)
                    .filterIsInstance<AgentAction.Done>()
                    .firstOrNull()
                val doneMsg = if (doneAction != null && doneAction.message.isNotBlank()) {
                    doneAction.message
                } else {
                    "From ${snippets.first().documentTitle}: ${snippets.first().text.take(180)}"
                }
                finishHandledGoal(
                    rawGoal = rawGoal,
                    message = doneMsg,
                    context = service,
                    stepLabel = "Step 1 [vault, ${result.providerLabel}]"
                )
            }
        }
    }

    private suspend fun CoroutineScope.handleRedactedScreenSummary(
        apiKey: String,
        service: AgentAccessibilityService
    ) {
        updateStatus("Reading screen safely...", "Summarizing...")
        val rawScreen = service.getFastScreenSnapshot()
        if (rawScreen.isBlank()) {
            finishHandledGoal(
                rawGoal = "Summarize this screen",
                message = "Screen text is unavailable or hidden by Privacy Guardrails.",
                context = service,
                stepLabel = "Step 0 [privacy]"
            )
            return
        }

        val redactedScreen = SafetyGuard.redactSensitiveText(rawScreen, service)
        val prompt = "Screen Elements (redacted):\n$redactedScreen"
        val brainMode = readBrainMode(service)

        when (val result = requestNextBrainTurn(
            geminiApiKey = apiKey,
            userPrompt = prompt,
            geminiModels = GeminiClient.DEFAULT_FALLBACK_MODELS,
            brainMode = brainMode,
            systemPrompt = SCREEN_SUMMARY_SYSTEM_PROMPT
        )) {
            is BrainTurnResult.Error -> finishWithError(result.message)
            is BrainTurnResult.Success -> {
                val doneAction = AgentPrompts.parseActions(result.rawJson)
                    .filterIsInstance<AgentAction.Done>()
                    .firstOrNull()
                val summary = if (doneAction != null && doneAction.message.isNotBlank()) {
                    doneAction.message
                } else {
                    "Screen summarized."
                }
                finishHandledGoal(
                    rawGoal = "Summarize this screen",
                    message = summary,
                    context = service,
                    stepLabel = "Step 1 [summary, ${result.providerLabel}]"
                )
            }
        }
    }

    private suspend fun requestNextBrainTurn(
        geminiApiKey: String,
        userPrompt: String,
        geminiModels: List<String>,
        brainMode: String,
        systemPrompt: String = AgentPrompts.SYSTEM_PROMPT
    ): BrainTurnResult {
        val geminiKeys = GeminiClient.parseApiKeys(geminiApiKey).ifEmpty {
            AgentAccessibilityService.instance?.let { GeminiClient.getConfiguredKeys(it) }.orEmpty()
        }
        val groqKey = resolveGroqKey()
        val errors = mutableListOf<String>()

        if (brainMode == BRAIN_MODE_ULTRA_FAST) {
            if (groqKey.isNotEmpty()) {
                when (val groqResult = groqClient.generateAction(
                    apiKey = groqKey,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    models = listOf(GroqClient.MODEL_FAST_20B, GroqClient.MODEL_ACCURATE_120B)
                )) {
                    is GroqResult.Success -> {
                        return BrainTurnResult.Success(
                            rawJson = groqResult.rawJson,
                            providerLabel = "groq/${groqResult.modelUsed}, ${groqResult.latencyMs}ms"
                        )
                    }
                    is GroqResult.Failure -> {
                        errors.add("Groq: ${groqResult.message}")
                        Log.w(TAG, "Groq Ultra-Fast failed (${groqResult.message}); falling back to Gemini.")
                    }
                }
            }

            if (geminiKeys.isNotEmpty()) {
                val geminiStartMs = SystemClock.elapsedRealtime()
                when (val geminiResult = geminiClient.generateAction(
                    apiKeys = geminiKeys,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    models = geminiModels
                )) {
                    is GeminiResult.Success -> {
                        val latencyMs = SystemClock.elapsedRealtime() - geminiStartMs
                        return BrainTurnResult.Success(
                            rawJson = geminiResult.rawJson,
                            providerLabel = "gemini/${geminiResult.modelUsed}, ${latencyMs}ms"
                        )
                    }
                    is GeminiResult.Error -> {
                        errors.add("Gemini: ${geminiResult.message}")
                        invokeGroqBackupAfterGeminiFailure(
                            groqKey = groqKey,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            geminiError = geminiResult.message,
                            errors = errors
                        )?.let { return it }
                    }
                }
            }

            return BrainTurnResult.Error(
                errors.joinToString(" | ").ifBlank { "No Groq or Gemini API key configured." }
            )
        }

        // Accurate (Default): 120B -> Gemini Flash-Lite (all keys) -> Groq Backup (120B -> 20B)
        if (groqKey.isNotEmpty()) {
            when (val groq120 = groqClient.generateAction(
                apiKey = groqKey,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                models = listOf(GroqClient.MODEL_ACCURATE_120B)
            )) {
                is GroqResult.Success -> {
                    return BrainTurnResult.Success(
                        rawJson = groq120.rawJson,
                        providerLabel = "groq/${groq120.modelUsed}, ${groq120.latencyMs}ms"
                    )
                }
                is GroqResult.Failure -> {
                    errors.add("Groq 120B: ${groq120.message}")
                    Log.w(TAG, "Groq 120B failed (${groq120.message}); trying Gemini before Groq backup.")
                }
            }
        }

        if (geminiKeys.isNotEmpty()) {
            val geminiStartMs = SystemClock.elapsedRealtime()
            when (val geminiResult = geminiClient.generateAction(
                apiKeys = geminiKeys,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                models = geminiModels
            )) {
                is GeminiResult.Success -> {
                    val latencyMs = SystemClock.elapsedRealtime() - geminiStartMs
                    return BrainTurnResult.Success(
                        rawJson = geminiResult.rawJson,
                        providerLabel = "gemini/${geminiResult.modelUsed}, ${latencyMs}ms"
                    )
                }
                is GeminiResult.Error -> {
                    errors.add("Gemini: ${geminiResult.message}")
                    invokeGroqBackupAfterGeminiFailure(
                        groqKey = groqKey,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        geminiError = geminiResult.message,
                        errors = errors
                    )?.let { return it }
                }
            }
        } else if (groqKey.isNotEmpty()) {
            invokeGroqBackupAfterGeminiFailure(
                groqKey = groqKey,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                geminiError = "No Gemini keys configured",
                errors = errors
            )?.let { return it }
        }

        return BrainTurnResult.Error(
            errors.joinToString(" | ").ifBlank { "No Groq or Gemini API key configured." }
        )
    }

    private suspend fun invokeGroqBackupAfterGeminiFailure(
        groqKey: String,
        systemPrompt: String,
        userPrompt: String,
        geminiError: String,
        errors: MutableList<String>
    ): BrainTurnResult.Success? {
        if (groqKey.isEmpty()) {
            FileLogger.w(
                TAG,
                "Gemini fallback failed ($geminiError); Groq backup skipped (Groq key missing)."
            )
            errors.add("Groq: Groq key missing")
            return null
        }

        FileLogger.w(
            TAG,
            "Gemini fallback failed ($geminiError); invoking Groq backup (${GroqClient.MODEL_ACCURATE_120B} -> ${GroqClient.MODEL_FAST_20B})."
        )
        return when (val groqBackup = groqClient.generateAction(
            apiKey = groqKey,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            models = GroqClient.FALLBACK_MODELS
        )) {
            is GroqResult.Success -> {
                FileLogger.i(
                    TAG,
                    "Groq backup (${groqBackup.modelUsed}) succeeded in ${groqBackup.latencyMs}ms"
                )
                BrainTurnResult.Success(
                    rawJson = groqBackup.rawJson,
                    providerLabel = "groq/${groqBackup.modelUsed}, ${groqBackup.latencyMs}ms"
                )
            }
            is GroqResult.Failure -> {
                FileLogger.w(
                    TAG,
                    "Groq backup failed (${groqBackup.message}) alongside Gemini ($geminiError)."
                )
                errors.add("Groq backup: ${groqBackup.message}")
                null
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
        service: AgentAccessibilityService,
        bypassSafetyGuard: Boolean = false
    ): ActionExecutionOutcome {
        return when (action) {
            is AgentAction.Done -> {
                val msg = "Step $step/$MAX_STEPS [$modelUsed] Done: ${action.message}"
                appendLog(msg)

                val goalForMemory = originalGoalForLearning.ifEmpty { currentGoal }
                val isReadOnlyQuery = LocalCommandRouter.isCacheableReadOnlyQuery(goalForMemory)
                if (goalForMemory.isNotBlank() && !isMetaRecallCommand(goalForMemory)) {
                    PersonalMemory.recordInteraction(
                        context = service,
                        query = goalForMemory,
                        answer = action.message,
                        cacheable = isReadOnlyQuery
                    )
                }

                maybeLearnSkillFromExecution(service)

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
                if (!success) failedStepsInTask++
                recordStep(step, modelUsed, "open_app(${action.appName}) — ${action.reason}", action.reason, success)
                if (success) {
                    service.invalidateUiCache()
                    recordedSkillSteps.add(SkillStep(SkillCache.ACTION_OPEN_APP, action.appName, ""))
                    _events.tryEmit(AgentEvent.Speak("Opening ${action.appName}"))
                }
                ActionExecutionOutcome(StepOutcome.SETTLE_OPEN, succeeded = success)
            }
            is AgentAction.OpenPlayStore -> {
                val success = service.executeAction { openPlayStore(action.appName) }
                if (!success) failedStepsInTask++
                if (success) {
                    service.invalidateUiCache()
                }
                recordStep(step, modelUsed, "open_play_store(${action.appName}) — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_OPEN, succeeded = success)
            }
            is AgentAction.Click -> executeTargetedGestureAction(
                step = step,
                modelUsed = modelUsed,
                id = action.id,
                label = action.label,
                reason = action.reason,
                actionName = "click",
                displayVerb = "tap",
                pendingAction = action,
                checkPlayStoreInstall = true,
                recordSkillOnSuccess = true,
                bypassSafetyGuard = bypassSafetyGuard,
                service = service
            ) { targetId, targetLabel -> clickById(targetId, targetLabel, action.reason) }
            is AgentAction.LongPress -> executeTargetedGestureAction(
                step = step,
                modelUsed = modelUsed,
                id = action.id,
                label = action.label,
                reason = action.reason,
                actionName = "long_press",
                displayVerb = "long-press",
                pendingAction = action,
                checkPlayStoreInstall = false,
                recordSkillOnSuccess = false,
                bypassSafetyGuard = bypassSafetyGuard,
                service = service
            ) { targetId, targetLabel -> longPressById(targetId, targetLabel) }
            is AgentAction.DoubleTap -> executeTargetedGestureAction(
                step = step,
                modelUsed = modelUsed,
                id = action.id,
                label = action.label,
                reason = action.reason,
                actionName = "double_tap",
                displayVerb = "double-tap",
                pendingAction = action,
                checkPlayStoreInstall = false,
                recordSkillOnSuccess = false,
                bypassSafetyGuard = bypassSafetyGuard,
                service = service
            ) { targetId, targetLabel -> doubleTapById(targetId, targetLabel) }
            is AgentAction.Type -> {
                val actionKey = "type#${action.id}"
                if (actionKey in failedActionsForScreen) {
                    failedStepsInTask++
                    val strictFail = "Action type(#${action.id}) FAILED. Do NOT repeat it; choose a different node, scroll, or use Search."
                    recordStep(step, modelUsed, strictFail, action.reason, success = false)
                    return ActionExecutionOutcome(StepOutcome.NO_DELAY, succeeded = false)
                }
                val inputLabel = try {
                    service.actionExecutor.getInputHintOrLabel(action.id)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read input hint for node ${action.id}", e)
                    ""
                }
                val success = try {
                    service.actionExecutor.typeTextWithRecovery(action.id, action.text)
                } catch (e: Exception) {
                    Log.e(TAG, "typeTextWithRecovery failed for node ${action.id}", e)
                    false
                }
                if (success) {
                    recordStep(step, modelUsed, "type(#${action.id}, \"${action.text}\") — ${action.reason}", action.reason, true)
                    recordedSkillSteps.add(SkillStep(SkillCache.ACTION_TYPE_INPUT, inputLabel, action.text))
                } else {
                    failedStepsInTask++
                    failedActionsForScreen.add(actionKey)
                    val strictFail = "Action type(#${action.id}) FAILED. Do NOT repeat it; choose a different node, scroll, or use Search."
                    recordStep(step, modelUsed, strictFail, action.reason, false)
                }
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.Scroll -> {
                val success = service.executeAction { scroll(action.direction) }
                if (!success) failedStepsInTask++
                val scrollHint = if (success) {
                    service.invalidateUiCache()
                    action.reason
                } else {
                    "${action.reason} (cannot scroll ${action.direction}; use Search, tap a visible item, or go_back instead)"
                }
                recordStep(step, modelUsed, "scroll(${action.direction}) — $scrollHint", action.reason, success)
                if (success) {
                    recordedSkillSteps.add(SkillStep(SkillCache.ACTION_SCROLL, action.direction, ""))
                }
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.SwipeLeft -> {
                val success = service.executeAction { swipeHorizontal("left") }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(step, modelUsed, "swipe_left — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.SwipeRight -> {
                val success = service.executeAction { swipeHorizontal("right") }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(step, modelUsed, "swipe_right — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.ZoomIn -> {
                val success = service.executeAction { pinchZoom(zoomIn = true) }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(step, modelUsed, "zoom_in — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.ZoomOut -> {
                val success = service.executeAction { pinchZoom(zoomIn = false) }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(step, modelUsed, "zoom_out — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.Drag -> {
                val success = service.executeAction { drag(action.fromId, action.toId) }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(
                    step,
                    modelUsed,
                    "drag(#${action.fromId} -> #${action.toId}) — ${action.reason}",
                    action.reason,
                    success
                )
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.GoBack -> {
                val success = service.executeAction { pressBack() }
                if (success) {
                    service.invalidateUiCache()
                    recordRecentUiStep("go_back", -1, "")
                } else {
                    failedStepsInTask++
                }
                recordStep(step, modelUsed, "go_back — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_ACTION, succeeded = success)
            }
            is AgentAction.GoHome -> {
                val success = service.executeAction { pressHome() }
                if (success) service.invalidateUiCache() else failedStepsInTask++
                recordStep(step, modelUsed, "go_home — ${action.reason}", action.reason, success)
                ActionExecutionOutcome(StepOutcome.SETTLE_OPEN, succeeded = success)
            }
            is AgentAction.ShowNumbers -> {
                val message = when {
                    service.isBlockedScreen() ->
                        "Cannot show numbers on protected banking or password screens."
                    !Settings.canDrawOverlays(service) ->
                        "Please enable Display over other apps permission to show numbers."
                    else -> {
                        val count = NumberOverlayManager.showNumbers(service)
                        if (count > 0) {
                            "Showing $count numbered items. Say click or long press followed by a number."
                        } else {
                            "No clickable items found on screen."
                        }
                    }
                }
                completeTerminalUiMessage(step, modelUsed, "show_numbers", message)
            }
            is AgentAction.HideNumbers -> {
                NumberOverlayManager.hideNumbers()
                completeTerminalUiMessage(step, modelUsed, "hide_numbers", "Hid numbered items.")
            }
        }
    }

    private fun completeTerminalUiMessage(
        step: Int,
        modelUsed: String,
        actionLabel: String,
        message: String
    ): ActionExecutionOutcome {
        val logLine = "Step $step/$MAX_STEPS [$modelUsed] $actionLabel -> Done: $message"
        appendLog(logLine)
        _uiState.update {
            it.copy(
                isRunning = false,
                awaitingUserReply = false,
                pendingQuestion = "",
                statusText = message,
                shortStatus = message
            )
        }
        _events.tryEmit(AgentEvent.Done(message))
        return ActionExecutionOutcome(StepOutcome.STOP, succeeded = true)
    }

    private suspend fun executeTargetedGestureAction(
        step: Int,
        modelUsed: String,
        id: Int,
        label: String,
        reason: String,
        actionName: String,
        displayVerb: String,
        pendingAction: AgentAction,
        checkPlayStoreInstall: Boolean,
        recordSkillOnSuccess: Boolean,
        bypassSafetyGuard: Boolean,
        service: AgentAccessibilityService,
        executorBlock: com.voiceagent.app.accessibility.ActionExecutor.(Int, String) -> Boolean
    ): ActionExecutionOutcome {
        val nodeLabel = try {
            service.actionExecutor.getNodeLabel(id)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to inspect label for node $id", e)
            ""
        }
        val effectiveLabel = label.ifBlank { nodeLabel }
        val normalizedEffective = effectiveLabel.trim().lowercase()
        val sameScreenConfirmed = normalizedEffective.isNotEmpty() &&
            lastConfirmedSensitiveLabel == normalizedEffective &&
            lastConfirmedSensitiveScreenHash == currentScreenHash
        val isSafetyBypassed = bypassSafetyGuard || confirmedNodeId == id || sameScreenConfirmed

        val guardrailMode = SafetyGuard.getGuardrailModeEnum(service)
        if ((SafetyGuard.shouldConfirmAction(nodeLabel, currentGoal, guardrailMode) ||
                SafetyGuard.shouldConfirmAction(label, currentGoal, guardrailMode)) &&
            !isSafetyBypassed
        ) {
            val question = "Should I $displayVerb $effectiveLabel?"
            pendingSensitiveAction = PendingSensitiveAction(
                step = step,
                goal = currentGoal,
                modelUsed = modelUsed,
                action = pendingAction,
                label = effectiveLabel,
                stepHistorySnapshot = stepHistory.toList()
            )
            lastAskedQuestion = question
            val logLine = "Step $step/$MAX_STEPS [safety]: Sensitive action '$effectiveLabel' — asking confirmation."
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

        if (confirmedNodeId == id) {
            confirmedNodeId = null
        }
        if (bypassSafetyGuard && normalizedEffective.isNotEmpty()) {
            lastConfirmedSensitiveLabel = normalizedEffective
            lastConfirmedSensitiveScreenHash = currentScreenHash
        }

        val isInstallClick = checkPlayStoreInstall &&
            service.executeAction { isForegroundPackage(PLAY_STORE_PACKAGE) } &&
            effectiveLabel.equals("install", ignoreCase = true)

        val actionKey = "$actionName#$id"
        if (actionName == "click" && isClickGoBackPingPong(id)) {
            failedStepsInTask++
            failedActionsForScreen.add(actionKey)
            val loopWarning =
                "LOOP DETECTED: click(#$id) opened the wrong screen/popup earlier. Do NOT click #$id again — if a profile popup has a 'Message' button, tap that, or tap a different node/Search."
            stepHistory.add(loopWarning)
            appendLog("Step $step/$MAX_STEPS [loop]: $loopWarning")
            updateStatus(
                status = "Step $step/$MAX_STEPS: Loop detected on #$id",
                short = "Avoiding loop..."
            )
            return ActionExecutionOutcome(StepOutcome.NO_DELAY, succeeded = false)
        }

        if (actionKey in failedActionsForScreen) {
            failedStepsInTask++
            val strictFail = "Action $actionName(#$id) FAILED. Do NOT repeat it; choose a different node, scroll, or use Search."
            recordStep(step, modelUsed, strictFail, reason, success = false)
            return ActionExecutionOutcome(StepOutcome.NO_DELAY, succeeded = false)
        }

        val success = service.executeAction { executorBlock(id, label) }
        if (success) {
            service.invalidateUiCache()
            recordRecentUiStep(actionName, id, effectiveLabel)
            recordStep(
                step,
                modelUsed,
                "$actionName(#$id, \"$effectiveLabel\") — $reason",
                reason,
                true
            )
            if (recordSkillOnSuccess && !isInstallClick && effectiveLabel.isNotBlank()) {
                recordedSkillSteps.add(SkillStep(SkillCache.ACTION_CLICK_LABEL, effectiveLabel, ""))
            }
        } else {
            failedStepsInTask++
            failedActionsForScreen.add(actionKey)
            val failDetail = service.actionExecutor.lastClickFailureDetail
            val strictFail = if (failDetail.isNotEmpty()) {
                failDetail
            } else {
                "Action $actionName(#$id) FAILED. Do NOT repeat it; choose a different node, scroll, or use Search."
            }
            recordStep(step, modelUsed, strictFail, reason, false)
        }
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
        stepHistory.add("$summary -> $outcome")
        appendLog(line)
        updateStatus(
            status = "Step $step/$MAX_STEPS ($modelUsed): $summary",
            short = shortReason.ifBlank { summary }
        )
    }

    private fun isRefusalReply(reply: String): Boolean {
        return isRefusalReplyNormalized(reply)
    }

    private fun isAffirmativeReply(reply: String): Boolean {
        return isAffirmativeReplyNormalized(reply)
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
        FileLogger.i(TAG, entry)
        _uiState.update { it.copy(logs = it.logs + entry) }
    }

    private fun isMetaRecallCommand(raw: String): Boolean {
        val lower = raw.trim().lowercase().trimEnd('.', '?', '!')
        return lower in META_RECALL_COMMANDS
    }

    private fun isClickGoBackPingPong(nodeId: Int): Boolean {
        if (recentUiSteps.size < 2) return false
        val last = recentUiSteps[recentUiSteps.lastIndex]
        val prev = recentUiSteps[recentUiSteps.lastIndex - 1]
        return last.action == "go_back" && prev.action == "click" && prev.nodeId == nodeId
    }

    private fun recordRecentUiStep(action: String, nodeId: Int, label: String) {
        recentUiSteps.add(RecentUiStep(action = action, nodeId = nodeId, label = label))
        while (recentUiSteps.size > 6) {
            recentUiSteps.removeAt(0)
        }
    }

    private fun recordForegroundPackage(service: AgentAccessibilityService) {
        try {
            service.getForegroundPackage()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { visitedPackages.add(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to record foreground package", e)
        }
    }

    private fun maybeLearnSkillFromExecution(service: AgentAccessibilityService) {
        val goalForMemory = originalGoalForLearning.ifEmpty { currentGoal }
        val isReadOnlyQuery = LocalCommandRouter.isCacheableReadOnlyQuery(goalForMemory)
        val realActionCount = recordedSkillSteps.count { it.action in REAL_UI_SKILL_ACTIONS }
        recordForegroundPackage(service)
        if (!isReplayingSkill &&
            !isReadOnlyQuery &&
            failedStepsInTask <= 1 &&
            realActionCount >= 2
        ) {
            val learned = SkillCache.learnFromExecution(
                context = service,
                goal = goalForMemory,
                steps = recordedSkillSteps,
                visitedPackages = visitedPackages,
                failedStepCount = failedStepsInTask
            )
            if (learned != null) {
                val learnLine = "Learned skill saved: \"${learned.pattern}\" (${learned.steps.size} steps)"
                appendLog(learnLine)
            }
        }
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
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_BRAIN_MODE = "brain_mode"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val BRAIN_MODE_ACCURATE = "accurate"
        private const val BRAIN_MODE_ULTRA_FAST = "ultra_fast"
        private const val MAX_STEPS = 12
        private const val INTRA_BATCH_DELAY_MS = 150L
        private const val TRANSIENT_SCREEN_RETRY_MS = 350L
        private const val UI_SETTLE_POLL_MS = 50L
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val PLAY_STORE_POLL_MS = 2500L
        private const val PLAY_STORE_TIMEOUT_MS = 90_000L
        private const val PLAY_STORE_LAUNCH_SETTLE_MS = 2000L
        private const val PRIVACY_PAUSE_MESSAGE =
            "Paused for privacy on this banking or password screen."
        private const val EMPTY_TREE_MESSAGE = "I can't read this screen."

        private val PLAY_STORE_OPEN_LABELS = setOf("open", "play")

        private val REAL_UI_SKILL_ACTIONS = setOf(
            SkillCache.ACTION_OPEN_APP,
            SkillCache.ACTION_CLICK_LABEL,
            SkillCache.ACTION_TYPE_INPUT,
            SkillCache.ACTION_SELECT_GRID_ITEM
        )

        private val META_RECALL_COMMANDS = setOf(
            "repeat that",
            "say that again",
            "what did you say",
            "repeat your answer",
            "repeat last answer",
            "what did i say",
            "what did i just say",
            "what did i tell you",
            "repeat what i said"
        )

        private val REFUSAL_PHRASES = setOf(
            "no",
            "non",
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
            "nevermind",
            "nahi",
            "nahin",
            "na",
            "mat karo",
            "rehne do",
            "ruko",
            "band karo",
            "cancel karo",
            "नहीं",
            "मत करो",
            "रुक जाओ",
            "रहने दो"
        )

        private val REFUSAL_PREFIXES = listOf(
            "no,",
            "no ",
            "non,",
            "non ",
            "nope,",
            "nope ",
            "cancel ",
            "stop ",
            "don't ",
            "dont ",
            "never mind",
            "nahi,",
            "nahi ",
            "nahin,",
            "nahin ",
            "na,",
            "na ",
            "mat ",
            "rehne do",
            "ruko",
            "band karo",
            "नहीं,",
            "नहीं ",
            "मत ",
            "रुक "
        )

        private val AFFIRMATIVE_PHRASES = setOf(
            "yes",
            "yas",
            "ya",
            "yeah",
            "yep",
            "yup",
            "haan",
            "ha",
            "haa",
            "ji",
            "hanji",
            "theek hai",
            "thik hai",
            "kar do",
            "bhej do",
            "chalo",
            "हाँ",
            "हां",
            "जी",
            "कर दो",
            "भेज दो",
            "ठीक है",
            "ok",
            "okay",
            "confirm",
            "send",
            "send it",
            "go ahead",
            "sure",
            "do it",
            "tap it",
            "proceed"
        )

        private val AFFIRMATIVE_PREFIXES = listOf(
            "yes,",
            "yes ",
            "yas ",
            "ya ",
            "yeah ",
            "yep ",
            "haan,",
            "haan ",
            "ha ",
            "haa ",
            "ji ",
            "hanji ",
            "theek hai",
            "thik hai",
            "kar do",
            "bhej do",
            "chalo ",
            "हाँ,",
            "हाँ ",
            "हां,",
            "हां ",
            "जी ",
            "कर दो",
            "भेज दो",
            "ठीक है",
            "ok,",
            "ok ",
            "okay,",
            "okay ",
            "sure ",
            "confirm ",
            "send ",
            "do it",
            "go ahead"
        )

        /**
         * Pure classifier checking whether a short confirmation reply is affirmative.
         */
        internal fun isAffirmativeReplyNormalized(reply: String): Boolean {
            val normalized = reply.trim().lowercase().replace(Regex("[.!?,।]+$"), "").trim()
            if (normalized in AFFIRMATIVE_PHRASES) {
                return true
            }
            return AFFIRMATIVE_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
        }

        /**
         * Pure classifier checking whether a short confirmation reply is negative/cancel.
         */
        internal fun isRefusalReplyNormalized(reply: String): Boolean {
            val normalized = reply.trim().lowercase().replace(Regex("[.!?,।]+$"), "").trim()
            if (normalized in REFUSAL_PHRASES) {
                return true
            }
            return REFUSAL_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
        }

        private val FINAL_CONFIRMED_ACTION_REGEX = Regex(
            "\\b(send|save|delete)\\b",
            RegexOption.IGNORE_CASE
        )

        /**
         * Returns true when a confirmed sensitive action is a terminal commit (Send/Save/Delete).
         */
        internal fun isFinalConfirmedActionLabel(label: String): Boolean {
            return FINAL_CONFIRMED_ACTION_REGEX.containsMatchIn(label.trim())
        }

        private const val VAULT_QA_SYSTEM_PROMPT =
            """You answer questions strictly using ONLY the provided Saved Document Excerpts.
Reply ONLY with valid JSON: {"actions":[{"action":"done","message":"your concise 1-2 sentence spoken answer citing the source document title"}]}.
Do NOT invent or assume facts outside the excerpts. If the excerpts don't answer the question, state that clearly."""

        private const val SCREEN_SUMMARY_SYSTEM_PROMPT =
            """Summarize what is currently displayed in the provided redacted Android screen elements in 1-2 concise spoken sentences.
Reply ONLY with valid JSON: {"actions":[{"action":"done","message":"your 1-2 sentence spoken summary"}]}.
Ignore [REDACTED] tokens naturally without trying to guess hidden values."""
    }
}
