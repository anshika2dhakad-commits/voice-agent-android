package com.voiceagent.app.notifications

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import com.voiceagent.app.safety.SafetyGuard

/**
 * 0-API local notification reader backed by Android [NotificationListenerService].
 * Filters ongoing system alerts, blocked banking/UPI apps, and redacts OTP/PIN/CVV messages.
 */
class AgentNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "AgentNotificationListener connected")
    }

    override fun onListenerDisconnected() {
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "AgentNotificationListener disconnected")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Returns up to [maxCount] sanitized active notification summaries formatted as
     * `"<AppName>: <Title> — <Text>"` (max 100 chars each).
     */
    fun getReadableNotifications(maxCount: Int = 5): List<String> {
        val rawList = try {
            activeNotifications?.toList().orEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read activeNotifications", e)
            return emptyList()
        }

        val ownPackage = packageName
        val results = mutableListOf<String>()
        val sorted = rawList.sortedByDescending { it.postTime }

        for (sbn in sorted) {
            if (results.size >= maxCount) break
            val pkg = sbn.packageName.orEmpty()
            if (pkg.isEmpty() || pkg == ownPackage) continue
            if (pkg == SYSTEM_UI_PACKAGE || pkg == ANDROID_SYSTEM_PACKAGE) continue
            if (SafetyGuard.isBlockedPackage(pkg)) continue

            val notification = sbn.notification ?: continue
            val flags = notification.flags
            if (sbn.isOngoing ||
                (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (flags and Notification.FLAG_GROUP_SUMMARY) != 0
            ) {
                continue
            }

            val extras = notification.extras ?: continue
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
            val body = bigText.ifEmpty {
                extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            }
            if (title.isEmpty() && body.isEmpty()) continue

            val appName = resolveAppLabel(pkg)
            val combinedRaw = "$title $body"
            val formatted = if (containsSensitiveCode(combinedRaw)) {
                "$appName: Sensitive OTP/verification code hidden for privacy"
            } else {
                formatEntry(appName = appName, title = title, body = body)
            }
            results.add(formatted.take(MAX_ENTRY_CHARS))
        }

        return results
    }

    private fun resolveAppLabel(pkg: String): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(pkg, 0)
            }
            packageManager.getApplicationLabel(info)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: pkg.substringAfterLast('.')
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve label for $pkg: ${e.message}")
            pkg.substringAfterLast('.')
        }
    }

    private fun formatEntry(appName: String, title: String, body: String): String {
        val cleanTitle = title.replace(Regex("\\s+"), " ").trim()
        val cleanBody = body.replace(Regex("\\s+"), " ").trim()
        return when {
            cleanTitle.isNotEmpty() && cleanBody.isNotEmpty() -> "$appName: $cleanTitle — $cleanBody"
            cleanTitle.isNotEmpty() -> "$appName: $cleanTitle"
            else -> "$appName: $cleanBody"
        }
    }

    private fun containsSensitiveCode(text: String): Boolean {
        return OTP_PATTERN_REGEX.containsMatchIn(text)
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val MAX_ENTRY_CHARS = 100
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val ANDROID_SYSTEM_PACKAGE = "android"

        private val OTP_PATTERN_REGEX = Regex(
            "(?:\\b(?:otp|one[- ]time\\s+password|verification\\s+code|security\\s+code|cvv|mpin|upi\\s+pin)\\b|\\bpin\\s+(?:is|:)\\s*\\d{4,8}\\b)",
            RegexOption.IGNORE_CASE
        )

        @Volatile
        var instance: AgentNotificationListener? = null
            private set

        /**
         * Returns true when [AgentNotificationListener] is enabled in Android Notification Access settings
         * or currently connected.
         */
        fun isAccessEnabled(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val flatComponent = ComponentName(context, AgentNotificationListener::class.java)
                    .flattenToString()
                val enabledListeners = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ).orEmpty()
                enabledListeners.split(':').any { entry ->
                    entry.trim().equals(flatComponent, ignoreCase = true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to check Notification Access status: ${e.message}")
                false
            }
        }
    }
}
