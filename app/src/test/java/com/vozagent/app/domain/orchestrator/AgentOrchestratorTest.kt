package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.engine.ListeningProfile
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.executor.TtsGateway
import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.AgentState
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.nlu.RuleBasedSpanishInterpreter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AgentOrchestratorTest {

    private class FakeSpeechEngine : SpeechRecognitionEngine {
        override val engineName = "FakeHybridSTT"
        override val isModelLoaded = MutableStateFlow(false)
        override val isListening = MutableStateFlow(false)
        private val _events = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 16)
        override val events: Flow<SpeechEvent> = _events

        val profileHistory = mutableListOf<ListeningProfile>()

        override suspend fun loadModel(modelDirectory: File): Result<Unit> {
            isModelLoaded.value = true
            return Result.success(Unit)
        }

        override suspend fun startListening(): Result<Unit> {
            isListening.value = true
            return Result.success(Unit)
        }

        override suspend fun setListeningProfile(profile: ListeningProfile) {
            profileHistory.add(profile)
        }

        override suspend fun stopListening() {
            isListening.value = false
        }

        override fun release() = Unit

        suspend fun emit(event: SpeechEvent) {
            _events.emit(event)
        }
    }

    private class FakeAccessibilityGateway(
        private val snapshot: UiScreenSnapshot = UiScreenSnapshot(packageName = "com.test")
    ) : AccessibilityGateway {
        override val isConnected: StateFlow<Boolean> = MutableStateFlow(true)
        override fun captureScreenSnapshot(): UiScreenSnapshot = snapshot
        override fun performGlobalNavigation(action: GlobalNavAction) = ActionExecutionResult(true, "OK")
        override fun clickElementByQuery(query: String, longClick: Boolean) = ActionExecutionResult(true, "OK")
        override fun typeTextInFocusedField(text: String, submit: Boolean) = ActionExecutionResult(true, "OK")
        override suspend fun searchInCurrentApp(query: String, openMatch: Boolean) = ActionExecutionResult(true, "OK")
        override fun performScroll(direction: ScrollDirection) = ActionExecutionResult(true, "OK")
        override fun readScreenSummary() = ActionExecutionResult(true, "Pantalla de prueba")
    }

    private class RecordingExecutor : DeviceActionExecutor {
        val executed = mutableListOf<AgentAction>()
        override suspend fun execute(action: AgentAction): ActionExecutionResult {
            executed.add(action)
            return ActionExecutionResult(true, "Ejecutado $action")
        }
    }

    private class RecordingTts : TtsGateway {
        val spoken = mutableListOf<String>()
        override fun speak(message: String) {
            spoken.add(message)
        }
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Test
    fun `processes wake word with inline command and returns to wake word when continuous mode is off`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeSpeechEngine()
            val executor = RecordingExecutor()
            val tts = RecordingTts()
            val settings = MutableStateFlow(
                AgentSettings(
                    wakeWord = "oye agente",
                    wakeWordEnabled = true,
                    continuousConversationEnabled = false
                )
            )

            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibilityGateway(),
                ttsGateway = tts,
                settingsFlow = settings
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            advanceUntilIdle()
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)

            // Ignore speech without wake word
            engine.emit(SpeechEvent.FinalResult("conversacion normal de fondo"))
            advanceUntilIdle()
            assertTrue(executor.executed.isEmpty())

            // Trigger wake word + inline command
            engine.emit(SpeechEvent.FinalResult("oye agente abre whatsapp"))
            advanceUntilIdle()

            assertEquals(listOf(AgentAction.OpenApp("whatsapp")), executor.executed)
            assertEquals(1, orchestrator.runtime.value.history.size)
            assertTrue(orchestrator.runtime.value.history.first().success)
            assertTrue(tts.spoken.isNotEmpty())
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)
        }

    @Test
    fun `continuous conversation chains follow-up commands without repeating wake word until listo`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeSpeechEngine()
            val executor = RecordingExecutor()
            val settings = MutableStateFlow(
                AgentSettings(
                    wakeWord = "oye agente",
                    wakeWordEnabled = true,
                    continuousConversationEnabled = true,
                    guidedConfirmationEnabled = false,
                    ttsFeedbackEnabled = false
                )
            )

            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibilityGateway(),
                ttsGateway = RecordingTts(),
                settingsFlow = settings
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)

            // Step 1: Activate + open WhatsApp
            engine.emit(SpeechEvent.FinalResult("oye agente abre whatsapp"))
            assertEquals(
                AgentState.ListeningCommand("", isFollowUpSession = true),
                orchestrator.runtime.value.state
            )
            assertEquals(ListeningProfile.ACTIVE_COMMAND, engine.profileHistory.last())

            // Step 2: Follow-up WITHOUT wake word
            engine.emit(SpeechEvent.FinalResult("busca el chat amor"))
            // Step 3: Follow-up dictation WITHOUT wake word
            engine.emit(SpeechEvent.FinalResult("dicta ya voy llegando"))
            // Step 4: Follow-up send WITHOUT wake word
            engine.emit(SpeechEvent.FinalResult("dale enviar"))

            assertEquals(
                listOf(
                    AgentAction.OpenApp("whatsapp"),
                    AgentAction.SearchInApp("amor", openMatch = true),
                    AgentAction.TypeText("ya voy llegando", submit = false),
                    AgentAction.ClickElement("enviar", longClick = false)
                ),
                executor.executed
            )

            // Step 5: End session cleanly
            engine.emit(SpeechEvent.FinalResult("listo"))
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)
            assertEquals(ListeningProfile.PASSIVE_WAKE_WORD, engine.profileHistory.last())
        }

    @Test
    fun `uses N-best alternative when primary ASR hypothesis is garbled`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeSpeechEngine()
            val executor = RecordingExecutor()
            val settings = MutableStateFlow(
                AgentSettings(
                    wakeWord = "oye agente",
                    wakeWordEnabled = false,
                    continuousConversationEnabled = false,
                    ttsFeedbackEnabled = false
                )
            )

            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibilityGateway(),
                ttsGateway = RecordingTts(),
                settingsFlow = settings
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            engine.emit(
                SpeechEvent.FinalResult(
                    text = "a ver agua sap",
                    alternatives = listOf("abre whatsapp")
                )
            )

            assertEquals(listOf(AgentAction.OpenApp("whatsapp")), executor.executed)
        }

    @Test
    fun `submitTextCommand executes directly and supports repeat last`() = runTest {
        val executor = RecordingExecutor()
        val orchestrator = AgentOrchestrator(
            scope = backgroundScope,
            speechEngine = FakeSpeechEngine(),
            interpreter = RuleBasedSpanishInterpreter(),
            executor = executor,
            accessibilityGateway = FakeAccessibilityGateway(),
            ttsGateway = RecordingTts(),
            settingsFlow = MutableStateFlow(AgentSettings(ttsFeedbackEnabled = false))
        )

        val res1 = orchestrator.submitTextCommand("baja")
        assertTrue(res1.success)

        val res2 = orchestrator.submitTextCommand("repite")
        assertTrue(res2.success)

        assertEquals(
            listOf(
                AgentAction.Scroll(ScrollDirection.DOWN),
                AgentAction.Scroll(ScrollDirection.DOWN)
            ),
            executor.executed
        )
        assertEquals(2, orchestrator.runtime.value.history.size)
    }

    @Test
    fun `updating wake word refreshes WaitingForWakeWord state immediately`() =
        runTest(UnconfinedTestDispatcher()) {
            val settings = MutableStateFlow(AgentSettings(wakeWord = "oye agente", wakeWordEnabled = true))
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = FakeSpeechEngine(),
                interpreter = RuleBasedSpanishInterpreter(),
                executor = RecordingExecutor(),
                accessibilityGateway = FakeAccessibilityGateway(),
                ttsGateway = RecordingTts(),
                settingsFlow = settings
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            advanceUntilIdle()
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)

            settings.value = settings.value.copy(wakeWord = "hola jarvis")
            advanceUntilIdle()
            assertEquals(AgentState.WaitingForWakeWord("hola jarvis"), orchestrator.runtime.value.state)
        }

    @Test
    fun `partial result wake word activates command mode immediately without waiting for silence`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeSpeechEngine()
            val tts = RecordingTts()
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = RecordingExecutor(),
                accessibilityGateway = FakeAccessibilityGateway(),
                ttsGateway = tts,
                settingsFlow = MutableStateFlow(AgentSettings(wakeWord = "oye agente", wakeWordEnabled = true))
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            assertEquals(AgentState.WaitingForWakeWord("oye agente"), orchestrator.runtime.value.state)

            engine.emit(SpeechEvent.PartialResult("oye agente"))
            assertEquals(AgentState.ListeningCommand("", isFollowUpSession = false), orchestrator.runtime.value.state)
            assertEquals(ListeningProfile.ACTIVE_COMMAND, engine.profileHistory.last())
            assertTrue(tts.spoken.contains("Te escucho"))
        }

    @Test
    fun `falls back to screen-aware matching when user speaks a visible element name directly`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeSpeechEngine()
            val executor = RecordingExecutor()
            val snapshot = UiScreenSnapshot(
                packageName = "com.whatsapp",
                nodes = listOf(
                    UiNodeInfo(id = "n_1", text = "Amor", isClickable = true),
                    UiNodeInfo(id = "n_2", text = "Trabajo", isClickable = true)
                )
            )
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibilityGateway(snapshot),
                ttsGateway = RecordingTts(),
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        continuousConversationEnabled = true,
                        guidedConfirmationEnabled = false,
                        ttsFeedbackEnabled = false
                    )
                )
            )

            orchestrator.startVoiceSession(File("/tmp/fake-model"))
            engine.emit(SpeechEvent.FinalResult("el amor"))
            engine.emit(SpeechEvent.FinalResult("amor"))

            assertEquals(
                listOf(
                    AgentAction.SearchInApp("amor", openMatch = true),
                    AgentAction.SearchInApp("amor", openMatch = true)
                ),
                executor.executed
            )
        }
}
