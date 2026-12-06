package com.voiceagent.app.brain

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.voiceagent.app.utils.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * User-selectable offline LiteRT-LM model choice (3-way toggle, defaulting to [NONE]).
 */
enum class OfflineModelChoice(
    val prefValue: String,
    val displayName: String,
    val fileName: String?,
    val downloadUrl: String?,
    val approximateSizeLabel: String
) {
    NONE(
        prefValue = "none",
        displayName = "Off (Cloud + Local Regex Only)",
        fileName = null,
        downloadUrl = null,
        approximateSizeLabel = "0 MB"
    ),
    QWEN_0_6B(
        prefValue = "qwen_0_6b",
        displayName = "Qwen3-0.6B (Fast, ~600 MB)",
        fileName = "Qwen3-0.6B.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
        approximateSizeLabel = "~600 MB"
    ),
    GEMMA_4_E2B(
        prefValue = "gemma_4_e2b",
        displayName = "Gemma 4 E2B (Smart, ~2.6 GB)",
        fileName = "gemma-4-E2B-it.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        approximateSizeLabel = "~2.6 GB"
    );

    companion object {
        fun fromPrefValue(raw: String?): OfflineModelChoice {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.prefValue == clean } ?: NONE
        }
    }
}

/**
 * Manages optional on-device `.litertlm` model downloads, lifecycle, and single-threaded
 * LiteRT-LM inference for offline task decomposition.
 */
object OfflineLlmManager {

    private const val TAG = "VoiceAgent"
    private const val PREFS_NAME = "voice_agent_prefs"
    private const val KEY_OFFLINE_MODEL_CHOICE = "offline_model_choice"
    private const val KEY_OFFLINE_USE_GPU = "offline_llm_use_gpu"
    private const val MODELS_DIR_NAME = "models"
    internal const val MIN_VALID_MODEL_BYTES = 100L * 1024L * 1024L
    private const val MAX_NUM_TOKENS = 2048
    private const val MAX_OUTPUT_TOKENS = 512

    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteRT-LM-Engine").apply { isDaemon = true }
    }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile
    private var appContext: Context? = null

    private var activeEngine: Engine? = null
    private var activeEngineChoice: OfflineModelChoice = OfflineModelChoice.NONE
    private var activeEngineClosed = AtomicBoolean(true)
    private val activeDownloadCall = AtomicReference<Call?>(null)

    private val _selectedChoiceFlow = MutableStateFlow(OfflineModelChoice.NONE)
    val selectedChoiceFlow: StateFlow<OfflineModelChoice> = _selectedChoiceFlow.asStateFlow()

    private val _loadedChoiceFlow = MutableStateFlow(OfflineModelChoice.NONE)
    val loadedChoiceFlow: StateFlow<OfflineModelChoice> = _loadedChoiceFlow.asStateFlow()

    private val _useGpuFlow = MutableStateFlow(false)
    val useGpuFlow: StateFlow<Boolean> = _useGpuFlow.asStateFlow()

    private val _downloadingChoiceFlow = MutableStateFlow<OfflineModelChoice?>(null)
    val downloadingChoiceFlow: StateFlow<OfflineModelChoice?> = _downloadingChoiceFlow.asStateFlow()

    private val _downloadProgressFlow = MutableStateFlow(0)
    val downloadProgressFlow: StateFlow<Int> = _downloadProgressFlow.asStateFlow()

    private val _statusMessageFlow = MutableStateFlow("")
    val statusMessageFlow: StateFlow<String> = _statusMessageFlow.asStateFlow()

    /**
     * Initializes cached preferences without eagerly loading any `.litertlm` model into RAM.
     */
    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        _selectedChoiceFlow.value = getSelectedChoice(appCtx)
        _useGpuFlow.value = isGpuEnabled(appCtx)
    }

    fun getSelectedChoice(context: Context? = appContext): OfflineModelChoice {
        val ctx = context ?: return _selectedChoiceFlow.value
        return try {
            val saved = ctx.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_OFFLINE_MODEL_CHOICE, OfflineModelChoice.NONE.prefValue)
            val parsed = OfflineModelChoice.fromPrefValue(saved)
            _selectedChoiceFlow.value = parsed
            parsed
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed reading offline model preference: ${e.message}")
            OfflineModelChoice.NONE
        }
    }

    /**
     * Persists [choice] and immediately closes any loaded engine when switching away or to [OfflineModelChoice.NONE].
     */
    suspend fun setSelectedChoice(context: Context, choice: OfflineModelChoice) {
        val appCtx = context.applicationContext
        appContext = appCtx
        _selectedChoiceFlow.value = choice
        try {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_OFFLINE_MODEL_CHOICE, choice.prefValue)
                .apply()
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed saving offline model choice", e)
        }
        withContext(engineDispatcher) {
            if (choice == OfflineModelChoice.NONE || activeEngineChoice != choice) {
                closeActiveEngineOnDispatcher()
            }
        }
    }

    fun isGpuEnabled(context: Context? = appContext): Boolean {
        val ctx = context ?: return _useGpuFlow.value
        return try {
            val enabled = ctx.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_OFFLINE_USE_GPU, false)
            _useGpuFlow.value = enabled
            enabled
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed reading GPU preference: ${e.message}")
            false
        }
    }

    suspend fun setGpuEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        appContext = appCtx
        _useGpuFlow.value = enabled
        try {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_OFFLINE_USE_GPU, enabled)
                .apply()
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed saving GPU preference", e)
        }
        withContext(engineDispatcher) {
            closeActiveEngineOnDispatcher()
        }
    }

    fun getModelsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, MODELS_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getModelFile(context: Context, choice: OfflineModelChoice): File? {
        val name = choice.fileName ?: return null
        return File(getModelsDir(context), name)
    }

    /**
     * Returns true when the `.litertlm` file for [choice] exists on disk and exceeds 100 MB.
     */
    fun isModelDownloaded(
        context: Context,
        choice: OfflineModelChoice,
        minBytes: Long = MIN_VALID_MODEL_BYTES
    ): Boolean {
        val file = getModelFile(context, choice) ?: return false
        return file.exists() && file.isFile && file.length() > minBytes
    }

    /**
     * Downloads [choice] into `filesDir/models` via temporary file streaming and atomic rename.
     */
    suspend fun downloadModel(
        context: Context,
        choice: OfflineModelChoice,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val url = choice.downloadUrl
            ?: return@withContext Result.failure(IllegalArgumentException("No download URL for ${choice.name}"))
        val targetFile = getModelFile(context, choice)
            ?: return@withContext Result.failure(IllegalArgumentException("No file name for ${choice.name}"))

        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        _downloadingChoiceFlow.value = choice
        _downloadProgressFlow.value = 0
        _statusMessageFlow.value = "Downloading ${choice.displayName}..."
        onProgress(0)

        try {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
            val request = Request.Builder().url(url).build()
            val call = downloadClient.newCall(request)
            activeDownloadCall.set(call)

            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val err = "Download failed (HTTP ${response.code}) for ${choice.fileName}"
                    _statusMessageFlow.value = err
                    return@withContext Result.failure(IllegalStateException(err))
                }
                val body = response.body
                    ?: return@withContext Result.failure(IllegalStateException("Empty download response"))
                val totalBytes = body.contentLength()
                var downloadedBytes = 0L
                var lastReportedPercent = -1

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            if (totalBytes > 0L) {
                                val percent = ((downloadedBytes * 100L) / totalBytes)
                                    .toInt()
                                    .coerceIn(0, 100)
                                if (percent != lastReportedPercent) {
                                    lastReportedPercent = percent
                                    _downloadProgressFlow.value = percent
                                    onProgress(percent)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (tmpFile.length() <= MIN_VALID_MODEL_BYTES) {
                tmpFile.delete()
                val err = "Downloaded file for ${choice.fileName} is incomplete."
                _statusMessageFlow.value = err
                return@withContext Result.failure(IllegalStateException(err))
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            _downloadProgressFlow.value = 100
            onProgress(100)
            _statusMessageFlow.value = "${choice.displayName} ready offline."
            FileLogger.i(TAG, "Downloaded offline model ${choice.fileName} (${targetFile.length()} bytes)")
            Result.success(targetFile)
        } catch (e: CancellationException) {
            tmpFile.delete()
            _statusMessageFlow.value = "Download cancelled."
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            val msg = "Download failed: ${e.message ?: "unknown error"}"
            _statusMessageFlow.value = msg
            FileLogger.e(TAG, "Failed downloading ${choice.fileName}", e)
            Result.failure(e)
        } finally {
            activeDownloadCall.set(null)
            _downloadingChoiceFlow.value = null
        }
    }

    fun cancelDownload() {
        try {
            activeDownloadCall.getAndSet(null)?.cancel()
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed cancelling active download: ${e.message}")
        }
    }

    /**
     * Imports a user-selected `.litertlm` file into `filesDir/models` cleanly.
     */
    suspend fun importModelFromUri(
        context: Context,
        choice: OfflineModelChoice,
        uri: Uri
    ): Result<File> = withContext(Dispatchers.IO) {
        val targetFile = getModelFile(context, choice)
            ?: return@withContext Result.failure(IllegalArgumentException("Cannot import for NONE"))
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.import.tmp")
        try {
            _statusMessageFlow.value = "Importing ${choice.fileName}..."
            if (tmpFile.exists()) tmpFile.delete()

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalStateException("Unable to open selected file"))
            inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }

            if (tmpFile.length() <= MIN_VALID_MODEL_BYTES) {
                tmpFile.delete()
                val err = "Selected file is smaller than 100 MB and does not look like a full .litertlm model."
                _statusMessageFlow.value = err
                return@withContext Result.failure(IllegalArgumentException(err))
            }

            withContext(engineDispatcher) {
                if (activeEngineChoice == choice) {
                    closeActiveEngineOnDispatcher()
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            _statusMessageFlow.value = "Imported ${choice.displayName}."
            FileLogger.i(TAG, "Imported offline model ${choice.fileName} (${targetFile.length()} bytes)")
            Result.success(targetFile)
        } catch (e: CancellationException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            val msg = "Import failed: ${e.message ?: "unknown error"}"
            _statusMessageFlow.value = msg
            FileLogger.e(TAG, "Failed importing ${choice.fileName}", e)
            Result.failure(e)
        }
    }

    /**
     * Unloads active engine if needed and deletes the downloaded `.litertlm` model file.
     */
    suspend fun deleteModel(context: Context, choice: OfflineModelChoice): Boolean =
        withContext(Dispatchers.IO) {
            withContext(engineDispatcher) {
                if (activeEngineChoice == choice) {
                    closeActiveEngineOnDispatcher()
                }
            }
            if (getSelectedChoice(context) == choice) {
                setSelectedChoice(context, OfflineModelChoice.NONE)
            }
            val file = getModelFile(context, choice) ?: return@withContext false
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            val deleted = !file.exists() || file.delete()
            _statusMessageFlow.value = if (deleted) {
                "Deleted ${choice.fileName}."
            } else {
                "Could not delete ${choice.fileName}."
            }
            deleted
        }

    /**
     * Closes any currently initialized LiteRT-LM engine cleanly.
     */
    suspend fun releaseEngine() {
        withContext(engineDispatcher) {
            closeActiveEngineOnDispatcher()
        }
    }

    /**
     * Decomposes [command] offline via LiteRT-LM on a single dedicated background thread.
     * Returns `null` immediately when [OfflineModelChoice.NONE] is active, file is missing, or on error.
     */
    suspend fun decomposeOffline(
        command: String,
        context: Context? = appContext
    ): List<SubTask>? {
        val ctx = context ?: return null
        val choice = getSelectedChoice(ctx)
        if (choice == OfflineModelChoice.NONE) {
            return null
        }
        if (!isModelDownloaded(ctx, choice)) {
            return null
        }
        val cleanCommand = command.trim()
        if (cleanCommand.isEmpty()) {
            return null
        }

        return withContext(engineDispatcher) {
            val startNs = System.nanoTime()
            try {
                val engine = ensureEngineLoadedOnDispatcher(ctx, choice, isGpuEnabled(ctx))
                    ?: return@withContext null

                val conversationConfig = ConversationConfig(
                    systemInstruction = Contents.of(OFFLINE_DECOMPOSE_SYSTEM_PROMPT),
                    maxOutputToken = MAX_OUTPUT_TOKENS
                )
                val rawResponse = engine.createConversation(conversationConfig).use { conversation ->
                    val message = conversation.sendMessage(cleanCommand)
                    val textFromContents = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString(separator = "") { it.text }
                        .trim()
                    textFromContents.ifEmpty { message.toString().trim() }
                }

                val parsed = TaskDecomposer.parseSubTasksJson(rawResponse)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                FileLogger.i(
                    TAG,
                    "OfflineLLM [${choice.displayName}, ${elapsedMs}ms] -> ${parsed?.size ?: 0} subtasks"
                )
                parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: LiteRtLmJniException) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                FileLogger.e(
                    TAG,
                    "OfflineLLM [${choice.displayName}, ${elapsedMs}ms] JNI error: ${e.message}",
                    e
                )
                null
            } catch (e: Exception) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                FileLogger.e(
                    TAG,
                    "OfflineLLM [${choice.displayName}, ${elapsedMs}ms] failed: ${e.message}",
                    e
                )
                null
            }
        }
    }

    private fun ensureEngineLoadedOnDispatcher(
        context: Context,
        choice: OfflineModelChoice,
        useGpu: Boolean
    ): Engine? {
        if (choice == OfflineModelChoice.NONE) {
            closeActiveEngineOnDispatcher()
            return null
        }
        val modelFile = getModelFile(context, choice) ?: return null
        if (!isModelDownloaded(context, choice)) {
            closeActiveEngineOnDispatcher()
            return null
        }

        val current = activeEngine
        if (current != null && !activeEngineClosed.get() && activeEngineChoice == choice) {
            return current
        }

        closeActiveEngineOnDispatcher()

        val preferredBackend: Backend = if (useGpu) Backend.GPU() else Backend.CPU()
        val initialized = tryInitializeEngine(modelFile.absolutePath, preferredBackend)
            ?: if (useGpu) {
                FileLogger.w(
                    TAG,
                    "GPU init failed for ${choice.fileName}; falling back to CPU backend."
                )
                tryInitializeEngine(modelFile.absolutePath, Backend.CPU())
            } else {
                null
            }

        if (initialized == null) {
            _loadedChoiceFlow.value = OfflineModelChoice.NONE
            return null
        }

        activeEngine = initialized
        activeEngineChoice = choice
        activeEngineClosed = AtomicBoolean(false)
        _loadedChoiceFlow.value = choice
        return initialized
    }

    private fun tryInitializeEngine(modelPath: String, backend: Backend): Engine? {
        var candidate: Engine? = null
        return try {
            val config = EngineConfig(
                modelPath = modelPath,
                backend = backend,
                maxNumTokens = MAX_NUM_TOKENS
            )
            candidate = Engine(config)
            candidate.initialize()
            candidate
        } catch (e: LiteRtLmJniException) {
            FileLogger.e(TAG, "LiteRtLmJniException initializing ${backend.javaClass.simpleName}", e)
            closeCandidateSafely(candidate)
            null
        } catch (e: Exception) {
            FileLogger.e(TAG, "Exception initializing ${backend.javaClass.simpleName}", e)
            closeCandidateSafely(candidate)
            null
        }
    }

    private fun closeCandidateSafely(candidate: Engine?) {
        if (candidate == null) return
        try {
            candidate.close()
        } catch (e: Exception) {
            FileLogger.w(TAG, "Failed closing uninitialized candidate engine: ${e.message}")
        }
    }

    private fun closeActiveEngineOnDispatcher() {
        val engine = activeEngine ?: return
        if (activeEngineClosed.compareAndSet(false, true)) {
            try {
                engine.close()
                FileLogger.i(TAG, "Closed LiteRT-LM engine (${activeEngineChoice.displayName})")
            } catch (e: LiteRtLmJniException) {
                FileLogger.e(TAG, "LiteRtLmJniException closing engine", e)
            } catch (e: Exception) {
                FileLogger.e(TAG, "Failed closing LiteRT-LM engine", e)
            }
        }
        activeEngine = null
        activeEngineChoice = OfflineModelChoice.NONE
        _loadedChoiceFlow.value = OfflineModelChoice.NONE
    }

    private const val OFFLINE_DECOMPOSE_SYSTEM_PROMPT =
        """You split an Android voice command into subtasks. Output ONLY a JSON array of objects, no markdown or extra text.
Allowed "type" values: "open_app", "select_item", "share_to", "search_and_select", "call", "scroll", "custom".
Fields per object: "type", "target", "query", "text".
Example: [{"type":"open_app","target":"WhatsApp","query":"","text":""},{"type":"search_and_select","target":"Anshika","query":"Anshika","text":""}]"""
}
