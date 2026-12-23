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
import com.vozagent.app.domain.model.DisambiguationOption
import com.vozagent.app.domain.model.InteractionPrompt
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.nlu.CommandInterpreter
import com.vozagent.app.domain.nlu.SpanishPhoneticCorrector
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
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
 * Central state machine coordinating:
 * - Local speech recognition (Vosk wake-word + Android On-Device neural STT)
 * - Guided interactive dialog (disambiguation when 2+ chats match, confirmation/editing before sending,
 *   and conversational recovery when something isn't found)
 * - Multi-step chained workflows & continuous follow-up conversation sessions
 * - Echo-free TTS prompting (`setMutedForTts` + `speakAndAwait`)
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
    private val adaptiveMemory: com.vozagent.app.domain.memory.AdaptiveMemoryRepository? = null,
    private val embeddedClassifier: com.vozagent.app.domain.nlu.EmbeddedIntentClassifier? = null,
    private val blackBox: com.vozagent.app.domain.diagnostics.DiagnosticBlackBox? = null,
    private val localLlmAvailableProvider: () -> Boolean = { false },
    private val localLlmNameProvider: () -> String = { "Sin modelo LLM cargado" },
    private val onRequestStopService: () -> Unit = {},
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private sealed interface PendingInteraction {
        val prompt: String
        val quickReplies: List<String>

        data class ChooseOption(
            val query: String,
            val options: List<DisambiguationOption>,
            val remainingActions: List<AgentAction>,
            val sourcePlan: AgentActionPlan,
            val targetPackageName: String? = null,
            override val prompt: String,
            override val quickReplies: List<String>
        ) : PendingInteraction

        data class ConfirmBeforeSend(
            val draftedText: String?,
            val sendAction: AgentAction,
            val remainingActions: List<AgentAction>,
            val sourcePlan: AgentActionPlan,
            override val prompt: String,
            override val quickReplies: List<String>
        ) : PendingInteraction

        data class RecoverNotFound(
            val failedAction: AgentAction,
            val failedQuery: String,
            val suggestions: List<String>,
            val remainingActions: List<AgentAction>,
            val sourcePlan: AgentActionPlan,
            val targetPackageName: String? = null,
            override val prompt: String,
            override val quickReplies: List<String>
        ) : PendingInteraction

        data class ClarifyIntent(
            val originalUtterance: String,
            val proposedActions: List<AgentAction>?,
            val proposedSummary: String?,
            override val prompt: String,
            override val quickReplies: List<String>
        ) : PendingInteraction
    }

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

    private val conversationMemory = ArrayDeque<String>(10)
    private var speechCollectorJob: Job? = null
    private var commandWindowTimeoutJob: Job? = null
    private var lastExecutedPlan: AgentActionPlan? = null
    private var lastDraftedMessage: String? = null
    private var pendingInteraction: PendingInteraction? = null
    private var isAwakeForCommand: Boolean = false

    fun recentConversationTurns(): List<String> = synchronized(conversationMemory) {
        conversationMemory.toList()
    }

    fun refreshLlmProviderStatus() {
        _runtime.update {
            it.copy(
                localLlmAvailable = localLlmAvailableProvider(),
                localLlmProviderName = localLlmNameProvider()
            )
        }
    }

    /**
     * Allows the user to correct any past utterance from the UI so VozAgent immediately learns
     * a personal routine and records a high-priority training example for LoRA fine-tuning.
     */
    suspend fun teachCorrection(originalUtterance: String, correctedCommand: String): String {
        val cleanOrig = originalUtterance.trim()
        val cleanTarget = correctedCommand.trim()
        if (cleanOrig.isBlank() || cleanTarget.isBlank()) {
            return "Escribe la acción correcta para enseñarle a VozAgent."
        }
        val mem = adaptiveMemory ?: return "Memoria adaptativa no disponible."
        mem.learnRoutine(triggerPhrase = cleanOrig, targetCommand = cleanTarget)

        val interpreted = interpreter.interpret(cleanTarget, null)
        if (interpreted != null) {
            mem.recordTrainingExample(
                com.vozagent.app.domain.memory.TrainingExample(
                    id = UUID.randomUUID().toString(),
                    timestampMs = clockMillis(),
                    packageName = null,
                    appDisplayName = "Corrección del usuario",
                    visibleNodes = emptyList(),
                    userUtterance = cleanOrig,
                    expectedSummary = interpreted.summary,
                    expectedPlanJson = com.vozagent.app.domain.nlu.LocalLlmInterpreter.serializePlanToJson(interpreted),
                    source = com.vozagent.app.domain.memory.TrainingExampleSource.USER_CORRECTION
                )
            )
            val firstAction = interpreted.actions.firstOrNull()
            val mappedIntent = firstAction?.let {
                com.vozagent.app.domain.nlu.EmbeddedIntentClassifier.mapActionToIntent(it)
            }
            if (mappedIntent != null) {
                embeddedClassifier?.reinforceExample(cleanOrig, mappedIntent)
            }
        }
        return "Aprendido: cuando digas «$cleanOrig» ejecutaré «$cleanTarget»."
    }
    private var isFollowUpSession: Boolean = false

    init {
        scope.launch {
            accessibilityGateway.isConnected.collect { connected ->
                _runtime.update { it.copy(isAccessibilityConnected = connected) }
                blackBox?.log(
                    com.vozagent.app.domain.diagnostics.DiagnosticCategory.ACCESSIBILITY,
                    if (connected) "Servicio de Accesibilidad conectado" else "Servicio de Accesibilidad desconectado"
                )
            }
        }
        scope.launch {
            speechEngine.audioLevel.collect { level ->
                _runtime.update { it.copy(audioLevel = level) }
            }
        }
        scope.launch {
            speechEngine.audioHealthNote.collect { note ->
                _runtime.update {
                    it.copy(
                        audioHealthNote = note,
                        activeSpeechEngineLabel = speechEngine.engineName
                    )
                }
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
                if (_runtime.value.isServiceRunning && pendingInteraction == null) {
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
        pendingInteraction = null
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

    fun triggerManualCommandWindow() {
        if (!_runtime.value.isServiceRunning) return
        scope.launch {
            if (pendingInteraction != null) {
                enterWaitingForUserResponseState(pendingInteraction!!)
            } else {
                enterActiveCommandMode(followUp = false)
            }
        }
    }

    suspend fun stopVoiceSession() {
        commandWindowTimeoutJob?.cancel()
        pendingInteraction = null
        isAwakeForCommand = false
        isFollowUpSession = false
        speechEngine.setMutedForTts(false)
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
     * Submits a typed command OR a quick-reply tap from the guided dialog card.
     */
    suspend fun submitTextCommand(rawCommand: String): ActionExecutionResult {
        val cleaned = rawCommand.trim()
        if (cleaned.isBlank()) {
            return ActionExecutionResult(false, "Escribe o dicta un comando.")
        }
        val activeDialog = pendingInteraction
        if (activeDialog != null) {
            return handlePendingInteractionReply(activeDialog, listOf(cleaned), triggeredByVoice = false)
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
            SpeechEvent.Ready -> {
                _runtime.update { it.copy(activeSpeechEngineLabel = speechEngine.engineName) }
            }

            is SpeechEvent.PartialResult -> {
                val text = event.text.trim()
                if (text.isBlank()) return

                val activeDialog = pendingInteraction
                if (activeDialog != null) {
                    _runtime.update {
                        it.copy(
                            state = AgentState.WaitingForUserResponse(
                                prompt = activeDialog.prompt,
                                quickReplies = activeDialog.quickReplies,
                                partialText = text
                            ),
                            partialTranscript = text
                        )
                    }
                    return
                }

                if (!isAwakeForCommand && settings.wakeWordEnabled) {
                    val wakeMatch = wakeWordDetector.detect(text, settings.wakeWord)
                    when (wakeMatch) {
                        WakeWordMatch.NotMatched -> Unit

                        WakeWordMatch.TriggeredOnly -> {
                            activateAfterWakeWord()
                        }

                        is WakeWordMatch.TriggeredWithCommand -> {
                            _runtime.update {
                                it.copy(
                                    state = AgentState.ListeningCommand(
                                        wakeMatch.commandText,
                                        isFollowUpSession = false
                                    ),
                                    partialTranscript = wakeMatch.commandText
                                )
                            }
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

                // Priority 1: If VozAgent is waiting for user's answer in a guided dialog turn
                val activeDialog = pendingInteraction
                if (activeDialog != null) {
                    commandWindowTimeoutJob?.cancel()
                    handlePendingInteractionReply(activeDialog, allHypotheses, triggeredByVoice = true)
                    return
                }

                if (settings.wakeWordEnabled && !isAwakeForCommand) {
                    val matchPair = allHypotheses.firstNotNullOfOrNull { hyp ->
                        val match = wakeWordDetector.detect(hyp, settings.wakeWord)
                        if (match !is WakeWordMatch.NotMatched) hyp to match else null
                    } ?: return

                    when (val match = matchPair.second) {
                        WakeWordMatch.NotMatched -> Unit
                        WakeWordMatch.TriggeredOnly -> {
                            activateAfterWakeWord()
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
                pendingInteraction = null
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

    private suspend fun handlePendingInteractionReply(
        interaction: PendingInteraction,
        candidates: List<String>,
        triggeredByVoice: Boolean
    ): ActionExecutionResult {
        val primaryReply = candidates.first()
        _runtime.update { it.copy(lastUtterance = primaryReply, partialTranscript = "") }

        return when (interaction) {
            is PendingInteraction.ChooseOption -> {
                val parsed = candidates
                    .map { GuidedDialogParser.parseDisambiguationReply(it, interaction.options) }
                    .firstOrNull { it !is DisambiguationReply.Unrecognized }
                    ?: DisambiguationReply.Unrecognized

                when (parsed) {
                    DisambiguationReply.Cancel -> {
                        pendingInteraction = null
                        val feedback = "De acuerdo, cancelé la selección. ¿Qué deseas hacer ahora?"
                        recordAndRespond(primaryReply, "Selección cancelada", true, feedback, triggeredByVoice)
                    }

                    is DisambiguationReply.Selected -> {
                        pendingInteraction = null
                        val selectAction = AgentAction.SelectDisambiguatedOption(
                            targetLabel = interaction.query,
                            occurrenceIndex = parsed.option.index
                        )
                        val refocusPrefix = buildRefocusActionsIfInVozAgent(interaction.targetPackageName)
                        val resumedPlan = interaction.sourcePlan.copy(
                            actions = refocusPrefix + listOf(selectAction) + interaction.remainingActions,
                            summary = "Abrir ${parsed.option.label}"
                        )
                        runPlanWithGuidance(resumedPlan, primaryReply, triggeredByVoice)
                    }

                    DisambiguationReply.Unrecognized -> {
                        val reprompt = "No entendí cuál elegiste. Di el primero, el segundo o cancelar."
                        speakWithoutEcho(reprompt)
                        enterWaitingForUserResponseState(interaction)
                        ActionExecutionResult(false, reprompt)
                    }
                }
            }

            is PendingInteraction.ConfirmBeforeSend -> {
                val parsed = candidates
                    .map { GuidedDialogParser.parseConfirmationReply(it) }
                    .firstOrNull { it !is ConfirmationReply.Unrecognized }
                    ?: ConfirmationReply.Unrecognized

                when (parsed) {
                    ConfirmationReply.Confirm -> {
                        pendingInteraction = null
                        val confirmedAction = when (val act = interaction.sendAction) {
                            is AgentAction.ClickElement -> act.copy(confirmed = true)
                            is AgentAction.TypeText -> act.copy(confirmed = true)
                            else -> act
                        }
                        val resumedPlan = interaction.sourcePlan.copy(
                            actions = listOf(confirmedAction) + interaction.remainingActions,
                            summary = "Enviar mensaje confirmado"
                        )
                        runPlanWithGuidance(resumedPlan, primaryReply, triggeredByVoice)
                    }

                    ConfirmationReply.Cancel -> {
                        pendingInteraction = null
                        val feedback = "Entendido, no envié el mensaje. ¿Quieres escribir otro texto o hacer algo más?"
                        recordAndRespond(primaryReply, "Envío cancelado", true, feedback, triggeredByVoice)
                    }

                    is ConfirmationReply.EditMessage -> {
                        val typeResult = executor.execute(
                            AgentAction.TypeText(text = parsed.newText, submit = false, confirmed = true)
                        )
                        if (!typeResult.success) {
                            pendingInteraction = null
                            return recordAndRespond(primaryReply, "Cambiar mensaje", false, typeResult.spokenFeedback, triggeredByVoice)
                        }
                        lastDraftedMessage = parsed.newText
                        val updatedPrompt = "Cambié el texto a «${parsed.newText}». ¿Quieres que lo envíe ahora o cancelamos?"
                        val updatedInteraction = interaction.copy(
                            draftedText = parsed.newText,
                            prompt = updatedPrompt
                        )
                        pendingInteraction = updatedInteraction
                        speakWithoutEcho(updatedPrompt)
                        enterWaitingForUserResponseState(updatedInteraction)
                        ActionExecutionResult(true, updatedPrompt)
                    }

                    ConfirmationReply.Unrecognized -> {
                        val reprompt = "¿Quieres que envíe el mensaje? Puedes decir sí, cancelar o cambia por otro texto."
                        speakWithoutEcho(reprompt)
                        enterWaitingForUserResponseState(interaction)
                        ActionExecutionResult(false, reprompt)
                    }
                }
            }

            is PendingInteraction.RecoverNotFound -> {
                val parsed = GuidedDialogParser.parseNotFoundRecoveryReply(primaryReply)
                when (parsed) {
                    NotFoundRecoveryReply.Cancel -> {
                        pendingInteraction = null
                        val feedback = "De acuerdo, cancelé la búsqueda. ¿Qué deseas hacer ahora?"
                        recordAndRespond(primaryReply, "Búsqueda cancelada", true, feedback, triggeredByVoice)
                    }

                    NotFoundRecoveryReply.ReadScreen -> {
                        val readResult = accessibilityGateway.readScreenSummary()
                        val followPrompt = "${readResult.spokenFeedback} ¿Con qué nombre quieres intentar o cancelamos?"
                        val updated = interaction.copy(prompt = followPrompt)
                        pendingInteraction = updated
                        speakWithoutEcho(followPrompt)
                        enterWaitingForUserResponseState(updated)
                        ActionExecutionResult(true, followPrompt)
                    }

                    is NotFoundRecoveryReply.RetryWithQuery -> {
                        pendingInteraction = null
                        val retryAction = when (interaction.failedAction) {
                            is AgentAction.SearchInApp ->
                                AgentAction.SearchInApp(query = parsed.newQuery, openMatch = true)
                            is AgentAction.ClickElement ->
                                AgentAction.ClickElement(query = parsed.newQuery, longClick = interaction.failedAction.longClick)
                            else ->
                                AgentAction.SearchInApp(query = parsed.newQuery, openMatch = true)
                        }
                        val refocusPrefix = buildRefocusActionsIfInVozAgent(interaction.targetPackageName)
                        val resumedPlan = interaction.sourcePlan.copy(
                            actions = refocusPrefix + listOf(retryAction) + interaction.remainingActions,
                            summary = "Reintentar con \"${parsed.newQuery}\""
                        )
                        runPlanWithGuidance(resumedPlan, primaryReply, triggeredByVoice)
                    }
                }
            }

            is PendingInteraction.ClarifyIntent -> {
                val parsed = GuidedDialogParser.parseClarificationReply(primaryReply)
                when (parsed) {
                    ClarificationReply.Cancel -> {
                        pendingInteraction = null
                        val feedback = "De acuerdo, no hice ningún cambio. ¿Qué deseas hacer ahora?"
                        recordAndRespond(primaryReply, "Acción cancelada", true, feedback, triggeredByVoice)
                    }

                    ClarificationReply.ReadScreen -> {
                        val readResult = accessibilityGateway.readScreenSummary()
                        val followPrompt = "${readResult.spokenFeedback} ¿Qué quieres que haga ahora?"
                        val updated = interaction.copy(prompt = followPrompt)
                        pendingInteraction = updated
                        speakWithoutEcho(followPrompt)
                        enterWaitingForUserResponseState(updated)
                        ActionExecutionResult(true, followPrompt)
                    }

                    ClarificationReply.AcceptProposal -> {
                        pendingInteraction = null
                        val proposed = interaction.proposedActions
                        if (!proposed.isNullOrEmpty()) {
                            val plan = AgentActionPlan(
                                actions = proposed,
                                source = InterpretationSource.RULE_ENGINE,
                                confidence = 0.92f,
                                summary = interaction.proposedSummary ?: "Ejecutar acción sugerida",
                                rawUtterance = interaction.originalUtterance
                            )
                            runPlanWithGuidance(plan, primaryReply, triggeredByVoice)
                        } else {
                            val readResult = accessibilityGateway.readScreenSummary()
                            val feedback = "${readResult.spokenFeedback} Dime qué deseas hacer."
                            recordAndRespond(primaryReply, "Leer pantalla", true, feedback, triggeredByVoice)
                        }
                    }

                    is ClarificationReply.NewCommand -> {
                        pendingInteraction = null
                        processCommandCandidates(candidates, triggeredByVoice)
                    }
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

        // Capture foreground screen snapshot BEFORE updating UI transcript so VozAgent never reads its own new card
        val snapshot = accessibilityGateway.captureScreenSnapshot()
        val screenContext = ScreenContextAnalyzer.analyze(snapshot)
        appendConversationTurn("Usuario (${screenContext.appDisplayName}): $primaryUtterance")

        _runtime.update {
            it.copy(
                state = AgentState.Processing(primaryUtterance),
                lastUtterance = primaryUtterance,
                partialTranscript = ""
            )
        }

        // 0. Check learned personal voice routines & rewrite learned aliases from AdaptiveMemory
        val expandedCandidates = mutableListOf<String>()
        for (candidate in candidates) {
            val routine = adaptiveMemory?.findMatchingRoutine(candidate, snapshot?.packageName)
            if (routine != null) {
                expandedCandidates.add(routine.targetCommand)
            }
            val aliased = adaptiveMemory?.applyAliases(candidate, snapshot?.packageName) ?: candidate
            expandedCandidates.add(aliased)
            if (aliased != candidate) {
                expandedCandidates.add(candidate)
            }
        }
        val finalCandidates = expandedCandidates.distinct()

        // Try primary/personalized transcript first, then N-best acoustic alternatives for much higher accuracy
        var matchedUtterance = finalCandidates.firstOrNull() ?: primaryUtterance
        var plan: AgentActionPlan? = null

        // Phase 1: Live Screen Reasoning & Q&A first for natural questions about the visible screen
        for (candidate in finalCandidates) {
            val reasoned = ScreenReasoningEngine.tryReasonAboutScreen(candidate, snapshot, screenContext)
            if (reasoned != null) {
                plan = reasoned
                matchedUtterance = candidate
                break
            }
        }

        if (plan == null) {
            for (candidate in finalCandidates) {
                val interpreted = interpreter.interpret(candidate, snapshot)
                if (interpreted != null) {
                    plan = interpreted
                    matchedUtterance = candidate
                    break
                }
            }
        }

        // Screen-aware contextual fallback: ONLY for short direct labels on external apps (NEVER inside VozAgent itself)
        if (plan == null && snapshot != null && snapshot.nodes.isNotEmpty()) {
            plan = buildContextualScreenPlan(matchedUtterance, snapshot, screenContext)
        }

        if (plan != null && snapshot != null) {
            blackBox?.log(
                com.vozagent.app.domain.diagnostics.DiagnosticCategory.NLU,
                "Plan [${plan.source.name} ${(plan.confidence * 100).toInt()}%]: ${plan.summary}",
                "app=${screenContext.appDisplayName}, actions=${plan.actions.size}"
            )
        } else if (plan == null && snapshot != null) {
            blackBox?.log(
                com.vozagent.app.domain.diagnostics.DiagnosticCategory.NLU,
                "Sin plan directo para «$primaryUtterance»",
                "app=${screenContext.appDisplayName}, nodes=${snapshot.nodes.size}"
            )
        }

        if (plan == null) {
            val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
            if (settingsFlow.value.guidedConfirmationEnabled) {
                val clarification = ScreenContextAnalyzer.buildCriticalClarification(primaryUtterance, screenContext)
                val interaction = PendingInteraction.ClarifyIntent(
                    originalUtterance = primaryUtterance,
                    proposedActions = clarification.proposedActions,
                    proposedSummary = clarification.proposedSummary,
                    prompt = clarification.prompt,
                    quickReplies = clarification.quickReplies
                )
                pendingInteraction = interaction
                recordExecution(
                    utterance = primaryUtterance,
                    summary = "Aclaración contextual (${screenContext.appDisplayName})",
                    source = InterpretationSource.RULE_ENGINE,
                    success = false,
                    feedback = clarification.prompt,
                    latencyMs = latency
                )
                speakWithoutEcho(clarification.prompt)
                enterWaitingForUserResponseState(interaction)
                return ActionExecutionResult(false, clarification.prompt)
            }

            val feedback = "No te entendí bien: \"$primaryUtterance\". Repite o di \"listo\"."
            recordExecution(
                utterance = primaryUtterance,
                summary = "Comando no reconocido",
                source = InterpretationSource.RULE_ENGINE,
                success = false,
                feedback = feedback,
                latencyMs = latency
            )
            speakWithoutEcho("No te entendí bien, repite por favor.")
            finishCommandTurn(keepSessionAlive = triggeredByVoice && settingsFlow.value.continuousConversationEnabled)
            return ActionExecutionResult(false, feedback)
        }

        return runPlanWithGuidance(plan, matchedUtterance, triggeredByVoice, startedAt, snapshot, screenContext)
    }

    private fun buildContextualScreenPlan(
        utterance: String,
        snapshot: com.vozagent.app.domain.model.UiScreenSnapshot,
        screenContext: ScreenContext
    ): AgentActionPlan? {
        // Never self-click cards or transcripts inside VozAgent's own UI
        if (screenContext.isVozAgent) return null

        val cleaned = SpanishTextNormalizer.normalize(utterance)
            .removePrefix("el ")
            .removePrefix("la ")
            .removePrefix("los ")
            .removePrefix("las ")
            .removePrefix("al ")
            .trim()
        if (cleaned.length < 2) return null

        val tokens = cleaned.split(" ").filter { it.isNotBlank() }
        if (tokens.size > 3) return null

        // Ignore conversational sentences, negations, or verbs that are NOT bare UI labels
        val nonLabelTokens = setOf(
            "no", "entonces", "porque", "abre", "abriste", "abrir", "busca", "buscar",
            "envia", "enviale", "manda", "mandale", "mensaje", "quiero", "queria", "puedes"
        )
        if (tokens.any { it in nonLabelTokens }) return null

        val screenMatches = com.vozagent.app.domain.executor.UiNodeMatcher.findMatches(
            nodes = snapshot.nodes,
            rawQuery = cleaned,
            minimumScore = 0.78,
            excludeEditable = true,
            maxResults = 4
        )
        if (screenMatches.isNotEmpty()) {
            val action = if (screenContext.category == ScreenAppCategory.MESSAGING) {
                AgentAction.SearchInApp(query = cleaned, openMatch = true)
            } else {
                AgentAction.ClickElement(query = cleaned, longClick = false)
            }
            return AgentActionPlan(
                actions = listOf(action),
                source = InterpretationSource.RULE_ENGINE,
                confidence = 0.82f,
                summary = if (action is AgentAction.SearchInApp) {
                    "Abrir \"$cleaned\" en ${screenContext.appDisplayName}"
                } else {
                    "Tocar \"$cleaned\" en ${screenContext.appDisplayName}"
                },
                rawUtterance = utterance
            )
        }
        return null
    }

    private suspend fun runPlanWithGuidance(
        plan: AgentActionPlan,
        utterance: String,
        triggeredByVoice: Boolean,
        startedAt: Long = clockMillis(),
        initialSnapshot: com.vozagent.app.domain.model.UiScreenSnapshot? = null,
        initialContext: ScreenContext? = null
    ): ActionExecutionResult {
        _runtime.update { it.copy(state = AgentState.Executing(plan.summary)) }

        val settings = settingsFlow.value
        val actions = plan.actions
        var lastResult = ActionExecutionResult(true, "Listo.")
        val spokenSummaries = mutableListOf<String>()

        for (index in actions.indices) {
            val action = actions[index]
            val remaining = if (index < actions.lastIndex) actions.subList(index + 1, actions.size) else emptyList()

            // Local LLM agentic AskUser tool: asks a natural screen-grounded question with options
            if (action is AgentAction.AskUser) {
                val quick = action.quickReplies.ifEmpty { listOf("Leer pantalla", "Cancelar") }
                val interaction = PendingInteraction.ClarifyIntent(
                    originalUtterance = utterance,
                    proposedActions = action.proposedActions.takeIf { it.isNotEmpty() },
                    proposedSummary = plan.summary,
                    prompt = action.question,
                    quickReplies = quick
                )
                pendingInteraction = interaction
                val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
                appendConversationTurn("VozAgent: ${action.question}")
                recordExecution(utterance, plan.summary, plan.source, true, action.question, latency)
                speakWithoutEcho(action.question)
                enterWaitingForUserResponseState(interaction)
                return ActionExecutionResult(true, action.question)
            }

            // Objective Screen Grounding Skill verification before executing UI-dependent actions
            val isUnconfirmedDirectAction = index == 0 && when (action) {
                is AgentAction.ClickElement -> !action.confirmed
                is AgentAction.TypeText -> !action.confirmed
                is AgentAction.SearchInApp, is AgentAction.Scroll -> true
                else -> false
            }
            if (settings.guidedConfirmationEnabled && isUnconfirmedDirectAction) {
                val snap = initialSnapshot ?: accessibilityGateway.captureScreenSnapshot()
                val ctx = initialContext ?: ScreenContextAnalyzer.analyze(snap)
                val hasReliableUi = (snap != null && snap.nodes.isNotEmpty()) || ctx.isVozAgent
                if (hasReliableUi) {
                    val grounding = ScreenGroundingSkill.verifyPlanAgainstScreen(plan, snap, ctx)
                    if (grounding.verdict != ScreenGroundingSkill.AlignmentVerdict.ALIGNED) {
                        val interaction = PendingInteraction.ClarifyIntent(
                            originalUtterance = utterance,
                            proposedActions = grounding.proposedActions.takeIf { it.isNotEmpty() },
                            proposedSummary = grounding.proposedSummary,
                            prompt = grounding.question,
                            quickReplies = grounding.quickReplies.ifEmpty { listOf("Leer pantalla", "Cancelar") }
                        )
                        pendingInteraction = interaction
                        val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
                        recordExecution(utterance, "Verificación de pantalla (${ctx.appDisplayName})", plan.source, false, grounding.question, latency)
                        speakWithoutEcho(grounding.question)
                        enterWaitingForUserResponseState(interaction)
                        return ActionExecutionResult(false, grounding.question)
                    }
                }
            }

            // Guided safety gate: confirm before sending a message!
            if (settings.guidedConfirmationEnabled && needsSendConfirmation(action)) {
                val drafted = when (action) {
                    is AgentAction.TypeText -> {
                        // Type the draft first so the user sees it in the input field before confirming!
                        val draftRes = executor.execute(action.copy(submit = false, confirmed = true))
                        if (!draftRes.success) {
                            lastResult = draftRes
                            break
                        }
                        lastDraftedMessage = action.text
                        action.text
                    }

                    else -> lastDraftedMessage
                }

                val sendAction = when (action) {
                    is AgentAction.TypeText -> AgentAction.ClickElement("enviar", longClick = false, confirmed = false)
                    else -> action
                }

                val prompt = if (!drafted.isNullOrBlank()) {
                    "Escribí «$drafted». ¿Quieres que lo envíe, cambiamos el texto o cancelamos?"
                } else {
                    "¿Confirmas que quieres enviar el mensaje?"
                }

                val interaction = PendingInteraction.ConfirmBeforeSend(
                    draftedText = drafted,
                    sendAction = sendAction,
                    remainingActions = remaining,
                    sourcePlan = plan,
                    prompt = prompt,
                    quickReplies = listOf("Sí, enviar", "Cancelar")
                )
                pendingInteraction = interaction
                val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
                recordExecution(utterance, "Esperando confirmación de envío", plan.source, true, prompt, latency)
                speakWithoutEcho(prompt)
                enterWaitingForUserResponseState(interaction)
                return ActionExecutionResult(true, prompt)
            }

            lastResult = executeSingleAction(action)

            if (action is AgentAction.TypeText && lastResult.success) {
                lastDraftedMessage = action.text
            }

            // Guided branch: did the action ask for Disambiguation or Not-Found Recovery?
            val promptRequest = lastResult.interactionPrompt
            if (!lastResult.success && promptRequest != null && settings.guidedConfirmationEnabled) {
                val activeExternalPkg = accessibilityGateway.currentPackageName()
                    ?.takeUnless { isNonLaunchableOverlayPackage(it) }
                    ?: initialSnapshot?.packageName?.takeUnless { isNonLaunchableOverlayPackage(it) }
                val interaction = when (promptRequest) {
                    is InteractionPrompt.DisambiguateOptions -> {
                        val quick = promptRequest.options.map { "${it.index + 1}. ${it.label}" } + "Cancelar"
                        PendingInteraction.ChooseOption(
                            query = promptRequest.query,
                            options = promptRequest.options,
                            remainingActions = remaining,
                            sourcePlan = plan,
                            targetPackageName = activeExternalPkg,
                            prompt = lastResult.spokenFeedback,
                            quickReplies = quick
                        )
                    }

                    is InteractionPrompt.NotFoundRecovery -> {
                        val sugText = if (promptRequest.visibleSuggestions.isNotEmpty()) {
                            " Veo en pantalla: ${promptRequest.visibleSuggestions.take(3).joinToString(", ")}."
                        } else ""
                        val recoveryPrompt =
                            "No encontré «${promptRequest.query}».$sugText ¿Con qué otro nombre quieres intentar, quieres que lea la pantalla o cancelamos?"
                        val quick = promptRequest.visibleSuggestions.take(2) + listOf("Lee la pantalla", "Cancelar")
                        PendingInteraction.RecoverNotFound(
                            failedAction = action,
                            failedQuery = promptRequest.query,
                            suggestions = promptRequest.visibleSuggestions,
                            remainingActions = remaining,
                            sourcePlan = plan,
                            targetPackageName = activeExternalPkg,
                            prompt = recoveryPrompt,
                            quickReplies = quick
                        )
                    }
                }

                pendingInteraction = interaction
                val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
                recordExecution(utterance, plan.summary, plan.source, false, interaction.prompt, latency)
                speakWithoutEcho(interaction.prompt)
                enterWaitingForUserResponseState(interaction)
                return ActionExecutionResult(false, interaction.prompt)
            }

            if (lastResult.spokenFeedback.isNotBlank()) {
                spokenSummaries.add(lastResult.spokenFeedback)
            }

            if (!lastResult.success) break
            if (actions.size > 1 && action !is AgentAction.WaitForUi) {
                delay(220L)
            }
        }

        val latency = (clockMillis() - startedAt).coerceAtLeast(0L)
        val endedSessionExplicitly = actions.any {
            it is AgentAction.EndConversationSession ||
                it is AgentAction.PauseListening ||
                it is AgentAction.StopAgent
        }

        if (actions.none { it is AgentAction.RepeatLast || it is AgentAction.EndConversationSession }) {
            lastExecutedPlan = plan
        }

        // Screen-aware follow-up question tailored to the ACTUAL app and controls visible now
        val lastAction = actions.lastOrNull()
        val postContext = ScreenContextAnalyzer.analyze(accessibilityGateway.captureScreenSnapshot())
        val baseFeedback = if (actions.size > 1) {
            spokenSummaries.lastOrNull().orEmpty().ifBlank { lastResult.spokenFeedback }
        } else {
            lastResult.spokenFeedback
        }
        val finalFeedback = when {
            !lastResult.success -> lastResult.spokenFeedback
            endedSessionExplicitly -> lastResult.spokenFeedback
            settings.guidedConfirmationEnabled -> ScreenContextAnalyzer.buildPostActionFollowUp(
                lastAction = lastAction,
                baseFeedback = baseFeedback,
                postContext = postContext,
                wasMultiStep = actions.size > 1
            )
            else -> baseFeedback
        }

        recordExecution(
            utterance = utterance,
            summary = plan.summary,
            source = plan.source,
            success = lastResult.success,
            feedback = finalFeedback,
            latencyMs = latency
        )
        appendConversationTurn("VozAgent: $finalFeedback")

        // Automatically collect privacy-safe training examples for local Few-Shot RAG & LoRA export
        // (initialSnapshot is null on Financial Shield apps -> strictly excluded!)
        val mem = adaptiveMemory
        if (lastResult.success && mem != null && !endedSessionExplicitly) {
            val nonMetaActions = actions.none {
                it is AgentAction.LearnAlias ||
                    it is AgentAction.LearnRoutine ||
                    it is AgentAction.RepeatLast ||
                    it is AgentAction.ShowHelp
            }
            val safeSnapshot = initialSnapshot
            val safeContext = initialContext ?: ScreenContextAnalyzer.analyze(safeSnapshot)
            if (nonMetaActions && safeSnapshot != null && !safeContext.isVozAgent) {
                mem.recordTrainingExample(
                    com.vozagent.app.domain.memory.TrainingExample(
                        id = UUID.randomUUID().toString(),
                        timestampMs = clockMillis(),
                        packageName = safeSnapshot.packageName,
                        appDisplayName = safeContext.appDisplayName,
                        visibleNodes = safeContext.visibleHighlights,
                        userUtterance = utterance,
                        expectedSummary = plan.summary,
                        expectedPlanJson = com.vozagent.app.domain.nlu.LocalLlmInterpreter.serializePlanToJson(plan),
                        source = com.vozagent.app.domain.memory.TrainingExampleSource.SUCCESSFUL_EXECUTION
                    )
                )
                actions.firstOrNull()?.let { firstAct ->
                    com.vozagent.app.domain.nlu.EmbeddedIntentClassifier.mapActionToIntent(firstAct)
                }?.let { intent ->
                    embeddedClassifier?.reinforceExample(utterance, intent, learningRate = 0.10)
                }
            }
        }

        speakWithoutEcho(finalFeedback)

        val shouldKeepFollowUp = triggeredByVoice &&
            !endedSessionExplicitly &&
            settings.continuousConversationEnabled &&
            _runtime.value.isServiceRunning

        finishCommandTurn(keepSessionAlive = shouldKeepFollowUp)
        return lastResult.copy(spokenFeedback = finalFeedback)
    }

    private fun appendConversationTurn(turn: String) {
        synchronized(conversationMemory) {
            if (conversationMemory.size >= 8) {
                conversationMemory.removeFirst()
            }
            conversationMemory.addLast(turn)
        }
    }

    private suspend fun executeSingleAction(action: AgentAction): ActionExecutionResult = when (action) {
        AgentAction.EndConversationSession -> {
            pendingInteraction = null
            isAwakeForCommand = false
            isFollowUpSession = false
            ActionExecutionResult(true, "Listo, quedo atento a tu palabra clave.")
        }

        AgentAction.PauseListening -> {
            pendingInteraction = null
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
                var res = ActionExecutionResult(true, "Listo.")
                for (prevAct in previous.actions) {
                    res = executeSingleAction(prevAct)
                    if (!res.success) break
                }
                res
            }
        }

        AgentAction.ShowHelp -> ActionExecutionResult(
            success = true,
            spokenFeedback = "Puedes controlar cualquier app por voz, o enseñarme diciendo: recuerda que amor corona es Amorcito, o cuando diga noticias haz buscar noticias en Google."
        )

        is AgentAction.SpeakResponse -> ActionExecutionResult(true, action.message)

        is AgentAction.LearnAlias -> {
            val mem = adaptiveMemory
            if (mem == null) {
                ActionExecutionResult(false, "La memoria adaptativa no está disponible.")
            } else {
                val activePkg = accessibilityGateway.currentPackageName()
                    ?.takeUnless { it == "com.vozagent.app" }
                mem.learnAlias(action.spokenPhrase, action.targetLabel, activePkg)
                ActionExecutionResult(
                    true,
                    "Perfecto, recordaré que «${action.spokenPhrase}» se refiere a «${action.targetLabel}»."
                )
            }
        }

        is AgentAction.LearnRoutine -> {
            val mem = adaptiveMemory
            if (mem == null) {
                ActionExecutionResult(false, "La memoria adaptativa no está disponible.")
            } else {
                mem.learnRoutine(action.triggerPhrase, action.targetCommand)
                ActionExecutionResult(
                    true,
                    "Listo, aprendí tu rutina: cuando digas «${action.triggerPhrase}» ejecutaré «${action.targetCommand}»."
                )
            }
        }

        else -> executor.execute(action)
    }

    private fun needsSendConfirmation(action: AgentAction): Boolean = when (action) {
        is AgentAction.ClickElement -> !action.confirmed && isSendQuery(action.query)
        is AgentAction.TypeText -> action.submit && !action.confirmed
        else -> false
    }

    private fun isSendQuery(query: String): Boolean =
        SpanishTextNormalizer.normalize(query) in setOf("enviar", "send", "mandar")

    private suspend fun recordAndRespond(
        utterance: String,
        summary: String,
        success: Boolean,
        feedback: String,
        triggeredByVoice: Boolean
    ): ActionExecutionResult {
        recordExecution(utterance, summary, InterpretationSource.RULE_ENGINE, success, feedback, 5L)
        speakWithoutEcho(feedback)
        finishCommandTurn(keepSessionAlive = triggeredByVoice && settingsFlow.value.continuousConversationEnabled)
        return ActionExecutionResult(success, feedback)
    }

    private suspend fun enterWaitingForUserResponseState(interaction: PendingInteraction) {
        isAwakeForCommand = true
        isFollowUpSession = true
        if (_runtime.value.isServiceRunning) {
            speechEngine.setListeningProfile(ListeningProfile.ACTIVE_COMMAND)
        }
        _runtime.update {
            it.copy(
                state = AgentState.WaitingForUserResponse(
                    prompt = interaction.prompt,
                    quickReplies = interaction.quickReplies,
                    partialText = ""
                ),
                lastFeedback = interaction.prompt,
                partialTranscript = ""
            )
        }
        scheduleCommandWindowTimeout(extraSeconds = 6)
    }

    private suspend fun activateAfterWakeWord() {
        isAwakeForCommand = true
        isFollowUpSession = false
        blackBox?.log(
            com.vozagent.app.domain.diagnostics.DiagnosticCategory.WAKE_WORD,
            "Wake-word activado -> cambiando a modo comando",
            "engine=${speechEngine.engineName}"
        )
        // Release Vosk mic FIRST while TTS speaks so AudioFlinger cleanly hands off to Android On-Device STT
        speechEngine.setMutedForTts(true)
        speechEngine.setListeningProfile(ListeningProfile.ACTIVE_COMMAND)
        _runtime.update {
            it.copy(
                state = AgentState.ListeningCommand("", isFollowUpSession = false),
                partialTranscript = ""
            )
        }
        try {
            if (settingsFlow.value.ttsFeedbackEnabled) {
                ttsGateway.speakAndAwait("Te escucho")
            }
        } finally {
            speechEngine.setMutedForTts(false)
        }
        _runtime.update {
            it.copy(
                state = AgentState.ListeningCommand("", isFollowUpSession = false),
                partialTranscript = "",
                activeSpeechEngineLabel = speechEngine.engineName
            )
        }
        scheduleCommandWindowTimeout()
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
            pendingInteraction = null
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

    private fun scheduleCommandWindowTimeout(extraSeconds: Int = 0) {
        commandWindowTimeoutJob?.cancel()
        if (!settingsFlow.value.wakeWordEnabled && pendingInteraction == null) return
        val windowSec = (settingsFlow.value.activeCommandWindowSeconds + extraSeconds).coerceIn(6, 35)
        commandWindowTimeoutJob = scope.launch {
            delay(windowSec * 1000L)
            if (isAwakeForCommand || pendingInteraction != null) {
                pendingInteraction = null
                finishCommandTurn(keepSessionAlive = false)
            }
        }
    }

    private suspend fun speakWithoutEcho(message: String) {
        if (!settingsFlow.value.ttsFeedbackEnabled || message.isBlank()) return
        if (_runtime.value.isServiceRunning) {
            speechEngine.setMutedForTts(true)
            try {
                ttsGateway.speakAndAwait(message)
            } finally {
                speechEngine.setMutedForTts(false)
            }
        } else {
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

    private fun buildRefocusActionsIfInVozAgent(targetPackageName: String?): List<AgentAction> {
        if (targetPackageName.isNullOrBlank()) return emptyList()
        if (isNonLaunchableOverlayPackage(targetPackageName)) return emptyList()
        val currentPkg = accessibilityGateway.currentPackageName() ?: return emptyList()
        return if (currentPkg.startsWith("com.vozagent.app") || currentPkg != targetPackageName) {
            listOf(
                AgentAction.OpenApp(targetPackageName),
                AgentAction.WaitForUi(1200L, "Volviendo a la aplicación")
            )
        } else {
            emptyList()
        }
    }

    private fun isNonLaunchableOverlayPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.startsWith("com.vozagent.app") ||
            lower == "com.android.systemui" ||
            lower.contains("inputmethod") ||
            lower.contains("honeyboard") ||
            lower.contains("gboard") ||
            lower.contains("swiftkey")
    }

    companion object {
        private const val MAX_HISTORY_ITEMS = 40
    }
}
