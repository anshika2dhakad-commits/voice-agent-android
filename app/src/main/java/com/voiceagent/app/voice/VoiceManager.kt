package com.voiceagent.app.voice

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.voiceagent.app.brain.MultilingualNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Represents one of the 4 supported assistant voices and whether its TTS data is installed.
 */
data class VoiceOption(
    val id: String,
    val name: String,
    val label: String,
    val localeTag: String,
    val isInstalled: Boolean,
    val isNetworkRequired: Boolean
)

/**
 * Speech recognizer locale preference under Voice & Wake Word settings.
 */
enum class SpeechLanguageMode(
    val prefValue: String,
    val label: String,
    val recognizerLocaleTag: String
) {
    AUTO_HINGLISH("auto_hinglish", "Auto / Hinglish (en-IN)", "en-IN"),
    HINDI("hi_in", "Hindi (hi-IN)", "hi-IN"),
    ENGLISH("en_in", "English (en-IN)", "en-IN");

    companion object {
        fun fromPref(raw: String?): SpeechLanguageMode {
            val clean = raw.orEmpty().trim().lowercase()
            return entries.firstOrNull { it.prefValue == clean } ?: AUTO_HINGLISH
        }
    }
}

/**
 * Coordinates Android native SpeechRecognizer (`en-IN` / `hi-IN`) and dual-voice TextToSpeech
 * with Google TTS preference, automatic English/Hindi voice switching, main-thread affinity,
 * and self-hearing prevention.
 */
class VoiceManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _ttsStatusSummary = MutableStateFlow("Checking installed TTS voices...")
    val ttsStatusSummary: StateFlow<String> = _ttsStatusSummary.asStateFlow()

    private val fastSttManager = FastSttManager(appContext)
    private var fastSttJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false
    private var isDestroyed = false
    private var activeVoiceName: String = ""
    private var activeEnVoiceName: String = ""
    private var activeHiVoiceName: String = ""
    private var activeEngineLabel: String = "Google TTS"

    private var activeOnResult: ((String) -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null
    private var activeOnPartialTranscript: ((String) -> Unit)? = null
    private var activeOnAudioLevel: ((Float) -> Unit)? = null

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

            activeEngineLabel = if (preferGoogleEngine) "Google TTS" else "System TTS"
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
            if (activeEngineLabel == "System TTS") {
                val defaultEngine = tts.defaultEngine.orEmpty()
                if (defaultEngine.contains("google", ignoreCase = true)) {
                    activeEngineLabel = "Google TTS"
                } else if (defaultEngine.isNotBlank()) {
                    activeEngineLabel = defaultEngine.substringAfterLast('.')
                }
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
     * Returns the 4 distinct voice slots (Indian English Female/Male, Hindi Female/Male).
     */
    fun getAvailableVoices(): List<VoiceOption> = refreshAvailableVoicesInternal()

    /**
     * Re-queries TTS voices (for example after returning from Google TTS voice downloads).
     */
    fun refreshVoices() {
        mainScope.launch {
            if (!isDestroyed && isTtsReady) {
                refreshAvailableVoicesInternal()
                applySavedVoiceInternal()
            }
        }
    }

    /**
     * Persists [voiceName] as the preferred voice for its locale (or English by default)
     * and applies it immediately to [TextToSpeech].
     */
    fun setVoiceByName(voiceName: String) {
        val cleanName = voiceName.trim()
        if (cleanName.isEmpty()) return

        val isHindiVoice = _availableVoices.value
            .firstOrNull { it.name == cleanName }
            ?.localeTag
            ?.startsWith("hi", ignoreCase = true) == true
        if (isHindiVoice) {
            setHindiVoiceByName(cleanName)
        } else {
            setEnglishVoiceByName(cleanName)
        }
    }

    /**
     * Persists [voiceName] as the preferred Indian English (`en-IN`) voice.
     */
    fun setEnglishVoiceByName(voiceName: String) {
        val cleanName = voiceName.trim()
        if (cleanName.isEmpty()) return
        activeEnVoiceName = cleanName
        saveVoiceName(cleanName, KEY_SELECTED_EN_VOICE)
        saveVoiceName(cleanName, KEY_SELECTED_VOICE)
        mainScope.launch {
            if (!isDestroyed) {
                applyVoiceInternal(cleanName)
            }
        }
    }

    /**
     * Persists [voiceName] as the preferred Hindi (`hi-IN`) voice.
     */
    fun setHindiVoiceByName(voiceName: String) {
        val cleanName = voiceName.trim()
        if (cleanName.isEmpty()) return
        activeHiVoiceName = cleanName
        saveVoiceName(cleanName, KEY_SELECTED_HI_VOICE)
        mainScope.launch {
            if (!isDestroyed) {
                applyVoiceInternal(cleanName)
            }
        }
    }

    /**
     * Applies [option] (if installed) and speaks a natural preview line; returns false if download is needed.
     */
    fun previewVoice(option: VoiceOption): Boolean {
        if (!option.isInstalled || option.name.isBlank()) {
            return false
        }
        val isHindi = option.localeTag.startsWith("hi", ignoreCase = true)
        if (isHindi) {
            activeHiVoiceName = option.name
            saveVoiceName(option.name, KEY_SELECTED_HI_VOICE)
        } else {
            activeEnVoiceName = option.name
            saveVoiceName(option.name, KEY_SELECTED_EN_VOICE)
            saveVoiceName(option.name, KEY_SELECTED_VOICE)
        }
        mainScope.launch {
            if (isDestroyed) return@launch
            applyVoiceInternal(option.name)
            val sample = if (isHindi) PREVIEW_PHRASE_HI else PREVIEW_PHRASE_EN
            speakInternal(sample, onDone = null, overrideVoiceName = option.name)
        }
        return true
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
            val enInVoices = rawVoices.filter { isIndianEnglishLocale(it.locale) }
            val hiInVoices = rawVoices
                .filter { isHindiLocale(it.locale) }
                .sortedByDescending { it.locale?.country.equals("IN", ignoreCase = true) }

            Log.i(
                TAG,
                "TTS[$activeEngineLabel] online=$online enIN=${enInVoices.size} hi=${hiInVoices.size} " +
                    "voices=${(enInVoices + hiInVoices).joinToString { "${it.name}(net=${it.isNetworkConnectionRequired},missing=${it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true})" }}"
            )

            val enInUsed = mutableSetOf<String>()
            val enInFemale = pickSlotVoice(
                voices = enInVoices,
                preferredTokens = EN_IN_FEMALE_TOKENS,
                excludedTokens = EN_IN_MALE_TOKENS,
                usedNames = enInUsed,
                online = online,
                allowFallback = true
            )
            val enInMale = pickSlotVoice(
                voices = enInVoices,
                preferredTokens = EN_IN_MALE_TOKENS,
                excludedTokens = EN_IN_FEMALE_TOKENS,
                usedNames = enInUsed,
                online = online,
                allowFallback = false
            )

            val hiInUsed = mutableSetOf<String>()
            val hiInFemale = pickSlotVoice(
                voices = hiInVoices,
                preferredTokens = HI_IN_FEMALE_TOKENS,
                excludedTokens = HI_IN_MALE_TOKENS,
                usedNames = hiInUsed,
                online = online,
                allowFallback = true
            )
            val hiInMale = pickSlotVoice(
                voices = hiInVoices,
                preferredTokens = HI_IN_MALE_TOKENS,
                excludedTokens = HI_IN_FEMALE_TOKENS,
                usedNames = hiInUsed,
                online = online,
                allowFallback = false
            )

            val options = listOf(
                buildOption("en_in_female", "Indian English (Female)", "en-IN", enInFemale),
                buildOption("en_in_male", "Indian English (Male)", "en-IN", enInMale),
                buildOption("hi_in_female", "Hindi (Female)", "hi-IN", hiInFemale),
                buildOption("hi_in_male", "Hindi (Male)", "hi-IN", hiInMale)
            )

            val readyCount = options.count { it.isInstalled }
            _ttsStatusSummary.value = if (readyCount == options.size) {
                "$activeEngineLabel: 4/4 voices ready"
            } else {
                "$activeEngineLabel: $readyCount/4 ready • Install 'English (India)' & 'Hindi (India)' in Google TTS"
            }
            _availableVoices.value = options
            options
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query TTS voices", e)
            _ttsStatusSummary.value = "$activeEngineLabel: Unable to inspect TTS voices"
            emptyList()
        }
    }

    private fun pickSlotVoice(
        voices: List<Voice>,
        preferredTokens: List<String>,
        excludedTokens: List<String>,
        usedNames: MutableSet<String>,
        online: Boolean,
        allowFallback: Boolean
    ): Voice? {
        val usable = voices.filter { voice ->
            val features = voice.features.orEmpty()
            val notInstalled = features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            !notInstalled && (online || !voice.isNetworkConnectionRequired) && voice.name !in usedNames
        }.sortedWith(compareBy<Voice>({ it.isNetworkConnectionRequired }, { it.name }))

        // First look for explicit token order (e.g. ena/enc/ahp/cxx vs end/ene, hia/hic/hid vs hie)
        for (token in preferredTokens) {
            val match = usable.firstOrNull { hasVoiceToken(it.name, token) }
            if (match != null) {
                usedNames.add(match.name)
                return match
            }
        }

        if (allowFallback) {
            val nonExcluded = usable.firstOrNull { voice ->
                excludedTokens.none { token -> hasVoiceToken(voice.name, token) }
            }
            if (nonExcluded != null) {
                usedNames.add(nonExcluded.name)
                return nonExcluded
            }
        }

        return null
    }

    private fun hasVoiceToken(voiceName: String, token: String): Boolean {
        val pattern = Regex("(^|[^a-z0-9])${Regex.escape(token)}($|[^a-z0-9])", RegexOption.IGNORE_CASE)
        return pattern.containsMatchIn(voiceName)
    }

    private fun buildOption(
        id: String,
        baseLabel: String,
        localeTag: String,
        voice: Voice?
    ): VoiceOption {
        val installed = voice != null
        val networkOnly = voice?.isNetworkConnectionRequired == true
        val statusSuffix = when {
            !installed -> " [Download needed]"
            networkOnly -> " [Online]"
            else -> ""
        }
        return VoiceOption(
            id = id,
            name = voice?.name.orEmpty(),
            label = "$baseLabel$statusSuffix",
            localeTag = localeTag,
            isInstalled = installed,
            isNetworkRequired = networkOnly
        )
    }

    private fun isIndianEnglishLocale(locale: Locale?): Boolean {
        if (locale == null) return false
        return locale.language.equals("en", ignoreCase = true) &&
            locale.country.equals("IN", ignoreCase = true)
    }

    private fun isHindiLocale(locale: Locale?): Boolean {
        if (locale == null) return false
        if (!locale.language.equals("hi", ignoreCase = true)) return false
        return locale.country.equals("IN", ignoreCase = true) || locale.country.isEmpty()
    }

    private fun applySavedVoiceInternal() {
        val options = _availableVoices.value
        val legacySaved = getSavedVoiceName(appContext)
        val savedEn = getSavedEnglishVoiceName(appContext)
        val savedHi = getSavedHindiVoiceName(appContext)

        val defaultEn = options.firstOrNull {
            it.isInstalled && it.name.isNotEmpty() && it.localeTag == LOCALE_EN_IN
        }
        val legacyEn = legacySaved.takeIf { name ->
            options.any { it.name == name && it.isInstalled && it.localeTag == LOCALE_EN_IN }
        }.orEmpty()
        activeEnVoiceName = savedEn.takeIf { name ->
            options.any { it.name == name && it.isInstalled }
        } ?: legacyEn.ifEmpty { defaultEn?.name.orEmpty() }

        val defaultHi = options.firstOrNull {
            it.isInstalled && it.name.isNotEmpty() && it.localeTag == LOCALE_HI_IN
        }
        val legacyHi = legacySaved.takeIf { name ->
            options.any { it.name == name && it.isInstalled && it.localeTag == LOCALE_HI_IN }
        }.orEmpty()
        activeHiVoiceName = savedHi.takeIf { name ->
            options.any { it.name == name && it.isInstalled }
        } ?: legacyHi.ifEmpty { defaultHi?.name.orEmpty() }

        val initial = activeEnVoiceName.ifEmpty {
            activeHiVoiceName.ifEmpty {
                options.firstOrNull { it.isInstalled && it.name.isNotEmpty() }?.name.orEmpty()
            }
        }
        if (initial.isNotEmpty()) {
            applyVoiceInternal(initial)
        }
    }

    private fun applyVoiceInternal(voiceName: String): Boolean {
        val tts = textToSpeech ?: return false
        return try {
            val match = tts.voices?.firstOrNull { it.name == voiceName } ?: return false
            val notInstalled = match.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
            if (notInstalled) {
                return false
            }
            // IMPORTANT: setLanguage() resets tts.voice to the locale's default voice on Android,
            // so always set language FIRST (if needed) and setVoice() AFTER.
            if (tts.voice?.locale != match.locale) {
                tts.language = match.locale
            }
            val result = tts.setVoice(match)
            if (result != TextToSpeech.SUCCESS) {
                Log.w(TAG, "setVoice('${match.name}') failed with status=$result")
                return false
            }
            activeVoiceName = match.name
            Log.d(
                TAG,
                "Applied TTS voice: ${match.name} (${match.locale.toLanguageTag()}, net=${match.isNetworkConnectionRequired})"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply TTS voice '$voiceName'", e)
            false
        }
    }

    private fun isDeviceOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            Log.w(TAG, "Connectivity check skipped: ${e.message}")
            true
        }
    }

    private fun saveVoiceName(voiceName: String, key: String = KEY_SELECTED_VOICE) {
        try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, voiceName)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save selected voice ($key)", e)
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

    private fun speakInternal(
        text: String,
        onDone: (() -> Unit)?,
        overrideVoiceName: String? = null
    ) {
        val tts = textToSpeech
        if (tts == null) {
            Log.w(TAG, "TextToSpeech unavailable for speak('$text')")
            onDone?.invoke()
            return
        }

        try {
            if (!overrideVoiceName.isNullOrBlank()) {
                if (tts.voice?.name != overrideVoiceName) {
                    applyVoiceInternal(overrideVoiceName)
                }
            } else {
                val speechMode = getSpeechLanguageMode(appContext)
                val targetLocaleTag = resolveTtsLocaleForUtterance(text, speechMode)
                val targetVoiceName = if (targetLocaleTag == LOCALE_HI_IN) {
                    activeHiVoiceName
                } else {
                    activeEnVoiceName
                }

                val appliedNamed = targetVoiceName.isNotEmpty() &&
                    (tts.voice?.name == targetVoiceName || applyVoiceInternal(targetVoiceName))
                if (!appliedNamed) {
                    val desiredLang = if (targetLocaleTag == LOCALE_HI_IN) "hi" else "en"
                    if (!tts.voice?.locale?.language.equals(desiredLang, ignoreCase = true)) {
                        tts.language = Locale.forLanguageTag(targetLocaleTag)
                    }
                }
            }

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
     * Starts listening via [FastSttManager] (Groq Whisper Turbo -> Whisper -> Gemini Audio) when
     * enabled and online with a configured API key, falling back automatically to Android
     * [SpeechRecognizer] (Tier 4).
     */
    fun startListening(
        onPartialTranscript: (String) -> Unit = {},
        onAudioLevel: (Float) -> Unit = {},
        onStatusUpdate: (String) -> Unit = {},
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainScope.launch {
            if (isDestroyed) return@launch
            stopSpeakingInternal()
            stopListeningInternal()

            val guardDelayMs = WakeWordManager.remainingHandoffGuardMs(WAKE_HANDOFF_GUARD_MS)
            if (guardDelayMs > 0L) {
                delay(guardDelayMs)
                if (isDestroyed) return@launch
            }

            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val fastSttEnabled = prefs.getBoolean(KEY_FAST_CLOUD_STT, true)
            val groqKey = prefs.getString(KEY_GROQ_API_KEY, "").orEmpty().trim()
            val geminiKey = com.voiceagent.app.brain.GeminiClient.getConfiguredKeys(appContext)
                .firstOrNull().orEmpty()
            val hasCloudKey = groqKey.isNotEmpty() || geminiKey.isNotEmpty()

            if (fastSttEnabled && hasCloudKey && isDeviceOnline(appContext)) {
                fastSttJob = mainScope.launch {
                    when (val result = fastSttManager.listenAndTranscribe(
                        groqApiKey = groqKey,
                        geminiApiKey = geminiKey,
                        onAudioLevel = { level ->
                            mainHandler.post {
                                if (!isDestroyed) onAudioLevel(level)
                            }
                        },
                        onTranscribing = {
                            mainHandler.post {
                                if (!isDestroyed) onStatusUpdate("Transcribing...")
                            }
                        }
                    )) {
                        is FastSttResult.Success -> {
                            if (!isDestroyed) {
                                onResult(result.text)
                            }
                        }
                        is FastSttResult.NoSpeech -> {
                            if (!isDestroyed) {
                                onError(result.reason)
                            }
                        }
                        FastSttResult.Cancelled -> Unit
                        is FastSttResult.CloudFailed -> {
                            Log.w(
                                TAG,
                                "FastStt cloud tiers failed (${result.reason}); falling back to Android SpeechRecognizer"
                            )
                            if (!isDestroyed) {
                                startAndroidSpeechRecognizer(
                                    onPartialTranscript = onPartialTranscript,
                                    onAudioLevel = onAudioLevel,
                                    onResult = onResult,
                                    onError = onError
                                )
                            }
                        }
                    }
                }
                return@launch
            }

            startAndroidSpeechRecognizer(
                onPartialTranscript = onPartialTranscript,
                onAudioLevel = onAudioLevel,
                onResult = onResult,
                onError = onError
            )
        }
    }

    private fun startAndroidSpeechRecognizer(
        onPartialTranscript: (String) -> Unit = {},
        onAudioLevel: (Float) -> Unit = {},
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isDestroyed) return
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            Log.e(TAG, "Speech recognition service is not available on this device")
            onError("Speech recognition unavailable")
            return
        }

        activeOnResult = onResult
        activeOnError = onError
        activeOnPartialTranscript = onPartialTranscript
        activeOnAudioLevel = onAudioLevel

        try {
            val recognizer = getOrCreateRecognizer()
            val localeTag = getSpeechLanguageMode(appContext).recognizerLocaleTag
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            }
            recognizer.startListening(intent)
            Log.d(TAG, "SpeechRecognizer started listening ($localeTag)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start SpeechRecognizer", e)
            val errCb = activeOnError
            clearRecognizerCallbacks()
            errCb?.invoke("Failed to start microphone")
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
        fastSttJob?.cancel()
        fastSttJob = null
        fastSttManager.cancelRecording()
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
            override fun onRmsChanged(rmsdB: Float) {
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                val levelCb = activeOnAudioLevel ?: return
                mainHandler.post { levelCb.invoke(normalized) }
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    val partialCb = activeOnPartialTranscript ?: return
                    mainHandler.post { partialCb.invoke(partial) }
                }
            }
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
        activeOnPartialTranscript = null
        activeOnAudioLevel = null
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
        private const val WAKE_HANDOFF_GUARD_MS = 300L
        const val LOCALE_EN_IN = "en-IN"
        const val LOCALE_HI_IN = "hi-IN"
        private const val GOOGLE_TTS_ENGINE = "com.google.android.tts"
        private const val PREVIEW_PHRASE_EN = "Hello, I am Jarvis, your personal voice assistant."
        private const val PREVIEW_PHRASE_HI = "नमस्ते, मैं जार्विस हूँ, आपका वॉइस असिस्टेंट।"
        private const val PREFS_NAME = "voice_agent_prefs"
        private const val KEY_SELECTED_VOICE = "selected_voice_name"
        private const val KEY_SELECTED_EN_VOICE = "selected_en_voice_name"
        private const val KEY_SELECTED_HI_VOICE = "selected_hi_voice_name"
        private const val KEY_SPEECH_LANGUAGE_MODE = "speech_language_mode"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_FAST_CLOUD_STT = "fast_cloud_stt_enabled"

        private val EN_IN_FEMALE_TOKENS = listOf("ena", "enc", "ahp", "cxx", "female")
        private val EN_IN_MALE_TOKENS = listOf("end", "ene", "male")
        private val HI_IN_FEMALE_TOKENS = listOf("hia", "hic", "hid", "cfn", "female")
        private val HI_IN_MALE_TOKENS = listOf("hie", "male")

        /**
         * Selects `"hi-IN"` when [text] contains Devanagari script or when [speechLanguageMode]
         * is explicitly set to Hindi-only; otherwise returns `"en-IN"`.
         */
        fun resolveTtsLocaleForUtterance(
            text: String,
            speechLanguageMode: SpeechLanguageMode = SpeechLanguageMode.AUTO_HINGLISH
        ): String {
            if (MultilingualNormalizer.containsDevanagari(text)) {
                return LOCALE_HI_IN
            }
            return if (speechLanguageMode == SpeechLanguageMode.HINDI) {
                LOCALE_HI_IN
            } else {
                LOCALE_EN_IN
            }
        }

        fun getSpeechLanguageMode(context: Context): SpeechLanguageMode {
            return try {
                val raw = context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_SPEECH_LANGUAGE_MODE, SpeechLanguageMode.AUTO_HINGLISH.prefValue)
                SpeechLanguageMode.fromPref(raw)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read speech language mode: ${e.message}")
                SpeechLanguageMode.AUTO_HINGLISH
            }
        }

        fun setSpeechLanguageMode(context: Context, mode: SpeechLanguageMode) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SPEECH_LANGUAGE_MODE, mode.prefValue)
                    .apply()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save speech language mode", e)
            }
        }

        fun getSavedVoiceName(context: Context): String {
            return getSavedEnglishVoiceName(context)
        }

        fun getSavedEnglishVoiceName(context: Context): String {
            return try {
                val prefs = context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val enVoice = prefs.getString(KEY_SELECTED_EN_VOICE, "").orEmpty().trim()
                enVoice.ifEmpty { prefs.getString(KEY_SELECTED_VOICE, "").orEmpty().trim() }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read saved English voice name", e)
                ""
            }
        }

        fun getSavedHindiVoiceName(context: Context): String {
            return try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_SELECTED_HI_VOICE, "")
                    .orEmpty()
                    .trim()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read saved Hindi voice name", e)
                ""
            }
        }

        /**
         * Opens the Google TTS (or system TTS) voice pack downloader so users can install male/female voices.
         */
        fun openVoiceDataInstaller(context: Context) {
            val candidateIntents = listOf(
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                    setPackage(GOOGLE_TTS_ENGINE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent("com.android.settings.TTS_SETTINGS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            for (intent in candidateIntents) {
                try {
                    context.startActivity(intent)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "TTS installer/settings candidate failed (${intent.action}): ${e.message}")
                }
            }
            Log.e(TAG, "No TTS installer or settings screen could be opened")
        }
    }
}
