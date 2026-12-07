package com.voiceagent.app.brain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class GeminiKeyRotationTest {

    @Test
    fun rotatesFromKey1ToKey2OnHttp429_onSameFastModel() = runBlocking {
        val calls = mutableListOf<Pair<String, String>>()
        val client = GeminiClient(
            nowProvider = { 1_000_000L },
            requestExecutor = { apiKey, model, _ ->
                calls.add(apiKey to model)
                if (apiKey == "AIzaKeyOne111111111111111111111") {
                    GeminiClient.HttpAttempt(
                        code = 429,
                        body = """{"error":{"message":"RESOURCE_EXHAUSTED"}}"""
                    )
                } else {
                    GeminiClient.HttpAttempt(
                        code = 200,
                        body = """{"candidates":[{"content":{"parts":[{"text":"{\"actions\":[{\"action\":\"done\",\"message\":\"OK\"}]}"}]}}]}"""
                    )
                }
            }
        )

        val result = client.generateAction(
            apiKeys = listOf("AIzaKeyOne111111111111111111111", "AIzaKeyTwo222222222222222222222"),
            systemPrompt = "sys",
            userPrompt = "usr",
            models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")
        )

        assertTrue(result is GeminiResult.Success)
        assertEquals("gemini-3.5-flash-lite", (result as GeminiResult.Success).modelUsed)
        assertEquals(
            listOf(
                "AIzaKeyOne111111111111111111111" to "gemini-3.5-flash-lite",
                "AIzaKeyTwo222222222222222222222" to "gemini-3.5-flash-lite"
            ),
            calls
        )
    }

    @Test
    fun skipsModelOn503AndTimeoutCooldown() = runBlocking {
        var nowMs = 10_000L
        val calls = mutableListOf<String>()
        val client = GeminiClient(
            nowProvider = { nowMs },
            requestExecutor = { _, model, _ ->
                calls.add(model)
                when (model) {
                    "gemini-3.5-flash-lite" -> GeminiClient.HttpAttempt(code = 503, body = "unavailable")
                    "gemini-3.1-flash-lite" -> GeminiClient.HttpAttempt(
                        code = -1,
                        body = "",
                        exception = SocketTimeoutException("read timed out")
                    )
                    else -> GeminiClient.HttpAttempt(
                        code = 200,
                        body = """{"candidates":[{"content":{"parts":[{"text":"{\"actions\":[{\"action\":\"done\",\"message\":\"OK\"}]}"}]}}]}"""
                    )
                }
            }
        )

        val first = client.generateAction(
            apiKeys = listOf("AIzaKeyOne111111111111111111111"),
            systemPrompt = "sys",
            userPrompt = "usr",
            models = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.8-flash")
        )
        assertTrue(first is GeminiResult.Success)
        assertEquals("gemini-3.8-flash", (first as GeminiResult.Success).modelUsed)

        calls.clear()
        nowMs += 30_000L // within 2-minute cooldown
        val second = client.generateAction(
            apiKeys = listOf("AIzaKeyOne111111111111111111111"),
            systemPrompt = "sys",
            userPrompt = "usr",
            models = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.8-flash")
        )
        assertTrue(second is GeminiResult.Success)
        assertEquals(listOf("gemini-3.8-flash"), calls)
    }
}
