package com.voiceagent.app

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.brain.AgentController
import com.voiceagent.app.brain.OfflineLlmManager
import com.voiceagent.app.brain.OfflineModelChoice
import com.voiceagent.app.knowledge.DocumentVault
import com.voiceagent.app.knowledge.VaultDocument
import com.voiceagent.app.memory.CustomRoutine
import com.voiceagent.app.memory.LearnedSkill
import com.voiceagent.app.memory.PersonalMemory
import com.voiceagent.app.memory.RoutineManager
import com.voiceagent.app.memory.SkillCache
import com.voiceagent.app.notifications.AgentNotificationListener
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.utils.FileLogger
import com.voiceagent.app.voice.FloatingOverlayService
import com.voiceagent.app.voice.VoiceManager
import com.voiceagent.app.voice.WakeModelState
import com.voiceagent.app.voice.WakeWordManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main setup, permissions, and debug console for the Voice Agent app.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogger.init(applicationContext)
        SafetyGuard.init(this)
        OfflineLlmManager.init(this)
        lifecycleScope.launch(Dispatchers.IO) {
            DocumentVault.init(this@MainActivity)
            _vaultDocuments.value = DocumentVault.listDocuments(this@MainActivity)
        }
        handleIncomingIntent(intent)
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    VoiceAgentScreen(agentController = AgentController.instance)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_SEND) return

        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()

        lifecycleScope.launch(Dispatchers.IO) {
            DocumentVault.init(this@MainActivity)
            val outcome = when {
                streamUri != null -> DocumentVault.ingestUri(this@MainActivity, streamUri)
                sharedText.isNotBlank() -> DocumentVault.ingestText(
                    context = this@MainActivity,
                    title = subject.ifEmpty { "Shared Note" },
                    rawText = sharedText,
                    sourceType = "text"
                )
                else -> null
            }
            if (outcome != null) {
                _vaultDocuments.value = DocumentVault.listDocuments(this@MainActivity)
                _vaultStatusMessage.value = outcome.message
            }
        }
    }

    companion object {
        private val _vaultDocuments = MutableStateFlow<List<VaultDocument>>(emptyList())
        val vaultDocumentsFlow = _vaultDocuments.asStateFlow()

        private val _vaultStatusMessage = MutableStateFlow("")
        val vaultStatusFlow = _vaultStatusMessage.asStateFlow()

        fun updateVaultState(documents: List<VaultDocument>, status: String? = null) {
            _vaultDocuments.value = documents
            if (status != null) {
                _vaultStatusMessage.value = status
            }
        }
    }
}

@Composable
private fun VoiceAgentScreen(agentController: AgentController) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val prefs = remember(context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var isAccessibilityEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    var hasMicPermission by remember { mutableStateOf(hasPermission(context, Manifest.permission.RECORD_AUDIO)) }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember { mutableStateOf(hasPostNotificationsPermission(context)) }
    var hasNotificationAccess by remember { mutableStateOf(AgentNotificationListener.isAccessEnabled(context)) }
    var hasContactsPermission by remember { mutableStateOf(hasPermission(context, Manifest.permission.READ_CONTACTS)) }
    var hasCallPhonePermission by remember { mutableStateOf(hasPermission(context, Manifest.permission.CALL_PHONE)) }

    var apiKey by remember { mutableStateOf(prefs.getString(KEY_API_KEY, "").orEmpty()) }
    var showApiKey by remember { mutableStateOf(false) }
    var groqApiKey by remember { mutableStateOf(prefs.getString(KEY_GROQ_API_KEY, "").orEmpty()) }
    var showGroqKey by remember { mutableStateOf(false) }
    var showFloatingIcon by remember {
        mutableStateOf(prefs.getBoolean(KEY_SHOW_FLOATING_ICON, true))
    }
    var customWakeWord by remember {
        mutableStateOf(
            prefs.getString(KEY_CUSTOM_WAKE_WORD, DEFAULT_WAKE_WORD).orEmpty()
                .ifBlank { DEFAULT_WAKE_WORD }
        )
    }
    var wakeWordEnabled by remember {
        mutableStateOf(prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false))
    }
    var fastCloudSttEnabled by remember {
        mutableStateOf(prefs.getBoolean(KEY_FAST_CLOUD_STT, true))
    }
    var brainMode by remember {
        mutableStateOf(
            prefs.getString(KEY_BRAIN_MODE, BRAIN_MODE_ACCURATE).orEmpty()
                .ifBlank { BRAIN_MODE_ACCURATE }
        )
    }
    var guardrailMode by remember {
        mutableStateOf(SafetyGuard.getGuardrailMode(context))
    }
    var selectedVoiceName by remember { mutableStateOf(VoiceManager.getSavedVoiceName(context)) }
    var selectedSlotId by remember { mutableStateOf("") }
    var voiceMenuExpanded by remember { mutableStateOf(false) }
    var voiceStatusMessage by remember { mutableStateOf("") }
    var commandText by remember { mutableStateOf("") }
    var replyText by remember { mutableStateOf("") }

    var isParsing by remember { mutableStateOf(false) }
    var parseStatus by remember { mutableStateOf("") }

    val voiceManager = remember(context) { VoiceManager(context) }
    DisposableEffect(voiceManager) {
        onDispose {
            voiceManager.destroy()
        }
    }

    val agentState by agentController.uiState.collectAsStateWithLifecycle()
    val isOverlayRunning by FloatingOverlayService.isRunning.collectAsStateWithLifecycle()
    val wakeModelState by WakeWordManager.modelState.collectAsStateWithLifecycle()
    val availableVoices by voiceManager.availableVoices.collectAsStateWithLifecycle()
    val ttsStatusSummary by voiceManager.ttsStatusSummary.collectAsStateWithLifecycle()
    val isModelReadyOnDisk = remember(wakeModelState) { WakeWordManager.isModelReady(context) }

    val learnedSkills by SkillCache.skillsFlow.collectAsStateWithLifecycle()
    val personalMemories by PersonalMemory.memoryFlow.collectAsStateWithLifecycle()
    val customRoutines by RoutineManager.routinesFlow.collectAsStateWithLifecycle()
    val vaultDocuments by MainActivity.vaultDocumentsFlow.collectAsStateWithLifecycle()
    val vaultStatus by MainActivity.vaultStatusFlow.collectAsStateWithLifecycle()
    val selectedOfflineModel by OfflineLlmManager.selectedChoiceFlow.collectAsStateWithLifecycle()
    val loadedOfflineModel by OfflineLlmManager.loadedChoiceFlow.collectAsStateWithLifecycle()
    val offlineUseGpu by OfflineLlmManager.useGpuFlow.collectAsStateWithLifecycle()
    val downloadingOfflineModel by OfflineLlmManager.downloadingChoiceFlow.collectAsStateWithLifecycle()
    val offlineDownloadProgress by OfflineLlmManager.downloadProgressFlow.collectAsStateWithLifecycle()
    val offlineStatus by OfflineLlmManager.statusMessageFlow.collectAsStateWithLifecycle()

    var memorySectionExpanded by remember { mutableStateOf(false) }
    var vaultSectionExpanded by remember { mutableStateOf(false) }
    var offlineSectionExpanded by remember { mutableStateOf(false) }
    var offlineModelRefreshTick by remember { mutableStateOf(0) }
    var pendingImportModelChoice by remember { mutableStateOf<OfflineModelChoice?>(null) }
    var showSkillsList by remember { mutableStateOf(false) }
    var showAddRoutineDialog by remember { mutableStateOf(false) }

    var excludedFoldersInput by remember(context) {
        mutableStateOf(SafetyGuard.getExcludedFolders(context).joinToString(", "))
    }
    var redactedKeywordsInput by remember(context) {
        mutableStateOf(SafetyGuard.getCustomRedactedKeywords(context).joinToString(", "))
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                DocumentVault.init(context)
                val outcome = DocumentVault.ingestUri(context, uri)
                MainActivity.updateVaultState(
                    documents = DocumentVault.listDocuments(context),
                    status = outcome.message
                )
            }
        }
    }

    val offlineModelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val choice = pendingImportModelChoice
        pendingImportModelChoice = null
        if (uri != null && choice != null) {
            scope.launch(Dispatchers.IO) {
                OfflineLlmManager.importModelFromUri(context, choice, uri)
                offlineModelRefreshTick++
            }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            SkillCache.loadSkills(context)
            PersonalMemory.loadAll(context)
            RoutineManager.loadRoutines(context)
            SafetyGuard.init(context)
            OfflineLlmManager.init(context)
            DocumentVault.init(context)
            MainActivity.updateVaultState(DocumentVault.listDocuments(context))
        }
    }

    val micLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
    }

    val contactsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasContactsPermission = granted
    }

    val callPhoneLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCallPhonePermission = granted
    }

    fun refreshPermissions() {
        isAccessibilityEnabled = isAccessibilityServiceEnabled(context)
        hasMicPermission = hasPermission(context, Manifest.permission.RECORD_AUDIO)
        hasOverlayPermission = Settings.canDrawOverlays(context)
        hasNotificationPermission = hasPostNotificationsPermission(context)
        hasNotificationAccess = AgentNotificationListener.isAccessEnabled(context)
        hasContactsPermission = hasPermission(context, Manifest.permission.READ_CONTACTS)
        hasCallPhonePermission = hasPermission(context, Manifest.permission.CALL_PHONE)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
                voiceManager.refreshVoices()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(customWakeWord, wakeWordEnabled, isOverlayRunning) {
        if (wakeWordEnabled && isOverlayRunning) {
            delay(600L)
            FloatingOverlayService.refreshWakeWord(context)
        }
    }

    val allPermissionsGranted = isAccessibilityEnabled &&
        hasMicPermission &&
        (!showFloatingIcon || hasOverlayPermission) &&
        hasNotificationPermission

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Jarvis",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold
        )

        PermissionRow(
            title = "Accessibility Service",
            granted = isAccessibilityEnabled,
            actionLabel = "Enable",
            onAction = { openAccessibilitySettings(context) }
        )

        PermissionRow(
            title = "Microphone",
            granted = hasMicPermission,
            actionLabel = "Allow",
            onAction = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        )

        PermissionRow(
            title = "Display Over Other Apps",
            granted = hasOverlayPermission,
            actionLabel = "Allow",
            onAction = { openOverlaySettings(context) }
        )

        PermissionRow(
            title = "Notifications",
            granted = hasNotificationPermission,
            actionLabel = "Allow",
            onAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        )

        PermissionRow(
            title = "Notification Access",
            granted = hasNotificationAccess,
            actionLabel = "Enable",
            onAction = { openNotificationListenerSettings(context) }
        )

        PermissionRow(
            title = "Contacts (Optional)",
            granted = hasContactsPermission,
            actionLabel = "Allow",
            onAction = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) }
        )

        PermissionRow(
            title = "Direct Calling (Optional)",
            granted = hasCallPhonePermission,
            actionLabel = "Allow",
            onAction = { callPhoneLauncher.launch(Manifest.permission.CALL_PHONE) }
        )

        Button(
            onClick = {
                if (isOverlayRunning) {
                    agentController.stop()
                    FloatingOverlayService.stop(context)
                } else {
                    FloatingOverlayService.start(context)
                }
            },
            enabled = allPermissionsGranted || isOverlayRunning,
            colors = if (isOverlayRunning) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = if (isOverlayRunning) "Stop Assistant" else "Start Assistant")
        }

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Show Floating Mic Icon",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (showFloatingIcon) {
                        "Floating mic bubble visible over other apps"
                    } else {
                        "Bubble hidden — wake word keeps working in background"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = showFloatingIcon,
                onCheckedChange = { checked ->
                    showFloatingIcon = checked
                    FloatingOverlayService.setFloatingIconVisible(context, checked)
                }
            )
        }

        val selectedVoiceOption = availableVoices.firstOrNull { it.id == selectedSlotId }
            ?: availableVoices.firstOrNull { it.name.isNotEmpty() && it.name == selectedVoiceName }
            ?: availableVoices.firstOrNull()
        val hasMissingVoices = availableVoices.any { !it.isInstalled }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Assistant Voice",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = {
                            if (availableVoices.isEmpty()) {
                                voiceManager.getAvailableVoices()
                            }
                            voiceMenuExpanded = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = selectedVoiceOption?.label ?: "Loading voices...",
                            maxLines = 1
                        )
                    }
                    DropdownMenu(
                        expanded = voiceMenuExpanded,
                        onDismissRequest = { voiceMenuExpanded = false }
                    ) {
                        if (availableVoices.isEmpty()) {
                            DropdownMenuItem(
                                text = { Text("Loading Google TTS voices...") },
                                onClick = { voiceMenuExpanded = false }
                            )
                        } else {
                            availableVoices.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    onClick = {
                                        voiceMenuExpanded = false
                                        selectedSlotId = option.id
                                        if (option.isInstalled && option.name.isNotEmpty()) {
                                            selectedVoiceName = option.name
                                            voiceStatusMessage = ""
                                            voiceManager.setVoiceByName(option.name)
                                            FloatingOverlayService.refreshVoice(context)
                                        } else {
                                            voiceStatusMessage =
                                                "${option.label} requires Google TTS voice data. Tap 'Download Indian / Hindi Voices' below."
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
                Button(
                    onClick = {
                        val option = selectedVoiceOption
                        if (option != null && voiceManager.previewVoice(option)) {
                            selectedVoiceName = option.name
                            voiceStatusMessage = ""
                            FloatingOverlayService.refreshVoice(context)
                        } else {
                            voiceStatusMessage =
                                "This voice pack isn't downloaded yet. Tap 'Download Indian / Hindi Voices' below."
                        }
                    }
                ) {
                    Text(text = "Preview")
                }
            }

            Text(
                text = ttsStatusSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (voiceStatusMessage.isNotEmpty()) {
                Text(
                    text = voiceStatusMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (hasMissingVoices || availableVoices.isEmpty()) {
                OutlinedButton(
                    onClick = { VoiceManager.openVoiceDataInstaller(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = "Download Indian / Hindi Voices (Google TTS)")
                }
            }
        }

        HorizontalDivider()

        OutlinedTextField(
            value = customWakeWord,
            onValueChange = { updated ->
                customWakeWord = updated
                val toSave = updated.trim().ifBlank { DEFAULT_WAKE_WORD }
                prefs.edit().putString(KEY_CUSTOM_WAKE_WORD, toSave).apply()
            },
            label = { Text("Custom Wake Word") },
            placeholder = { Text(DEFAULT_WAKE_WORD) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Always-On Wake Word",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = when (val state = wakeModelState) {
                        is WakeModelState.Downloading ->
                            "Downloading offline voice model (${state.progressPercent}%)..."
                        WakeModelState.Extracting ->
                            "Unpacking offline voice model..."
                        is WakeModelState.Error ->
                            "Model error: ${state.message}"
                        WakeModelState.Ready ->
                            "Offline model ready (0 API cost)"
                        WakeModelState.Idle ->
                            if (isModelReadyOnDisk) "Offline model ready (0 API cost)"
                            else "Downloads ~36 MB model on first enable"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = wakeWordEnabled,
                enabled = hasMicPermission,
                onCheckedChange = { checked ->
                    wakeWordEnabled = checked
                    prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, checked).apply()
                    if (checked) {
                        if (!WakeWordManager.isModelReady(context)) {
                            scope.launch(Dispatchers.IO) {
                                val ok = WakeWordManager.ensureModelDownloaded(context)
                                if (ok) {
                                    FloatingOverlayService.refreshWakeWord(context)
                                }
                            }
                        } else {
                            FloatingOverlayService.refreshWakeWord(context)
                        }
                    } else {
                        FloatingOverlayService.refreshWakeWord(context)
                    }
                }
            )
        }

        when (val state = wakeModelState) {
            is WakeModelState.Downloading -> {
                LinearProgressIndicator(
                    progress = { state.progressPercent / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            WakeModelState.Extracting -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            else -> Unit
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Fast Cloud STT (Whisper Turbo)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = when {
                        !fastCloudSttEnabled ->
                            "Using Android built-in SpeechRecognizer only"
                        groqApiKey.isNotBlank() || apiKey.isNotBlank() ->
                            "500ms silence stop -> Groq Whisper Turbo -> Gemini -> Android"
                        else ->
                            "Add a Groq or Gemini key below (Android STT used until set)"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = fastCloudSttEnabled,
                onCheckedChange = { checked ->
                    fastCloudSttEnabled = checked
                    prefs.edit().putBoolean(KEY_FAST_CLOUD_STT, checked).apply()
                }
            )
        }

        HorizontalDivider()

        val activeBrainLabel = when {
            groqApiKey.isNotBlank() || apiKey.isNotBlank() -> {
                if (brainMode == BRAIN_MODE_ULTRA_FAST) {
                    "Active Brain (Ultra-Fast): Groq 20B -> Groq 120B -> Gemini Flash-Lite"
                } else {
                    "Active Brain (Accurate): Groq 120B -> Gemini Flash-Lite -> Groq 20B"
                }
            }
            else ->
                "Active Brain: Offline Local & Skills Only"
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Brain Mode",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val isAccurate = brainMode != BRAIN_MODE_ULTRA_FAST
                if (isAccurate) {
                    Button(
                        onClick = { },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Accurate (Default)")
                    }
                    OutlinedButton(
                        onClick = {
                            brainMode = BRAIN_MODE_ULTRA_FAST
                            prefs.edit().putString(KEY_BRAIN_MODE, BRAIN_MODE_ULTRA_FAST).apply()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Ultra-Fast (20B)")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            brainMode = BRAIN_MODE_ACCURATE
                            prefs.edit().putString(KEY_BRAIN_MODE, BRAIN_MODE_ACCURATE).apply()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Accurate (Default)")
                    }
                    Button(
                        onClick = { },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Ultra-Fast (20B)")
                    }
                }
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = activeBrainLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Guardrail Mode",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val isBalanced = guardrailMode != SafetyGuard.GUARDRAIL_STRICT
                if (isBalanced) {
                    Button(
                        onClick = { },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Balanced (Default)")
                    }
                    OutlinedButton(
                        onClick = {
                            guardrailMode = SafetyGuard.GUARDRAIL_STRICT
                            SafetyGuard.setGuardrailMode(context, SafetyGuard.GUARDRAIL_STRICT)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Strict")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            guardrailMode = SafetyGuard.GUARDRAIL_BALANCED
                            SafetyGuard.setGuardrailMode(context, SafetyGuard.GUARDRAIL_BALANCED)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Balanced (Default)")
                    }
                    Button(
                        onClick = { },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "Strict")
                    }
                }
            }
            Text(
                text = if (guardrailMode == SafetyGuard.GUARDRAIL_STRICT) {
                    "Strict: confirms every Send, Save, Delete, Pay, and Uninstall tap."
                } else {
                    "Balanced: blocks banking/UPI & confirms Pay/Uninstall; skips redundant confirm on direct commands."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        OutlinedTextField(
            value = groqApiKey,
            onValueChange = { updated ->
                groqApiKey = updated
                prefs.edit().putString(KEY_GROQ_API_KEY, updated.trim()).apply()
            },
            label = { Text("Groq API Key (Ultra-Fast Primary)") },
            placeholder = { Text("Optional: gsk_...") },
            singleLine = true,
            visualTransformation = if (showGroqKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                TextButton(onClick = { showGroqKey = !showGroqKey }) {
                    Text(text = if (showGroqKey) "Hide" else "Show")
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = apiKey,
            onValueChange = { updated ->
                apiKey = updated
                prefs.edit().putString(KEY_API_KEY, updated.trim()).apply()
            },
            label = { Text("Gemini API Key") },
            placeholder = { Text("Paste Google AI Studio key") },
            singleLine = true,
            visualTransformation = if (showApiKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                TextButton(onClick = { showApiKey = !showApiKey }) {
                    Text(text = if (showApiKey) "Hide" else "Show")
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = commandText,
            onValueChange = { commandText = it },
            label = { Text("Debug Text Command") },
            placeholder = { Text("Open Keep Notes and write Buy milk") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(
                onClick = {
                    agentController.start(
                        apiKey = apiKey,
                        goal = commandText,
                        groqApiKey = groqApiKey
                    )
                },
                enabled = !agentState.isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = if (agentState.isRunning) "Running..." else "Run")
            }

            Button(
                onClick = { agentController.stop() },
                enabled = agentState.isRunning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.weight(1f)
            ) {
                Text(text = "Stop")
            }
        }

        Text(
            text = "Status: ${agentState.statusText}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        if (agentState.awaitingUserReply && !agentState.isRunning) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Agent Question: ${agentState.pendingQuestion}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    OutlinedTextField(
                        value = replyText,
                        onValueChange = { replyText = it },
                        label = { Text("Your Reply") },
                        placeholder = { Text("Yes / email address") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val submitted = replyText
                            replyText = ""
                            agentController.submitReply(submitted)
                        },
                        enabled = replyText.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = "Reply")
                    }
                }
            }
        }

        if (agentState.logs.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Live Step Log",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    agentState.logs.forEach { entry ->
                        Text(
                            text = entry,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        HorizontalDivider()

        MemoryAndShortcutsSection(
            expanded = memorySectionExpanded,
            onToggleExpanded = { memorySectionExpanded = !memorySectionExpanded },
            skills = learnedSkills,
            showSkills = showSkillsList,
            onToggleShowSkills = { showSkillsList = !showSkillsList },
            onDeleteSkill = { skillId ->
                scope.launch(Dispatchers.IO) { SkillCache.deleteSkill(context, skillId) }
            },
            memories = personalMemories,
            onDeleteMemory = { key ->
                scope.launch(Dispatchers.IO) { PersonalMemory.forget(context, key) }
            },
            routines = customRoutines,
            onOpenAddRoutine = { showAddRoutineDialog = true },
            onDeleteRoutine = { trigger ->
                scope.launch(Dispatchers.IO) { RoutineManager.deleteRoutine(context, trigger) }
            }
        )

        DocumentVaultAndPrivacySection(
            expanded = vaultSectionExpanded,
            onToggleExpanded = { vaultSectionExpanded = !vaultSectionExpanded },
            documents = vaultDocuments,
            vaultStatus = vaultStatus,
            onAddDocument = {
                documentPickerLauncher.launch(arrayOf("application/pdf", "image/*", "text/*"))
            },
            onDeleteDocument = { docId ->
                scope.launch(Dispatchers.IO) {
                    DocumentVault.deleteDocument(context, docId)
                    MainActivity.updateVaultState(
                        documents = DocumentVault.listDocuments(context),
                        status = "Removed document from vault."
                    )
                }
            },
            excludedFoldersText = excludedFoldersInput,
            onExcludedFoldersChange = { excludedFoldersInput = it },
            redactedKeywordsText = redactedKeywordsInput,
            onRedactedKeywordsChange = { redactedKeywordsInput = it },
            onSavePrivacyRules = {
                SafetyGuard.setExcludedFolders(
                    context,
                    SafetyGuard.parseCommaSeparated(excludedFoldersInput)
                )
                SafetyGuard.setCustomRedactedKeywords(
                    context,
                    SafetyGuard.parseCommaSeparated(redactedKeywordsInput)
                )
                MainActivity.updateVaultState(
                    documents = vaultDocuments,
                    status = "Privacy guardrails saved."
                )
            }
        )

        OfflineAiParserSection(
            expanded = offlineSectionExpanded,
            onToggleExpanded = { offlineSectionExpanded = !offlineSectionExpanded },
            selectedChoice = selectedOfflineModel,
            loadedChoice = loadedOfflineModel,
            useGpu = offlineUseGpu,
            downloadingChoice = downloadingOfflineModel,
            downloadProgress = offlineDownloadProgress,
            statusMessage = offlineStatus,
            refreshTick = offlineModelRefreshTick,
            onSelectChoice = { choice ->
                scope.launch {
                    OfflineLlmManager.setSelectedChoice(context, choice)
                }
            },
            onToggleGpu = { enabled ->
                scope.launch {
                    OfflineLlmManager.setGpuEnabled(context, enabled)
                }
            },
            onDownloadModel = { choice ->
                scope.launch {
                    OfflineLlmManager.downloadModel(context, choice)
                    offlineModelRefreshTick++
                }
            },
            onCancelDownload = {
                OfflineLlmManager.cancelDownload()
            },
            onImportModel = { choice ->
                pendingImportModelChoice = choice
                offlineModelPickerLauncher.launch(arrayOf("*/*"))
            },
            onDeleteModel = { choice ->
                scope.launch {
                    OfflineLlmManager.deleteModel(context, choice)
                    offlineModelRefreshTick++
                }
            }
        )

        HorizontalDivider()

        OutlinedButton(
            onClick = {
                isParsing = true
                scope.launch {
                    try {
                        for (secondsLeft in 3 downTo 1) {
                            parseStatus = "Capturing screen in ${secondsLeft}s..."
                            delay(1000L)
                        }
                        val service = AgentAccessibilityService.instance
                        if (service == null) {
                            parseStatus = "Accessibility Service is not running."
                            Log.w(TAG, "Test Parse skipped: service is null")
                        } else {
                            val json = withContext(Dispatchers.Default) {
                                service.captureScreenJson()
                            }
                            Log.d(TAG, "Parsed UI JSON:\n$json")
                            parseStatus = "Logged ${json.length} chars to Logcat (tag: $TAG)."
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Test Parse failed", e)
                        parseStatus = "Test Parse failed: ${e.message ?: "unknown error"}"
                    } finally {
                        isParsing = false
                    }
                }
            },
            enabled = !isParsing && !agentState.isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = if (isParsing) "Waiting 3s..." else "Test Parse (3s delay)")
        }

        OutlinedButton(
            onClick = {
                scope.launch {
                    val resultMsg = withContext(Dispatchers.IO) {
                        shareDebugLogs(context)
                    }
                    parseStatus = resultMsg
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "Share Debug Logs")
        }

        if (parseStatus.isNotEmpty()) {
            Text(
                text = parseStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showAddRoutineDialog) {
        AddRoutineDialog(
            onDismiss = { showAddRoutineDialog = false },
            onSave = { trigger, commands ->
                showAddRoutineDialog = false
                scope.launch(Dispatchers.IO) {
                    RoutineManager.saveRoutine(context, trigger, commands)
                }
            }
        )
    }
}

@Composable
private fun MemoryAndShortcutsSection(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    skills: List<LearnedSkill>,
    showSkills: Boolean,
    onToggleShowSkills: () -> Unit,
    onDeleteSkill: (String) -> Unit,
    memories: Map<String, String>,
    onDeleteMemory: (String) -> Unit,
    routines: List<CustomRoutine>,
    onOpenAddRoutine: () -> Unit,
    onDeleteRoutine: (String) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Memory & Shortcuts",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${skills.size} skills • ${memories.size} memories • ${routines.size} routines",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onToggleExpanded) {
                    Text(text = if (expanded) "Hide" else "Show")
                }
            }

            if (expanded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Learned Skills (${skills.size})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    TextButton(
                        onClick = onToggleShowSkills,
                        enabled = skills.isNotEmpty()
                    ) {
                        Text(text = if (showSkills) "Hide Skills" else "View Skills")
                    }
                }

                if (showSkills) {
                    skills.forEach { skill ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = skill.pattern,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "${skill.steps.size} steps • used ${skill.useCount}x",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onDeleteSkill(skill.id) }) {
                                Text(text = "Delete")
                            }
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = "Personal Memories (${memories.size})",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                if (memories.isEmpty()) {
                    Text(
                        text = "Say \"remember that mom is Maa\" to teach an alias.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    memories.entries.forEach { (key, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "$key → $value",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { onDeleteMemory(key) }) {
                                Text(text = "Delete")
                            }
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Offline Routines (${routines.size})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    OutlinedButton(onClick = onOpenAddRoutine) {
                        Text(text = "Add Routine")
                    }
                }

                routines.forEach { routine ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "\"${routine.triggerPhrase}\"",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = routine.commands.joinToString(", "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { onDeleteRoutine(routine.triggerPhrase) }) {
                            Text(text = "Delete")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DocumentVaultAndPrivacySection(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    documents: List<VaultDocument>,
    vaultStatus: String,
    onAddDocument: () -> Unit,
    onDeleteDocument: (String) -> Unit,
    excludedFoldersText: String,
    onExcludedFoldersChange: (String) -> Unit,
    redactedKeywordsText: String,
    onRedactedKeywordsChange: (String) -> Unit,
    onSavePrivacyRules: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Document Vault & Privacy Guardrails",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${documents.size} saved docs",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onToggleExpanded) {
                    Text(if (expanded) "Hide" else "Manage")
                }
            }

            if (expanded) {
                Button(
                    onClick = onAddDocument,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Add Document (PDF / Image / Text)")
                }

                if (vaultStatus.isNotBlank()) {
                    Text(
                        text = vaultStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                if (documents.isEmpty()) {
                    Text(
                        text = "No documents saved yet. Tap Add Document or Share any PDF, screenshot, or text to Jarvis.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    documents.forEach { doc ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = doc.title,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "${doc.sourceType.uppercase()} - ${doc.chunks.size} chunks",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onDeleteDocument(doc.id) }) {
                                Text("Delete")
                            }
                        }
                    }
                }

                HorizontalDivider()

                OutlinedTextField(
                    value = excludedFoldersText,
                    onValueChange = onExcludedFoldersChange,
                    label = { Text("Excluded Folders (comma-separated)") },
                    placeholder = { Text("Private, Banking, Passwords, Secret") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = redactedKeywordsText,
                    onValueChange = onRedactedKeywordsChange,
                    label = { Text("Custom Redacted Keywords (comma-separated)") },
                    placeholder = { Text("account number, secretCode") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    onClick = onSavePrivacyRules,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Privacy Rules")
                }
            }
        }
    }
}

@Composable
private fun OfflineAiParserSection(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    selectedChoice: OfflineModelChoice,
    loadedChoice: OfflineModelChoice,
    useGpu: Boolean,
    downloadingChoice: OfflineModelChoice?,
    downloadProgress: Int,
    statusMessage: String,
    refreshTick: Int,
    onSelectChoice: (OfflineModelChoice) -> Unit,
    onToggleGpu: (Boolean) -> Unit,
    onDownloadModel: (OfflineModelChoice) -> Unit,
    onCancelDownload: () -> Unit,
    onImportModel: (OfflineModelChoice) -> Unit,
    onDeleteModel: (OfflineModelChoice) -> Unit
) {
    val context = LocalContext.current

    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Offline AI Parser (LiteRT-LM)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = selectedChoice.displayName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onToggleExpanded) {
                    Text(if (expanded) "Hide" else "Configure")
                }
            }

            if (expanded) {
                OfflineModelChoice.entries.forEach { choice ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RadioButton(
                            selected = selectedChoice == choice,
                            onClick = { onSelectChoice(choice) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = choice.displayName,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (choice == OfflineModelChoice.NONE) {
                                Text(
                                    text = "Default — neither model loaded (0 MB RAM).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()

                listOf(OfflineModelChoice.QWEN_0_6B, OfflineModelChoice.GEMMA_4_E2B).forEach { choice ->
                    val isDownloaded = remember(choice, refreshTick, downloadingChoice) {
                        OfflineLlmManager.isModelDownloaded(context, choice)
                    }
                    val isLoaded = loadedChoice == choice
                    val isDownloading = downloadingChoice == choice
                    val statusLabel = when {
                        isLoaded -> "Loaded in RAM"
                        isDownloaded -> "Downloaded (${choice.approximateSizeLabel})"
                        else -> "Not downloaded"
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = choice.displayName,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Status: $statusLabel",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isLoaded || isDownloaded) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }

                        if (isDownloading) {
                            LinearProgressIndicator(
                                progress = { downloadProgress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Downloading: $downloadProgress%",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                TextButton(onClick = onCancelDownload) {
                                    Text("Cancel")
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { onDownloadModel(choice) },
                                    enabled = downloadingChoice == null,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (isDownloaded) "Re-download" else "Download")
                                }
                                OutlinedButton(
                                    onClick = { onImportModel(choice) },
                                    enabled = downloadingChoice == null,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Import .litertlm")
                                }
                                if (isDownloaded) {
                                    TextButton(onClick = { onDeleteModel(choice) }) {
                                        Text("Delete")
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Use GPU Acceleration (Experimental)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Defaults to CPU for maximum compatibility; falls back to CPU on GPU errors.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = useGpu,
                        onCheckedChange = onToggleGpu
                    )
                }

                if (statusMessage.isNotBlank()) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun AddRoutineDialog(
    onDismiss: () -> Unit,
    onSave: (trigger: String, commands: List<String>) -> Unit
) {
    var trigger by remember { mutableStateOf("") }
    var commandsInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Offline Routine") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = trigger,
                    onValueChange = { trigger = it },
                    label = { Text("Trigger Phrase") },
                    placeholder = { Text("good night") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = commandsInput,
                    onValueChange = { commandsInput = it },
                    label = { Text("Commands (comma-separated)") },
                    placeholder = { Text("mute, set alarm for 6:30 am") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedCommands = commandsInput.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (trigger.isNotBlank() && parsedCommands.isNotEmpty()) {
                        onSave(trigger.trim(), parsedCommands)
                    }
                },
                enabled = trigger.isNotBlank() && commandsInput.isNotBlank()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    val containerColor = if (granted) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (granted) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (granted) "Granted" else "Missing",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            if (!granted) {
                OutlinedButton(onClick = onAction) {
                    Text(text = actionLabel)
                }
            }
        }
    }
}

private fun hasPermission(context: Context, permission: String): Boolean {
    return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

private fun hasPostNotificationsPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        return true
    }
    return hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)
}

private fun openAccessibilitySettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to open Accessibility Settings", e)
    }
}

private fun openOverlaySettings(context: Context) {
    try {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to open Overlay Settings", e)
    }
}

private fun openNotificationListenerSettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to open Notification Listener Settings", e)
    }
}

private fun shareDebugLogs(context: Context): String {
    return try {
        val logFile = FileLogger.getShareableLogFile(context)
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, logFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Jarvis Debug Logs")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Share Debug Logs").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        "Opened share sheet for ${logFile.name}."
    } catch (e: Exception) {
        FileLogger.e(TAG, "Failed to share debug logs", e)
        "Could not share debug logs: ${e.message ?: "unknown error"}"
    }
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    if (AgentAccessibilityService.instance != null) {
        return true
    }
    return try {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val enabledServices = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        val expectedClass = AgentAccessibilityService::class.java.name
        enabledServices.any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo
            serviceInfo?.packageName == context.packageName && serviceInfo.name == expectedClass
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to check Accessibility Service status", e)
        false
    }
}

private const val TAG = "VoiceAgent"
private const val PREFS_NAME = "voice_agent_prefs"
private const val KEY_API_KEY = "gemini_api_key"
private const val KEY_GROQ_API_KEY = "groq_api_key"
private const val KEY_SHOW_FLOATING_ICON = "show_floating_icon"
private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
private const val KEY_CUSTOM_WAKE_WORD = "custom_wake_word"
private const val KEY_FAST_CLOUD_STT = "fast_cloud_stt_enabled"
private const val KEY_BRAIN_MODE = "brain_mode"
private const val BRAIN_MODE_ACCURATE = "accurate"
private const val BRAIN_MODE_ULTRA_FAST = "ultra_fast"
private const val DEFAULT_WAKE_WORD = "hey nova"
