package com.voiceagent.app.safety

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGuardTest {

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
}
