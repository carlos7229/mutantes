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

    val diagnosticBlackBox: com.vozagent.app.domain.diagnostics.DiagnosticBlackBox =
        com.vozagent.app.domain.diagnostics.DiagnosticBlackBox()

    val modelManager: VoskModelManager = VoskModelManager(appContext)

    private val voskSpeechEngine: VoskSpeechEngine = VoskSpeechEngine(blackBox = diagnosticBlackBox)
    private val androidOnDeviceSpeechEngine: AndroidOnDeviceSpeechEngine =
        AndroidOnDeviceSpeechEngine(appContext, blackBox = diagnosticBlackBox)

    private val hybridSpeechEngine: HybridSpeechEngine = HybridSpeechEngine(
        scope = applicationScope,
        voskEngine = voskSpeechEngine,
        onDeviceEngine = androidOnDeviceSpeechEngine,
        settingsFlow = settingsRepository.settings,
        context = appContext,
        blackBox = diagnosticBlackBox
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
    }.getOrNull()?.also { classifier ->
        // Replay persisted user corrections & successful executions in background so startup is instant
        applicationScope.launch(Dispatchers.Default) {
            adaptiveMemoryRepository.snapshot.value.trainingExamples
                .asReversed()
                .filter { it.source != com.vozagent.app.domain.memory.TrainingExampleSource.SEED_INITIAL }
                .forEach { ex ->
                    localLlmInterpreterPlaceholderParseIntent(ex.expectedPlanJson)?.let { intent ->
                        val lr = if (ex.source == com.vozagent.app.domain.memory.TrainingExampleSource.USER_CORRECTION) 0.28 else 0.10
                        classifier.reinforceExample(ex.userUtterance, intent, learningRate = lr)
                    }
                }
        }
    }

    private fun localLlmInterpreterPlaceholderParseIntent(planJson: String): String? = runCatching {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(planJson) as? kotlinx.serialization.json.JsonObject
            ?: return null
        val actions = root["actions"] as? kotlinx.serialization.json.JsonArray ?: return null
        val first = actions.firstOrNull() as? kotlinx.serialization.json.JsonObject ?: return null
        val type = (first["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return null
        when (type) {
            "open_app" -> "OPEN_APP"
            "search_in_app" -> "SEARCH_IN_APP"
            "click" -> {
                val target = (first["target"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                if (target.equals("enviar", ignoreCase = true)) "SEND_MESSAGE" else "CLICK_ELEMENT"
            }
            "type" -> "TYPE_TEXT"
            "scroll" -> {
                val dir = (first["direction"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                if (dir.equals("UP", ignoreCase = true)) "SCROLL_UP" else "SCROLL_DOWN"
            }
            "global_nav" -> {
                val nav = (first["nav"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                if (nav.equals("HOME", ignoreCase = true)) "NAV_HOME" else "NAV_BACK"
            }
            "read_screen" -> "READ_SCREEN"
            "web_search" -> "WEB_SEARCH"
            "dial" -> "CALL_CONTACT"
            "ask_user" -> "ASK_CLARIFICATION"
            else -> null
        }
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
        embeddedClassifier = embeddedIntentClassifier,
        adaptiveMemory = adaptiveMemoryRepository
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
        blackBox = diagnosticBlackBox,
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
