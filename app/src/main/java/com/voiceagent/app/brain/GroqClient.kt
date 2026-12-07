package com.voiceagent.app.brain

import android.os.SystemClock
import android.util.Log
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result of a Groq LPU generation request including latency in milliseconds.
 */
sealed class GroqResult {
    data class Success(
        val rawJson: String,
        val modelUsed: String,
        val latencyMs: Long
    ) : GroqResult()

    data class Failure(val message: String) : GroqResult()
}

/**
 * Ultra-fast OpenAI-compatible REST client for Groq LPU inference with model fallback.
 */
class GroqClient {

    /**
     * Requests the next UI action JSON from Groq using [FALLBACK_MODELS] in order.
     */
    suspend fun generateAction(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        models: List<String> = FALLBACK_MODELS
    ): GroqResult {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return GroqResult.Failure("Groq API key is empty.")
        }

        var lastFailure = "Unknown Groq error"
        val nowMs = SystemClock.elapsedRealtime()

        for (model in models) {
            currentCoroutineContext().ensureActive()

            if (model in unavailableModels) {
                lastFailure = "$model unavailable (HTTP 404)"
                continue
            }
            val blockedUntil = rateLimitedUntilMs[model] ?: 0L
            if (nowMs < blockedUntil) {
                val remainingSec = ((blockedUntil - nowMs) / 1000L).coerceAtLeast(1L)
                lastFailure = "$model rate-limit cooldown (${remainingSec}s left)"
                continue
            }

            val outcome = executeGroqCall(
                trimmedKey = trimmedKey,
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                useJsonObjectFormat = !model.contains("gpt-oss", ignoreCase = true)
            )
            when (outcome) {
                is AttemptOutcome.Success -> return outcome.result
                is AttemptOutcome.NetworkError -> {
                    lastFailure = outcome.message
                    continue
                }
                is AttemptOutcome.RetryWithoutJsonFormat -> {
                    Log.w(TAG, "Groq $model rejected strict json_object; retrying without response_format.")
                    when (val relaxedOutcome = executeGroqCall(
                        trimmedKey = trimmedKey,
                        model = model,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        useJsonObjectFormat = false
                    )) {
                        is AttemptOutcome.Success -> return relaxedOutcome.result
                        is AttemptOutcome.RetryWithoutJsonFormat,
                        is AttemptOutcome.ModelError,
                        is AttemptOutcome.NetworkError -> {
                            lastFailure = relaxedOutcome.errorMessage()
                        }
                    }
                }
                is AttemptOutcome.ModelError -> {
                    lastFailure = outcome.message
                }
            }
        }

        Log.w(TAG, "All Groq models failed: $lastFailure")
        return GroqResult.Failure("All Groq models failed ($lastFailure)")
    }

    private sealed class AttemptOutcome {
        data class Success(val result: GroqResult.Success) : AttemptOutcome()
        object RetryWithoutJsonFormat : AttemptOutcome()
        data class ModelError(val message: String) : AttemptOutcome()
        data class NetworkError(val message: String) : AttemptOutcome()

        fun errorMessage(): String = when (this) {
            is Success -> ""
            RetryWithoutJsonFormat -> "Strict JSON validation failed"
            is ModelError -> message
            is NetworkError -> message
        }
    }

    private fun executeGroqCall(
        trimmedKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        useJsonObjectFormat: Boolean
    ): AttemptOutcome {
        val payload = buildRequestPayload(model, systemPrompt, userPrompt, useJsonObjectFormat)
        val request = Request.Builder()
            .url(ENDPOINT_URL)
            .addHeader("Authorization", "Bearer $trimmedKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val startMs = SystemClock.elapsedRealtime()
        return try {
            sharedHttpClient.newCall(request).execute().use { response ->
                val latencyMs = SystemClock.elapsedRealtime() - startMs
                val responseBody = response.body?.string().orEmpty()
                val code = response.code

                if (response.isSuccessful) {
                    val content = extractChoiceContent(responseBody)
                    if (content != null) {
                        Log.d(TAG, "Groq succeeded with model=$model in ${latencyMs}ms")
                        return AttemptOutcome.Success(
                            GroqResult.Success(
                                rawJson = content,
                                modelUsed = model,
                                latencyMs = latencyMs
                            )
                        )
                    }
                    val emptyMsg = "$model returned empty content."
                    Log.w(TAG, emptyMsg)
                    return AttemptOutcome.ModelError(emptyMsg)
                }

                val apiError = extractErrorMessage(responseBody)
                val msg = "$model failed (HTTP $code): $apiError"
                when (code) {
                    400 -> {
                        if (useJsonObjectFormat && apiError.contains("json", ignoreCase = true)) {
                            AttemptOutcome.RetryWithoutJsonFormat
                        } else {
                            Log.w(TAG, "Groq 400 on $model: $apiError")
                            AttemptOutcome.ModelError(msg)
                        }
                    }
                    404 -> {
                        unavailableModels.add(model)
                        Log.w(TAG, "Groq model $model not available (HTTP 404); skipping for session.")
                        AttemptOutcome.ModelError(msg)
                    }
                    429 -> {
                        rateLimitedUntilMs[model] = SystemClock.elapsedRealtime() + RATE_LIMIT_COOLDOWN_MS
                        Log.w(TAG, "Groq model $model rate-limited (HTTP 429); cooling down and trying next model.")
                        AttemptOutcome.ModelError(msg)
                    }
                    in RETRYABLE_HTTP_CODES -> {
                        Log.w(TAG, "Groq model $model unavailable (HTTP $code: $apiError). Trying next model.")
                        AttemptOutcome.ModelError(msg)
                    }
                    else -> {
                        Log.e(TAG, "Groq error on $model: HTTP $code - $apiError")
                        AttemptOutcome.ModelError(msg)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e(TAG, "Network error calling Groq ($model)", e)
            AttemptOutcome.NetworkError("Network error: ${e.message ?: "Check internet connection"}")
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error calling Groq ($model)", e)
            AttemptOutcome.ModelError("Request error: ${e.message ?: "Unknown error"}")
        }
    }

    private fun buildRequestPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        useJsonObjectFormat: Boolean
    ): String {
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt)
            )
            .put(
                JSONObject()
                    .put("role", "user")
                    .put("content", userPrompt)
            )

        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", 0.1)
            if (model.contains("gpt-oss", ignoreCase = true)) {
                put("max_completion_tokens", GPT_OSS_MAX_COMPLETION_TOKENS)
                put("reasoning_effort", "low")
                if (useJsonObjectFormat) {
                    put("reasoning_format", "hidden")
                }
            } else {
                put("max_tokens", MAX_TOKENS)
            }
            if (useJsonObjectFormat) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
        }.toString()
    }

    private fun extractChoiceContent(responseBody: String): String? {
        if (responseBody.isEmpty()) return null
        return try {
            val root = JSONObject(responseBody)
            val choices = root.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val first = choices.optJSONObject(0) ?: return null
            val message = first.optJSONObject("message") ?: return null
            val rawContent = message.optString("content").trim()
            if (rawContent.isEmpty()) return null
            extractFirstValidJsonObject(rawContent) ?: rawContent
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Groq response envelope", e)
            null
        }
    }

    private fun extractFirstValidJsonObject(text: String): String? {
        val cleaned = text.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        var depth = 0
        var startIdx = -1
        var inString = false
        var escaped = false
        for (i in cleaned.indices) {
            val ch = cleaned[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (ch == '{') {
                if (depth == 0) startIdx = i
                depth++
            } else if (ch == '}' && depth > 0) {
                depth--
                if (depth == 0 && startIdx >= 0) {
                    val candidate = cleaned.substring(startIdx, i + 1)
                    try {
                        JSONObject(candidate)
                        return candidate
                    } catch (_: Exception) {
                        startIdx = -1
                    }
                }
            }
        }
        return null
    }

    private fun extractErrorMessage(responseBody: String): String {
        if (responseBody.isEmpty()) return "Empty error body"
        return try {
            val root = JSONObject(responseBody)
            val errorObj = root.optJSONObject("error")
            errorObj?.optString("message")?.takeIf { it.isNotBlank() } ?: responseBody.take(200)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse Groq error JSON: ${e.message}")
            responseBody.take(200)
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val ENDPOINT_URL = "https://api.groq.com/openai/v1/chat/completions"
        private const val MAX_TOKENS = 512
        private const val GPT_OSS_MAX_COMPLETION_TOKENS = 1024
        private const val RATE_LIMIT_COOLDOWN_MS = 15_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val RETRYABLE_HTTP_CODES = setOf(400, 404, 429, 503)

        private val unavailableModels: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        private val rateLimitedUntilMs = ConcurrentHashMap<String, Long>()

        private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()

        const val MODEL_ACCURATE_120B = "openai/gpt-oss-120b"
        const val MODEL_FAST_20B = "openai/gpt-oss-20b"

        val FALLBACK_MODELS: List<String> = listOf(
            MODEL_ACCURATE_120B,
            MODEL_FAST_20B
        )
    }
}
