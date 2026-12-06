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
        // Pay and Uninstall always confirm in both modes
        assertTrue(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Pay",
                userCommand = "tap pay",
                mode = SafetyGuard.GUARDRAIL_BALANCED
            )
        )
        assertTrue(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Uninstall",
                userCommand = "click uninstall",
                mode = SafetyGuard.GUARDRAIL_BALANCED
            )
        )

        // Balanced skips redundant confirm when immediate spoken command explicitly named it
        assertFalse(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Send",
                userCommand = "click on send",
                mode = SafetyGuard.GUARDRAIL_BALANCED
            )
        )
        assertFalse(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Delete for everyone",
                userCommand = "delete for everyone",
                mode = SafetyGuard.GUARDRAIL_BALANCED
            )
        )
        // Balanced still confirms multi-step workflows
        assertTrue(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Send",
                userCommand = "send hi to Anshika on WhatsApp",
                mode = SafetyGuard.GUARDRAIL_BALANCED
            )
        )

        // Strict always confirms Send/Delete/Save
        assertTrue(
            SafetyGuard.shouldConfirmSensitiveAction(
                buttonLabel = "Send",
                userCommand = "click on send",
                mode = SafetyGuard.GUARDRAIL_STRICT
            )
        )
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
}
