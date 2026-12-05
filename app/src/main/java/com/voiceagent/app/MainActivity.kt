package com.voiceagent.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.brain.AgentController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main setup and testing screen for Accessibility permissions and Phase 2 Gemini agent control.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    VoiceAgentScreen(agentController = sharedAgentController)
                }
            }
        }
    }

    companion object {
        private val sharedAgentController = AgentController()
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

    var isServiceEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    var apiKey by remember { mutableStateOf(prefs.getString(KEY_API_KEY, "").orEmpty()) }
    var showApiKey by remember { mutableStateOf(false) }
    var commandText by remember { mutableStateOf("") }
    var replyText by remember { mutableStateOf("") }

    var isParsing by remember { mutableStateOf(false) }
    var parseStatus by remember { mutableStateOf("") }

    val agentState by agentController.uiState.collectAsStateWithLifecycle()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isServiceEnabled = isAccessibilityServiceEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Voice Agent (Phase 2)",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold
        )

        AccessibilityStatusBadge(enabled = isServiceEnabled)

        OutlinedButton(
            onClick = { openAccessibilitySettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "Open Accessibility Settings")
        }

        HorizontalDivider()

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
            label = { Text("Test Command") },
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
                onClick = { agentController.start(apiKey = apiKey, goal = commandText) },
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

        if (parseStatus.isNotEmpty()) {
            Text(
                text = parseStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AccessibilityStatusBadge(enabled: Boolean) {
    val containerColor = if (enabled) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (enabled) {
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
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Accessibility Service",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (enabled) "Enabled" else "Disabled",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
        }
    }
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
