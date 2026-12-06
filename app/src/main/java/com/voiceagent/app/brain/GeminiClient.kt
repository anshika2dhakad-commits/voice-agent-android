package com.voiceagent.app.brain

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result of a Gemini API generation request including which model succeeded.
 */
sealed class GeminiResult {
    data class Success(val rawJson: String, val modelUsed: String) : GeminiResult()
    data class Error(val message: String) : GeminiResult()
}

/**
 * Lightweight OkHttp REST client for the Gemini API with automatic model fallback.
 */
class GeminiClient {

    /**
     * Sends [userPrompt] to Gemini using [models] as the ordered fallback chain.
     */
    suspend fun generateAction(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        models: List<String> = DEFAULT_FALLBACK_MODELS
    ): GeminiResult {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return GeminiResult.Error("Gemini API key is empty.")
        }

        var lastFailure = "Unknown error"
        val nowMs = SystemClock.elapsedRealtime()

        for (model in models) {
            currentCoroutineContext().ensureActive()

            if (model in unavailableModels) {
                continue
            }
            val blockedUntil = rateLimitedUntilMs[model] ?: 0L
            if (nowMs < blockedUntil) {
                continue
            }

            val payload = buildRequestPayload(model, systemPrompt, userPrompt)
            val url = "$BASE_URL/$model:generateContent"
            val request = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", trimmedKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            var retryWithBackoff = false
            try {
                sharedHttpClient.newCall(request).execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    val code = response.code

                    if (response.isSuccessful) {
                        val text = extractCandidateText(responseBody)
                        if (text != null) {
                            Log.d(TAG, "Gemini response succeeded with model=$model")
                            return GeminiResult.Success(rawJson = text, modelUsed = model)
                        }
                        lastFailure = "$model returned an empty candidate response."
                        Log.w(TAG, lastFailure)
                        return@use
                    }

                    val apiError = extractErrorMessage(responseBody)
                    lastFailure = "$model failed (HTTP $code): $apiError"

                    if (code == 429) {
                        rateLimitedUntilMs[model] = SystemClock.elapsedRealtime() + QUOTA_COOLDOWN_MS
                    } else if (code == 404) {
                        unavailableModels.add(model)
                    }

                    if (code in RETRYABLE_HTTP_CODES) {
                        Log.w(TAG, "Model $model unavailable (HTTP $code: $apiError). Trying next fallback model.")
                        retryWithBackoff = (code == HTTP_SERVICE_UNAVAILABLE)
                        return@use
                    }

                    Log.e(TAG, "Non-retryable Gemini error on $model: HTTP $code - $apiError")
                    return GeminiResult.Error("HTTP $code: $apiError")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                rateLimitedUntilMs[model] = SystemClock.elapsedRealtime() + QUOTA_COOLDOWN_MS
                lastFailure = "Network error ($model): ${e.message ?: "timeout"}"
                Log.w(TAG, "Network error calling $model (${e.message}); cooling down and trying next fallback model.")
            } catch (e: Exception) {
                lastFailure = "Request error ($model): ${e.message ?: "Unknown error"}"
                Log.e(TAG, "Unexpected error calling $model", e)
            }

            if (retryWithBackoff) {
                delay(BACKOFF_503_DELAY_MS)
            }
        }

        Log.e(TAG, "All fallback models failed. Last error: $lastFailure")
        return GeminiResult.Error("All models failed ($lastFailure)")
    }

    private fun buildRequestPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String
    ): String {
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", systemPrompt))
        )
        val userContent = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))

        val thinkingLevel = when (model) {
            "gemini-3.5-flash-lite", "gemini-3.1-flash-lite" -> "MINIMAL"
            else -> "LOW"
        }
        val thinkingConfig = JSONObject().put("thinkingLevel", thinkingLevel)

        val generationConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("temperature", 0.1)
            .put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            .put("thinkingConfig", thinkingConfig)

        return JSONObject()
            .put("systemInstruction", systemInstruction)
            .put("contents", JSONArray().put(userContent))
            .put("generationConfig", generationConfig)
            .toString()
    }

    private fun extractCandidateText(responseBody: String): String? {
        if (responseBody.isEmpty()) {
            return null
        }
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) {
                return null
            }
            val firstCandidate = candidates.optJSONObject(0) ?: return null
            val content = firstCandidate.optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            if (parts.length() == 0) {
                return null
            }
            val text = parts.optJSONObject(0)?.optString("text")?.trim().orEmpty()
            text.ifEmpty { null }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Gemini response envelope", e)
            null
        }
    }

    private fun extractErrorMessage(responseBody: String): String {
        if (responseBody.isEmpty()) {
            return "Empty error body"
        }
        return try {
            val root = JSONObject(responseBody)
            val errorObj = root.optJSONObject("error")
            errorObj?.optString("message")?.takeIf { it.isNotBlank() } ?: responseBody.take(200)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse error JSON: ${e.message}")
            responseBody.take(200)
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val HTTP_SERVICE_UNAVAILABLE = 503
        private const val BACKOFF_503_DELAY_MS = 500L
        private const val QUOTA_COOLDOWN_MS = 10 * 60_000L
        private const val MAX_OUTPUT_TOKENS = 250
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val RETRYABLE_HTTP_CODES = setOf(429, 503, 404)

        private val unavailableModels: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        private val rateLimitedUntilMs = ConcurrentHashMap<String, Long>()

        /**
         * Returns true when [model] is currently marked unavailable or within its cooldown window.
         */
        fun isModelCoolingDown(model: String): Boolean {
            if (model in unavailableModels) return true
            val blockedUntil = rateLimitedUntilMs[model] ?: return false
            return SystemClock.elapsedRealtime() < blockedUntil
        }

        private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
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
    }
}
