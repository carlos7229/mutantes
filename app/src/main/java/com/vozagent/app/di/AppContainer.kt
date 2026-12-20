package com.vozagent.app.di

import android.content.Context
import com.vozagent.app.data.executor.AndroidDeviceActionExecutor
import com.vozagent.app.data.executor.AndroidTtsGateway
import com.vozagent.app.data.llm.MediaPipeLocalLlmProvider
import com.vozagent.app.data.memory.FileAdaptiveMemoryRepository
import com.vozagent.app.data.preferences.AgentSettingsRepository
import com.vozagent.app.data.speech.AndroidOnDeviceSpeechEngine
import com.vozagent.app.data.speech.HybridSpeechEngine
import com.vozagent.app.data.speech.VoskModelManager
import com.vozagent.app.data.speech.VoskSpeechEngine
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.executor.TtsGateway
import com.vozagent.app.domain.nlu.HybridCommandInterpreter
import com.vozagent.app.domain.nlu.LlmInferenceProvider
import com.vozagent.app.domain.nlu.LocalLlmInterpreter
import com.vozagent.app.domain.nlu.RuleBasedSpanishInterpreter
import com.vozagent.app.domain.orchestrator.AgentOrchestrator
import com.vozagent.app.domain.security.SensitiveAppGuard
import com.vozagent.app.service.AccessibilityBridge
import com.vozagent.app.service.VozListeningService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Explicit, zero-reflection Dependency Injection container for VozAgent (100% offline).
 */
class AppContainer(private val appContext: Context) {

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsRepository: AgentSettingsRepository = AgentSettingsRepository(
        context = appContext,
        scope = applicationScope
    )

    val adaptiveMemoryRepository: FileAdaptiveMemoryRepository = FileAdaptiveMemoryRepository(appContext)

    val modelManager: VoskModelManager = VoskModelManager(appContext)

    private val voskSpeechEngine: VoskSpeechEngine = VoskSpeechEngine()
    private val androidOnDeviceSpeechEngine: AndroidOnDeviceSpeechEngine =
        AndroidOnDeviceSpeechEngine(appContext)

    private val hybridSpeechEngine: HybridSpeechEngine = HybridSpeechEngine(
        scope = applicationScope,
        voskEngine = voskSpeechEngine,
        onDeviceEngine = androidOnDeviceSpeechEngine,
        settingsFlow = settingsRepository.settings
    )

    val speechEngine: SpeechRecognitionEngine = hybridSpeechEngine

    fun triggerSpanishOnDeviceDownload(): Boolean = hybridSpeechEngine.triggerSpanishOnDeviceDownload()

    val sensitiveAppGuard: SensitiveAppGuard = SensitiveAppGuard()

    val accessibilityGateway: AccessibilityGateway = AccessibilityBridge.apply {
        configureGuard(sensitiveAppGuard) { settingsRepository.settings.value }
    }

    val ttsGateway: TtsGateway = AndroidTtsGateway(appContext)

    val mediaPipeLlmProvider: MediaPipeLocalLlmProvider = MediaPipeLocalLlmProvider(appContext)
    val llmProvider: LlmInferenceProvider = mediaPipeLlmProvider

    val ruleInterpreter: RuleBasedSpanishInterpreter = RuleBasedSpanishInterpreter()

    val embeddedIntentClassifier: com.vozagent.app.domain.nlu.EmbeddedIntentClassifier? = runCatching {
        appContext.assets.open(com.vozagent.app.domain.nlu.EmbeddedIntentClassifier.ASSET_MODEL_PATH)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
            .let { com.vozagent.app.domain.nlu.EmbeddedIntentClassifier.fromJson(it) }
    }.getOrNull()

    private var orchestratorRef: AgentOrchestrator? = null

    val localLlmInterpreter: LocalLlmInterpreter = LocalLlmInterpreter(
        provider = llmProvider,
        adaptiveMemory = adaptiveMemoryRepository,
        recentConversationProvider = { orchestratorRef?.recentConversationTurns().orEmpty() }
    )

    val hybridInterpreter: HybridCommandInterpreter = HybridCommandInterpreter(
        ruleInterpreter = ruleInterpreter,
        llmInterpreter = localLlmInterpreter,
        isLlmFallbackEnabled = { settingsRepository.settings.value.localLlmFallbackEnabled },
        embeddedClassifier = embeddedIntentClassifier
    )

    val actionExecutor: DeviceActionExecutor = AndroidDeviceActionExecutor(
        context = appContext,
        accessibilityGateway = accessibilityGateway
    )

    val orchestrator: AgentOrchestrator = AgentOrchestrator(
        scope = applicationScope,
        speechEngine = speechEngine,
        interpreter = hybridInterpreter,
        executor = actionExecutor,
        accessibilityGateway = accessibilityGateway,
        ttsGateway = ttsGateway,
        settingsFlow = settingsRepository.settings,
        adaptiveMemory = adaptiveMemoryRepository,
        embeddedClassifier = embeddedIntentClassifier,
        localLlmAvailableProvider = { localLlmInterpreter.isAvailable },
        localLlmNameProvider = { localLlmInterpreter.providerName },
        onRequestStopService = { VozListeningService.stop(appContext) }
    ).also { created ->
        orchestratorRef = created
        // Lazily initialize any previously imported local MediaPipe .task model in the background
        applicationScope.launch {
            mediaPipeLlmProvider.initializeIfInstalled()
            created.refreshLlmProviderStatus()
        }
    }
}
