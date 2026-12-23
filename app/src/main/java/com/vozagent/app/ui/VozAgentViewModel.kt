package com.vozagent.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.vozagent.app.data.llm.LocalLlmStatus
import com.vozagent.app.data.speech.ModelStatus
import com.vozagent.app.di.AppContainer
import com.vozagent.app.domain.diagnostics.DiagnosticEvent
import com.vozagent.app.domain.memory.AdaptiveMemorySnapshot
import com.vozagent.app.domain.model.AgentRuntimeSnapshot
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.service.VozListeningService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SystemReadiness(
    val hasMicrophonePermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val isIgnoringBatteryOptimizations: Boolean = true
)

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isAutoProtectedFinancial: Boolean
)

data class VozAgentUiState(
    val runtime: AgentRuntimeSnapshot = AgentRuntimeSnapshot(),
    val settings: AgentSettings = AgentSettings(),
    val modelStatus: ModelStatus = ModelStatus.NotInstalled,
    val localLlmStatus: LocalLlmStatus = LocalLlmStatus.NotInstalled,
    val adaptiveMemory: AdaptiveMemorySnapshot = AdaptiveMemorySnapshot(),
    val diagnosticEvents: List<DiagnosticEvent> = emptyList(),
    val hasBundledModel: Boolean = false,
    val readiness: SystemReadiness = SystemReadiness(),
    val installedApps: List<InstalledAppItem> = emptyList(),
    val transientMessage: String? = null
)

class VozAgentViewModel(
    private val appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val readinessFlow = MutableStateFlow(readSystemReadiness())
    private val installedAppsFlow = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    private val transientMessageFlow = MutableStateFlow<String?>(null)
    private val hasBundled = container.modelManager.hasBundledSpanishModel()

    private val baseStateFlow = combine(
        container.orchestrator.runtime,
        container.settingsRepository.settings,
        container.modelManager.status,
        readinessFlow
    ) { runtime, settings, modelStatus, readiness ->
        VozAgentUiState(
            runtime = runtime,
            settings = settings,
            modelStatus = modelStatus,
            hasBundledModel = hasBundled,
            readiness = readiness
        )
    }

    private val aiStateFlow = combine(
        container.mediaPipeLlmProvider.status,
        container.adaptiveMemoryRepository.snapshot,
        container.diagnosticBlackBox.events
    ) { llmStatus, memory, diagEvents ->
        Triple(llmStatus, memory, diagEvents)
    }

    val uiState: StateFlow<VozAgentUiState> = combine(
        baseStateFlow,
        aiStateFlow,
        installedAppsFlow,
        transientMessageFlow
    ) { base, (llmStatus, memory, diagEvents), apps, message ->
        base.copy(
            localLlmStatus = llmStatus,
            adaptiveMemory = memory,
            diagnosticEvents = diagEvents,
            installedApps = apps,
            transientMessage = message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = VozAgentUiState(
            modelStatus = container.modelManager.status.value,
            localLlmStatus = container.mediaPipeLlmProvider.status.value,
            adaptiveMemory = container.adaptiveMemoryRepository.snapshot.value,
            diagnosticEvents = container.diagnosticBlackBox.events.value,
            hasBundledModel = hasBundled,
            readiness = readSystemReadiness()
        )
    )

    init {
        if (container.modelManager.findInstalledModelDir() == null && hasBundled) {
            prepareBundledSpanishModel()
        }
        loadInstalledApps()
    }

    fun refreshSystemStatus() {
        readinessFlow.value = readSystemReadiness()
        container.modelManager.refreshStatus()
        container.orchestrator.refreshLlmProviderStatus()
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
        val canUseSystem = container.speechEngine.isOnDeviceSystemAvailable
        if (container.modelManager.findInstalledModelDir() == null && !hasBundled && !canUseSystem) {
            transientMessageFlow.value = "Importa un archivo ZIP de modelo español Vosk en Ajustes."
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

    fun teachCorrection(
        originalUtterance: String,
        correctedCommand: String,
        executeAfterSave: Boolean = false
    ) {
        viewModelScope.launch {
            val feedback = container.orchestrator.teachCorrection(originalUtterance, correctedCommand)
            if (executeAfterSave) {
                val execResult = container.orchestrator.submitTextCommand(correctedCommand)
                transientMessageFlow.value = "$feedback\nResultado: ${execResult.spokenFeedback}"
            } else {
                transientMessageFlow.value = feedback
            }
        }
    }

    fun importLocalLlmModel(uri: Uri) {
        viewModelScope.launch {
            val result = container.mediaPipeLlmProvider.importModelFromUri(uri)
            container.orchestrator.refreshLlmProviderStatus()
            transientMessageFlow.value = if (result.isSuccess) {
                "Modelo LLM local cargado y listo 100% offline."
            } else {
                result.exceptionOrNull()?.message ?: "No se pudo cargar el modelo local (.task)."
            }
        }
    }

    fun importLoraAdapter(uri: Uri) {
        viewModelScope.launch {
            val result = container.mediaPipeLlmProvider.importLoraFromUri(uri)
            container.orchestrator.refreshLlmProviderStatus()
            transientMessageFlow.value = if (result.isSuccess) {
                "Adaptador LoRA personalizado aplicado al LLM local."
            } else {
                result.exceptionOrNull()?.message ?: "No se pudo cargar el adaptador LoRA."
            }
        }
    }

    fun deleteLocalLlmModel() {
        viewModelScope.launch {
            container.mediaPipeLlmProvider.deleteLocalModel()
            container.orchestrator.refreshLlmProviderStatus()
            transientMessageFlow.value = "Modelo LLM local eliminado."
        }
    }

    fun deleteLoraAdapter() {
        viewModelScope.launch {
            container.mediaPipeLlmProvider.deleteLoraAdapter()
            container.orchestrator.refreshLlmProviderStatus()
            transientMessageFlow.value = "Adaptador LoRA eliminado."
        }
    }

    fun exportTrainingDataset(uri: Uri) {
        viewModelScope.launch {
            val result = container.adaptiveMemoryRepository.exportDatasetToUri(uri)
            transientMessageFlow.value = if (result.isSuccess) {
                "Dataset exportado con ${result.getOrNull() ?: 0} ejemplos (.jsonl) listo para entrenar LoRA gratis."
            } else {
                result.exceptionOrNull()?.message ?: "No se pudo exportar el dataset."
            }
        }
    }

    fun deleteLearnedAlias(spokenPhrase: String) {
        viewModelScope.launch {
            container.adaptiveMemoryRepository.deleteAlias(spokenPhrase)
            transientMessageFlow.value = "Alias «$spokenPhrase» eliminado."
        }
    }

    fun deleteLearnedRoutine(triggerPhrase: String) {
        viewModelScope.launch {
            container.adaptiveMemoryRepository.deleteRoutine(triggerPhrase)
            transientMessageFlow.value = "Rutina «$triggerPhrase» eliminada."
        }
    }

    fun clearTrainingExamples() {
        viewModelScope.launch {
            container.adaptiveMemoryRepository.clearTrainingExamples()
            transientMessageFlow.value = "Ejemplos de entrenamiento borrados."
        }
    }

    fun prepareBundledSpanishModel() {
        viewModelScope.launch {
            val result = container.modelManager.ensureBundledModelInstalled()
            if (result.isFailure) {
                transientMessageFlow.value = result.exceptionOrNull()?.message
                    ?: "No se pudo preparar el modelo offline."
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

    fun setContinuousConversationEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setContinuousConversationEnabled(enabled) }
    }

    fun setGuidedConfirmationEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setGuidedConfirmationEnabled(enabled) }
    }

    fun setSpeechEngineMode(mode: com.vozagent.app.domain.model.SpeechEngineMode) {
        viewModelScope.launch {
            container.settingsRepository.setSpeechEngineMode(mode)
            transientMessageFlow.value = when (mode) {
                com.vozagent.app.domain.model.SpeechEngineMode.HYBRID_ON_DEVICE ->
                    "Motor Híbrido activado (Vosk wake-word + Android On-Device para comandos)."
                com.vozagent.app.domain.model.SpeechEngineMode.SYSTEM_OFFLINE_ONLY ->
                    "Motor Android On-Device / Offline activado."
                com.vozagent.app.domain.model.SpeechEngineMode.VOSK_ONLY ->
                    "Motor Solo Vosk Offline (N-best) activado."
            }
        }
    }

    fun triggerSpanishOnDevicePackDownload() {
        val triggered = container.triggerSpanishOnDeviceDownload()
        transientMessageFlow.value = if (triggered) {
            "Se solicitó a Android descargar el paquete de voz español On-Device en segundo plano."
        } else {
            "Descarga manual: Ajustes de Android → Sistema → Reconocimiento de voz de Google → Sin conexión → Español."
        }
    }

    fun setTtsFeedbackEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setTtsFeedbackEnabled(enabled) }
    }

    fun setLocalLlmFallbackEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setLocalLlmFallbackEnabled(enabled) }
    }

    fun setCommandWindowSeconds(seconds: Int) {
        viewModelScope.launch { container.settingsRepository.setActiveCommandWindowSeconds(seconds) }
    }

    fun setFinancialShieldEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsRepository.setFinancialShieldEnabled(enabled)
            transientMessageFlow.value = if (enabled) {
                "Escudo financiero activado."
            } else {
                "Escudo financiero desactivado."
            }
        }
    }

    fun setStrictAllowlistMode(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsRepository.setStrictAllowlistMode(enabled)
            transientMessageFlow.value = if (enabled) {
                "Modo estricto activado: solo apps autorizadas."
            } else {
                "Modo estándar activado: bloquea financieras y apps protegidas."
            }
        }
    }

    fun toggleCustomBlockedPackage(packageName: String) {
        viewModelScope.launch { container.settingsRepository.toggleCustomBlockedPackage(packageName) }
    }

    fun toggleCustomAllowedPackage(packageName: String) {
        viewModelScope.launch { container.settingsRepository.toggleCustomAllowedPackage(packageName) }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = appContext.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(launcherIntent, 0)
                }

                resolved
                    .mapNotNull { info ->
                        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                        if (pkg == appContext.packageName) return@mapNotNull null
                        val label = info.loadLabel(pm)?.toString()?.trim().takeUnless { it.isNullOrBlank() } ?: pkg
                        InstalledAppItem(
                            packageName = pkg,
                            label = label,
                            isAutoProtectedFinancial = container.sensitiveAppGuard
                                .isSensitiveFinancialOrSecurityPackage(pkg)
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedWith(
                        compareByDescending<InstalledAppItem> { it.isAutoProtectedFinancial }
                            .thenBy { it.label.lowercase() }
                    )
            }
            installedAppsFlow.value = apps
        }
    }

    fun exportDiagnosticsReport(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val state = uiState.value
                    val headers = listOf(
                        "Dispositivo: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})",
                        "Locale: ${java.util.Locale.getDefault().toLanguageTag()}",
                        "Modo de voz: ${state.settings.speechEngineMode} | Motor activo: ${state.runtime.activeSpeechEngineLabel}",
                        "Salud audio: ${state.runtime.audioHealthNote ?: "normal"} | On-Device STT: ${state.runtime.onDeviceSttAvailable}",
                        "Permisos: Mic=${state.readiness.hasMicrophonePermission}, Notif=${state.readiness.hasNotificationPermission}, Accesibilidad=${state.runtime.isAccessibilityConnected}, SinRestricciónBatería=${state.readiness.isIgnoringBatteryOptimizations}",
                        "Modelo Vosk: ${state.modelStatus} | ML Embebido: ${container.embeddedIntentClassifier?.modelVersion ?: "no"} | LLM Local: ${state.runtime.localLlmProviderName}"
                    )
                    val report = container.diagnosticBlackBox.formatReport(headers)
                    appContext.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(report.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("No se pudo abrir el archivo destino.")
                    container.diagnosticBlackBox.events.value.size
                }
            }
            transientMessageFlow.value = if (result.isSuccess) {
                "Diagnóstico exportado (${result.getOrNull() ?: 0} eventos)."
            } else {
                result.exceptionOrNull()?.message ?: "No se pudo exportar el diagnóstico."
            }
        }
    }

    fun clearDiagnosticLogs() {
        container.diagnosticBlackBox.clear()
        transientMessageFlow.value = "Registros de la Caja Negra borrados."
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

        val powerManager = appContext.getSystemService(android.os.PowerManager::class.java)
        val ignoringBattery = runCatching {
            powerManager?.isIgnoringBatteryOptimizations(appContext.packageName) ?: true
        }.getOrDefault(true)

        return SystemReadiness(
            hasMicrophonePermission = mic,
            hasNotificationPermission = notif,
            isIgnoringBatteryOptimizations = ignoringBattery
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
