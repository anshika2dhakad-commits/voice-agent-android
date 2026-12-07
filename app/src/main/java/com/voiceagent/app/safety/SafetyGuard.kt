package com.voiceagent.app.safety

import android.content.Context
import android.util.Log

/**
 * Guardrail confirmation strictness levels.
 */
enum class GuardrailMode {
    BALANCED,
    STRICT
}

/**
 * Privacy and high-stakes action guardrails for Phase 4 and Phase 10.
 */
object SafetyGuard {

    private const val TAG = "VoiceAgent"
    private const val PREFS_NAME = "voice_agent_prefs"
    private const val KEY_GUARDRAIL_MODE = "guardrail_mode"
    private const val KEY_EXCLUDED_FOLDERS = "privacy_excluded_folders"
    private const val KEY_REDACTED_KEYWORDS = "privacy_redacted_keywords"

    const val GUARDRAIL_BALANCED = "balanced"
    const val GUARDRAIL_STRICT = "strict"

    val DEFAULT_EXCLUDED_FOLDERS: List<String> = listOf(
        "Private",
        "Banking",
        "Passwords",
        "Secret"
    )

    @Volatile
    private var cachedGuardrailMode: String = GUARDRAIL_BALANCED

    @Volatile
    private var cachedExcludedFolders: List<String> = DEFAULT_EXCLUDED_FOLDERS

    @Volatile
    private var cachedCustomKeywords: List<String> = emptyList()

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
        "post",
        "submit",
        "transfer",
        "upi",
        "uninstall",
        "reset",
        "format",
        "checkout"
    )

    private val SENSITIVE_REGEX: Regex = Regex(
        "\\b(?:${SENSITIVE_KEYWORDS.joinToString("|") { Regex.escape(it) }})\\b",
        RegexOption.IGNORE_CASE
    )

    private val ALWAYS_CONFIRM_REGEX: Regex = Regex(
        "\\b(?:pay|paise\\s*bhej\\w*|rupaye?\\s*bhej\\w*|transfer|upi|uninstall|reset|format|place\\s+order|checkout)\\b|पैसे\\s*भेज\\S*|यूपीआई|अनइंस्टॉल|रीसेट",
        RegexOption.IGNORE_CASE
    )

    private val SOFT_SENSITIVE_VERB_REGEX: Regex = Regex(
        "\\b(send|delete|save|post|submit|remove|confirm)\\b",
        RegexOption.IGNORE_CASE
    )

    private val POLITE_CMD_PREFIX_REGEX: Regex = Regex(
        "^(?:(?:hey|ok)\\s+jarvis|jarvis|please|can\\s+you|could\\s+you|just)\\b[,:\\s]*",
        RegexOption.IGNORE_CASE
    )

    private val IMMEDIATE_TAP_ACTION_REGEX: Regex = Regex(
        "^(?:click|tap|press|hit)(?:\\s+on)?\\s+(?:the\\s+)?(.+?)(?:\\s+button)?$",
        RegexOption.IGNORE_CASE
    )

    private val IMMEDIATE_DIRECT_ACTION_REGEX: Regex = Regex(
        "^(send|delete|save|remove|confirm)(?:\\s+(?:it|this|that|now|for\\s+everyone|message|note|chat|photo|image|file|button))?$",
        RegexOption.IGNORE_CASE
    )

    // OTP / Verification code / PIN followed by digits: e.g. "OTP is 482910", "PIN: 1234"
    private val OTP_AFTER_LABEL_REGEX: Regex = Regex(
        "(\\b(?:otp|one[-\\s]?time\\s+pass(?:word|code)|verification\\s+code|security\\s+code|auth(?:entication)?\\s+code|passcode|m?pin|upi\\s+pin|secret\\s+code|login\\s+code)\\b(?:\\s+(?:is|number|no\\.?|code))?\\s*(?:[:=#\\-])?\\s*)(\\d{4,6})\\b",
        RegexOption.IGNORE_CASE
    )

    // Digits followed by OTP/verification phrasing: e.g. "482910 is your OTP"
    private val OTP_BEFORE_LABEL_REGEX: Regex = Regex(
        "\\b(\\d{4,6})(\\s+(?:is\\s+(?:your|the)|for\\s+(?:your|the)|-)\\s+(?:otp|one[-\\s]?time\\s+pass(?:word|code)|verification\\s+code|security\\s+code|passcode|m?pin)\\b)",
        RegexOption.IGNORE_CASE
    )

    // Indian Aadhaar number: 12 digits optionally grouped 4-4-4 by spaces or hyphens
    private val AADHAAR_REGEX: Regex = Regex(
        "\\b\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}\\b"
    )

    // Indian PAN card: 5 letters + 4 digits + 1 letter
    private val PAN_REGEX: Regex = Regex(
        "\\b[A-Za-z]{5}\\d{4}[A-Za-z]\\b"
    )

    // Payment card numbers (13-19 digits, plain or grouped by space/hyphen)
    private val CARD_NUMBER_REGEX: Regex = Regex(
        "\\b(?:\\d{4}[\\s-]?){3}\\d{1,7}\\b"
    )

    // CVV / CVC codes
    private val CVV_REGEX: Regex = Regex(
        "(\\b(?:cvv|cvc|cid)\\b(?:\\s*(?:is|code|no\\.?|number|:|=|#|-))?\\s*)(\\d{3,4})\\b",
        RegexOption.IGNORE_CASE
    )

    // Password / secret values following explicit assignment labels
    private val PASSWORD_VALUE_REGEX: Regex = Regex(
        "(\\b(?:password|passwd|pwd|secret\\s*key|api\\s*key|access\\s*token|pin\\s*number)\\b\\s*(?:is|:|=)\\s*)([^\\s,;\\]\\)\"']+)",
        RegexOption.IGNORE_CASE
    )

    // Gemini API keys (AIza...) and Groq API keys (gsk_...)
    private val GEMINI_API_KEY_REGEX: Regex = Regex("AIza[0-9A-Za-z\\-_]{25,}")
    private val GROQ_API_KEY_REGEX: Regex = Regex("gsk_[0-9A-Za-z]{20,}")

    /**
     * Loads saved excluded folders and custom redacted keywords into memory.
     */
    fun init(context: Context) {
        getGuardrailMode(context)
        getExcludedFolders(context)
        getCustomRedactedKeywords(context)
    }

    /**
     * Returns configured guardrail mode (`balanced` by default or `strict`).
     */
    fun getGuardrailMode(context: Context?): String {
        if (context == null) return cachedGuardrailMode
        return try {
            val saved = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GUARDRAIL_MODE, GUARDRAIL_BALANCED)
                .orEmpty()
                .trim()
                .lowercase()
            val normalized = if (saved == GUARDRAIL_STRICT) GUARDRAIL_STRICT else GUARDRAIL_BALANCED
            cachedGuardrailMode = normalized
            normalized
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read guardrail mode: ${e.message}")
            cachedGuardrailMode
        }
    }

    /**
     * Saves user-selected guardrail mode (`balanced` or `strict`).
     */
    fun setGuardrailMode(context: Context, mode: String) {
        val normalized = if (mode.trim().lowercase() == GUARDRAIL_STRICT) {
            GUARDRAIL_STRICT
        } else {
            GUARDRAIL_BALANCED
        }
        cachedGuardrailMode = normalized
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_GUARDRAIL_MODE, normalized)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save guardrail mode", e)
        }
    }

    /**
     * Returns configured guardrail mode enum ([GuardrailMode.BALANCED] by default).
     */
    fun getGuardrailModeEnum(context: Context?): GuardrailMode {
        return if (getGuardrailMode(context) == GUARDRAIL_STRICT) {
            GuardrailMode.STRICT
        } else {
            GuardrailMode.BALANCED
        }
    }

    /**
     * Returns true when confirmation should pause execution for [actionLabel] under [mode].
     */
    fun shouldConfirmAction(
        actionLabel: String,
        userCommand: String,
        mode: GuardrailMode
    ): Boolean {
        val cleanLabel = actionLabel.trim()
        if (cleanLabel.isEmpty() || !isSensitiveAction(cleanLabel)) {
            return false
        }
        if (ALWAYS_CONFIRM_REGEX.containsMatchIn(cleanLabel) ||
            ALWAYS_CONFIRM_REGEX.containsMatchIn(userCommand)
        ) {
            return true
        }
        if (mode == GuardrailMode.STRICT) {
            return true
        }
        return !isBalancedExplicitAuthorization(cleanLabel, userCommand)
    }

    /**
     * Returns true when confirmation should pause execution for [buttonLabel] under configured [mode].
     */
    fun shouldConfirmSensitiveAction(
        buttonLabel: String?,
        userCommand: String?,
        context: Context? = null,
        mode: String = getGuardrailMode(context)
    ): Boolean {
        val enumMode = if (mode.trim().lowercase() == GUARDRAIL_STRICT) {
            GuardrailMode.STRICT
        } else {
            GuardrailMode.BALANCED
        }
        return shouldConfirmAction(
            actionLabel = buttonLabel.orEmpty(),
            userCommand = userCommand.orEmpty(),
            mode = enumMode
        )
    }

    private fun isBalancedExplicitAuthorization(actionLabel: String, userCommand: String): Boolean {
        val normalizedCmd = userCommand.trim()
            .lowercase()
            .replace(Regex("[.,?!'\":;।]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalizedCmd.isEmpty()) {
            return false
        }

        val labelVerbs = SOFT_SENSITIVE_VERB_REGEX.findAll(actionLabel)
            .map { it.groupValues[1].lowercase() }
            .toSet()
        if (labelVerbs.isEmpty()) {
            return false
        }

        if ("send" in labelVerbs) {
            val authorizedSend = Regex("\\b(?:send|share|bhejo|bhej)\\b").containsMatchIn(normalizedCmd) ||
                SEND_AUTH_TOKENS.any { token -> normalizedCmd.contains(token) }
            if (authorizedSend) return true
        }

        if ("delete" in labelVerbs) {
            val authorizedDelete = DELETE_AUTH_PHRASES.any { phrase ->
                normalizedCmd.contains(phrase)
            }
            if (authorizedDelete) return true
        }

        if ("save" in labelVerbs) {
            val authorizedSave = SAVE_AUTH_PHRASES.any { phrase ->
                normalizedCmd.contains(phrase)
            }
            if (authorizedSave) return true
        }

        var cleanCmd = normalizedCmd
        repeat(2) {
            cleanCmd = POLITE_CMD_PREFIX_REGEX.replaceFirst(cleanCmd, "").trim()
        }
        val tapMatch = IMMEDIATE_TAP_ACTION_REGEX.matchEntire(cleanCmd)
        if (tapMatch != null) {
            val targetPhrase = tapMatch.groupValues[1]
            val cmdVerbs = SOFT_SENSITIVE_VERB_REGEX.findAll(targetPhrase)
                .map { it.groupValues[1].lowercase() }
                .toSet()
            return cmdVerbs.any { it in labelVerbs }
        }
        val directMatch = IMMEDIATE_DIRECT_ACTION_REGEX.matchEntire(cleanCmd)
        return directMatch != null && directMatch.groupValues[1].lowercase() in labelVerbs
    }

    private val SEND_AUTH_TOKENS = listOf(
        "send it",
        "yes send",
        "click send",
        "tap send",
        "click on send",
        "tap on send",
        "share it",
        "share ",
        "message ",
        "bhejo",
        "bhej do",
        "send karo",
        "share karo",
        "भेजो",
        "भेज दो"
    )

    private val DELETE_AUTH_PHRASES = listOf(
        "delete it",
        "delete for everyone",
        "click delete",
        "tap delete",
        "click on delete",
        "tap on delete",
        "delete karo",
        "hata do",
        "mita do",
        "डिलीट करो",
        "हटा दो"
    )

    private val SAVE_AUTH_PHRASES = listOf(
        "save it",
        "click save",
        "tap save",
        "click on save",
        "tap on save",
        "save karo",
        "सेव करो"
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

    /**
     * Returns configured excluded folder names (or [DEFAULT_EXCLUDED_FOLDERS] if unset).
     */
    fun getExcludedFolders(context: Context?): List<String> {
        if (context == null) return cachedExcludedFolders
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_EXCLUDED_FOLDERS)) {
                cachedExcludedFolders = DEFAULT_EXCLUDED_FOLDERS
                return DEFAULT_EXCLUDED_FOLDERS
            }
            val parsed = parseCommaSeparated(prefs.getString(KEY_EXCLUDED_FOLDERS, null))
            cachedExcludedFolders = parsed
            parsed
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read excluded folders: ${e.message}")
            cachedExcludedFolders
        }
    }

    /**
     * Saves user-configured excluded folder names.
     */
    fun setExcludedFolders(context: Context, folders: List<String>) {
        val cleaned = folders.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        cachedExcludedFolders = cleaned
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_EXCLUDED_FOLDERS, cleaned.joinToString(", "))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save excluded folders", e)
        }
    }

    /**
     * Returns configured custom redacted keywords.
     */
    fun getCustomRedactedKeywords(context: Context?): List<String> {
        if (context == null) return cachedCustomKeywords
        return try {
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_REDACTED_KEYWORDS, null)
            val parsed = parseCommaSeparated(raw)
            cachedCustomKeywords = parsed
            parsed
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read custom redacted keywords: ${e.message}")
            cachedCustomKeywords
        }
    }

    /**
     * Saves custom redacted keywords for privacy scrubbing before cloud LLM calls.
     */
    fun setCustomRedactedKeywords(context: Context, keywords: List<String>) {
        val cleaned = keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        cachedCustomKeywords = cleaned
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_REDACTED_KEYWORDS, cleaned.joinToString(", "))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save custom redacted keywords", e)
        }
    }

    /**
     * Returns true if [pathOrName] contains any folder segment listed in [excludedFolders].
     */
    fun isExcludedPath(
        pathOrName: String?,
        excludedFolders: List<String> = cachedExcludedFolders
    ): Boolean {
        if (pathOrName.isNullOrBlank() || excludedFolders.isEmpty()) {
            return false
        }
        val segments = pathOrName
            .split('/', '\\', ':')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false

        for (folder in excludedFolders) {
            val normalizedFolder = folder.trim().lowercase()
            if (normalizedFolder.isEmpty()) continue
            if (segments.any { seg -> seg == normalizedFolder || seg.contains("/$normalizedFolder/") }) {
                return true
            }
        }
        return false
    }

    /**
     * Masks OTPs, PINs, Aadhaar, PAN, CVV/card numbers, inline passwords, and custom keywords
     * with `[REDACTED]` before any text is transmitted to a cloud model.
     */
    fun redactSensitiveText(
        input: String,
        context: Context? = null,
        customKeywords: List<String>? = null
    ): String {
        if (input.isEmpty()) return input

        var result = input
        result = OTP_AFTER_LABEL_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        result = OTP_BEFORE_LABEL_REGEX.replace(result) { match ->
            "[REDACTED]${match.groupValues[2]}"
        }
        result = PASSWORD_VALUE_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        result = CVV_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        result = CARD_NUMBER_REGEX.replace(result, "[REDACTED]")
        result = AADHAAR_REGEX.replace(result, "[REDACTED]")
        result = PAN_REGEX.replace(result, "[REDACTED]")
        result = GEMINI_API_KEY_REGEX.replace(result, "[REDACTED]")
        result = GROQ_API_KEY_REGEX.replace(result, "[REDACTED]")

        val keywords = customKeywords ?: getCustomRedactedKeywords(context)
        for (keyword in keywords) {
            val trimmed = keyword.trim()
            if (trimmed.length < 2) continue
            val escaped = Regex.escape(trimmed)
            val pattern = if (trimmed.all { it.isLetterOrDigit() || it == '_' }) {
                Regex("\\b$escaped\\b", RegexOption.IGNORE_CASE)
            } else {
                Regex(escaped, RegexOption.IGNORE_CASE)
            }
            result = pattern.replace(result, "[REDACTED]")
        }
        return result
    }

    fun parseCommaSeparated(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
