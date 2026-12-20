package com.vozagent.app.di

import android.content.Context
import com.vozagent.app.data.executor.AndroidDeviceActionExecutor
import com.vozagent.app.data.executor.AndroidTtsGateway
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
import com.vozagent.app.domain.nlu.StubLocalLlmProvider
import com.vozagent.app.domain.orchestrator.AgentOrchestrator
import com.vozagent.app.domain.security.SensitiveAppGuard
import com.vozagent.app.service.AccessibilityBridge
import com.vozagent.app.service.VozListeningService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Explicit, zero-reflection Dependency Injection container for VozAgent.
 */
class AppContainer(private val appContext: Context) {

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsRepository: AgentSettingsRepository = AgentSettingsRepository(
        context = appContext,
        scope = applicationScope
    )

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

    val llmProvider: LlmInferenceProvider = StubLocalLlmProvider()

    val ruleInterpreter: RuleBasedSpanishInterpreter = RuleBasedSpanishInterpreter()

    val localLlmInterpreter: LocalLlmInterpreter = LocalLlmInterpreter(llmProvider)

    val hybridInterpreter: HybridCommandInterpreter = HybridCommandInterpreter(
        ruleInterpreter = ruleInterpreter,
        llmInterpreter = localLlmInterpreter,
        isLlmFallbackEnabled = { settingsRepository.settings.value.localLlmFallbackEnabled }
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
        localLlmAvailableProvider = { localLlmInterpreter.isAvailable },
        localLlmNameProvider = { localLlmInterpreter.providerName },
        onRequestStopService = { VozListeningService.stop(appContext) }
    )
}
