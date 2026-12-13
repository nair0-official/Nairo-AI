package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID

/**
 * Represents an installed or available TextToSpeech voice ranked for naturalness.
 */
data class NairoVoiceOption(
    val name: String,
    val displayName: String,
    val localeTag: String,
    val qualityLabel: String,
    val qualityScore: Int,
    val isNetworkRequired: Boolean
)

/**
 * Coordinates Android SpeechRecognizer and TextToSpeech on the main thread.
 * - Handles SpeechRecognizer lifecycle cleanly (destroying previous instances before restart to
 *   prevent ERROR_RECOGNIZER_BUSY, ignoring stale listener callbacks, and falling back across
 *   locales on ERROR_LANGUAGE_NOT_SUPPORTED / ERROR_LANGUAGE_UNAVAILABLE).
 * - Automatically selects the most natural, high-quality TTS voice matching en-IN / hi-IN / en-US,
 *   persists user voice/rate/pitch preferences, and stops TTS immediately on mic tap.
 */
class VoiceController(
    context: Context,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit,
    private val onError: (String) -> Unit,
    private val onVoicesLoaded: (List<NairoVoiceOption>, String?, Float, Float) -> Unit = { _, _, _, _ -> }
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false
    private var isListeningActive = false
    private var isManualStop = false
    private var recognizerGeneration = 0L
    private var pendingStartRunnable: Runnable? = null

    private var installedVoicesMap: Map<String, Voice> = emptyMap()
    private var rankedVoices: List<NairoVoiceOption> = emptyList()
    private var selectedVoiceName: String? = prefs.getString(KEY_VOICE_NAME, null)
    private var speechRate: Float = prefs.getFloat(KEY_SPEECH_RATE, DEFAULT_SPEECH_RATE).coerceIn(0.75f, 1.30f)
    private var pitch: Float = prefs.getFloat(KEY_PITCH, DEFAULT_PITCH).coerceIn(0.80f, 1.25f)

    init {
        initTextToSpeech()
    }

    private fun initTextToSpeech() {
        mainHandler.post {
            try {
                textToSpeech?.shutdown()
            } catch (_: Exception) {
            }
            isTtsReady = false
            textToSpeech = TextToSpeech(appContext) { status ->
                mainHandler.post {
                    if (status == TextToSpeech.SUCCESS) {
                        val tts = textToSpeech ?: return@post
                        tts.setSpeechRate(speechRate)
                        tts.setPitch(pitch)
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                mainHandler.post { onSpeakingChanged(true) }
                            }

                            override fun onDone(utteranceId: String?) {
                                mainHandler.post { onSpeakingChanged(false) }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                mainHandler.post { onSpeakingChanged(false) }
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                mainHandler.post { onSpeakingChanged(false) }
                            }
                        })
                        isTtsReady = true
                        loadAndSelectBestVoice(tts)
                    } else {
                        Log.e(TAG, "TextToSpeech initialization failed with status=$status")
                    }
                }
            }
        }
    }

    private fun loadAndSelectBestVoice(tts: TextToSpeech) {
        val online = isNetworkAvailable()
        val rawVoices = try {
            tts.voices.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query TTS voices", e)
            emptySet()
        }

        val usableVoices = rawVoices.filter { voice ->
            val features = voice.features ?: emptySet()
            val notInstalled = features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            val lang = voice.locale?.language?.lowercase().orEmpty()
            val isSupportedLang = lang == "en" || lang == "hi"
            !notInstalled && isSupportedLang
        }

        val candidates = usableVoices.ifEmpty { rawVoices.toList() }
        installedVoicesMap = candidates.associateBy { it.name }

        val scoredOptions = candidates
            .map { voice ->
                val score = scoreVoiceNaturalness(voice, online)
                val tag = voice.locale?.toLanguageTag() ?: "en-US"
                val qualityLabel = buildQualityLabel(voice)
                NairoVoiceOption(
                    name = voice.name,
                    displayName = formatFriendlyVoiceName(voice),
                    localeTag = tag,
                    qualityLabel = qualityLabel,
                    qualityScore = score,
                    isNetworkRequired = voice.isNetworkConnectionRequired
                )
            }
            .sortedByDescending { it.qualityScore }

        rankedVoices = scoredOptions

        // Apply saved voice if still available, else auto-pick top natural voice
        val chosenVoice = selectedVoiceName?.let { installedVoicesMap[it] }
            ?: scoredOptions.firstOrNull { online || !it.isNetworkRequired }?.let { installedVoicesMap[it.name] }
            ?: scoredOptions.firstOrNull()?.let { installedVoicesMap[it.name] }

        if (chosenVoice != null) {
            applyVoiceInternal(tts, chosenVoice)
            selectedVoiceName = chosenVoice.name
        } else {
            val indianEnglish = Locale("en", "IN")
            val langResult = tts.setLanguage(indianEnglish)
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                tts.setLanguage(Locale.US)
            }
        }

        onVoicesLoaded(rankedVoices, selectedVoiceName, speechRate, pitch)
    }

    private fun applyVoiceInternal(tts: TextToSpeech, voice: Voice) {
        try {
            val result = tts.setVoice(voice)
            if (result == TextToSpeech.ERROR) {
                tts.setLanguage(voice.locale ?: Locale("en", "IN"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed setting voice ${voice.name}, falling back to locale", e)
            tts.setLanguage(Locale("en", "IN"))
        }
        tts.setSpeechRate(speechRate)
        tts.setPitch(pitch)
    }

    fun refreshVoices() {
        mainHandler.post {
            val tts = textToSpeech
            if (isTtsReady && tts != null) {
                loadAndSelectBestVoice(tts)
            } else {
                initTextToSpeech()
            }
        }
    }

    fun selectVoice(voiceName: String, speakSample: Boolean = true) {
        mainHandler.post {
            val voice = installedVoicesMap[voiceName] ?: return@post
            selectedVoiceName = voiceName
            prefs.edit().putString(KEY_VOICE_NAME, voiceName).apply()
            textToSpeech?.let { applyVoiceInternal(it, voice) }
            onVoicesLoaded(rankedVoices, selectedVoiceName, speechRate, pitch)
            if (speakSample) {
                speak("Hi, I'm NAIRO. Main aapki screen padh sakta hoon aur commands handle kar sakta hoon.")
            }
        }
    }

    fun updateSpeechTuning(newRate: Float, newPitch: Float) {
        val clampedRate = newRate.coerceIn(0.75f, 1.30f)
        val clampedPitch = newPitch.coerceIn(0.80f, 1.25f)
        mainHandler.post {
            speechRate = clampedRate
            pitch = clampedPitch
            prefs.edit()
                .putFloat(KEY_SPEECH_RATE, clampedRate)
                .putFloat(KEY_PITCH, clampedPitch)
                .apply()
            textToSpeech?.setSpeechRate(clampedRate)
            textToSpeech?.setPitch(clampedPitch)
            onVoicesLoaded(rankedVoices, selectedVoiceName, speechRate, pitch)
        }
    }

    fun testCurrentVoice() {
        speak("Hello! I am NAIRO. Ready to read your screen and help out.")
    }

    fun buildInstallTtsDataIntent(): Intent {
        val installIntent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val canHandleInstall = installIntent.resolveActivity(appContext.packageManager) != null
        return if (canHandleInstall) {
            installIntent
        } else {
            Intent("com.android.settings.TTS_SETTINGS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Starts speech recognition safely on the main thread after verifying RECORD_AUDIO permission,
     * availability, stopping active TTS output, and tearing down any prior recognizer instance.
     */
    fun startListening() {
        mainHandler.post {
            // 1. Stop any ongoing speech immediately so NAIRO doesn't hear itself
            stopSpeakingInternal()

            // 2. Verify runtime microphone permission
            val hasMicPermission = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMicPermission) {
                isListeningActive = false
                onListeningChanged(false)
                onError("Microphone permission is required. Enable it in Controls.")
                return@post
            }

            // 3. Verify system RecognitionService availability (requires <queries> on Android 11+)
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                isListeningActive = false
                onListeningChanged(false)
                onError("Speech recognition service is unavailable on this device. Install or enable Google Speech Services.")
                return@post
            }

            // Cancel any pending delayed start
            pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingStartRunnable = null

            val hadExistingRecognizer = speechRecognizer != null
            isManualStop = false
            destroyRecognizerInternal()

            val generation = ++recognizerGeneration
            val startAction = Runnable {
                if (generation != recognizerGeneration) return@Runnable
                startRecognizerSession(
                    generation = generation,
                    languageTag = PRIMARY_SPEECH_LOCALE,
                    allowLocaleFallback = true
                )
            }

            if (hadExistingRecognizer) {
                // Brief settle delay prevents ERROR_RECOGNIZER_BUSY (code 8) when re-creating immediately
                pendingStartRunnable = startAction
                mainHandler.postDelayed(startAction, RECREATE_DELAY_MS)
            } else {
                startAction.run()
            }
        }
    }

    private fun startRecognizerSession(
        generation: Long,
        languageTag: String,
        allowLocaleFallback: Boolean
    ) {
        if (generation != recognizerGeneration) return

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        } catch (e: Exception) {
            Log.e(TAG, "createSpeechRecognizer failed", e)
            isListeningActive = false
            onListeningChanged(false)
            onError(e.localizedMessage ?: "Unable to initialize speech recognizer.")
            return
        }

        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (generation != recognizerGeneration) return
                isListeningActive = true
                onListeningChanged(true)
                onAudioLevelChanged(0.15f)
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (generation != recognizerGeneration) return
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.05f, 1f)
                onAudioLevelChanged(normalized)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (generation != recognizerGeneration) return
                isListeningActive = false
                onListeningChanged(false)
                onAudioLevelChanged(0f)
            }

            override fun onError(error: Int) {
                if (generation != recognizerGeneration) return
                isListeningActive = false
                onAudioLevelChanged(0f)
                destroyRecognizerInternal()

                // Auto-fallback once if en-IN isn't installed/supported on this device
                if (allowLocaleFallback &&
                    (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                ) {
                    val fallbackTag = Locale.getDefault().toLanguageTag().takeIf {
                        !it.equals(languageTag, ignoreCase = true)
                    } ?: "en-US"
                    Log.w(TAG, "Speech locale $languageTag unavailable (code=$error); retrying with $fallbackTag")
                    val retryGen = ++recognizerGeneration
                    mainHandler.postDelayed({
                        if (retryGen == recognizerGeneration) {
                            startRecognizerSession(
                                generation = retryGen,
                                languageTag = fallbackTag,
                                allowLocaleFallback = false
                            )
                        }
                    }, RECREATE_DELAY_MS)
                    return
                }

                onListeningChanged(false)
                val message = mapSpeechError(error, isManualStop)
                isManualStop = false
                if (message != null) {
                    onError(message)
                }
            }

            override fun onResults(results: Bundle?) {
                if (generation != recognizerGeneration) return
                isListeningActive = false
                isManualStop = false
                onListeningChanged(false)
                onAudioLevelChanged(0f)

                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = matches?.firstOrNull()?.trim().orEmpty()
                destroyRecognizerInternal()

                if (best.isNotEmpty()) {
                    onFinalResult(best)
                } else {
                    onError("Didn't catch that. Tap the orb and try again.")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (generation != recognizerGeneration) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    onPartialResult(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        }

        try {
            recognizer.startListening(intent)
            isListeningActive = true
            onListeningChanged(true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start SpeechRecognizer", e)
            isListeningActive = false
            destroyRecognizerInternal()
            onListeningChanged(false)
            onError(e.localizedMessage ?: "Failed to start microphone recognition.")
        }
    }

    fun stopListening() {
        mainHandler.post {
            isManualStop = true
            pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingStartRunnable = null

            if (isListeningActive) {
                try {
                    speechRecognizer?.stopListening()
                } catch (_: Exception) {
                    destroyRecognizerInternal()
                }
            } else {
                destroyRecognizerInternal()
            }
            isListeningActive = false
            onListeningChanged(false)
            onAudioLevelChanged(0f)
        }
    }

    fun speak(text: String) {
        val cleanText = sanitizeForSpeech(text)
        if (cleanText.isEmpty()) return
        mainHandler.post {
            val tts = textToSpeech
            if (!isTtsReady || tts == null) {
                Log.w(TAG, "TTS not ready yet; skipping speech output.")
                return@post
            }
            tts.setSpeechRate(speechRate)
            tts.setPitch(pitch)
            val utteranceId = UUID.randomUUID().toString()
            tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
    }

    fun stopSpeaking() {
        mainHandler.post { stopSpeakingInternal() }
    }

    private fun stopSpeakingInternal() {
        try {
            if (textToSpeech?.isSpeaking == true) {
                textToSpeech?.stop()
            }
        } catch (_: Exception) {
        }
        onSpeakingChanged(false)
    }

    private fun destroyRecognizerInternal() {
        val current = speechRecognizer ?: return
        speechRecognizer = null
        try {
            current.cancel()
        } catch (_: Exception) {
        }
        try {
            current.destroy()
        } catch (_: Exception) {
        }
    }

    fun release() {
        mainHandler.post {
            recognizerGeneration++
            pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingStartRunnable = null
            isListeningActive = false
            destroyRecognizerInternal()
            stopSpeakingInternal()
            try {
                textToSpeech?.shutdown()
            } catch (_: Exception) {
            }
            textToSpeech = null
            isTtsReady = false
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun scoreVoiceNaturalness(voice: Voice, online: Boolean): Int {
        var score = 0
        val tag = voice.locale?.toLanguageTag()?.lowercase().orEmpty()
        score += when {
            tag == "en-in" -> 45
            tag == "en-us" -> 36
            tag == "hi-in" -> 32
            tag == "en-gb" -> 28
            tag.startsWith("en") -> 20
            tag.startsWith("hi") -> 18
            else -> 0
        }

        score += when (voice.quality) {
            Voice.QUALITY_VERY_HIGH -> 45
            Voice.QUALITY_HIGH -> 32
            Voice.QUALITY_NORMAL -> 15
            Voice.QUALITY_LOW -> 5
            else -> 0
        }

        val lowerName = voice.name.lowercase()
        if (NATURAL_VOICE_HINTS.any { it in lowerName }) {
            score += 14
        }

        if (voice.isNetworkConnectionRequired) {
            if (!online) {
                score -= 100
            } else {
                score -= 4 // Slight tie-breaker toward crisp zero-latency local HD voices
            }
        } else {
            score += 10
        }

        return score
    }

    private fun buildQualityLabel(voice: Voice): String {
        val quality = when (voice.quality) {
            Voice.QUALITY_VERY_HIGH -> "HD"
            Voice.QUALITY_HIGH -> "Enhanced"
            Voice.QUALITY_NORMAL -> "Standard"
            else -> "Basic"
        }
        val mode = if (voice.isNetworkConnectionRequired) "Network" else "Offline"
        return "$quality • $mode"
    }

    private fun formatFriendlyVoiceName(voice: Voice): String {
        val localeName = voice.locale?.let {
            val country = it.displayCountry.takeIf { c -> c.isNotBlank() }
            if (country != null) "${it.displayLanguage} ($country)" else it.displayLanguage
        } ?: "Voice"
        val shortCode = voice.name
            .substringAfterLast("-")
            .substringBefore("#")
            .uppercase()
            .take(8)
        return "$localeName • $shortCode"
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("[*_`#]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun mapSpeechError(code: Int, manualStop: Boolean): String? {
        return when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Speech network timed out. Check connection and tap to retry."
            SpeechRecognizer.ERROR_NETWORK ->
                "Network unavailable for speech recognition. Check your internet."
            SpeechRecognizer.ERROR_AUDIO ->
                "Audio recording error. Ensure no other app is locking the mic."
            SpeechRecognizer.ERROR_SERVER ->
                "Speech recognition server error. Tap to try again."
            SpeechRecognizer.ERROR_CLIENT ->
                if (manualStop) null else "Voice session reset. Tap the orb to speak again."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "No speech detected. Tap the orb and speak clearly."
            SpeechRecognizer.ERROR_NO_MATCH ->
                "Didn't catch that. Tap the orb and try again."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                "Speech recognizer was busy — reset complete. Tap to speak."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "Microphone permission is required."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "Speech language pack unavailable on this device. Check Google Voice settings."
            else ->
                "Voice input error ($code). Tap to retry."
        }
    }

    companion object {
        private const val TAG = "VoiceController"
        private const val PREFS_NAME = "nairo_voice_prefs"
        private const val KEY_VOICE_NAME = "selected_voice_name"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_PITCH = "speech_pitch"
        private const val PRIMARY_SPEECH_LOCALE = "en-IN"
        private const val RECREATE_DELAY_MS = 140L
        private const val DEFAULT_SPEECH_RATE = 0.98f
        private const val DEFAULT_PITCH = 1.0f

        private val NATURAL_VOICE_HINTS = listOf(
            "neural", "wavenet", "journey", "studio", "natural",
            "sfg", "fis", "iol", "iom", "enc", "end", "ene", "enh"
        )
    }
}
