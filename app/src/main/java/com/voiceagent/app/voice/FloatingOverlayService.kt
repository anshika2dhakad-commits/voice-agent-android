package com.voiceagent.app.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.voiceagent.app.MainActivity
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.brain.AgentController
import com.voiceagent.app.brain.AgentEvent
import com.voiceagent.app.brain.LocalCommandRouter
import com.voiceagent.app.utils.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground service hosting a minimal draggable floating mic button over all apps.
 */
class FloatingOverlayService : Service() {

    private enum class OverlayVisualState {
        IDLE,
        LISTENING,
        WORKING
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val agentController = AgentController.instance

    @Volatile
    private var stopAfterNextDone: Boolean = false

    private var voiceManager: VoiceManager? = null
    private var wakeWordManager: WakeWordManager? = null
    private var windowManager: WindowManager? = null
    private var overlayRoot: LinearLayout? = null
    private var micContainer: FrameLayout? = null
    private var micIcon: ImageView? = null
    private var workingSpinner: ProgressBar? = null
    private var statusPill: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var visualState: OverlayVisualState = OverlayVisualState.IDLE
    private var isServiceActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        FileLogger.init(applicationContext)
        isServiceActive = true
        _isRunning.value = true

        if (!startForegroundCompat()) {
            stopSelf()
            return
        }

        voiceManager = VoiceManager(this)
        wakeWordManager = WakeWordManager(this)
        AssistantBarOverlay.setOnStopListener {
            emergencyStop()
        }
        if (isFloatingIconVisible()) {
            setupOverlayWindow()
        }
        observeAgentController()
        syncWakeWordState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                emergencyStop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_ASSISTANT -> {
                stopAfterNextDone = true
                wakeWordManager?.stop()
                voiceManager?.stopListening()
                AssistantBarOverlay.hideImmediate()
                updateVisualState(OverlayVisualState.IDLE, pillText = null)
                serviceScope.launch {
                    delay(2800L)
                    if (isServiceActive && stopAfterNextDone) {
                        stopAfterNextDone = false
                        stopSelf()
                    }
                }
            }
            ACTION_REFRESH_WAKE_WORD -> {
                syncWakeWordState()
            }
            ACTION_REFRESH_OVERLAY_VISIBILITY -> {
                syncOverlayVisibility()
            }
            ACTION_REFRESH_VOICE -> {
                voiceManager?.reloadSavedVoice()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isServiceActive = false
        _isRunning.value = false
        serviceScope.cancel()
        wakeWordManager?.destroy()
        wakeWordManager = null
        voiceManager?.destroy()
        voiceManager = null
        AssistantBarOverlay.setOnStopListener(null)
        AssistantBarOverlay.hideImmediate()
        removeOverlayWindow()
        super.onDestroy()
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            ensureNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    Log.e(TAG, "RECORD_AUDIO permission missing for microphone foreground service")
                    return false
                }
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start FloatingOverlayService in foreground", e)
            false
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Voice Agent Assistant",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the floating voice control button active."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Agent active")
            .setContentText("Tap the floating mic button on any screen.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPendingIntent)
            .build()
    }

    private fun setupOverlayWindow() {
        if (overlayRoot != null) {
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission not granted; floating icon hidden")
            return
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            Log.e(TAG, "WindowManager unavailable")
            return
        }
        windowManager = wm

        val density = resources.displayMetrics.density
        val buttonSizePx = (56 * density).toInt()
        val marginPx = (16 * density).toInt()
        val pillGapPx = (10 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val micBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(buttonSizePx, buttonSizePx)
        }

        val icon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_btn_speak_now)
            setColorFilter(Color.WHITE)
            val pad = (14 * density).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            val spinnerSize = (28 * density).toInt()
            layoutParams = FrameLayout.LayoutParams(spinnerSize, spinnerSize, Gravity.CENTER)
            visibility = View.GONE
        }

        micBox.addView(icon)
        micBox.addView(spinner)

        val pill = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (210 * density).toInt()
            val hPad = (12 * density).toInt()
            val vPad = (6 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * density
                setColor(Color.parseColor("#E6111827"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = pillGapPx
            }
            visibility = View.GONE
        }

        root.addView(micBox)
        root.addView(pill)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = marginPx
            y = (160 * density).toInt()
        }

        attachDragAndTapListener(micBox, root, params, wm)

        overlayRoot = root
        micContainer = micBox
        micIcon = icon
        workingSpinner = spinner
        statusPill = pill
        layoutParams = params

        updateVisualState(OverlayVisualState.IDLE, pillText = null)

        try {
            wm.addView(root, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add floating overlay view", e)
            overlayRoot = null
        }
    }

    private fun attachDragAndTapListener(
        target: View,
        root: View,
        params: WindowManager.LayoutParams,
        wm: WindowManager
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        try {
                            wm.updateViewLayout(root, params)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to update overlay position", e)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        handleMicTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun observeAgentController() {
        serviceScope.launch {
            agentController.uiState.collect { state ->
                if (!isServiceActive) return@collect
                if (state.isRunning) {
                    val statusMsg = state.shortStatus.ifBlank { "Working..." }
                    updateVisualState(
                        OverlayVisualState.WORKING,
                        pillText = statusMsg
                    )
                    AssistantBarOverlay.updateStatus(statusMsg)
                } else if (visualState == OverlayVisualState.WORKING && !state.awaitingUserReply) {
                    updateVisualState(OverlayVisualState.IDLE, pillText = null)
                    if (state.statusText.contains("privacy", ignoreCase = true)) {
                        AssistantBarOverlay.showPrivacyNotice(this@FloatingOverlayService, state.statusText)
                    }
                }
            }
        }

        serviceScope.launch {
            _temporarilyHidden.collect { hidden ->
                if (!isServiceActive) return@collect
                overlayRoot?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }

        serviceScope.launch {
            LocalCommandRouter.isContinuousScrollingFlow.collect { isScrolling ->
                if (!isServiceActive) return@collect
                if (isScrolling && isWakeWordEnabled()) {
                    wakeWordManager?.resume()
                }
            }
        }

        serviceScope.launch {
            agentController.events.collect { event ->
                if (!isServiceActive) return@collect
                when (event) {
                    is AgentEvent.Speak -> {
                        AssistantBarOverlay.showSpeaking(
                            context = this@FloatingOverlayService,
                            status = event.text
                        )
                        voiceManager?.speak(event.text)
                    }
                    is AgentEvent.Done -> {
                        val shouldStopService = stopAfterNextDone
                        if (shouldStopService) {
                            stopAfterNextDone = false
                            wakeWordManager?.stop()
                        }
                        updateVisualState(OverlayVisualState.IDLE, pillText = null)
                        AssistantBarOverlay.showSpeaking(
                            context = this@FloatingOverlayService,
                            status = event.message
                        )
                        val vm = voiceManager
                        if (vm != null) {
                            vm.speak(event.message) {
                                AssistantBarOverlay.scheduleAutoDismiss()
                                if (shouldStopService) {
                                    stopSelf()
                                } else if (isServiceActive && visualState == OverlayVisualState.IDLE) {
                                    resumeWakeWordIfEnabled()
                                }
                            }
                        } else {
                            AssistantBarOverlay.scheduleAutoDismiss()
                            if (shouldStopService) {
                                stopSelf()
                            } else {
                                resumeWakeWordIfEnabled()
                            }
                        }
                    }
                    is AgentEvent.Error -> {
                        updateVisualState(OverlayVisualState.IDLE, pillText = null)
                        if (event.message.contains("privacy", ignoreCase = true)) {
                            AssistantBarOverlay.showPrivacyNotice(this@FloatingOverlayService, event.message)
                        } else {
                            AssistantBarOverlay.showSpeaking(
                                context = this@FloatingOverlayService,
                                status = event.message
                            )
                        }
                        val vm = voiceManager
                        if (vm != null) {
                            vm.speak(event.message) {
                                AssistantBarOverlay.scheduleAutoDismiss()
                                if (isServiceActive && visualState == OverlayVisualState.IDLE) {
                                    resumeWakeWordIfEnabled()
                                }
                            }
                        } else {
                            AssistantBarOverlay.scheduleAutoDismiss()
                            resumeWakeWordIfEnabled()
                        }
                    }
                    is AgentEvent.AskUser -> {
                        wakeWordManager?.pause()
                        updateVisualState(OverlayVisualState.WORKING, pillText = event.question)
                        AssistantBarOverlay.showSpeaking(
                            context = this@FloatingOverlayService,
                            status = event.question
                        )
                        voiceManager?.speak(event.question) {
                            if (isServiceActive && agentController.uiState.value.awaitingUserReply) {
                                listenForReply()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleMicTap() {
        when (visualState) {
            OverlayVisualState.WORKING -> {
                emergencyStop()
            }
            OverlayVisualState.LISTENING -> {
                voiceManager?.stopListening()
                if (agentController.uiState.value.awaitingUserReply) {
                    agentController.stop()
                }
                updateVisualState(OverlayVisualState.IDLE, pillText = null)
                resumeWakeWordIfEnabled()
            }
            OverlayVisualState.IDLE -> {
                if (agentController.uiState.value.awaitingUserReply) {
                    listenForReply()
                } else {
                    listenForNewCommand()
                }
            }
        }
    }

    private fun listenForNewCommand() {
        if (AgentAccessibilityService.instance == null) {
            voiceManager?.speak("Please enable Accessibility Service first.")
            return
        }

        val vm = voiceManager ?: return
        if (agentController.uiState.value.awaitingUserReply) {
            agentController.cancelPendingQuestion("Replaced by new command")
        }
        wakeWordManager?.pause()
        updateVisualState(OverlayVisualState.LISTENING, pillText = "Listening...")
        AssistantBarOverlay.showListening(this, "Listening...")
        vm.startListening(
            onPartialTranscript = { partial ->
                if (isServiceActive) {
                    AssistantBarOverlay.updateLiveTranscript(partial)
                }
            },
            onAudioLevel = { level ->
                if (isServiceActive) {
                    AssistantBarOverlay.updateAudioLevel(level)
                }
            },
            onStatusUpdate = { status ->
                if (isServiceActive) {
                    updateVisualState(OverlayVisualState.WORKING, pillText = status)
                    AssistantBarOverlay.updateStatus(status)
                }
            },
            onResult = { command ->
                if (!isServiceActive) return@startListening
                val apiKey = loadSavedApiKey()
                val groqApiKey = loadSavedGroqApiKey()
                updateVisualState(OverlayVisualState.WORKING, pillText = "Thinking...")
                AssistantBarOverlay.showProcessing(
                    context = this,
                    transcript = command,
                    status = "Thinking..."
                )
                agentController.start(apiKey = apiKey, goal = command, groqApiKey = groqApiKey)
            },
            onError = { errorMsg ->
                if (!isServiceActive) return@startListening
                Log.w(TAG, "Command listening error: $errorMsg")
                updateVisualState(OverlayVisualState.IDLE, pillText = null)
                AssistantBarOverlay.updateStatus(errorMsg)
                AssistantBarOverlay.scheduleAutoDismiss()
                resumeWakeWordIfEnabled()
            }
        )
    }

    private fun listenForReply() {
        val vm = voiceManager ?: return
        wakeWordManager?.pause()
        updateVisualState(OverlayVisualState.LISTENING, pillText = "Listening for reply...")
        AssistantBarOverlay.showListening(this, "Listening for reply...")
        vm.startListening(
            onPartialTranscript = { partial ->
                if (isServiceActive) {
                    AssistantBarOverlay.updateLiveTranscript(partial)
                }
            },
            onAudioLevel = { level ->
                if (isServiceActive) {
                    AssistantBarOverlay.updateAudioLevel(level)
                }
            },
            onStatusUpdate = { status ->
                if (isServiceActive) {
                    updateVisualState(OverlayVisualState.WORKING, pillText = status)
                    AssistantBarOverlay.updateStatus(status)
                }
            },
            onResult = { reply ->
                if (!isServiceActive) return@startListening
                updateVisualState(OverlayVisualState.WORKING, pillText = "Resuming...")
                AssistantBarOverlay.showProcessing(
                    context = this,
                    transcript = reply,
                    status = "Resuming..."
                )
                agentController.submitReply(reply)
            },
            onError = { errorMsg ->
                if (!isServiceActive) return@startListening
                Log.w(TAG, "Reply listening error: $errorMsg")
                agentController.cancelPendingQuestion("Cancelled ($errorMsg)")
                updateVisualState(OverlayVisualState.IDLE, pillText = null)
                AssistantBarOverlay.updateStatus(errorMsg)
                AssistantBarOverlay.scheduleAutoDismiss()
                resumeWakeWordIfEnabled()
            }
        )
    }

    private fun emergencyStop() {
        FileLogger.i(TAG, "Emergency stop triggered from floating overlay")
        LocalCommandRouter.requestStopContinuousScroll()
        agentController.stop()
        voiceManager?.stopListening()
        voiceManager?.stopSpeaking()
        AssistantBarOverlay.hideImmediate()
        updateVisualState(OverlayVisualState.IDLE, pillText = null)
        resumeWakeWordIfEnabled()
    }

    private fun syncWakeWordState() {
        val enabled = isWakeWordEnabled()
        if (!enabled) {
            wakeWordManager?.stop()
            return
        }

        val phrase = loadCustomWakeWord()
        wakeWordManager?.start(phrase) {
            val continuousScrolling = LocalCommandRouter.isContinuousScrolling()
            if (!isServiceActive || (visualState != OverlayVisualState.IDLE && !continuousScrolling)) {
                return@start
            }
            if (continuousScrolling) {
                LocalCommandRouter.requestStopContinuousScroll()
                agentController.stop()
            }
            if (agentController.uiState.value.awaitingUserReply) {
                agentController.cancelPendingQuestion("Reset by wake word")
            }
            listenForNewCommand()
        }
        if ((visualState != OverlayVisualState.IDLE || agentController.uiState.value.isRunning) &&
            !LocalCommandRouter.isContinuousScrolling()
        ) {
            wakeWordManager?.pause()
        }
    }

    private fun resumeWakeWordIfEnabled() {
        if (!isServiceActive || !isWakeWordEnabled()) {
            return
        }
        syncWakeWordState()
    }

    private fun isWakeWordEnabled(): Boolean {
        return try {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAKE_WORD_ENABLED, false)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read wake_word_enabled", e)
            false
        }
    }

    private fun loadCustomWakeWord(): String {
        return try {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CUSTOM_WAKE_WORD, DEFAULT_WAKE_WORD)
                .orEmpty()
                .ifBlank { DEFAULT_WAKE_WORD }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read custom_wake_word", e)
            DEFAULT_WAKE_WORD
        }
    }

    private fun updateVisualState(newState: OverlayVisualState, pillText: String?) {
        visualState = newState
        val density = resources.displayMetrics.density
        val strokePx = (3 * density).toInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            when (newState) {
                OverlayVisualState.IDLE -> {
                    setColor(Color.parseColor("#1E293B"))
                    setStroke((1.5f * density).toInt(), Color.parseColor("#475569"))
                }
                OverlayVisualState.LISTENING -> {
                    setColor(Color.parseColor("#0F766E"))
                    setStroke(strokePx, Color.parseColor("#2DD4BF"))
                }
                OverlayVisualState.WORKING -> {
                    setColor(Color.parseColor("#3730A3"))
                    setStroke(strokePx, Color.parseColor("#818CF8"))
                }
            }
        }

        micContainer?.background = bg

        when (newState) {
            OverlayVisualState.IDLE -> {
                micIcon?.visibility = View.VISIBLE
                workingSpinner?.visibility = View.GONE
                statusPill?.visibility = View.GONE
            }
            OverlayVisualState.LISTENING -> {
                micIcon?.visibility = View.VISIBLE
                workingSpinner?.visibility = View.GONE
                statusPill?.text = pillText ?: "Listening..."
                statusPill?.visibility = View.VISIBLE
            }
            OverlayVisualState.WORKING -> {
                micIcon?.visibility = View.GONE
                workingSpinner?.visibility = View.VISIBLE
                statusPill?.text = pillText ?: "Working..."
                statusPill?.visibility = View.VISIBLE
            }
        }
    }

    private fun syncOverlayVisibility() {
        if (isFloatingIconVisible()) {
            setupOverlayWindow()
        } else {
            removeOverlayWindow()
        }
    }

    private fun isFloatingIconVisible(): Boolean {
        return try {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SHOW_FLOATING_ICON, true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read show_floating_icon", e)
            true
        }
    }

    private fun loadSavedApiKey(): String {
        return com.voiceagent.app.brain.GeminiClient.getConfiguredKeys(this).joinToString("\n")
    }

    private fun loadSavedGroqApiKey(): String {
        return try {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GROQ_API_KEY, "")
                .orEmpty()
                .trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load Groq API key", e)
            ""
        }
    }

    private fun removeOverlayWindow() {
        val root = overlayRoot ?: return
        try {
            windowManager?.removeView(root)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove floating overlay view", e)
        } finally {
            overlayRoot = null
            micContainer = null
            micIcon = null
            workingSpinner = null
            statusPill = null
            windowManager = null
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val CHANNEL_ID = "voice_agent_overlay"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.voiceagent.app.ACTION_STOP_OVERLAY"
        private const val ACTION_STOP_ASSISTANT = "com.voiceagent.app.ACTION_STOP_ASSISTANT"
        private const val ACTION_REFRESH_WAKE_WORD = "com.voiceagent.app.ACTION_REFRESH_WAKE_WORD"
        private const val ACTION_REFRESH_OVERLAY_VISIBILITY =
            "com.voiceagent.app.ACTION_REFRESH_OVERLAY_VISIBILITY"
        private const val ACTION_REFRESH_VOICE = "com.voiceagent.app.ACTION_REFRESH_VOICE"
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_CUSTOM_WAKE_WORD = "custom_wake_word"
        private const val KEY_SHOW_FLOATING_ICON = "show_floating_icon"
        private const val DEFAULT_WAKE_WORD = "hey nova"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _temporarilyHidden = MutableStateFlow(false)

        fun setTemporarilyHidden(hidden: Boolean) {
            _temporarilyHidden.value = hidden
        }

        fun start(context: Context) {
            try {
                val intent = Intent(context, FloatingOverlayService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start FloatingOverlayService", e)
            }
        }

        fun setFloatingIconVisible(context: Context, visible: Boolean) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SHOW_FLOATING_ICON, visible)
                    .apply()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save show_floating_icon", e)
            }
            if (!_isRunning.value) return
            sendServiceAction(context, ACTION_REFRESH_OVERLAY_VISIBILITY)
        }

        fun refreshVoice(context: Context) {
            if (!_isRunning.value) return
            sendServiceAction(context, ACTION_REFRESH_VOICE)
        }

        fun refreshWakeWord(context: Context) {
            if (!_isRunning.value) return
            sendServiceAction(context, ACTION_REFRESH_WAKE_WORD)
        }

        /**
         * Stops wake-word listening immediately and stops [FloatingOverlayService] once the
         * spoken `"Stopping assistant."` confirmation finishes.
         */
        fun requestStopAssistant(context: Context) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_WAKE_WORD_ENABLED, false)
                    .apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed persisting wake_word_enabled=false on stop: ${e.message}")
            }
            if (!_isRunning.value) return
            sendServiceAction(context, ACTION_STOP_ASSISTANT)
        }

        private fun sendServiceAction(context: Context, action: String) {
            try {
                val intent = Intent(context, FloatingOverlayService::class.java).apply {
                    this.action = action
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send action '$action' to FloatingOverlayService", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, FloatingOverlayService::class.java))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop FloatingOverlayService", e)
            }
        }
    }
}
