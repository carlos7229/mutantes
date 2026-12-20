package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.executor.TtsGateway
import com.vozagent.app.domain.executor.UiNodeMatcher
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenContextCriticalTest {

    private class FakeEngine : SpeechRecognitionEngine {
        override val engineName = "FakeCriticalSTT"
        override val isModelLoaded = MutableStateFlow(true)
        override val isListening = MutableStateFlow(false)
        private val _events = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 16)
        override val events: Flow<SpeechEvent> = _events

        override suspend fun loadModel(modelDirectory: File) = Result.success(Unit)
        override suspend fun startListening() = Result.success(Unit).also { isListening.value = true }
        override suspend fun stopListening() { isListening.value = false }
        override fun release() = Unit
        suspend fun emit(event: SpeechEvent) = _events.emit(event)
    }

    private class ConfigurableAccessibility(
        var snapshot: UiScreenSnapshot
    ) : AccessibilityGateway {
        override val isConnected: StateFlow<Boolean> = MutableStateFlow(true)
        override fun captureScreenSnapshot(): UiScreenSnapshot = snapshot
        override fun performGlobalNavigation(action: GlobalNavAction) = ActionExecutionResult(true, "OK")
        override fun clickElementByQuery(query: String, longClick: Boolean) = ActionExecutionResult(true, "OK")
        override fun typeTextInFocusedField(text: String, submit: Boolean) = ActionExecutionResult(true, "OK")
        override suspend fun searchInCurrentApp(query: String, openMatch: Boolean) = ActionExecutionResult(true, "OK")
        override fun performScroll(direction: ScrollDirection) = ActionExecutionResult(true, "OK")
        override fun readScreenSummary() = ActionExecutionResult(true, "En pantalla veo: Noticias, Buscar.")
    }

    private class RecordingExecutor : DeviceActionExecutor {
        val executed = mutableListOf<AgentAction>()
        override suspend fun execute(action: AgentAction): ActionExecutionResult {
            executed.add(action)
            return when (action) {
                is AgentAction.WebSearch -> ActionExecutionResult(true, "Buscando «${action.query}» en Google.")
                is AgentAction.OpenApp -> ActionExecutionResult(true, "Abrí ${action.appQuery}.")
                else -> ActionExecutionResult(true, "OK")
            }
        }
    }

    private class NoOpTts : TtsGateway {
        val spoken = mutableListOf<String>()
        override fun speak(message: String) { spoken.add(message) }
        override suspend fun speakAndAwait(message: String) { spoken.add(message) }
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Test
    fun `UiNodeMatcher does not false-match long multi-word sentences against single-word labels`() {
        val nodes = listOf(
            UiNodeInfo(id = "n1", text = "Google", isClickable = true),
            UiNodeInfo(id = "n2", text = "WhatsApp", isClickable = true)
        )
        assertNull(
            UiNodeMatcher.findBestMatch(
                nodes = nodes,
                rawQuery = "entonces google y busca noticias de manana",
                minimumScore = 0.72
            )
        )
        assertNull(
            UiNodeMatcher.findBestMatch(
                nodes = nodes,
                rawQuery = "no abriste whatsapp",
                minimumScore = 0.72
            )
        )
    }

    @Test
    fun `never self-clicks VozAgent UI and critically asks to open WhatsApp on complaint`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val executor = RecordingExecutor()
            val accessibility = ConfigurableAccessibility(
                UiScreenSnapshot(
                    packageName = "com.vozagent.app",
                    nodes = listOf(
                        UiNodeInfo(id = "h1", text = "no abriste whatsapp", isClickable = true),
                        UiNodeInfo(id = "h2", text = "abre whatsapp", isClickable = true)
                    )
                )
            )
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = accessibility,
                ttsGateway = NoOpTts(),
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        guidedConfirmationEnabled = true,
                        ttsFeedbackEnabled = false
                    )
                )
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))
            engine.emit(SpeechEvent.FinalResult("no abriste whatsapp"))
            advanceTimeBy(400L)
            runCurrent()

            // Must NOT have clicked VozAgent's own UI!
            assertTrue("Expected no blind execution, got ${executor.executed}", executor.executed.isEmpty())
            val state = orchestrator.runtime.value.state
            assertTrue("Expected WaitingForUserResponse, was $state", state is AgentState.WaitingForUserResponse)
            val prompt = (state as AgentState.WaitingForUserResponse).prompt
            assertTrue("Prompt should mention VozAgent and WhatsApp: $prompt", prompt.contains("VozAgent") && prompt.contains("WhatsApp"))

            // Confirming executes OpenApp("whatsapp")
            engine.emit(SpeechEvent.FinalResult("sí"))
            advanceTimeBy(400L)
            runCurrent()
            assertEquals(listOf(AgentAction.OpenApp("whatsapp")), executor.executed)
        }

    @Test
    fun `web search in Chrome never asks about sending a message`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val executor = RecordingExecutor()
            val tts = NoOpTts()
            val accessibility = ConfigurableAccessibility(
                UiScreenSnapshot(
                    packageName = "com.android.chrome",
                    nodes = listOf(
                        UiNodeInfo(id = "u1", text = "Buscar o escribir dirección web", isEditable = true),
                        UiNodeInfo(id = "r1", text = "Noticias de mañana", isClickable = true)
                    )
                )
            )
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = accessibility,
                ttsGateway = tts,
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        guidedConfirmationEnabled = true,
                        ttsFeedbackEnabled = true
                    )
                )
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))
            engine.emit(SpeechEvent.FinalResult("entonces google y busca noticias de mañana"))
            advanceTimeBy(400L)
            runCurrent()

            assertEquals(listOf(AgentAction.WebSearch("noticias de mañana")), executor.executed)
            val lastSpoken = tts.spoken.lastOrNull().orEmpty().lowercase()
            assertFalse("Should NEVER ask about sending a message in Chrome: $lastSpoken", lastSpoken.contains("mensaje"))
            assertTrue("Should ask about search results or scrolling: $lastSpoken", lastSpoken.contains("resultado") || lastSpoken.contains("pantalla"))
        }

    @Test
    fun `critically challenges send-message command when inside Chrome without a chat composer`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val executor = RecordingExecutor()
            val accessibility = ConfigurableAccessibility(
                UiScreenSnapshot(
                    packageName = "com.android.chrome",
                    nodes = listOf(
                        UiNodeInfo(id = "u1", text = "Buscar en Google", isEditable = true),
                        UiNodeInfo(id = "r1", text = "Noticias de hoy", isClickable = true)
                    )
                )
            )
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = accessibility,
                ttsGateway = NoOpTts(),
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        guidedConfirmationEnabled = true,
                        ttsFeedbackEnabled = false
                    )
                )
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))
            engine.emit(SpeechEvent.FinalResult("enviar mensaje"))
            advanceTimeBy(400L)
            runCurrent()

            assertTrue("Must not click enviar inside Chrome", executor.executed.isEmpty())
            val state = orchestrator.runtime.value.state
            assertTrue(state is AgentState.WaitingForUserResponse)
            val prompt = (state as AgentState.WaitingForUserResponse).prompt
            assertTrue("Should note Chrome has no send/chat: $prompt", prompt.contains("Chrome") && prompt.contains("WhatsApp"))
        }

    @Test
    fun `critically asks before acting on incomplete messaging request across apps`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val executor = RecordingExecutor()
            val accessibility = ConfigurableAccessibility(
                UiScreenSnapshot(
                    packageName = "com.vozagent.app",
                    nodes = listOf(UiNodeInfo(id = "v1", text = "VozAgent", isClickable = false))
                )
            )
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = accessibility,
                ttsGateway = NoOpTts(),
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        guidedConfirmationEnabled = true,
                        ttsFeedbackEnabled = false
                    )
                )
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))
            engine.emit(SpeechEvent.FinalResult("whatsapp y amor envíale un mensaje"))
            advanceTimeBy(400L)
            runCurrent()

            assertTrue("Should ask critically before executing incomplete request", executor.executed.isEmpty())
            val state = orchestrator.runtime.value.state as AgentState.WaitingForUserResponse
            assertTrue(state.prompt.contains("amor", ignoreCase = true) && state.prompt.contains("WhatsApp"))

            engine.emit(SpeechEvent.FinalResult("sí, abrir chat"))
            advanceTimeBy(2500L)
            runCurrent()
            assertTrue(executor.executed.contains(AgentAction.OpenApp("whatsapp")))
            assertTrue(executor.executed.contains(AgentAction.SearchInApp("amor", openMatch = true)))
        }
}
