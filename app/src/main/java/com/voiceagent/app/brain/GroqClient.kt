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

        for (model in models) {
            currentCoroutineContext().ensureActive()

            val payload = buildRequestPayload(model, systemPrompt, userPrompt)
            val request = Request.Builder()
                .url(ENDPOINT_URL)
                .addHeader("Authorization", "Bearer $trimmedKey")
                .addHeader("Content-Type", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val startMs = SystemClock.elapsedRealtime()
            try {
                sharedHttpClient.newCall(request).execute().use { response ->
                    val latencyMs = SystemClock.elapsedRealtime() - startMs
                    val responseBody = response.body?.string().orEmpty()
                    val code = response.code

                    if (response.isSuccessful) {
                        val content = extractChoiceContent(responseBody)
                        if (content != null) {
                            Log.d(TAG, "Groq succeeded with model=$model in ${latencyMs}ms")
                            return GroqResult.Success(
                                rawJson = content,
                                modelUsed = model,
                                latencyMs = latencyMs
                            )
                        }
                        lastFailure = "$model returned empty content."
                        Log.w(TAG, lastFailure)
                        return@use
                    }

                    val apiError = extractErrorMessage(responseBody)
                    lastFailure = "$model failed (HTTP $code): $apiError"

                    if (code in RETRYABLE_HTTP_CODES) {
                        Log.w(TAG, "Groq model $model unavailable (HTTP $code: $apiError). Trying next model.")
                        return@use
                    }

                    Log.e(TAG, "Non-retryable Groq error on $model: HTTP $code - $apiError")
                    return GroqResult.Failure("HTTP $code: $apiError")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.e(TAG, "Network error calling Groq ($model)", e)
                return GroqResult.Failure("Network error: ${e.message ?: "Check internet connection"}")
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error calling Groq ($model)", e)
                return GroqResult.Failure("Request error: ${e.message ?: "Unknown error"}")
            }
        }

        Log.w(TAG, "All Groq models failed: $lastFailure")
        return GroqResult.Failure("All Groq models failed ($lastFailure)")
    }

    private fun buildRequestPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String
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

        return JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.1)
            .put("max_tokens", MAX_TOKENS)
            .put("response_format", JSONObject().put("type", "json_object"))
            .toString()
    }

    private fun extractChoiceContent(responseBody: String): String? {
        if (responseBody.isEmpty()) return null
        return try {
            val root = JSONObject(responseBody)
            val choices = root.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val first = choices.optJSONObject(0) ?: return null
            val message = first.optJSONObject("message") ?: return null
            message.optString("content").trim().ifEmpty { null }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Groq response envelope", e)
            null
        }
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
        private const val MAX_TOKENS = 200
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val RETRYABLE_HTTP_CODES = setOf(429, 503)

        private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        val FALLBACK_MODELS: List<String> = listOf(
            "openai/gpt-oss-20b",
            "llama-3.1-8b-instant",
            "openai/gpt-oss-120b"
        )
    }
}
