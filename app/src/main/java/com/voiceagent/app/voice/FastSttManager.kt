package com.voiceagent.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.voiceagent.app.memory.PersonalMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Outcome from [FastSttManager.listenAndTranscribe].
 */
sealed class FastSttResult {
    data class Success(
        val text: String,
        val provider: String,
        val latencyMs: Long
    ) : FastSttResult()

    data class NoSpeech(val reason: String) : FastSttResult()
    data class CloudFailed(val reason: String) : FastSttResult()
    object Cancelled : FastSttResult()
}

/**
 * Sub-second Speech-to-Text manager:
 * 1) Records 16kHz mono 16-bit PCM via [AudioRecord] with 500ms silence auto-stop.
 * 2) Transcribes via Groq `whisper-large-v3-turbo` -> Groq `whisper-large-v3` -> Gemini `gemini-3.5-flash-lite`
 *    (caller falls back to Android [android.speech.SpeechRecognizer] on [FastSttResult.CloudFailed]).
 */
class FastSttManager(private val context: Context) {

    private val appContext = context.applicationContext

    @Volatile
    private var activeRecorder: AudioRecord? = null

    @Volatile
    private var cachedContactNames: List<String> = emptyList()

    @Volatile
    private var contactCacheTimestampMs: Long = 0L

    /**
     * Records one utterance with smart silence detection and transcribes via fastest available cloud tier.
     */
    suspend fun listenAndTranscribe(
        groqApiKey: String,
        geminiApiKey: String,
        onAudioLevel: (Float) -> Unit = {},
        onTranscribing: () -> Unit = {}
    ): FastSttResult = withContext(Dispatchers.IO) {
        val cleanGroqKey = groqApiKey.trim()
        val cleanGeminiKey = geminiApiKey.trim()
        if (cleanGroqKey.isEmpty() && cleanGeminiKey.isEmpty()) {
            return@withContext FastSttResult.CloudFailed("No cloud API keys configured")
        }
        if (!isOnline()) {
            return@withContext FastSttResult.CloudFailed("Device offline")
        }
        if (!hasMicPermission()) {
            return@withContext FastSttResult.CloudFailed("Microphone permission missing")
        }

        val wavBytes = try {
            recordUtteranceWav(onAudioLevel)
        } catch (e: CancellationException) {
            return@withContext FastSttResult.Cancelled
        } catch (e: Exception) {
            Log.e(TAG, "FastSttManager audio recording failed", e)
            return@withContext FastSttResult.CloudFailed(e.message ?: "Audio recording failed")
        }

        if (wavBytes == null) {
            return@withContext FastSttResult.NoSpeech("No speech heard")
        }

        onTranscribing()

        var lastFailure = "Cloud STT unavailable"

        if (cleanGroqKey.isNotEmpty()) {
            when (val tier1 = transcribeWithGroq(cleanGroqKey, GROQ_MODEL_TURBO, wavBytes)) {
                is TierAttempt.Text -> {
                    Log.i(TAG, "STT [groq/$GROQ_MODEL_TURBO, ${tier1.latencyMs}ms]: \"${tier1.transcript}\"")
                    return@withContext FastSttResult.Success(
                        text = tier1.transcript,
                        provider = "groq/$GROQ_MODEL_TURBO",
                        latencyMs = tier1.latencyMs
                    )
                }
                is TierAttempt.Fail -> {
                    lastFailure = tier1.reason
                    if (tier1.shouldTrySameProviderBackup) {
                        when (val tier2 = transcribeWithGroq(cleanGroqKey, GROQ_MODEL_BACKUP, wavBytes)) {
                            is TierAttempt.Text -> {
                                Log.i(TAG, "STT [groq/$GROQ_MODEL_BACKUP, ${tier2.latencyMs}ms]: \"${tier2.transcript}\"")
                                return@withContext FastSttResult.Success(
                                    text = tier2.transcript,
                                    provider = "groq/$GROQ_MODEL_BACKUP",
                                    latencyMs = tier2.latencyMs
                                )
                            }
                            is TierAttempt.Fail -> {
                                lastFailure = tier2.reason
                            }
                        }
                    }
                }
            }
        }

        if (cleanGeminiKey.isNotEmpty()) {
            when (val tier3 = transcribeWithGeminiAudio(cleanGeminiKey, wavBytes)) {
                is TierAttempt.Text -> {
                    Log.i(TAG, "STT [gemini/$GEMINI_AUDIO_MODEL, ${tier3.latencyMs}ms]: \"${tier3.transcript}\"")
                    return@withContext FastSttResult.Success(
                        text = tier3.transcript,
                        provider = "gemini/$GEMINI_AUDIO_MODEL",
                        latencyMs = tier3.latencyMs
                    )
                }
                is TierAttempt.Fail -> {
                    lastFailure = tier3.reason
                }
            }
        }

        FastSttResult.CloudFailed(lastFailure)
    }

    /**
     * Immediately interrupts any in-progress [AudioRecord] capture.
     */
    fun cancelRecording() {
        val recorder = activeRecorder ?: return
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (e: Exception) {
            Log.w(TAG, "FastSttManager stop skipped: ${e.message}")
        }
    }

    private suspend fun recordUtteranceWav(
        onAudioLevel: (Float) -> Unit
    ): ByteArray? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalStateException("Unsupported 16kHz AudioRecord configuration")
        }

        val chunkSamples = (SAMPLE_RATE_HZ * CHUNK_DURATION_MS / 1000).coerceAtLeast(320)
        val bufferSizeBytes = maxOf(minBufBytes * 2, chunkSamples * 2 * 4)

        var recorder = createInitializedRecorder(bufferSizeBytes)
        if (recorder == null) {
            // Brief yield in case Vosk just released AudioRecord on wake-word handoff.
            delay(HAL_RETRY_DELAY_MS)
            recorder = createInitializedRecorder(bufferSizeBytes)
        }
        if (recorder == null) {
            throw IllegalStateException("AudioRecord failed to initialize")
        }

        activeRecorder = recorder
        val pcmOut = ByteArrayOutputStream(SAMPLE_RATE_HZ * 2 * 4)
        val samples = ShortArray(chunkSamples)
        var speechStarted = false
        var speechAboveThresholdMs = 0L

        try {
            recorder.startRecording()
            val startMs = SystemClock.elapsedRealtime()
            var prevChunkMs = startMs
            var lastSpeechMs = startMs
            var lastUiLevelMs = 0L
            var noiseFloorRms = BASE_SPEECH_RMS_THRESHOLD

            while (true) {
                currentCoroutineContext().ensureActive()
                val readCount = recorder.read(samples, 0, samples.size)
                if (readCount < 0) {
                    Log.w(TAG, "AudioRecord.read returned error code=$readCount")
                    break
                }
                if (readCount == 0) {
                    delay(10L)
                    continue
                }

                val rms = computeRms(samples, readCount)
                val now = SystemClock.elapsedRealtime()
                val chunkElapsedMs = (now - prevChunkMs).coerceIn(1L, 200L)
                prevChunkMs = now
                if (now - lastUiLevelMs >= 60L) {
                    lastUiLevelMs = now
                    val normalizedLevel = (rms / 2400.0).toFloat().coerceIn(0f, 1f)
                    onAudioLevel(normalizedLevel)
                }

                if (!speechStarted && (now - startMs) <= NOISE_CALIBRATION_WINDOW_MS) {
                    noiseFloorRms = (noiseFloorRms * 0.7) + (rms * 0.3)
                }
                val activeThreshold = maxOf(BASE_SPEECH_RMS_THRESHOLD, noiseFloorRms * 1.8)
                    .coerceAtMost(MAX_ADAPTIVE_THRESHOLD)

                writeLittleEndianPcm(pcmOut, samples, readCount)

                if (rms >= activeThreshold) {
                    if (!speechStarted) {
                        speechStarted = true
                        Log.d(TAG, "FastStt speech started at ${now - startMs}ms (rms=${rms.toInt()})")
                    }
                    speechAboveThresholdMs += chunkElapsedMs
                    lastSpeechMs = now
                } else if (!speechStarted && (now - startMs) >= INITIAL_SPEECH_TIMEOUT_MS) {
                    Log.d(TAG, "FastStt timed out waiting for speech (${INITIAL_SPEECH_TIMEOUT_MS}ms)")
                    return null
                } else if (speechStarted && (now - lastSpeechMs) >= SILENCE_STOP_MS) {
                    Log.d(
                        TAG,
                        "FastStt stopped after ${SILENCE_STOP_MS}ms silence (total=${now - startMs}ms, speechMs=$speechAboveThresholdMs)"
                    )
                    break
                }

                if ((now - startMs) >= MAX_RECORD_MS) {
                    Log.d(TAG, "FastStt reached max cap (${MAX_RECORD_MS}ms)")
                    break
                }
            }
        } finally {
            if (activeRecorder === recorder) {
                activeRecorder = null
            }
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord.stop exception: ${e.message}")
            }
            try {
                recorder.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord.release exception: ${e.message}")
            }
        }

        if (!speechStarted || speechAboveThresholdMs < MIN_SPEECH_DURATION_MS) {
            Log.d(
                TAG,
                "FastStt discarded capture: speechStarted=$speechStarted, speechMs=$speechAboveThresholdMs (<${MIN_SPEECH_DURATION_MS}ms)"
            )
            return null
        }

        val pcmBytes = pcmOut.toByteArray()
        if (pcmBytes.size < MIN_VALID_PCM_BYTES) {
            return null
        }
        return wrapWithWavHeader(pcmBytes)
    }

    private fun createInitializedRecorder(bufferSizeBytes: Int): AudioRecord? {
        return try {
            val candidate = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                candidate
            } else {
                candidate.release()
                null
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing RECORD_AUDIO permission", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord creation attempt failed: ${e.message}")
            null
        }
    }

    private suspend fun transcribeWithGroq(
        groqApiKey: String,
        model: String,
        wavBytes: ByteArray
    ): TierAttempt {
        currentCoroutineContext().ensureActive()
        val promptHint = buildWhisperPromptHint()
        val requestBodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "audio.wav",
                wavBytes.toRequestBody(WAV_MEDIA_TYPE)
            )
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
        if (promptHint.isNotEmpty()) {
            requestBodyBuilder.addFormDataPart("prompt", promptHint)
        }
        val requestBody = requestBodyBuilder.build()

        val request = Request.Builder()
            .url(GROQ_STT_URL)
            .addHeader("Authorization", "Bearer $groqApiKey")
            .post(requestBody)
            .build()

        val startedMs = SystemClock.elapsedRealtime()
        return try {
            sharedHttpClient.newCall(request).execute().use { response ->
                val latencyMs = SystemClock.elapsedRealtime() - startedMs
                val body = response.body?.string().orEmpty()
                val code = response.code

                if (response.isSuccessful) {
                    val text = extractGroqTranscript(body)
                    if (!text.isNullOrEmpty()) {
                        return TierAttempt.Text(transcript = text, latencyMs = latencyMs)
                    }
                    Log.w(TAG, "Groq STT $model returned empty text in ${latencyMs}ms")
                    return TierAttempt.Fail(
                        reason = "$model returned empty transcript",
                        shouldTrySameProviderBackup = true
                    )
                }

                val errMsg = extractJsonErrorMessage(body)
                Log.w(TAG, "Groq STT $model failed HTTP $code (${latencyMs}ms): $errMsg")
                TierAttempt.Fail(
                    reason = "Groq $model HTTP $code: $errMsg",
                    shouldTrySameProviderBackup = (code == 429 || code == 503)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Groq STT $model network error: ${e.message}")
            TierAttempt.Fail(
                reason = "Groq $model network error: ${e.message ?: "timeout"}",
                shouldTrySameProviderBackup = false
            )
        } catch (e: Exception) {
            Log.e(TAG, "Groq STT $model unexpected error", e)
            TierAttempt.Fail(
                reason = "Groq $model error: ${e.message ?: "unknown"}",
                shouldTrySameProviderBackup = false
            )
        }
    }

    private suspend fun transcribeWithGeminiAudio(
        geminiApiKey: String,
        wavBytes: ByteArray
    ): TierAttempt {
        currentCoroutineContext().ensureActive()
        val encodedAudio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

        val partsArray = JSONArray()
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", encodedAudio)
                )
            )
            .put(JSONObject().put("text", GEMINI_TRANSCRIBE_PROMPT))

        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", partsArray)
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.0)
                    .put("maxOutputTokens", 120)
                    .put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
            )
            .toString()

        val request = Request.Builder()
            .url(GEMINI_AUDIO_URL)
            .addHeader("x-goog-api-key", geminiApiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val startedMs = SystemClock.elapsedRealtime()
        return try {
            sharedHttpClient.newCall(request).execute().use { response ->
                val latencyMs = SystemClock.elapsedRealtime() - startedMs
                val body = response.body?.string().orEmpty()
                val code = response.code

                if (response.isSuccessful) {
                    val text = extractGeminiTranscript(body)
                    if (!text.isNullOrEmpty()) {
                        return TierAttempt.Text(transcript = text, latencyMs = latencyMs)
                    }
                    Log.w(TAG, "Gemini audio returned empty transcript in ${latencyMs}ms")
                    return TierAttempt.Fail("Gemini returned empty transcript", shouldTrySameProviderBackup = false)
                }

                val errMsg = extractJsonErrorMessage(body)
                Log.w(TAG, "Gemini audio failed HTTP $code (${latencyMs}ms): $errMsg")
                TierAttempt.Fail("Gemini HTTP $code: $errMsg", shouldTrySameProviderBackup = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Gemini audio network error: ${e.message}")
            TierAttempt.Fail("Gemini network error: ${e.message ?: "timeout"}", shouldTrySameProviderBackup = false)
        } catch (e: Exception) {
            Log.e(TAG, "Gemini audio unexpected error", e)
            TierAttempt.Fail("Gemini error: ${e.message ?: "unknown"}", shouldTrySameProviderBackup = false)
        }
    }

    private fun computeRms(samples: ShortArray, count: Int): Double {
        var sumSq = 0.0
        for (i in 0 until count) {
            val sample = samples[i].toDouble()
            sumSq += sample * sample
        }
        return sqrt(sumSq / count)
    }

    private fun writeLittleEndianPcm(out: ByteArrayOutputStream, samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            val v = samples[i].toInt()
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
    }

    private fun wrapWithWavHeader(pcmBytes: ByteArray): ByteArray {
        val totalAudioLen = pcmBytes.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = SAMPLE_RATE_HZ * 2

        val header = ByteArray(WAV_HEADER_SIZE)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, totalDataLen)
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16)
        writeShortLE(header, 20, 1)
        writeShortLE(header, 22, 1)
        writeIntLE(header, 24, SAMPLE_RATE_HZ)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, 2)
        writeShortLE(header, 34, 16)
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, totalAudioLen)

        return ByteArray(WAV_HEADER_SIZE + totalAudioLen).apply {
            System.arraycopy(header, 0, this, 0, WAV_HEADER_SIZE)
            System.arraycopy(pcmBytes, 0, this, WAV_HEADER_SIZE, totalAudioLen)
        }
    }

    private fun writeIntLE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun extractGroqTranscript(body: String): String? {
        if (body.isEmpty()) return null
        return try {
            JSONObject(body).optString("text").trim().ifEmpty { null }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Groq STT JSON", e)
            null
        }
    }

    private fun extractGeminiTranscript(body: String): String? {
        if (body.isEmpty()) return null
        return try {
            val candidates = JSONObject(body).optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            if (parts.length() == 0) return null
            parts.optJSONObject(0)?.optString("text")?.trim()?.ifEmpty { null }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Gemini audio STT JSON", e)
            null
        }
    }

    private fun extractJsonErrorMessage(body: String): String {
        if (body.isEmpty()) return "Empty error body"
        return try {
            val root = JSONObject(body)
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: body.take(180)
        } catch (e: Exception) {
            body.take(180)
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun buildWhisperPromptHint(): String {
        val seenLower = HashSet<String>()
        val selected = mutableListOf<String>()
        var totalChars = MULTILINGUAL_WHISPER_PROMPT_PREFIX.length

        fun tryAppendTerm(rawTerm: String): Boolean {
            val clean = rawTerm.trim().replace(Regex("[,\\r\\n]+"), " ").replace(Regex("\\s+"), " ").trim()
            if (clean.length < 2) return true
            val key = clean.lowercase()
            if (!seenLower.add(key)) return true
            val separatorLen = 2
            if (totalChars + separatorLen + clean.length > MAX_WHISPER_PROMPT_CHARS) {
                return false
            }
            selected.add(clean)
            totalChars += separatorLen + clean.length
            return true
        }

        for (appHint in DEFAULT_WHISPER_APP_HINTS) {
            if (!tryAppendTerm(appHint)) break
        }

        val aliases = try {
            PersonalMemory.loadAll(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "PersonalMemory load skipped for Whisper prompt: ${e.message}")
            emptyMap()
        }
        for ((aliasKey, aliasVal) in aliases) {
            if (!tryAppendTerm(aliasVal)) break
            if (!tryAppendTerm(aliasKey)) break
        }

        for (contactName in loadCachedContactNames()) {
            if (!tryAppendTerm(contactName)) break
        }

        return if (selected.isEmpty()) {
            MULTILINGUAL_WHISPER_PROMPT_PREFIX
        } else {
            "$MULTILINGUAL_WHISPER_PROMPT_PREFIX ${selected.joinToString(", ")}"
        }
    }

    private fun loadCachedContactNames(): List<String> {
        val hasContacts = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasContacts) {
            return emptyList()
        }

        val now = SystemClock.elapsedRealtime()
        val cached = cachedContactNames
        if (cached.isNotEmpty() && (now - contactCacheTimestampMs) < CONTACT_CACHE_TTL_MS) {
            return cached
        }

        val names = mutableListOf<String>()
        try {
            appContext.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL",
                null,
                "${ContactsContract.Contacts.STARRED} DESC, ${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC"
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                if (idx >= 0) {
                    while (cursor.moveToNext() && names.size < MAX_PROMPT_CONTACTS) {
                        val name = cursor.getString(idx)?.trim().orEmpty()
                        if (name.length >= 2) {
                            names.add(name)
                        }
                    }
                }
            }
            cachedContactNames = names
            contactCacheTimestampMs = now
        } catch (e: Exception) {
            Log.w(TAG, "Contact name caching for Whisper prompt skipped: ${e.message}")
        }
        return names
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            Log.w(TAG, "FastStt connectivity check skipped: ${e.message}")
            true
        }
    }

    private sealed class TierAttempt {
        data class Text(val transcript: String, val latencyMs: Long) : TierAttempt()
        data class Fail(val reason: String, val shouldTrySameProviderBackup: Boolean) : TierAttempt()
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val SAMPLE_RATE_HZ = 16_000
        private const val CHUNK_DURATION_MS = 25
        private const val WAV_HEADER_SIZE = 44
        private const val INITIAL_SPEECH_TIMEOUT_MS = 4_000L
        private const val SILENCE_STOP_MS = 500L
        private const val MAX_RECORD_MS = 12_000L
        private const val NOISE_CALIBRATION_WINDOW_MS = 150L
        private const val HAL_RETRY_DELAY_MS = 80L
        private const val BASE_SPEECH_RMS_THRESHOLD = 900.0
        private const val MAX_ADAPTIVE_THRESHOLD = 1_800.0
        private const val MIN_SPEECH_DURATION_MS = 100L
        private const val MIN_VALID_PCM_BYTES = 3_200 // >= 100ms of 16kHz 16-bit mono audio
        private const val MAX_WHISPER_PROMPT_CHARS = 380
        private const val MAX_PROMPT_CONTACTS = 25
        private const val CONTACT_CACHE_TTL_MS = 10 * 60_000L
        private const val MULTILINGUAL_WHISPER_PROMPT_PREFIX =
            "Android voice commands in English, Hindi, and Hinglish: open WhatsApp, call Anshika on speaker, screenshot lekar Anshu ko bhejo, scroll down, show numbers, haan, nahi."
        private val DEFAULT_WHISPER_APP_HINTS = listOf("Khatabook", "WhatsApp", "Keep Notes", "Photos")

        private const val GROQ_STT_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        private const val GROQ_MODEL_TURBO = "whisper-large-v3-turbo"
        private const val GROQ_MODEL_BACKUP = "whisper-large-v3"

        private const val GEMINI_AUDIO_MODEL = "gemini-3.5-flash-lite"
        private const val GEMINI_AUDIO_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_AUDIO_MODEL:generateContent"
        private const val GEMINI_TRANSCRIBE_PROMPT =
            "Transcribe this voice command verbatim in its original English, Hindi (Devanagari), or Hinglish words. Output only the spoken words, nothing else."

        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
