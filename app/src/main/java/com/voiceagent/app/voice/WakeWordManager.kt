package com.voiceagent.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Download and readiness state for the offline Vosk wake-word model.
 */
sealed class WakeModelState {
    object Idle : WakeModelState()
    data class Downloading(val progressPercent: Int) : WakeModelState()
    object Extracting : WakeModelState()
    object Ready : WakeModelState()
    data class Error(val message: String) : WakeModelState()
}

/**
 * Continuously listens offline for a custom wake phrase using Vosk restricted grammar,
 * pauses and releases the microphone upon detection, plays a confirmation beep, and
 * resumes automatically after the command completes.
 */
class WakeWordManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var recognizer: Recognizer? = null

    private var activeWakePhrase: String = DEFAULT_WAKE_PHRASE
    private var activeCallback: (() -> Unit)? = null
    private var isEnabled = false
    private var isPaused = false
    private var isDestroyed = false

    private val isTriggering = AtomicBoolean(false)

    /**
     * Enables wake-word listening for [wakePhrase] and triggers [onWakeDetected] on detection.
     */
    fun start(wakePhrase: String, onWakeDetected: () -> Unit) {
        val normalized = normalizePhrase(wakePhrase)
        synchronized(stateLock) {
            if (isDestroyed) return
            activeWakePhrase = normalized
            activeCallback = onWakeDetected
            isEnabled = true
            isPaused = false
        }

        workerScope.launch {
            val ready = ensureModelDownloaded(appContext)
            if (!ready) {
                return@launch
            }
            synchronized(stateLock) {
                if (isDestroyed || !isEnabled || isPaused) return@launch
            }
            startRecognizerInternal()
        }
    }

    /**
     * Immediately pauses Vosk and releases the microphone without unloading the model.
     */
    fun pause() {
        synchronized(stateLock) {
            isPaused = true
        }
        stopSpeechServiceOnly()
    }

    /**
     * Resumes wake-word listening if enabled and not destroyed.
     */
    fun resume() {
        val shouldStart = synchronized(stateLock) {
            if (isDestroyed || !isEnabled) {
                false
            } else {
                isPaused = false
                true
            }
        }
        if (!shouldStart) return

        workerScope.launch {
            if (!isModelReady(appContext)) {
                val ready = ensureModelDownloaded(appContext)
                if (!ready) return@launch
            }
            synchronized(stateLock) {
                if (isDestroyed || !isEnabled || isPaused) return@launch
            }
            startRecognizerInternal()
        }
    }

    /**
     * Stops wake-word listening and disables auto-resume until [start] is called again.
     */
    fun stop() {
        synchronized(stateLock) {
            isEnabled = false
            isPaused = false
            activeCallback = null
        }
        stopSpeechServiceOnly()
    }

    /**
     * Releases Vosk speech service, recognizer, model, and coroutine scope.
     */
    fun destroy() {
        synchronized(stateLock) {
            isDestroyed = true
            isEnabled = false
            isPaused = false
            activeCallback = null
        }
        stopSpeechServiceOnly()
        synchronized(stateLock) {
            try {
                model?.close()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to close Vosk model", e)
            }
            model = null
        }
        workerScope.cancel()
    }

    private fun startRecognizerInternal() {
        val hasMic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Log.w(TAG, "WakeWordManager cannot start: RECORD_AUDIO missing")
            return
        }

        stopSpeechServiceOnly()

        synchronized(stateLock) {
            if (isDestroyed || !isEnabled || isPaused) return
            val modelDir = File(appContext.filesDir, MODEL_DIR_NAME)
            if (!isModelReady(appContext)) {
                Log.w(TAG, "WakeWordManager model directory missing")
                return
            }

            try {
                val loadedModel = model ?: Model(modelDir.absolutePath).also { model = it }
                val grammarJson = JSONArray(listOf(activeWakePhrase, "[unk]")).toString()
                val rec = Recognizer(loadedModel, SAMPLE_RATE, grammarJson)
                val service = SpeechService(rec, SAMPLE_RATE)

                recognizer = rec
                speechService = service
                isTriggering.set(false)

                service.startListening(createRecognitionListener(activeWakePhrase))
                Log.i(TAG, "WakeWordManager listening for '$activeWakePhrase'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Vosk SpeechService", e)
                stopSpeechServiceOnly()
            }
        }
    }

    private fun stopSpeechServiceOnly() {
        synchronized(stateLock) {
            val hadActiveMic = speechService != null || recognizer != null
            try {
                speechService?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Vosk SpeechService.stop skipped: ${e.message}")
            }
            try {
                speechService?.shutdown()
            } catch (e: Exception) {
                Log.w(TAG, "Vosk SpeechService.shutdown skipped: ${e.message}")
            }
            speechService = null

            try {
                recognizer?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Vosk Recognizer.close skipped: ${e.message}")
            }
            recognizer = null
            if (hadActiveMic) {
                lastMicReleaseElapsedMs = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun createRecognitionListener(expectedPhrase: String): RecognitionListener {
        return object : RecognitionListener {
            override fun onPartialResult(hypothesis: String?) {
                checkHypothesis(hypothesis, fieldName = "partial", expectedPhrase = expectedPhrase)
            }

            override fun onResult(hypothesis: String?) {
                checkHypothesis(hypothesis, fieldName = "text", expectedPhrase = expectedPhrase)
            }

            override fun onFinalResult(hypothesis: String?) {
                checkHypothesis(hypothesis, fieldName = "text", expectedPhrase = expectedPhrase)
            }

            override fun onError(exception: Exception?) {
                Log.e(TAG, "Vosk recognition error", exception)
            }

            override fun onTimeout() = Unit
        }
    }

    private fun checkHypothesis(
        hypothesisJson: String?,
        fieldName: String,
        expectedPhrase: String
    ) {
        if (hypothesisJson.isNullOrBlank()) return
        val transcript = try {
            JSONObject(hypothesisJson).optString(fieldName).trim().lowercase()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse Vosk hypothesis: $hypothesisJson")
            return
        }

        if (transcript.isEmpty() || transcript == "[unk]") return
        if (!transcript.contains(expectedPhrase)) return

        if (!isTriggering.compareAndSet(false, true)) return

        Log.i(TAG, "Wake word detected: '$transcript'")
        val callback = synchronized(stateLock) {
            if (isDestroyed || !isEnabled || isPaused) null else activeCallback
        } ?: return

        pause()
        playConfirmationTone()
        mainHandler.post { callback() }
    }

    private fun playConfirmationTone() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            mainHandler.postDelayed({
                try {
                    tone.release()
                } catch (e: Exception) {
                    Log.w(TAG, "ToneGenerator release failed: ${e.message}")
                }
            }, 220L)
        } catch (e: Exception) {
            Log.w(TAG, "Confirmation tone skipped: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val SAMPLE_RATE = 16000.0f
        private const val MODEL_DIR_NAME = "vosk-model"
        private const val DEFAULT_WAKE_PHRASE = "hey nova"
        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"

        @Volatile
        private var lastMicReleaseElapsedMs: Long = 0L

        /**
         * Returns remaining milliseconds (up to [guardMs]) since Vosk last released [android.media.AudioRecord],
         * allowing callers to avoid microphone contention when starting SpeechRecognizer / FastSttManager.
         */
        fun remainingHandoffGuardMs(guardMs: Long = 300L): Long {
            val releasedAt = lastMicReleaseElapsedMs
            if (releasedAt <= 0L) return 0L
            val elapsed = SystemClock.elapsedRealtime() - releasedAt
            return (guardMs - elapsed).coerceIn(0L, guardMs)
        }

        private val downloadMutex = Mutex()
        private val downloadClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        private val _modelState = MutableStateFlow<WakeModelState>(WakeModelState.Idle)
        val modelState: StateFlow<WakeModelState> = _modelState.asStateFlow()

        fun normalizePhrase(raw: String): String {
            return raw.trim()
                .lowercase()
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { DEFAULT_WAKE_PHRASE }
        }

        fun isModelReady(context: Context): Boolean {
            val modelDir = File(context.filesDir, MODEL_DIR_NAME)
            return File(modelDir, "conf").exists() && File(modelDir, "am").exists()
        }

        /**
         * Downloads and unpacks `vosk-model-small-en-in-0.4` into `filesDir/vosk-model` once.
         */
        suspend fun ensureModelDownloaded(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (isModelReady(appCtx)) {
                _modelState.value = WakeModelState.Ready
                return true
            }

            return downloadMutex.withLock {
                if (isModelReady(appCtx)) {
                    _modelState.value = WakeModelState.Ready
                    return@withLock true
                }

                val tempZip = File(appCtx.cacheDir, "vosk-model-small-en-in-0.4.zip")
                val tempExtractDir = File(appCtx.cacheDir, "vosk-extract-tmp")
                val targetDir = File(appCtx.filesDir, MODEL_DIR_NAME)

                try {
                    _modelState.value = WakeModelState.Downloading(0)
                    downloadModelZip(tempZip)

                    _modelState.value = WakeModelState.Extracting
                    tempExtractDir.deleteRecursively()
                    tempExtractDir.mkdirs()
                    unzipSafely(tempZip, tempExtractDir)

                    val unpackedRoot = findUnpackedModelRoot(tempExtractDir)
                    if (unpackedRoot == null) {
                        _modelState.value = WakeModelState.Error("Invalid Vosk model archive")
                        return@withLock false
                    }

                    targetDir.deleteRecursively()
                    if (!unpackedRoot.renameTo(targetDir)) {
                        unpackedRoot.copyRecursively(targetDir, overwrite = true)
                    }

                    if (!isModelReady(appCtx)) {
                        _modelState.value = WakeModelState.Error("Vosk model files incomplete")
                        return@withLock false
                    }

                    _modelState.value = WakeModelState.Ready
                    Log.i(TAG, "Vosk model ready at ${targetDir.absolutePath}")
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to download/unpack Vosk model", e)
                    _modelState.value = WakeModelState.Error(
                        e.message ?: "Model download failed"
                    )
                    false
                } finally {
                    tempZip.delete()
                    tempExtractDir.deleteRecursively()
                }
            }
        }

        private fun downloadModelZip(destZip: File) {
            val request = Request.Builder().url(MODEL_URL).build()
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code} downloading Vosk model")
                }
                val body = response.body ?: throw IllegalStateException("Empty Vosk model body")
                val totalBytes = body.contentLength()
                var bytesRead = 0L
                var lastPercent = -1

                body.byteStream().use { input ->
                    FileOutputStream(destZip).use { output ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            bytesRead += read
                            if (totalBytes > 0) {
                                val percent = ((bytesRead * 100) / totalBytes).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    _modelState.value = WakeModelState.Downloading(percent)
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun unzipSafely(zipFile: File, destDir: File) {
            val destCanonical = destDir.canonicalPath + File.separator
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                val buffer = ByteArray(8192)
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(destDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(destCanonical)) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val count = zis.read(buffer)
                                if (count == -1) break
                                fos.write(buffer, 0, count)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }

        private fun findUnpackedModelRoot(extractDir: File): File? {
            if (File(extractDir, "conf").exists()) {
                return extractDir
            }
            val subdirs = extractDir.listFiles { file -> file.isDirectory } ?: return null
            return subdirs.firstOrNull { dir ->
                File(dir, "conf").exists() && File(dir, "am").exists()
            }
        }
    }
}
