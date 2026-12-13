package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.NairoCoordinator
import com.example.core.NairoUiState
import com.example.data.MemoryEntity
import com.example.service.FloatingBubbleService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class NairoViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinator = NairoCoordinator.getInstance(application)
    private val memoryRepository = coordinator.memoryRepository

    val uiState: StateFlow<NairoUiState> = coordinator.state

    private val _memorySearchQuery = MutableStateFlow("")
    val memorySearchQuery: StateFlow<String> = _memorySearchQuery.asStateFlow()

    val filteredMemories: StateFlow<List<MemoryEntity>> = combine(
        memoryRepository.allMemories,
        _memorySearchQuery
    ) { all, query ->
        val q = query.trim()
        if (q.isEmpty()) {
            all
        } else {
            all.filter {
                it.fact.contains(q, ignoreCase = true) ||
                    it.category.contains(q, ignoreCase = true)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun refreshPermissions() {
        coordinator.refreshPermissions()
    }

    fun toggleVoiceListening() {
        coordinator.toggleVoiceFromOverlayOrApp(fromOverlay = false)
    }

    fun stopAllVoice() {
        coordinator.stopAllVoiceActivity()
    }

    fun sendQuery(text: String) {
        coordinator.sendUserQuery(text)
    }

    fun setAutoSpeak(enabled: Boolean) {
        coordinator.setAutoSpeak(enabled)
    }

    fun selectVoice(voiceName: String) {
        coordinator.selectVoice(voiceName)
    }

    fun updateSpeechTuning(rate: Float, pitch: Float) {
        coordinator.updateSpeechTuning(rate, pitch)
    }

    fun testCurrentVoice() {
        coordinator.testCurrentVoice()
    }

    fun refreshVoices() {
        coordinator.refreshVoices()
    }

    fun buildInstallTtsDataIntent() = coordinator.buildInstallTtsDataIntent()

    fun dismissError() {
        coordinator.dismissError()
    }

    fun clearConversation() {
        coordinator.clearConversation()
    }

    fun setBubbleEnabled(enabled: Boolean) {
        val context = getApplication<Application>()
        if (enabled) {
            FloatingBubbleService.start(context)
            coordinator.setBubbleRunning(true)
        } else {
            FloatingBubbleService.stop(context)
            coordinator.setBubbleRunning(false)
        }
    }

    fun updateMemorySearch(query: String) {
        _memorySearchQuery.value = query
    }

    fun saveManualMemory(fact: String, category: String) {
        if (fact.isBlank()) return
        viewModelScope.launch {
            memoryRepository.saveMemory(fact, category)
        }
    }

    fun deleteMemory(id: Long) {
        viewModelScope.launch {
            memoryRepository.deleteMemory(id)
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch {
            memoryRepository.clearAll()
        }
    }
}
