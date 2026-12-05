package com.voiceagent.app.safety

/**
 * Privacy and high-stakes action guardrails for Phase 4.
 */
object SafetyGuard {

    private val BLOCKED_PACKAGES: Set<String> = setOf(
        // UPI & Banking
        "com.google.android.apps.nbu.paisa.user",
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.sbi.lotusintouch",
        "com.csam.icici.bank.imobile",
        "com.snapwork.hdfc",
        "com.axis.mobile",
        // Password Managers
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "keepass2android.keepass2android"
    )

    private val SENSITIVE_KEYWORDS: List<String> = listOf(
        "place order",
        "pay",
        "send",
        "delete",
        "remove",
        "confirm",
        "save",
        "transfer",
        "uninstall",
        "checkout"
    )

    private val SENSITIVE_REGEX: Regex = Regex(
        "\\b(?:${SENSITIVE_KEYWORDS.joinToString("|") { Regex.escape(it) }})\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns true when [packageName] belongs to a sensitive banking, UPI, or password app.
     */
    fun isBlockedPackage(packageName: String?): Boolean {
        val normalized = packageName?.trim()?.lowercase() ?: return false
        return normalized in BLOCKED_PACKAGES
    }

    /**
     * Returns true when [buttonLabel] contains a high-stakes action keyword.
     */
    fun isSensitiveAction(buttonLabel: String?): Boolean {
        if (buttonLabel.isNullOrBlank()) {
            return false
        }
        return SENSITIVE_REGEX.containsMatchIn(buttonLabel.trim())
    }
}
