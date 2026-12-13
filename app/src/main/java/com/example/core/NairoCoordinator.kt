package com.example.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.ai.GeminiBrain
import com.example.data.MemoryDatabase
import com.example.data.MemoryRepository
import com.example.service.FloatingBubbleService
import com.example.service.NairoAccessibilityService
import com.example.voice.NairoVoiceOption
import com.example.voice.VoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class NairoPhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR
}

data class ChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val toolsUsed: List<String> = emptyList(),
    val timestamp: Long = System.currentTimeMillis()
)

data class NairoUiState(
    val phase: NairoPhase = NairoPhase.IDLE,
    val statusDetail: String = "Ready to assist",
    val partialTranscript: String = "",
    val audioLevel: Float = 0f,
    val messages: List<ChatMessage> = emptyList(),
    val errorMessage: String? = null,
    val isMicGranted: Boolean = false,
    val isOverlayGranted: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val isNotificationGranted: Boolean = true,
    val isBubbleRunning: Boolean = false,
    val autoSpeakReplies: Boolean = true,
    val availableVoices: List<NairoVoiceOption> = emptyList(),
    val selectedVoiceName: String? = null,
    val speechRate: Float = 0.98f,
    val speechPitch: Float = 1.0f
)

/**
 * Application-scoped coordinator uniting VoiceController, GeminiBrain, MemoryRepository,
 * FloatingBubbleService, and NairoAccessibilityService so the main UI and the floating
 * overlay bubble operate seamlessly from a single source of truth.
 */
class NairoCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val memoryRepository: MemoryRepository by lazy {
        MemoryRepository(MemoryDatabase.getInstance(appContext).memoryDao())
    }

    private val geminiBrain: GeminiBrain by lazy {
        GeminiBrain(memoryRepository)
    }

    private val _state = MutableStateFlow(NairoUiState())
    val state: StateFlow<NairoUiState> = _state.asStateFlow()

    private var nextMessageId = 1L

    private val voiceController: VoiceController by lazy {
        VoiceController(
            context = appContext,
            onListeningChanged = { listening ->
                _state.update { current ->
                    val nextPhase = when {
                        listening -> NairoPhase.LISTENING
                        current.phase == NairoPhase.LISTENING -> NairoPhase.IDLE
                        else -> current.phase
                    }
                    current.copy(
                        phase = nextPhase,
                        statusDetail = if (listening) "Listening…" else current.statusDetail,
                        partialTranscript = if (!listening) "" else current.partialTranscript
                    )
                }
            },
            onSpeakingChanged = { speaking ->
                _state.update { current ->
                    val nextPhase = when {
                        speaking -> NairoPhase.SPEAKING
                        current.phase == NairoPhase.SPEAKING -> NairoPhase.IDLE
                        else -> current.phase
                    }
                    current.copy(
                        phase = nextPhase,
                        statusDetail = if (speaking) "Speaking…" else "Ready to assist"
                    )
                }
            },
            onPartialResult = { partial ->
                _state.update { it.copy(partialTranscript = partial) }
            },
            onFinalResult = { spokenText ->
                sendUserQuery(spokenText, speakReply = _state.value.autoSpeakReplies)
            },
            onAudioLevelChanged = { level ->
                _state.update { it.copy(audioLevel = level) }
            },
            onError = { errMsg ->
                _state.update {
                    it.copy(
                        phase = NairoPhase.ERROR,
                        statusDetail = errMsg,
                        errorMessage = errMsg,
                        partialTranscript = ""
                    )
                }
            },
            onVoicesLoaded = { voices, activeVoice, rate, pitch ->
                _state.update {
                    it.copy(
                        availableVoices = voices,
                        selectedVoiceName = activeVoice,
                        speechRate = rate,
                        speechPitch = pitch
                    )
                }
            }
        )
    }

    init {
        // Keep Accessibility connection status synchronized reactively
        scope.launch {
            NairoAccessibilityService.isConnected.collect { connected ->
                refreshPermissions(accessibilityConnected = connected)
            }
        }
        refreshPermissions()
    }

    fun refreshPermissions(accessibilityConnected: Boolean? = null) {
        val micGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val overlayGranted = Settings.canDrawOverlays(appContext)

        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val accEnabled = accessibilityConnected ?: (NairoAccessibilityService.instance != null)

        _state.update {
            it.copy(
                isMicGranted = micGranted,
                isOverlayGranted = overlayGranted,
                isAccessibilityEnabled = accEnabled,
                isNotificationGranted = notifGranted,
                isBubbleRunning = FloatingBubbleService.isRunning
            )
        }
    }

    fun setBubbleRunning(running: Boolean) {
        _state.update { it.copy(isBubbleRunning = running) }
    }

    fun setAutoSpeak(enabled: Boolean) {
        _state.update { it.copy(autoSpeakReplies = enabled) }
        if (!enabled) {
            voiceController.stopSpeaking()
        }
    }

    fun selectVoice(voiceName: String) {
        voiceController.selectVoice(voiceName, speakSample = true)
    }

    fun updateSpeechTuning(rate: Float, pitch: Float) {
        voiceController.updateSpeechTuning(rate, pitch)
    }

    fun testCurrentVoice() {
        voiceController.testCurrentVoice()
    }

    fun refreshVoices() {
        voiceController.refreshVoices()
    }

    fun buildInstallTtsDataIntent(): Intent {
        return voiceController.buildInstallTtsDataIntent()
    }

    fun releaseVoiceResources() {
        voiceController.release()
    }

    fun dismissError() {
        _state.update {
            it.copy(
                errorMessage = null,
                phase = if (it.phase == NairoPhase.ERROR) NairoPhase.IDLE else it.phase,
                statusDetail = if (it.phase == NairoPhase.ERROR) "Ready to assist" else it.statusDetail
            )
        }
    }

    /**
     * Toggles voice interaction from either the main NAIRO screen or the Floating Bubble.
     * - If currently listening: stops listening.
     * - If currently speaking: stops speech.
     * - Otherwise: starts listening if RECORD_AUDIO is granted, or opens MainActivity to prompt.
     */
    fun toggleVoiceFromOverlayOrApp(fromOverlay: Boolean = false) {
        refreshPermissions()
        val current = _state.value

        when (current.phase) {
            NairoPhase.LISTENING -> {
                voiceController.stopListening()
                return
            }
            NairoPhase.SPEAKING -> {
                voiceController.stopSpeaking()
                return
            }
            NairoPhase.THINKING -> {
                return
            }
            NairoPhase.IDLE, NairoPhase.ERROR -> Unit
        }

        if (!current.isMicGranted) {
            _state.update {
                it.copy(
                    phase = NairoPhase.ERROR,
                    errorMessage = "Please enable Microphone permission so NAIRO can listen.",
                    statusDetail = "Microphone permission required"
                )
            }
            if (fromOverlay) {
                openMainApp()
            }
            return
        }

        _state.update { it.copy(errorMessage = null, partialTranscript = "") }
        voiceController.startListening()
    }

    fun stopAllVoiceActivity() {
        voiceController.stopListening()
        voiceController.stopSpeaking()
        _state.update {
            it.copy(
                phase = NairoPhase.IDLE,
                statusDetail = "Ready to assist",
                partialTranscript = "",
                audioLevel = 0f
            )
        }
    }

    fun sendUserQuery(
        query: String,
        speakReply: Boolean = _state.value.autoSpeakReplies
    ) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return

        voiceController.stopSpeaking()

        val userMsg = ChatMessage(
            id = nextMessageId++,
            isUser = true,
            text = trimmed
        )

        _state.update {
            it.copy(
                phase = NairoPhase.THINKING,
                statusDetail = "Thinking…",
                partialTranscript = "",
                errorMessage = null,
                messages = it.messages + userMsg
            )
        }

        scope.launch {
            try {
                val result = geminiBrain.processUserMessage(
                    userMessage = trimmed,
                    onToolProgress = { progressLabel ->
                        _state.update { it.copy(statusDetail = progressLabel) }
                    }
                )

                val assistantMsg = ChatMessage(
                    id = nextMessageId++,
                    isUser = false,
                    text = result.replyText,
                    toolsUsed = result.executedTools
                )

                _state.update {
                    it.copy(
                        phase = NairoPhase.IDLE,
                        statusDetail = "Ready to assist",
                        messages = it.messages + assistantMsg
                    )
                }

                if (speakReply) {
                    voiceController.speak(result.replyText)
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Gemini request timed out after fallback", e)
                val msg = "Request timed out. Please check your connection and try again."
                _state.update {
                    it.copy(
                        phase = NairoPhase.ERROR,
                        statusDetail = "Timed out",
                        errorMessage = msg
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Gemini request failed", e)
                val msg = e.localizedMessage ?: "Failed to reach Gemini AI."
                _state.update {
                    it.copy(
                        phase = NairoPhase.ERROR,
                        statusDetail = "Connection error",
                        errorMessage = msg
                    )
                }
            }
        }
    }

    fun clearConversation() {
        geminiBrain.clearSession()
        _state.update {
            it.copy(
                messages = emptyList(),
                errorMessage = null,
                phase = NairoPhase.IDLE,
                statusDetail = "Ready to assist"
            )
        }
    }

    fun openMainApp() {
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        appContext.startActivity(launchIntent)
    }

    companion object {
        private const val TAG = "NairoCoordinator"

        @Volatile
        private var INSTANCE: NairoCoordinator? = null

        fun getInstance(context: Context): NairoCoordinator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: NairoCoordinator(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
