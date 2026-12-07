package com.voiceagent.app.brain

import android.content.Context
import android.content.Intent
import android.util.Log
import com.voiceagent.app.accessibility.AgentAccessibilityService
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.utils.FileLogger
import kotlinx.coroutines.delay

/**
 * Outcome of executing an atomic multi-step helper skill (0 cloud calls for happy path).
 */
data class SkillResult(
    val success: Boolean,
    val message: String,
    val needsMiniLoop: Boolean = false,
    val pendingSendNodeId: Int? = null,
    val miniLoopGoal: String = ""
)

/**
 * High-precision deterministic skills for common multi-app workflows (zero gallery hunting).
 */
object AtomicSkills {

    private const val TAG = "VoiceAgent"
    private const val WHATSAPP_PACKAGE = "com.whatsapp"
    private const val PICKER_LAUNCH_SETTLE_MS = 1000L
    private const val SEARCH_EXPAND_SETTLE_MS = 450L
    private const val SEARCH_RESULTS_SETTLE_MS = 700L
    private const val PREVIEW_SCREEN_SETTLE_MS = 700L

    /**
     * Captures a live screenshot URI via [AgentAccessibilityService.captureScreenshotUri] and shares it
     * directly to [contactName] via [appName] (`Intent.ACTION_SEND` + exact contact verification).
     */
    suspend fun takeScreenshotAndShare(
        context: Context,
        contactName: String,
        appName: String = "WhatsApp",
        originalCommand: String = ""
    ): SkillResult {
        val service = AgentAccessibilityService.instance
            ?: return SkillResult(false, "Accessibility Service is disabled.")
        val cleanContact = contactName.trim()
        if (cleanContact.isEmpty()) {
            return SkillResult(false, "Missing contact name to share screenshot with.")
        }

        if (service.isBlockedScreen()) {
            return SkillResult(false, "Paused for privacy on this banking or password screen.")
        }

        val targetApp = appName.trim().ifEmpty { "WhatsApp" }
        when (val captureOutcome = service.captureScreenshotForShare(context)) {
            is AgentAccessibilityService.ScreenshotCaptureOutcome.Blocked -> {
                return SkillResult(false, "Paused for privacy on this banking or password screen.")
            }
            is AgentAccessibilityService.ScreenshotCaptureOutcome.Failed -> {
                return SkillResult(false, "Could not capture screenshot.")
            }
            is AgentAccessibilityService.ScreenshotCaptureOutcome.SystemShareOverlayClicked -> {
                FileLogger.i(TAG, "AtomicSkills: using system screenshot Share sheet fallback for '$cleanContact' via $targetApp")
                delay(PICKER_LAUNCH_SETTLE_MS)
                service.invalidateUiCache()
                val appTapped = service.executeAction {
                    findAndTapVerified(targetApp, exactWord = true, actionReason = "Choose $targetApp in Sharesheet")
                }
                if (!appTapped) {
                    return SkillResult(
                        success = false,
                        message = "Opened screenshot share sheet; continuing via mini-loop.",
                        needsMiniLoop = true,
                        miniLoopGoal = "Choose $targetApp, select '$cleanContact', and tap Send to share the screenshot."
                    )
                }
                delay(PICKER_LAUNCH_SETTLE_MS)
                service.invalidateUiCache()
            }
            is AgentAccessibilityService.ScreenshotCaptureOutcome.UriReady -> {
                val uri = captureOutcome.uri
                val targetPackage = if (targetApp.equals("WhatsApp", ignoreCase = true)) {
                    service.actionExecutor.findPackageNameForApp("WhatsApp") ?: WHATSAPP_PACKAGE
                } else {
                    service.actionExecutor.findPackageNameForApp(targetApp)
                }

                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (!targetPackage.isNullOrBlank()) {
                        setPackage(targetPackage)
                    }
                }

                val launched = try {
                    context.applicationContext.startActivity(shareIntent)
                    FileLogger.i(TAG, "AtomicSkills: launched ACTION_SEND to package=$targetPackage for '$cleanContact'")
                    true
                } catch (e: Exception) {
                    FileLogger.w(TAG, "Targeted ACTION_SEND ($targetPackage) failed: ${e.message}; retrying chooser")
                    try {
                        val fallback = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.applicationContext.startActivity(
                            Intent.createChooser(fallback, "Share screenshot").apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                        true
                    } catch (e2: Exception) {
                        Log.e(TAG, "Failed launching ACTION_SEND chooser", e2)
                        false
                    }
                }

                if (!launched) {
                    return SkillResult(false, "Could not open $targetApp to share screenshot.")
                }

                delay(PICKER_LAUNCH_SETTLE_MS)
                service.invalidateUiCache()
            }
        }

        // Step 5: Select exact contact (direct first, else Search & Select verified)
        var contactTapped = service.executeAction {
            findAndTapVerified(cleanContact, exactWord = true, actionReason = "Select contact $cleanContact")
        }
        if (!contactTapped) {
            contactTapped = searchAndSelectVerified(service, cleanContact)
        }

        if (!contactTapped) {
            return SkillResult(
                success = false,
                message = "Could not locate '$cleanContact' directly in $targetApp; continuing via mini-loop.",
                needsMiniLoop = true,
                miniLoopGoal = "Select '$cleanContact' in $targetApp and tap Send to share the screenshot."
            )
        }

        delay(PREVIEW_SCREEN_SETTLE_MS)
        service.invalidateUiCache()

        // Handle intermediate "Next" / "Forward" confirm button in pickers like WhatsApp multi-select
        var sendNodeId = service.actionExecutor.findNodeIdByLabel("Send")
        if (sendNodeId == null) {
            val nextId = service.actionExecutor.findNodeIdByLabel("Next")
                ?: service.actionExecutor.findNodeIdByLabel("Forward")
            if (nextId != null && service.executeAction { clickById(nextId, "Next", "Proceed to Send screen") }) {
                delay(PREVIEW_SCREEN_SETTLE_MS)
                service.invalidateUiCache()
                sendNodeId = service.actionExecutor.findNodeIdByLabel("Send")
            }
        }

        if (sendNodeId == null) {
            return SkillResult(
                success = false,
                message = "Selected $cleanContact; handing off remaining tap to mini-loop.",
                needsMiniLoop = true,
                miniLoopGoal = "Tap Send to share the screenshot with $cleanContact."
            )
        }

        val guardrailMode = SafetyGuard.getGuardrailModeEnum(service)
        val cmdForGuard = originalCommand.ifBlank { "take screenshot and share it to $cleanContact" }
        if (SafetyGuard.shouldConfirmAction("Send", cmdForGuard, guardrailMode)) {
            return SkillResult(
                success = false,
                message = "Should I tap Send?",
                pendingSendNodeId = sendNodeId
            )
        }

        val sent = service.executeAction {
            clickById(sendNodeId, "Send", "Send screenshot to $cleanContact")
        }
        return if (sent) {
            service.invalidateUiCache()
            SkillResult(true, "Captured screenshot and shared with $cleanContact.")
        } else {
            SkillResult(
                success = false,
                message = "Could not tap Send directly; handing off to mini-loop.",
                needsMiniLoop = true,
                miniLoopGoal = "Tap Send to finish sharing screenshot with $cleanContact."
            )
        }
    }

    private suspend fun searchAndSelectVerified(
        service: AgentAccessibilityService,
        contactName: String
    ): Boolean {
        var inputId = service.actionExecutor.findInputNodeIdByLabel("Search")
        if (inputId == null) {
            val searchBtnId = service.actionExecutor.findNodeIdByLabel("Search") ?: return false
            val openedSearch = service.executeAction {
                clickById(searchBtnId, "Search", "Search for $contactName")
            }
            if (!openedSearch) return false
            delay(SEARCH_EXPAND_SETTLE_MS)
            service.invalidateUiCache()
            inputId = service.actionExecutor.findInputNodeIdByLabel("Search") ?: return false
        }

        val typed = try {
            service.actionExecutor.typeTextWithRecovery(inputId, contactName)
        } catch (e: Exception) {
            Log.e(TAG, "AtomicSkills typeTextWithRecovery failed", e)
            false
        }
        if (!typed) return false
        delay(SEARCH_RESULTS_SETTLE_MS)
        service.invalidateUiCache()

        return service.executeAction {
            findAndTapVerified(contactName, exactWord = true, actionReason = "Select contact $contactName")
        }
    }
}
