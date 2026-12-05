package com.voiceagent.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Coordinates Android native SpeechRecognizer (en-IN) and TextToSpeech with strict
 * main-thread affinity and self-hearing prevention.
 */
class VoiceManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false
    private var isDestroyed = false

    private var activeOnResult: ((String) -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null

    private var pendingSpeakText: String? = null
    private var pendingSpeakOnDone: (() -> Unit)? = null
    private val utteranceCallbacks = mutableMapOf<String, () -> Unit>()

    init {
        initTextToSpeech()
    }

    private fun initTextToSpeech() {
        try {
            textToSpeech = TextToSpeech(appContext) { status ->
                mainHandler.post {
                    if (isDestroyed) return@post
                    if (status == TextToSpeech.SUCCESS) {
                        configureTtsEngine()
                    } else {
                        Log.e(TAG, "TextToSpeech init failed with status=$status")
                        isTtsReady = false
                        val fallback = pendingSpeakOnDone
                        pendingSpeakText = null
                        pendingSpeakOnDone = null
                        fallback?.invoke()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create TextToSpeech", e)
        }
    }

    private fun configureTtsEngine() {
        val tts = textToSpeech ?: return
        try {
            val indianLocale = Locale.forLanguageTag(LOCALE_EN_IN)
            val result = tts.setLanguage(indianLocale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.language = Locale.US
            }

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    completeUtterance(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    Log.e(TAG, "TTS utterance error for id=$utteranceId")
                    completeUtterance(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.e(TAG, "TTS utterance error code=$errorCode for id=$utteranceId")
                    completeUtterance(utteranceId)
                }
            })

            isTtsReady = true
            val queuedText = pendingSpeakText
            val queuedDone = pendingSpeakOnDone
            pendingSpeakText = null
            pendingSpeakOnDone = null
            if (!queuedText.isNullOrBlank()) {
                speakInternal(queuedText, queuedDone)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure TextToSpeech", e)
        }
    }

    private fun completeUtterance(utteranceId: String?) {
        mainHandler.post {
            if (isDestroyed || utteranceId == null) return@post
            val callback = utteranceCallbacks.remove(utteranceId)
            callback?.invoke()
        }
    }

    /**
     * Stops any active speech recognition first (no self-hearing) and speaks [text] via TTS.
     * Invokes [onDone] on the main thread when speaking completes.
     */
    fun speak(text: String, onDone: (() -> Unit)? = null) {
        mainScope.launch {
            if (isDestroyed) return@launch
            stopListeningInternal()

            val cleanText = text.trim()
            if (cleanText.isEmpty()) {
                onDone?.invoke()
                return@launch
            }

            if (!isTtsReady) {
                pendingSpeakText = cleanText
                pendingSpeakOnDone = onDone
                return@launch
            }

            speakInternal(cleanText, onDone)
        }
    }

    private fun speakInternal(text: String, onDone: (() -> Unit)?) {
        val tts = textToSpeech
        if (tts == null) {
            Log.w(TAG, "TextToSpeech unavailable for speak('$text')")
            onDone?.invoke()
            return
        }

        try {
            val utteranceId = UUID.randomUUID().toString()
            utteranceCallbacks.clear()
            if (onDone != null) {
                utteranceCallbacks[utteranceId] = onDone
            }
            val status = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (status == TextToSpeech.ERROR) {
                Log.e(TAG, "TextToSpeech.speak returned ERROR for '$text'")
                utteranceCallbacks.remove(utteranceId)
                onDone?.invoke()
            }
        } catch (e: Exception) {
            Log.e(TAG, "TextToSpeech.speak failed", e)
            onDone?.invoke()
        }
    }

    /**
     * Starts listening with Android [SpeechRecognizer] (en-IN) on [Dispatchers.Main].
     */
    fun startListening(
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainScope.launch {
            if (isDestroyed) return@launch
            stopSpeakingInternal()
            stopListeningInternal()

            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                Log.e(TAG, "Speech recognition service is not available on this device")
                onError("Speech recognition unavailable")
                return@launch
            }

            activeOnResult = onResult
            activeOnError = onError

            try {
                val recognizer = getOrCreateRecognizer()
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, LOCALE_EN_IN)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LOCALE_EN_IN)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                }
                recognizer.startListening(intent)
                Log.d(TAG, "SpeechRecognizer started listening (en-IN)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start SpeechRecognizer", e)
                val errCb = activeOnError
                clearRecognizerCallbacks()
                errCb?.invoke("Failed to start microphone")
            }
        }
    }

    /**
     * Cancels active speech recognition immediately.
     */
    fun stopListening() {
        mainScope.launch {
            stopListeningInternal()
        }
    }

    /**
     * Stops active TTS playback and clears pending utterance callbacks.
     */
    fun stopSpeaking() {
        mainScope.launch {
            stopSpeakingInternal()
        }
    }

    private fun stopSpeakingInternal() {
        pendingSpeakText = null
        pendingSpeakOnDone = null
        utteranceCallbacks.clear()
        try {
            textToSpeech?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop TextToSpeech", e)
        }
    }

    private fun stopListeningInternal() {
        clearRecognizerCallbacks()
        try {
            speechRecognizer?.cancel()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to cancel SpeechRecognizer", e)
        }
    }

    private fun getOrCreateRecognizer(): SpeechRecognizer {
        val existing = speechRecognizer
        if (existing != null) {
            return existing
        }

        val created = SpeechRecognizer.createSpeechRecognizer(appContext)
        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onError(error: Int) {
                val message = mapSpeechError(error)
                Log.w(TAG, "SpeechRecognizer error ($error): $message")
                val errCb = activeOnError
                clearRecognizerCallbacks()
                errCb?.invoke(message)
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val transcript = matches?.firstOrNull()?.trim().orEmpty()
                val resCb = activeOnResult
                val errCb = activeOnError
                clearRecognizerCallbacks()

                if (transcript.isNotEmpty()) {
                    Log.d(TAG, "SpeechRecognizer transcript: $transcript")
                    resCb?.invoke(transcript)
                } else {
                    errCb?.invoke("Didn't catch that")
                }
            }
        })
        speechRecognizer = created
        return created
    }

    private fun clearRecognizerCallbacks() {
        activeOnResult = null
        activeOnError = null
    }

    private fun mapSpeechError(error: Int): String {
        return when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error"
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Microphone busy"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
            else -> "Speech error ($error)"
        }
    }

    /**
     * Releases [SpeechRecognizer] and [TextToSpeech] resources cleanly.
     */
    fun destroy() {
        isDestroyed = true
        mainHandler.post {
            stopSpeakingInternal()
            stopListeningInternal()
            try {
                speechRecognizer?.destroy()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to destroy SpeechRecognizer", e)
            }
            speechRecognizer = null

            try {
                textToSpeech?.shutdown()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to shutdown TextToSpeech", e)
            }
            textToSpeech = null
            isTtsReady = false
            mainScope.cancel()
        }
    }

    companion object {
        private const val TAG = "VoiceAgent"
        private const val LOCALE_EN_IN = "en-IN"
    }
}
