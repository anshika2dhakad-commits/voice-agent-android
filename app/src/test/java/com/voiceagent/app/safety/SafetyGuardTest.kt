package com.voiceagent.app.safety

import com.voiceagent.app.utils.FileLogger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafetyGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun redactSensitiveText_masksOtpBeforeAndAfterLabel() {
        val msg1 = "Your verification code is 482910. Do not share OTP: 9123."
        val redacted1 = SafetyGuard.redactSensitiveText(msg1)
        assertFalse(redacted1.contains("482910"))
        assertFalse(redacted1.contains("9123"))
        assertTrue(redacted1.contains("[REDACTED]"))

        val msg2 = "739201 is your OTP for login"
        val redacted2 = SafetyGuard.redactSensitiveText(msg2)
        assertFalse(redacted2.contains("739201"))
        assertTrue(redacted2.contains("[REDACTED]"))
    }

    @Test
    fun redactSensitiveText_masksAadhaarPanAndCustomKeywords() {
        val raw = "Aadhaar 2345 6789 0123 and PAN ABCDE1234F for projectPhoenix and PIN: 4321"
        val redacted = SafetyGuard.redactSensitiveText(
            input = raw,
            customKeywords = listOf("projectPhoenix")
        )
        assertFalse(redacted.contains("2345"))
        assertFalse(redacted.contains("0123"))
        assertFalse(redacted.contains("ABCDE1234F"))
        assertFalse(redacted.contains("projectPhoenix"))
        assertFalse(redacted.contains("4321"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun isBlockedPackage_blocksBankingAndAllowsRegularApps() {
        assertTrue(SafetyGuard.isBlockedPackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(SafetyGuard.isBlockedPackage("com.phonepe.app"))
        assertTrue(SafetyGuard.isBlockedPackage("com.x8bit.bitwarden"))
        assertFalse(SafetyGuard.isBlockedPackage("com.whatsapp"))
    }

    @Test
    fun isExcludedPath_detectsExcludedFolders() {
        val excluded = listOf("Private", "Banking", "Passwords", "Secret")
        assertTrue(SafetyGuard.isExcludedPath("Documents/Private/tax_return.pdf", excluded))
        assertTrue(SafetyGuard.isExcludedPath("/storage/emulated/0/Banking/statement.pdf", excluded))
        assertFalse(SafetyGuard.isExcludedPath("Download/college_notes.pdf", excluded))
    }

    @Test
    fun balancedVsStrictGuardrail_behavesAsConfigured() {
        // High-risk actions always confirm in both BALANCED and STRICT modes
        assertTrue(SafetyGuard.shouldConfirmAction("Pay", "pay 500", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("Transfer", "transfer now", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("UPI", "tap upi", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("Uninstall", "click uninstall", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("Reset", "reset device", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("Format", "format card", GuardrailMode.BALANCED))

        // BALANCED bypasses confirmation when user explicitly authorizes the action
        assertFalse(SafetyGuard.shouldConfirmAction("Send", "yes send it", GuardrailMode.BALANCED))
        assertFalse(SafetyGuard.shouldConfirmAction("Send", "message hi to Anshika", GuardrailMode.BALANCED))
        assertFalse(SafetyGuard.shouldConfirmAction("Send", "click send", GuardrailMode.BALANCED))
        assertFalse(SafetyGuard.shouldConfirmAction("Delete", "delete it", GuardrailMode.BALANCED))
        assertFalse(
            SafetyGuard.shouldConfirmAction("Delete for everyone", "delete for everyone", GuardrailMode.BALANCED)
        )
        assertFalse(SafetyGuard.shouldConfirmAction("Save", "save it", GuardrailMode.BALANCED))

        // BALANCED still confirms when command did NOT explicitly authorize Send/Delete/Save
        assertTrue(SafetyGuard.shouldConfirmAction("Send", "open whatsapp and reply ok", GuardrailMode.BALANCED))
        assertTrue(SafetyGuard.shouldConfirmAction("Delete", "open photos and clean up", GuardrailMode.BALANCED))

        // STRICT always confirms even explicit commands
        assertTrue(SafetyGuard.shouldConfirmAction("Send", "yes send it", GuardrailMode.STRICT))
        assertTrue(SafetyGuard.shouldConfirmAction("Delete", "delete it", GuardrailMode.STRICT))
        assertTrue(SafetyGuard.shouldConfirmAction("Save", "save it", GuardrailMode.STRICT))
    }

    @Test
    fun fileLogger_redactsSensitiveText_andTrimsRollingCap() {
        val logFile = tempFolder.newFile("voice_agent_logs.txt")
        FileLogger.appendLineToFile(
            file = logFile,
            level = "I",
            tag = "VoiceAgent",
            message = "User OTP is 482910 and PAN ABCDE1234F",
            context = null,
            maxBytes = 200L,
            keepBytes = 100L
        )
        val contentAfterFirst = logFile.readText()
        assertFalse(contentAfterFirst.contains("482910"))
        assertFalse(contentAfterFirst.contains("ABCDE1234F"))
        assertTrue(contentAfterFirst.contains("[REDACTED]"))

        repeat(20) { idx ->
            FileLogger.appendLineToFile(
                file = logFile,
                level = "D",
                tag = "VoiceAgent",
                message = "Rolling test log entry number $idx with padding text",
                context = null,
                maxBytes = 2048L,
                keepBytes = 1024L
            )
        }
        assertTrue(logFile.length() <= 2048L)
    }

    @Test
    fun redactSensitiveText_masksGeminiAndGroqApiKeys() {
        val raw = "Gemini AIzaSyD8x9K2mPqR7tVwXyZ1234567890abcd and Groq gsk_1234567890abcdefABCDEF1234"
        val redacted = SafetyGuard.redactSensitiveText(raw)
        assertFalse(redacted.contains("AIzaSyD8x9K2"))
        assertFalse(redacted.contains("gsk_1234567890"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun shouldConfirmAction_allowsShareSendInBalancedModeAndConfirmsInStrictMode() {
        assertFalse(
            SafetyGuard.shouldConfirmAction(
                "Send",
                "take screenshot and share it to Anshika",
                GuardrailMode.BALANCED
            )
        )
        assertTrue(
            SafetyGuard.shouldConfirmAction(
                "Send",
                "take screenshot and share it to Anshika",
                GuardrailMode.STRICT
            )
        )
    }
}
