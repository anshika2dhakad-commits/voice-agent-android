package com.voiceagent.app.brain

import android.content.Context
import android.util.Log
import com.voiceagent.app.BuildConfig
import com.voiceagent.app.utils.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result of a Gemini API generation request.
 */
sealed class GeminiResult {
    data class Success(val rawJson: String, val modelUsed: String) : GeminiResult()
    data class Error(val message: String) : GeminiResult()
}

/**
 * Lightweight OkHttp REST client for Gemini with multi-key rotation and per-(keyIndex, model) cooldowns.
 */
class GeminiClient(
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val requestExecutor: (suspend (apiKey: String, model: String, payloadJson: String) -> HttpAttempt)? = null
) {

    data class HttpAttempt(
        val code: Int,
        val body: String,
        val exception: Exception? = null
    )

    private val instanceCooldownUntilMs = ConcurrentHashMap<Pair<Int, String>, Long>()
    private val instanceInvalidKeys = Collections.synchronizedSet(mutableSetOf<Int>())

    suspend fun generateAction(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        models: List<String> = DEFAULT_FALLBACK_MODELS
    ): GeminiResult {
        return generateAction(
            apiKeys = parseApiKeys(apiKey),
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            models = models
        )
    }

    suspend fun generateAction(
        apiKeys: List<String>,
        systemPrompt: String,
        userPrompt: String,
        models: List<String> = DEFAULT_FALLBACK_MODELS
    ): GeminiResult {
        val keys = apiKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (keys.isEmpty()) {
            return GeminiResult.Error("No Gemini API keys configured.")
        }

        val cooldownMap = if (requestExecutor == null) globalCooldownUntilMs else instanceCooldownUntilMs
        val invalidSet = if (requestExecutor == null) globalInvalidKeyIndices else instanceInvalidKeys

        var lastFailure = "All configured Gemini keys/models are currently on cooldown."
        val nowMs = nowProvider()

        for (model in models) {
            currentCoroutineContext().ensureActive()
            if (model in unavailableModels) {
                continue
            }
            val payload = if (requestExecutor != null) "{}" else buildRequestPayload(model, systemPrompt, userPrompt)

            for (keyIndex in keys.indices) {
                currentCoroutineContext().ensureActive()
                if (keyIndex in invalidSet) {
                    continue
                }
                val blockedUntil = cooldownMap[keyIndex to model] ?: 0L
                if (nowMs < blockedUntil) {
                    continue
                }

                val startNs = System.nanoTime()
                val attempt = if (requestExecutor != null) {
                    requestExecutor.invoke(keys[keyIndex], model, payload)
                } else {
                    executeHttpCall(keys[keyIndex], model, payload)
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

                if (attempt.exception != null) {
                    val ex = attempt.exception
                    if (ex is CancellationException) throw ex
                    val isTimeout = ex is SocketTimeoutException ||
                        ex.message?.contains("timeout", ignoreCase = true) == true
                    val cooldownMs = TIMEOUT_OR_503_COOLDOWN_MS
                    cooldownMap[keyIndex to model] = nowProvider() + cooldownMs
                    val reason = ex.message?.takeIf { it.isNotBlank() } ?: ex.javaClass.simpleName
                    lastFailure = if (isTimeout) {
                        "Timeout calling $model ($reason)"
                    } else {
                        "Network error calling $model ($reason)"
                    }
                    FileLogger.w(
                        TAG,
                        "Gemini [key #${keyIndex + 1}/${keys.size}, $model] failed ($reason); 2m cooldown."
                    )
                    continue
                }

                val code = attempt.code
                val responseBody = attempt.body

                if (code in 200..299) {
                    val text = extractCandidateText(responseBody)
                    if (text != null) {
                        FileLogger.i(
                            TAG,
                            "Gemini [key #${keyIndex + 1}/${keys.size}, $model] succeeded in ${elapsedMs}ms"
                        )
                        return GeminiResult.Success(rawJson = text, modelUsed = model)
                    }
                    lastFailure = "Gemini $model returned an empty candidate response."
                    FileLogger.w(TAG, "Gemini [key #${keyIndex + 1}/${keys.size}, $model] empty candidate.")
                    continue
                }

                val apiError = extractErrorMessage(responseBody)
                lastFailure = "Gemini $model HTTP $code: $apiError"

                when (code) {
                    401, 403 -> {
                        invalidSet.add(keyIndex)
                        FileLogger.w(
                            TAG,
                            "Gemini [key #${keyIndex + 1}/${keys.size}] rejected (HTTP $code); rotating key."
                        )
                    }
                    429 -> {
                        val cooldownMs = compute429CooldownMs(responseBody)
                        cooldownMap[keyIndex to model] = nowProvider() + cooldownMs
                        FileLogger.w(
                            TAG,
                            "Gemini [key #${keyIndex + 1}/${keys.size}, $model] HTTP 429; rotating key (cooldown ${cooldownMs / 1000}s)."
                        )
                    }
                    404 -> {
                        unavailableModels.add(model)
                        FileLogger.w(TAG, "Gemini $model returned HTTP 404; marking model unavailable.")
                        break
                    }
                    503 -> {
                        cooldownMap[keyIndex to model] = nowProvider() + TIMEOUT_OR_503_COOLDOWN_MS
                        FileLogger.w(
                            TAG,
                            "Gemini [key #${keyIndex + 1}/${keys.size}, $model] HTTP 503; 2m cooldown."
                        )
                    }
                    else -> {
                        FileLogger.e(TAG, "Gemini [key #${keyIndex + 1}/${keys.size}, $model] HTTP $code: $apiError")
                        return GeminiResult.Error(lastFailure)
                    }
                }
            }
        }

        return GeminiResult.Error(lastFailure)
    }

    private fun executeHttpCall(apiKey: String, model: String, payload: String): HttpAttempt {
        val url = "$BASE_URL/$model:generateContent"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            sharedHttpClient.newCall(request).execute().use { response ->
                HttpAttempt(
                    code = response.code,
                    body = response.body?.string().orEmpty()
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            HttpAttempt(code = -1, body = "", exception = e)
        } catch (e: Exception) {
            HttpAttempt(code = -1, body = "", exception = e)
        }
    }

    private fun buildRequestPayload(model: String, systemPrompt: String, userPrompt: String): String {
        val generationConfig = JSONObject().apply {
            put("responseMimeType", "application/json")
            put("temperature", 0.1)
            put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            if (model.startsWith("gemini-3")) {
                put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
            }
        }
        return JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            put("generationConfig", generationConfig)
        }.toString() ?: "{}"
    }

    private fun extractCandidateText(responseBody: String): String? {
        if (responseBody.isBlank()) return null
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates") ?: return extractCandidateTextFallback(responseBody)
            if (candidates.length() == 0) return null
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            for (i in 0 until parts.length()) {
                val text = parts.optJSONObject(i)?.optString("text")?.trim()
                if (!text.isNullOrEmpty()) return text
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Gemini response JSON", e)
            null
        } ?: extractCandidateTextFallback(responseBody)
    }

    private fun extractCandidateTextFallback(responseBody: String): String? {
        if (!responseBody.contains("\"candidates\"")) return null
        val match = Regex("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(responseBody) ?: return null
        return match.groupValues[1]
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun extractErrorMessage(responseBody: String): String {
        if (responseBody.isBlank()) return "Empty error response"
        return try {
            val errObj = JSONObject(responseBody).optJSONObject("error")
            val message = errObj?.optString("message")?.trim()
            if (!message.isNullOrEmpty()) message else responseBody.take(180)
        } catch (_: Exception) {
            responseBody.take(180)
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_SINGLE_API_KEY = "gemini_api_key"
        private const val KEY_MULTI_API_KEYS = "gemini_api_keys"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val TIMEOUT_OR_503_COOLDOWN_MS = 2 * 60_000L
        private const val DEFAULT_429_COOLDOWN_MS = 5 * 60_000L
        private const val DAILY_QUOTA_429_COOLDOWN_MS = 60 * 60_000L
        private const val MAX_OUTPUT_TOKENS = 250
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val RETRY_DELAY_REGEX = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"")

        private val unavailableModels: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        private val globalCooldownUntilMs = ConcurrentHashMap<Pair<Int, String>, Long>()
        private val globalInvalidKeyIndices = Collections.synchronizedSet(mutableSetOf<Int>())

        private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()

        val DEFAULT_FALLBACK_MODELS: List<String> = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-3.8-flash",
            "gemini-4-hydrogen"
        )

        val ESCALATED_FALLBACK_MODELS: List<String> = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-4-hydrogen"
        )

        /**
         * Returns true when [model] is unavailable or all [keyCount] keys are cooling down for it.
         */
        fun isModelCoolingDown(model: String, keyCount: Int = 1): Boolean {
            if (model in unavailableModels) return true
            val nowMs = System.currentTimeMillis()
            val count = maxOf(1, keyCount)
            for (idx in 0 until count) {
                if (idx in globalInvalidKeyIndices) continue
                val blockedUntil = globalCooldownUntilMs[idx to model] ?: 0L
                if (nowMs >= blockedUntil) return false
            }
            return true
        }

        fun parseApiKeys(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(',', '\n', '\r')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        fun maskApiKey(key: String): String {
            val trimmed = key.trim()
            if (trimmed.length <= 8) return "••••"
            return "${trimmed.take(4)}••••${trimmed.takeLast(4)}"
        }

        fun getConfiguredKeys(context: Context): List<String> {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val multi = parseApiKeys(prefs.getString(KEY_MULTI_API_KEYS, null))
                if (multi.isNotEmpty()) return multi
                val single = parseApiKeys(prefs.getString(KEY_SINGLE_API_KEY, null))
                if (single.isNotEmpty()) return single
                val buildMulti = parseApiKeys(BuildConfig.GEMINI_API_KEYS)
                if (buildMulti.isNotEmpty()) return buildMulti
                parseApiKeys(BuildConfig.GEMINI_API_KEY)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read configured Gemini keys: ${e.message}")
                emptyList()
            }
        }

        fun saveConfiguredKeys(context: Context, keys: List<String>) {
            val cleaned = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            try {
                globalInvalidKeyIndices.clear()
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_MULTI_API_KEYS, cleaned.joinToString("\n"))
                    .putString(KEY_SINGLE_API_KEY, cleaned.firstOrNull().orEmpty())
                    .apply()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save Gemini keys", e)
            }
        }

        internal fun compute429CooldownMs(responseBody: String): Long {
            if (responseBody.contains("generate_content_free_tier_requests", ignoreCase = true)) {
                return DAILY_QUOTA_429_COOLDOWN_MS
            }
            val match = RETRY_DELAY_REGEX.find(responseBody)
            val seconds = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            if (seconds != null && seconds > 0.0) {
                return (seconds * 1000.0).toLong().coerceAtLeast(1000L)
            }
            return DEFAULT_429_COOLDOWN_MS
        }
    }
}
