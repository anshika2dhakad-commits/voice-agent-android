package com.voiceagent.app.utils

import android.content.Context
import android.util.Log
import com.voiceagent.app.safety.SafetyGuard
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Privacy-safe file logger that mirrors `VoiceAgent` logs to `filesDir/voice_agent_logs.txt`
 * after redacting sensitive values via [SafetyGuard.redactSensitiveText].
 */
object FileLogger {

    private const val DEFAULT_TAG = "VoiceAgent"
    const val LOG_FILE_NAME = "voice_agent_logs.txt"
    internal const val MAX_LOG_BYTES = 1024L * 1024L
    internal const val KEEP_LOG_BYTES = 500L * 1024L

    private val lock = Any()
    private val logExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VoiceAgent-FileLogger").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    /**
     * Initializes [FileLogger] with application context and ensures [SafetyGuard] rules are loaded.
     */
    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        SafetyGuard.init(appCtx)
    }

    fun d(tag: String = DEFAULT_TAG, message: String) {
        Log.d(tag, message)
        enqueue("D", tag, message)
    }

    fun i(tag: String = DEFAULT_TAG, message: String) {
        Log.i(tag, message)
        enqueue("I", tag, message)
    }

    fun w(tag: String = DEFAULT_TAG, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.w(tag, message, throwable)
        } else {
            Log.w(tag, message)
        }
        val fullMessage = buildThrowableMessage(message, throwable)
        enqueue("W", tag, fullMessage)
    }

    fun e(tag: String = DEFAULT_TAG, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(tag, message, throwable)
        } else {
            Log.e(tag, message)
        }
        val fullMessage = buildThrowableMessage(message, throwable)
        enqueue("E", tag, fullMessage)
    }

    /**
     * Flushes queued writes and returns `filesDir/voice_agent_logs.txt`, creating it if empty.
     */
    fun getShareableLogFile(context: Context): File {
        init(context)
        try {
            logExecutor.submit { }.get(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(DEFAULT_TAG, "Timed out waiting for FileLogger flush: ${e.message}")
        }
        val file = getLogFile(context)
        synchronized(lock) {
            try {
                if (!file.exists()) {
                    file.parentFile?.mkdirs()
                    file.createNewFile()
                }
            } catch (e: Exception) {
                Log.e(DEFAULT_TAG, "Failed to prepare shareable log file", e)
            }
        }
        return file
    }

    fun getLogFile(context: Context): File {
        return File(context.applicationContext.filesDir, LOG_FILE_NAME)
    }

    private fun buildThrowableMessage(message: String, throwable: Throwable?): String {
        if (throwable == null) return message
        val stack = Log.getStackTraceString(throwable).trim()
        return if (stack.isNotEmpty()) "$message\n$stack" else message
    }

    private fun enqueue(level: String, tag: String, message: String) {
        val ctx = appContext ?: return
        try {
            logExecutor.execute {
                val file = getLogFile(ctx)
                appendLineToFile(
                    file = file,
                    level = level,
                    tag = tag,
                    message = message,
                    context = ctx
                )
            }
        } catch (e: Exception) {
            Log.w(DEFAULT_TAG, "Failed to enqueue log write: ${e.message}")
        }
    }

    /**
     * Appends a single timestamped, redacted log entry to [file] and enforces a 1 MB rolling cap.
     */
    internal fun appendLineToFile(
        file: File,
        level: String,
        tag: String,
        message: String,
        context: Context? = appContext,
        maxBytes: Long = MAX_LOG_BYTES,
        keepBytes: Long = KEEP_LOG_BYTES
    ) {
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(Date())
                val redactedMessage = SafetyGuard.redactSensitiveText(message, context)
                val entry = "[$timestamp] [$level/$tag] $redactedMessage\n"
                file.appendText(entry, Charsets.UTF_8)
                trimIfExceedsCap(file, maxBytes = maxBytes, keepBytes = keepBytes)
            } catch (e: Exception) {
                Log.w(DEFAULT_TAG, "Failed writing debug log file: ${e.message}")
            }
        }
    }

    private fun trimIfExceedsCap(file: File, maxBytes: Long, keepBytes: Long) {
        val length = file.length()
        if (length <= maxBytes) return
        val clampedKeep = keepBytes.coerceIn(1024L, maxBytes)
        val startOffset = (length - clampedKeep).coerceAtLeast(0L)
        val tailBytes = ByteArray((length - startOffset).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            raf.readFully(tailBytes)
        }
        val firstNewline = tailBytes.indexOf('\n'.code.toByte())
        val sliceStart = if (firstNewline in 0 until tailBytes.size - 1) {
            firstNewline + 1
        } else {
            0
        }
        val trimmedText = String(
            tailBytes,
            sliceStart,
            tailBytes.size - sliceStart,
            Charsets.UTF_8
        )
        file.writeText(trimmedText, Charsets.UTF_8)
    }
}
