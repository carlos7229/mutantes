package com.vozagent.app.domain.orchestrator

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
import com.vozagent.app.domain.nlu.WakeWordDetector
import com.vozagent.app.domain.nlu.WakeWordMatch
import kotlinx.coroutines.CoroutineScope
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
 * Central state machine coordinating local Vosk speech events, wake-word activation,
 * hybrid NLU interpretation, non-root execution, TTS feedback, and command history.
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
            localLlmAvailable = localLlmAvailableProvider(),
            localLlmProviderName = localLlmNameProvider()
        )
    )
    val runtime: StateFlow<AgentRuntimeSnapshot> = _runtime.asStateFlow()

    private var speechCollectorJob: Job? = null
    private var commandWindowTimeoutJob: Job? = null
    private var lastExecutedPlan: AgentActionPlan? = null
    private var isAwakeForCommand: Boolean = false

    init {
        scope.launch {
            accessibilityGateway.isConnected.collect { connected ->
                _runtime.update { it.copy(isAccessibilityConnected = connected) }
            }
        }
        scope.launch {
            settingsFlow.collect { settings ->
                if (_runtime.value.isServiceRunning) {
                    val currentState = _runtime.value.state
                    if (currentState is AgentState.WaitingForWakeWord || currentState is AgentState.ListeningCommand) {
                        if (!settings.wakeWordEnabled) {
                            isAwakeForCommand = true
                            _runtime.update { it.copy(state = AgentState.ListeningCommand(it.partialTranscript)) }
                        } else if (!isAwakeForCommand) {
                            _runtime.update { it.copy(state = AgentState.WaitingForWakeWord(settings.wakeWord)) }
                        }
                    }
                }
            }
        }
    }

    /**
     * Loads the offline Vosk model from disk (if not already loaded) and starts continuous microphone capture.
     */
    suspend fun startVoiceSession(modelDir: File): Result<Unit> {
        val settings = settingsFlow.value
        if (!speechEngine.isModelLoaded.value) {
            _runtime.update {
                it.copy(
                    state = AgentState.LoadingModel("Cargando modelo local Vosk..."),
                    isServiceRunning = true
                )
            }
            val loadResult = speechEngine.loadModel(modelDir)
            if (loadResult.isFailure) {
                val msg = loadResult.exceptionOrNull()?.message ?: "No se pudo cargar el modelo Vosk"
                _runtime.update { it.copy(state = AgentState.Error(msg), isServiceRunning = false) }
                return Result.failure(loadResult.exceptionOrNull() ?: IllegalStateException(msg))
            }
        }

        ensureSpeechCollector()
        val startResult = speechEngine.startListening()
        if (startResult.isFailure) {
            val msg = startResult.exceptionOrNull()?.message ?: "Error al iniciar micrófono"
            _runtime.update { it.copy(state = AgentState.Error(msg), isServiceRunning = false) }
            return startResult
        }

        isAwakeForCommand = !settings.wakeWordEnabled
        _runtime.update {
            it.copy(
                isServiceRunning = true,
                state = if (settings.wakeWordEnabled) {
                    AgentState.WaitingForWakeWord(settings.wakeWord)
                } else {
                    AgentState.ListeningCommand("")
                }
            )
        }
        return Result.success(Unit)
    }

    /**
     * Manually activates the active command window (Push-to-Talk or Floating Orb tap)
     * without waiting for the wake word.
     */
    fun triggerManualCommandWindow() {
        if (!_runtime.value.isServiceRunning) return
        isAwakeForCommand = true
        _runtime.update { it.copy(state = AgentState.ListeningCommand(""), partialTranscript = "") }
        scheduleCommandWindowTimeout()
    }

    suspend fun stopVoiceSession() {
        commandWindowTimeoutJob?.cancel()
        isAwakeForCommand = false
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
     * Directly processes a typed or quick-test Spanish command through the exact same
     * hybrid NLU + non-root executor pipeline used by voice input.
     */
    suspend fun submitTextCommand(rawCommand: String): ActionExecutionResult {
        val cleaned = rawCommand.trim()
        if (cleaned.isBlank()) {
            return ActionExecutionResult(false, "Escribe o dicta un comando.")
        }
        return processCommandUtterance(cleaned)
    }

    fun clearHistory() {
        _runtime.update { it.copy(history = emptyList()) }
    }

    private fun ensureSpeechCollector() {
        if (speechCollectorJob?.isActive == true) return
        speechCollectorJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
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
                        isAwakeForCommand = true
                        val inlineText = (wakeMatch as? WakeWordMatch.TriggeredWithCommand)?.commandText.orEmpty()
                        _runtime.update {
                            it.copy(
                                state = AgentState.ListeningCommand(inlineText),
                                partialTranscript = inlineText
                            )
                        }
                        scheduleCommandWindowTimeout()
                    }
                } else {
                    _runtime.update {
                        it.copy(
                            state = AgentState.ListeningCommand(text),
                            partialTranscript = text
                        )
                    }
                }
            }

            is SpeechEvent.FinalResult -> {
                val text = event.text.trim()
                if (text.isBlank()) return

                if (settings.wakeWordEnabled && !isAwakeForCommand) {
                    when (val match = wakeWordDetector.detect(text, settings.wakeWord)) {
                        WakeWordMatch.NotMatched -> Unit
                        WakeWordMatch.TriggeredOnly -> {
                            isAwakeForCommand = true
                            _runtime.update {
                                it.copy(
                                    state = AgentState.ListeningCommand(""),
                                    partialTranscript = ""
                                )
                            }
                            if (settings.ttsFeedbackEnabled) {
                                ttsGateway.speak("Te escucho")
                            }
                            scheduleCommandWindowTimeout()
                        }

                        is WakeWordMatch.TriggeredWithCommand -> {
                            commandWindowTimeoutJob?.cancel()
                            isAwakeForCommand = false
                            processCommandUtterance(match.commandText)
                        }
                    }
                } else {
                    // Strip wake word if the user repeated it while already awake
                    val commandText = when (val match = wakeWordDetector.detect(text, settings.wakeWord)) {
                        is WakeWordMatch.TriggeredWithCommand -> match.commandText
                        WakeWordMatch.TriggeredOnly -> ""
                        WakeWordMatch.NotMatched -> text
                    }
                    commandWindowTimeoutJob?.cancel()
                    if (commandText.isNotBlank()) {
                        processCommandUtterance(commandText)
                    }
                    if (settings.wakeWordEnabled) {
                        isAwakeForCommand = false
                        restoreListeningState()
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

    private suspend fun processCommandUtterance(utterance: String): ActionExecutionResult {
        val startedAt = clockMillis()
        _runtime.update {
            it.copy(
                state = AgentState.Processing(utterance),
                lastUtterance = utterance,
                partialTranscript = ""
            )
        }

        val snapshot = accessibilityGateway.captureScreenSnapshot()
        val plan = interpreter.interpret(utterance, snapshot)

        if (plan == null) {
            val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
            val feedback = "No entendí \"$utterance\". Di \"ayuda\" para ver comandos."
            recordExecution(
                utterance = utterance,
                summary = "Comando no reconocido",
                source = InterpretationSource.RULE_ENGINE,
                success = false,
                feedback = feedback,
                latencyMs = latency
            )
            speakIfEnabled(feedback)
            restoreListeningState()
            return ActionExecutionResult(false, feedback)
        }

        val result = executePlan(plan)
        val latency = (clockMillis() - startedAt).coerceAtLeast(0L)

        // Remember executable plans except RepeatLast itself
        if (plan.actions.none { it is AgentAction.RepeatLast }) {
            lastExecutedPlan = plan
        }

        recordExecution(
            utterance = utterance,
            summary = plan.summary,
            source = plan.source,
            success = result.success,
            feedback = result.spokenFeedback,
            latencyMs = latency
        )

        speakIfEnabled(result.spokenFeedback)
        restoreListeningState()
        return result
    }

    private suspend fun executePlan(plan: AgentActionPlan): ActionExecutionResult {
        _runtime.update { it.copy(state = AgentState.Executing(plan.summary)) }

        var lastResult = ActionExecutionResult(true, "Listo.")
        for (action in plan.actions) {
            lastResult = when (action) {
                AgentAction.PauseListening -> {
                    isAwakeForCommand = false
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
                    spokenFeedback = "Puedes decir: abre WhatsApp, atrás, inicio, baja, toca enviar, escribe hola, sube el volumen, linterna, o lee la pantalla."
                )

                is AgentAction.SpeakResponse -> ActionExecutionResult(true, action.message)

                else -> executor.execute(action)
            }

            if (!lastResult.success) break
            // Brief pacing between multi-step LLM actions so UI transitions settle
            if (plan.actions.size > 1) {
                delay(250L)
            }
        }
        return lastResult
    }

    private fun scheduleCommandWindowTimeout() {
        commandWindowTimeoutJob?.cancel()
        val windowSec = settingsFlow.value.activeCommandWindowSeconds.coerceIn(3, 30)
        commandWindowTimeoutJob = scope.launch {
            delay(windowSec * 1000L)
            if (isAwakeForCommand && settingsFlow.value.wakeWordEnabled) {
                isAwakeForCommand = false
                restoreListeningState()
            }
        }
    }

    private fun restoreListeningState() {
        val running = _runtime.value.isServiceRunning
        val settings = settingsFlow.value
        val nextState = when {
            !running -> AgentState.Idle
            settings.wakeWordEnabled && !isAwakeForCommand -> AgentState.WaitingForWakeWord(settings.wakeWord)
            else -> AgentState.ListeningCommand("")
        }
        _runtime.update {
            it.copy(
                state = nextState,
                partialTranscript = "",
                localLlmAvailable = localLlmAvailableProvider(),
                localLlmProviderName = localLlmNameProvider()
            )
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
