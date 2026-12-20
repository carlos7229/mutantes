package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.engine.ListeningProfile
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.executor.TtsGateway
import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.AgentRuntimeSnapshot
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.AgentState
import com.vozagent.app.domain.model.CommandExecutionRecord
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.nlu.CommandInterpreter
import com.vozagent.app.domain.nlu.SpanishPhoneticCorrector
import com.vozagent.app.domain.nlu.WakeWordDetector
import com.vozagent.app.domain.nlu.WakeWordMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * Central state machine coordinating local speech recognition (Vosk / Android On-Device Hybrid),
 * wake-word activation, N-best hypothesis selection, multi-step chained workflows,
 * continuous follow-up conversation sessions, non-root execution, and TTS feedback.
 */
class AgentOrchestrator(
    private val scope: CoroutineScope,
    private val speechEngine: SpeechRecognitionEngine,
    private val interpreter: CommandInterpreter,
    private val executor: DeviceActionExecutor,
    private val accessibilityGateway: AccessibilityGateway,
    private val ttsGateway: TtsGateway,
    private val wakeWordDetector: WakeWordDetector = WakeWordDetector(),
    private val settingsFlow: StateFlow<AgentSettings>,
    private val localLlmAvailableProvider: () -> Boolean = { false },
    private val localLlmNameProvider: () -> String = { "Sin modelo LLM cargado" },
    private val onRequestStopService: () -> Unit = {},
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val _runtime = MutableStateFlow(
        AgentRuntimeSnapshot(
            isAccessibilityConnected = accessibilityGateway.isConnected.value,
            activeSpeechEngineLabel = speechEngine.engineName,
            onDeviceSttAvailable = speechEngine.isOnDeviceSystemAvailable,
            localLlmAvailable = localLlmAvailableProvider(),
            localLlmProviderName = localLlmNameProvider()
        )
    )
    val runtime: StateFlow<AgentRuntimeSnapshot> = _runtime.asStateFlow()

    private var speechCollectorJob: Job? = null
    private var commandWindowTimeoutJob: Job? = null
    private var lastExecutedPlan: AgentActionPlan? = null
    private var isAwakeForCommand: Boolean = false
    private var isFollowUpSession: Boolean = false

    init {
        scope.launch {
            accessibilityGateway.isConnected.collect { connected ->
                _runtime.update { it.copy(isAccessibilityConnected = connected) }
            }
        }
        scope.launch {
            settingsFlow.collect { settings ->
                _runtime.update {
                    it.copy(
                        activeSpeechEngineLabel = speechEngine.engineName,
                        onDeviceSttAvailable = speechEngine.isOnDeviceSystemAvailable
                    )
                }
                if (_runtime.value.isServiceRunning) {
                    val currentState = _runtime.value.state
                    if (currentState is AgentState.WaitingForWakeWord || currentState is AgentState.ListeningCommand) {
                        if (!settings.wakeWordEnabled) {
                            isAwakeForCommand = true
                            speechEngine.setListeningProfile(ListeningProfile.ACTIVE_COMMAND)
                            _runtime.update {
                                it.copy(state = AgentState.ListeningCommand(it.partialTranscript, isFollowUpSession))
                            }
                        } else if (!isAwakeForCommand) {
                            speechEngine.setListeningProfile(ListeningProfile.PASSIVE_WAKE_WORD)
                            _runtime.update { it.copy(state = AgentState.WaitingForWakeWord(settings.wakeWord)) }
                        }
                    }
                }
            }
        }
    }

    /**
     * Loads the offline speech model (if not already loaded) and starts continuous microphone capture.
     */
    suspend fun startVoiceSession(modelDir: File): Result<Unit> {
        val settings = settingsFlow.value
        if (!speechEngine.isModelLoaded.value) {
            _runtime.update {
                it.copy(
                    state = AgentState.LoadingModel("Cargando motor de voz local..."),
                    isServiceRunning = true
                )
            }
            val loadResult = speechEngine.loadModel(modelDir)
            if (loadResult.isFailure) {
                val msg = loadResult.exceptionOrNull()?.message ?: "No se pudo iniciar el motor de voz"
                _runtime.update { it.copy(state = AgentState.Error(msg), isServiceRunning = false) }
                return Result.failure(loadResult.exceptionOrNull() ?: IllegalStateException(msg))
            }
        }

        ensureSpeechCollector()
        isAwakeForCommand = !settings.wakeWordEnabled
        isFollowUpSession = false

        val initialProfile = if (isAwakeForCommand) {
            ListeningProfile.ACTIVE_COMMAND
        } else {
            ListeningProfile.PASSIVE_WAKE_WORD
        }
        speechEngine.setListeningProfile(initialProfile)

        val startResult = speechEngine.startListening()
        if (startResult.isFailure) {
            val msg = startResult.exceptionOrNull()?.message ?: "Error al iniciar micrófono"
            _runtime.update { it.copy(state = AgentState.Error(msg), isServiceRunning = false) }
            return startResult
        }

        _runtime.update {
            it.copy(
                isServiceRunning = true,
                activeSpeechEngineLabel = speechEngine.engineName,
                onDeviceSttAvailable = speechEngine.isOnDeviceSystemAvailable,
                state = if (settings.wakeWordEnabled) {
                    AgentState.WaitingForWakeWord(settings.wakeWord)
                } else {
                    AgentState.ListeningCommand("", isFollowUpSession = false)
                }
            )
        }
        return Result.success(Unit)
    }

    /**
     * Manually activates the high-accuracy command window (Push-to-Talk or Notification action)
     * without waiting for the wake word.
     */
    fun triggerManualCommandWindow() {
        if (!_runtime.value.isServiceRunning) return
        scope.launch {
            enterActiveCommandMode(followUp = false)
        }
    }

    suspend fun stopVoiceSession() {
        commandWindowTimeoutJob?.cancel()
        isAwakeForCommand = false
        isFollowUpSession = false
        speechEngine.stopListening()
        _runtime.update {
            it.copy(
                state = AgentState.Idle,
                partialTranscript = "",
                isServiceRunning = false
            )
        }
    }

    /**
     * Directly processes a typed or quick-test Spanish command (including chained workflows)
     * through the exact same hybrid NLU + non-root executor pipeline used by voice input.
     */
    suspend fun submitTextCommand(rawCommand: String): ActionExecutionResult {
        val cleaned = rawCommand.trim()
        if (cleaned.isBlank()) {
            return ActionExecutionResult(false, "Escribe o dicta un comando.")
        }
        return processCommandCandidates(listOf(cleaned), triggeredByVoice = false)
    }

    fun clearHistory() {
        _runtime.update { it.copy(history = emptyList()) }
    }

    private fun ensureSpeechCollector() {
        if (speechCollectorJob?.isActive == true) return
        speechCollectorJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            speechEngine.events.collect { event ->
                handleSpeechEvent(event)
            }
        }
    }

    internal suspend fun handleSpeechEvent(event: SpeechEvent) {
        val settings = settingsFlow.value
        when (event) {
            SpeechEvent.Ready -> Unit

            is SpeechEvent.PartialResult -> {
                val text = event.text.trim()
                if (text.isBlank()) return

                if (!isAwakeForCommand && settings.wakeWordEnabled) {
                    val wakeMatch = wakeWordDetector.detect(text, settings.wakeWord)
                    if (wakeMatch !is WakeWordMatch.NotMatched) {
                        val inlineText = (wakeMatch as? WakeWordMatch.TriggeredWithCommand)?.commandText.orEmpty()
                        _runtime.update {
                            it.copy(
                                state = AgentState.ListeningCommand(inlineText, isFollowUpSession = false),
                                partialTranscript = inlineText
                            )
                        }
                    }
                } else {
                    _runtime.update {
                        it.copy(
                            state = AgentState.ListeningCommand(text, isFollowUpSession = isFollowUpSession),
                            partialTranscript = text
                        )
                    }
                }
            }

            is SpeechEvent.FinalResult -> {
                val allHypotheses = (listOf(event.text) + event.alternatives)
                    .map { SpanishPhoneticCorrector.correct(it) }
                    .filter { it.isNotBlank() }
                    .distinct()
                if (allHypotheses.isEmpty()) return

                if (settings.wakeWordEnabled && !isAwakeForCommand) {
                    val matchPair = allHypotheses.firstNotNullOfOrNull { hyp ->
                        val match = wakeWordDetector.detect(hyp, settings.wakeWord)
                        if (match !is WakeWordMatch.NotMatched) hyp to match else null
                    } ?: return

                    when (val match = matchPair.second) {
                        WakeWordMatch.NotMatched -> Unit
                        WakeWordMatch.TriggeredOnly -> {
                            enterActiveCommandMode(followUp = false)
                            if (settings.ttsFeedbackEnabled) {
                                ttsGateway.speak("Te escucho")
                            }
                        }

                        is WakeWordMatch.TriggeredWithCommand -> {
                            commandWindowTimeoutJob?.cancel()
                            val commandCandidates = allHypotheses.mapNotNull { hyp ->
                                (wakeWordDetector.detect(hyp, settings.wakeWord) as? WakeWordMatch.TriggeredWithCommand)?.commandText
                            }.distinct()
                            processCommandCandidates(
                                candidates = commandCandidates.ifEmpty { listOf(match.commandText) },
                                triggeredByVoice = true
                            )
                        }
                    }
                } else {
                    // Already awake (active command or follow-up chaining session)
                    val commandCandidates = allHypotheses.mapNotNull { hyp ->
                        when (val match = wakeWordDetector.detect(hyp, settings.wakeWord)) {
                            is WakeWordMatch.TriggeredWithCommand -> match.commandText
                            WakeWordMatch.TriggeredOnly -> null
                            WakeWordMatch.NotMatched -> hyp
                        }
                    }.filter { it.isNotBlank() }.distinct()

                    commandWindowTimeoutJob?.cancel()
                    if (commandCandidates.isNotEmpty()) {
                        processCommandCandidates(commandCandidates, triggeredByVoice = true)
                    } else {
                        scheduleCommandWindowTimeout()
                    }
                }
            }

            is SpeechEvent.Error -> {
                _runtime.update {
                    it.copy(
                        state = AgentState.Error(event.message),
                        partialTranscript = ""
                    )
                }
            }

            SpeechEvent.Stopped -> {
                commandWindowTimeoutJob?.cancel()
                isAwakeForCommand = false
                isFollowUpSession = false
                _runtime.update {
                    it.copy(
                        state = AgentState.Idle,
                        partialTranscript = "",
                        isServiceRunning = false
                    )
                }
            }
        }
    }

    private suspend fun processCommandCandidates(
        candidates: List<String>,
        triggeredByVoice: Boolean
    ): ActionExecutionResult {
        val primaryUtterance = candidates.first()
        val startedAt = clockMillis()
        _runtime.update {
            it.copy(
                state = AgentState.Processing(primaryUtterance),
                lastUtterance = primaryUtterance,
                partialTranscript = ""
            )
        }

        val snapshot = accessibilityGateway.captureScreenSnapshot()

        // Try primary transcript first, then N-best acoustic alternatives for much higher accuracy
        var matchedUtterance = primaryUtterance
        var plan: AgentActionPlan? = null
        for (candidate in candidates) {
            val interpreted = interpreter.interpret(candidate, snapshot)
            if (interpreted != null) {
                plan = interpreted
                matchedUtterance = candidate
                break
            }
        }

        if (plan == null) {
            val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
            val feedback = "No entendí \"$primaryUtterance\". Intenta de nuevo o di \"listo\"."
            recordExecution(
                utterance = primaryUtterance,
                summary = "Comando no reconocido",
                source = InterpretationSource.RULE_ENGINE,
                success = false,
                feedback = feedback,
                latencyMs = latency
            )
            speakIfEnabled(feedback)
            finishCommandTurn(keepSessionAlive = triggeredByVoice && settingsFlow.value.continuousConversationEnabled)
            return ActionExecutionResult(false, feedback)
        }

        val result = executePlan(plan)
        val latency = (clockMillis() - startedAt).coerceAtLeast(0L)

        val endedSessionExplicitly = plan.actions.any {
            it is AgentAction.EndConversationSession ||
                it is AgentAction.PauseListening ||
                it is AgentAction.StopAgent
        }

        if (plan.actions.none { it is AgentAction.RepeatLast || it is AgentAction.EndConversationSession }) {
            lastExecutedPlan = plan
        }

        recordExecution(
            utterance = matchedUtterance,
            summary = plan.summary,
            source = plan.source,
            success = result.success,
            feedback = result.spokenFeedback,
            latencyMs = latency
        )

        speakIfEnabled(result.spokenFeedback)

        val shouldKeepFollowUp = triggeredByVoice &&
            !endedSessionExplicitly &&
            settingsFlow.value.continuousConversationEnabled &&
            _runtime.value.isServiceRunning

        finishCommandTurn(keepSessionAlive = shouldKeepFollowUp)
        return result
    }

    private suspend fun executePlan(plan: AgentActionPlan): ActionExecutionResult {
        _runtime.update { it.copy(state = AgentState.Executing(plan.summary)) }

        var lastResult = ActionExecutionResult(true, "Listo.")
        val spokenSummaries = mutableListOf<String>()

        for (action in plan.actions) {
            lastResult = when (action) {
                AgentAction.EndConversationSession -> {
                    isAwakeForCommand = false
                    isFollowUpSession = false
                    ActionExecutionResult(true, "Listo, quedo atento a tu palabra clave.")
                }

                AgentAction.PauseListening -> {
                    isAwakeForCommand = false
                    isFollowUpSession = false
                    ActionExecutionResult(true, "Escucha en pausa. Di tu palabra clave para volver.")
                }

                AgentAction.StopAgent -> {
                    stopVoiceSession()
                    onRequestStopService()
                    ActionExecutionResult(true, "VozAgent detenido.")
                }

                AgentAction.RepeatLast -> {
                    val previous = lastExecutedPlan
                    if (previous == null) {
                        ActionExecutionResult(false, "Todavía no hay un comando anterior para repetir.")
                    } else {
                        executePlan(previous)
                    }
                }

                AgentAction.ShowHelp -> ActionExecutionResult(
                    success = true,
                    spokenFeedback = "Puedes encadenar comandos como: abre WhatsApp, después busca el chat amor, dicta hola y dale enviar. Al terminar di listo."
                )

                is AgentAction.SpeakResponse -> ActionExecutionResult(true, action.message)

                else -> executor.execute(action)
            }

            if (lastResult.spokenFeedback.isNotBlank()) {
                spokenSummaries.add(lastResult.spokenFeedback)
            }

            if (!lastResult.success) break
            if (plan.actions.size > 1 && action !is AgentAction.WaitForUi) {
                delay(220L)
            }
        }

        val combinedFeedback = if (plan.actions.size > 1 && lastResult.success) {
            spokenSummaries.lastOrNull().orEmpty().ifBlank { "Secuencia completada." }
        } else {
            lastResult.spokenFeedback
        }
        return lastResult.copy(spokenFeedback = combinedFeedback)
    }

    private suspend fun enterActiveCommandMode(followUp: Boolean) {
        isAwakeForCommand = true
        isFollowUpSession = followUp
        speechEngine.setListeningProfile(ListeningProfile.ACTIVE_COMMAND)
        _runtime.update {
            it.copy(
                state = AgentState.ListeningCommand("", isFollowUpSession = followUp),
                partialTranscript = "",
                activeSpeechEngineLabel = speechEngine.engineName
            )
        }
        scheduleCommandWindowTimeout()
    }

    private suspend fun finishCommandTurn(keepSessionAlive: Boolean) {
        val running = _runtime.value.isServiceRunning
        val settings = settingsFlow.value
        if (!running) {
            _runtime.update { it.copy(state = AgentState.Idle, partialTranscript = "") }
            return
        }

        if (keepSessionAlive || !settings.wakeWordEnabled) {
            enterActiveCommandMode(followUp = settings.wakeWordEnabled)
        } else {
            isAwakeForCommand = false
            isFollowUpSession = false
            commandWindowTimeoutJob?.cancel()
            speechEngine.setListeningProfile(ListeningProfile.PASSIVE_WAKE_WORD)
            _runtime.update {
                it.copy(
                    state = AgentState.WaitingForWakeWord(settings.wakeWord),
                    partialTranscript = "",
                    activeSpeechEngineLabel = speechEngine.engineName,
                    localLlmAvailable = localLlmAvailableProvider(),
                    localLlmProviderName = localLlmNameProvider()
                )
            }
        }
    }

    private fun scheduleCommandWindowTimeout() {
        commandWindowTimeoutJob?.cancel()
        if (!settingsFlow.value.wakeWordEnabled) return
        val windowSec = settingsFlow.value.activeCommandWindowSeconds.coerceIn(4, 30)
        commandWindowTimeoutJob = scope.launch {
            delay(windowSec * 1000L)
            if (isAwakeForCommand && settingsFlow.value.wakeWordEnabled) {
                finishCommandTurn(keepSessionAlive = false)
            }
        }
    }

    private fun speakIfEnabled(message: String) {
        if (settingsFlow.value.ttsFeedbackEnabled && message.isNotBlank()) {
            ttsGateway.speak(message)
        }
    }

    private fun recordExecution(
        utterance: String,
        summary: String,
        source: InterpretationSource,
        success: Boolean,
        feedback: String,
        latencyMs: Long
    ) {
        val entry = CommandExecutionRecord(
            id = UUID.randomUUID().toString(),
            utterance = utterance,
            actionSummary = summary,
            source = source,
            success = success,
            feedback = feedback,
            latencyMs = latencyMs,
            timestampMs = clockMillis()
        )
        _runtime.update { current ->
            current.copy(
                lastFeedback = feedback,
                history = (listOf(entry) + current.history).take(MAX_HISTORY_ITEMS)
            )
        }
    }

    companion object {
        private const val MAX_HISTORY_ITEMS = 40
    }
}
