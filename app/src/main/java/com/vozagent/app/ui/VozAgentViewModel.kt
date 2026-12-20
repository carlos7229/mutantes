package com.vozagent.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.vozagent.app.data.speech.ModelStatus
import com.vozagent.app.di.AppContainer
import com.vozagent.app.domain.model.AgentRuntimeSnapshot
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.service.VozListeningService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SystemReadiness(
    val hasMicrophonePermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val hasOverlayPermission: Boolean = false
)

data class VozAgentUiState(
    val runtime: AgentRuntimeSnapshot = AgentRuntimeSnapshot(),
    val settings: AgentSettings = AgentSettings(),
    val modelStatus: ModelStatus = ModelStatus.NotInstalled,
    val readiness: SystemReadiness = SystemReadiness(),
    val transientMessage: String? = null
)

class VozAgentViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val readinessFlow = MutableStateFlow(readSystemReadiness())
    private val transientMessageFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<VozAgentUiState> = combine(
        container.orchestrator.runtime,
        container.settingsRepository.settings,
        container.modelManager.status,
        readinessFlow,
        transientMessageFlow
    ) { runtime, settings, modelStatus, readiness, message ->
        VozAgentUiState(
            runtime = runtime,
            settings = settings,
            modelStatus = modelStatus,
            readiness = readiness,
            transientMessage = message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = VozAgentUiState(
            modelStatus = container.modelManager.status.value,
            readiness = readSystemReadiness()
        )
    )

    fun refreshSystemStatus() {
        readinessFlow.value = readSystemReadiness()
        container.modelManager.refreshStatus()
    }

    fun clearTransientMessage() {
        transientMessageFlow.value = null
    }

    fun startListeningService() {
        val readiness = readSystemReadiness()
        readinessFlow.value = readiness
        if (!readiness.hasMicrophonePermission) {
            transientMessageFlow.value = "Concede el permiso de micrófono para iniciar la escucha local."
            return
        }
        if (container.modelManager.findInstalledModelDir() == null) {
            transientMessageFlow.value = "Instala primero el modelo español Vosk en la pestaña Ajustes."
            return
        }
        VozListeningService.start(appContext)
    }

    fun stopListeningService() {
        VozListeningService.stop(appContext)
    }

    fun triggerPushToTalk() {
        if (uiState.value.runtime.isServiceRunning) {
            container.orchestrator.triggerManualCommandWindow()
        } else {
            startListeningService()
        }
    }

    fun executeManualCommand(commandText: String) {
        viewModelScope.launch {
            val result = container.orchestrator.submitTextCommand(commandText)
            transientMessageFlow.value = result.spokenFeedback
        }
    }

    fun downloadDefaultSpanishModel() {
        viewModelScope.launch {
            val result = container.modelManager.downloadDefaultSpanishModel()
            transientMessageFlow.value = if (result.isSuccess) {
                "Modelo español Vosk instalado y listo 100% offline."
            } else {
                result.exceptionOrNull()?.message ?: "No se pudo descargar el modelo."
            }
        }
    }

    fun importLocalModelZip(uri: Uri) {
        viewModelScope.launch {
            val result = container.modelManager.importModelFromZipUri(uri)
            transientMessageFlow.value = if (result.isSuccess) {
                "Modelo Vosk importado correctamente desde almacenamiento local."
            } else {
                result.exceptionOrNull()?.message ?: "Error al importar el ZIP."
            }
        }
    }

    fun deleteInstalledModel() {
        viewModelScope.launch {
            container.orchestrator.stopVoiceSession()
            container.modelManager.deleteInstalledModel()
            transientMessageFlow.value = "Modelo local eliminado."
        }
    }

    fun updateWakeWord(newWakeWord: String) {
        viewModelScope.launch {
            container.settingsRepository.updateWakeWord(newWakeWord)
            transientMessageFlow.value = "Palabra clave actualizada a \"${newWakeWord.trim().lowercase()}\"."
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setWakeWordEnabled(enabled) }
    }

    fun setTtsFeedbackEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setTtsFeedbackEnabled(enabled) }
    }

    fun setLocalLlmFallbackEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setLocalLlmFallbackEnabled(enabled) }
    }

    fun setFloatingOverlayEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setFloatingOverlayEnabled(enabled) }
    }

    fun setCommandWindowSeconds(seconds: Int) {
        viewModelScope.launch { container.settingsRepository.setActiveCommandWindowSeconds(seconds) }
    }

    fun clearHistory() {
        container.orchestrator.clearHistory()
    }

    private fun readSystemReadiness(): SystemReadiness {
        val mic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val overlay = Settings.canDrawOverlays(appContext)
        return SystemReadiness(
            hasMicrophonePermission = mic,
            hasNotificationPermission = notif,
            hasOverlayPermission = overlay
        )
    }

    companion object {
        fun factory(appContext: Context, container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    VozAgentViewModel(appContext.applicationContext, container) as T
            }
    }
}
