package com.voiceagent.app.voice

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Human-readable metadata for an available [TextToSpeech] voice.
 */
data class VoiceOption(
    val name: String,
    val label: String,
    val localeTag: String,
    val isNetworkRequired: Boolean
)

/**
 * Coordinates Android native SpeechRecognizer (en-IN) and TextToSpeech with Google TTS preference,
 * selectable Indian/international voices, main-thread affinity, and self-hearing prevention.
 */
class VoiceManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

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
        initTextToSpeech(preferGoogleEngine = true)
    }

    private fun initTextToSpeech(preferGoogleEngine: Boolean) {
        try {
            val listener = TextToSpeech.OnInitListener { status ->
                mainHandler.post {
                    if (isDestroyed) return@post
                    if (status == TextToSpeech.SUCCESS) {
                        configureTtsEngine()
                    } else if (preferGoogleEngine) {
                        Log.w(TAG, "Google TTS init failed (status=$status); falling back to default engine")
                        try {
                            textToSpeech?.shutdown()
                        } catch (e: Exception) {
                            Log.w(TAG, "Cleanup of failed Google TTS skipped: ${e.message}")
                        }
                        textToSpeech = null
                        initTextToSpeech(preferGoogleEngine = false)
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

            textToSpeech = if (preferGoogleEngine) {
                TextToSpeech(appContext, listener, GOOGLE_TTS_ENGINE)
            } else {
                TextToSpeech(appContext, listener)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create TextToSpeech (preferGoogle=$preferGoogleEngine)", e)
            if (preferGoogleEngine) {
                initTextToSpeech(preferGoogleEngine = false)
            }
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
            refreshAvailableVoicesInternal()
            applySavedVoiceInternal()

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

    /**
     * Queries available TTS voices grouped with Indian English & Hindi first, then US/UK/AU English.
     */
    fun getAvailableVoices(): List<VoiceOption> {
        val list = refreshAvailableVoicesInternal()
        return list
    }

    /**
     * Persists [voiceName] in SharedPreferences and applies it immediately to [TextToSpeech].
     */
    fun setVoiceByName(voiceName: String) {
        val cleanName = voiceName.trim()
        if (cleanName.isEmpty()) return

        saveVoiceName(cleanName)
        mainScope.launch {
            if (!isDestroyed) {
                applyVoiceInternal(cleanName)
            }
        }
    }

    /**
     * Applies [voiceName] and speaks a short sample line so the user can audition it live.
     */
    fun previewVoice(voiceName: String) {
        val cleanName = voiceName.trim()
        if (cleanName.isNotEmpty()) {
            saveVoiceName(cleanName)
        }
        mainScope.launch {
            if (isDestroyed) return@launch
            if (cleanName.isNotEmpty()) {
                applyVoiceInternal(cleanName)
            }
            speakInternal(PREVIEW_PHRASE, onDone = null)
        }
    }

    /**
     * Re-applies the saved voice from SharedPreferences (used when settings change in another screen).
     */
    fun reloadSavedVoice() {
        mainScope.launch {
            if (!isDestroyed) {
                applySavedVoiceInternal()
            }
        }
    }

    private fun refreshAvailableVoicesInternal(): List<VoiceOption> {
        val tts = textToSpeech ?: return emptyList()
        return try {
            val rawVoices = tts.voices?.toList().orEmpty()
            val online = isDeviceOnline(appContext)
            val filtered = rawVoices.filter { voice ->
                val rank = localePriority(voice.locale)
                rank <= MAX_PREFERRED_PRIORITY && (online || !voice.isNetworkConnectionRequired)
            }.ifEmpty {
                rawVoices.filter { voice ->
                    voice.locale.language.equals("en", ignoreCase = true) &&
                        (online || !voice.isNetworkConnectionRequired)
                }
            }

            val sorted = filtered.sortedWith(
                compareBy<Voice>(
                    { localePriority(it.locale) },
                    { it.isNetworkConnectionRequired },
                    { it.name }
                )
            )

            val counters = mutableMapOf<String, Int>()
            val options = sorted.map { voice ->
                val baseTitle = localeBaseLabel(voice.locale)
                val index = (counters[baseTitle] ?: 0) + 1
                counters[baseTitle] = index

                val genderHint = detectGenderHint(voice)
                val suffixParts = mutableListOf("Voice $index")
                if (genderHint != null) {
                    suffixParts.add(genderHint)
                }
                val networkSuffix = if (voice.isNetworkConnectionRequired) " [Online]" else ""
                val label = "$baseTitle (${suffixParts.joinToString(", ")})$networkSuffix"

                VoiceOption(
                    name = voice.name,
                    label = label,
                    localeTag = voice.locale.toLanguageTag(),
                    isNetworkRequired = voice.isNetworkConnectionRequired
                )
            }

            _availableVoices.value = options
            options
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query TTS voices", e)
            emptyList()
        }
    }

    private fun applySavedVoiceInternal() {
        val savedName = getSavedVoiceName(appContext)
        if (savedName.isNotEmpty() && applyVoiceInternal(savedName)) {
            return
        }

        // Default to the best available local Indian English voice if none saved yet
        val tts = textToSpeech ?: return
        try {
            val bestEnIn = tts.voices
                ?.firstOrNull { voice ->
                    voice.locale.language.equals("en", ignoreCase = true) &&
                        voice.locale.country.equals("IN", ignoreCase = true) &&
                        !voice.isNetworkConnectionRequired
                }
            if (bestEnIn != null) {
                tts.voice = bestEnIn
            }
        } catch (e: Exception) {
            Log.w(TAG, "Default en-IN voice selection skipped: ${e.message}")
        }
    }

    private fun applyVoiceInternal(voiceName: String): Boolean {
        val tts = textToSpeech ?: return false
        return try {
            val match = tts.voices?.firstOrNull { it.name == voiceName } ?: return false
            tts.voice = match
            tts.language = match.locale
            Log.d(TAG, "Applied TTS voice: ${match.name} (${match.locale.toLanguageTag()})")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply TTS voice '$voiceName'", e)
            false
        }
    }

    private fun localePriority(locale: Locale?): Int {
        if (locale == null) return 99
        val lang = locale.language.lowercase()
        val country = locale.country.uppercase()
        return when {
            lang == "en" && country == "IN" -> 0
            lang == "hi" && country == "IN" -> 1
            lang == "en" && country == "US" -> 2
            lang == "en" && country == "GB" -> 3
            lang == "en" && country == "AU" -> 4
            lang == "en" -> 5
            else -> 99
        }
    }

    private fun localeBaseLabel(locale: Locale?): String {
        if (locale == null) return "English"
        val lang = locale.language.lowercase()
        val country = locale.country.uppercase()
        return when {
            lang == "en" && country == "IN" -> "Indian English"
            lang == "hi" && country == "IN" -> "Hindi"
            lang == "en" && country == "US" -> "US English"
            lang == "en" && country == "GB" -> "UK English"
            lang == "en" && country == "AU" -> "Australian English"
            else -> locale.displayName.ifBlank { locale.toLanguageTag() }
        }
    }

    private fun detectGenderHint(voice: Voice): String? {
        val combined = buildString {
            append(voice.name.lowercase())
            append(' ')
            voice.features?.forEach { feature ->
                append(feature.lowercase())
                append(' ')
            }
        }
        return when {
            combined.contains("female") -> "Female"
            combined.contains("male") -> "Male"
            else -> null
        }
    }

    private fun isDeviceOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            Log.w(TAG, "Connectivity check skipped: ${e.message}")
            true
        }
    }

    private fun saveVoiceName(voiceName: String) {
        try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SELECTED_VOICE, voiceName)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save selected voice", e)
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
        private const val GOOGLE_TTS_ENGINE = "com.google.android.tts"
        private const val MAX_PREFERRED_PRIORITY = 4
        private const val PREVIEW_PHRASE = "Hello, I am your personal voice assistant."
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_SELECTED_VOICE = "selected_voice_name"

        fun getSavedVoiceName(context: Context): String {
            return try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_SELECTED_VOICE, "")
                    .orEmpty()
                    .trim()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read saved voice name", e)
                ""
            }
        }
    }
}
