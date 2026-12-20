package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.DeviceActionExecutor
import com.vozagent.app.domain.executor.TtsGateway
import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.AgentState
import com.vozagent.app.domain.model.DisambiguationOption
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InteractionPrompt
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.SpeechEvent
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class GuidedConversationTest {

    private class FakeEngine : SpeechRecognitionEngine {
        override val engineName = "FakeGuidedSTT"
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

    private class FakeAccessibility : AccessibilityGateway {
        override val isConnected: StateFlow<Boolean> = MutableStateFlow(true)
        override fun captureScreenSnapshot(): UiScreenSnapshot = UiScreenSnapshot("com.whatsapp")
        override fun performGlobalNavigation(action: GlobalNavAction) = ActionExecutionResult(true, "OK")
        override fun clickElementByQuery(query: String, longClick: Boolean) = ActionExecutionResult(true, "OK")
        override fun typeTextInFocusedField(text: String, submit: Boolean) = ActionExecutionResult(true, "OK")
        override suspend fun searchInCurrentApp(query: String, openMatch: Boolean) = ActionExecutionResult(true, "OK")
        override fun performScroll(direction: ScrollDirection) = ActionExecutionResult(true, "OK")
        override fun readScreenSummary() = ActionExecutionResult(true, "En pantalla veo: Amor casa, Amor trabajo.")
    }

    private class NoOpTts : TtsGateway {
        val spoken = mutableListOf<String>()
        override fun speak(message: String) { spoken.add(message) }
        override suspend fun speakAndAwait(message: String) { spoken.add(message) }
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Test
    fun `GuidedDialogParser parses confirmation, edit, disambiguation, and not-found replies`() {
        assertEquals(ConfirmationReply.Confirm, GuidedDialogParser.parseConfirmationReply("sí envíalo"))
        assertEquals(ConfirmationReply.Cancel, GuidedDialogParser.parseConfirmationReply("cancelar"))
        assertEquals(
            ConfirmationReply.EditMessage("Ya voy saliendo"),
            GuidedDialogParser.parseConfirmationReply("no, mejor escribe Ya voy saliendo")
        )

        val options = listOf(
            DisambiguationOption(0, "Amor ❤️"),
            DisambiguationOption(1, "Amor trabajo")
        )
        assertEquals(
            DisambiguationReply.Selected(options[0]),
            GuidedDialogParser.parseDisambiguationReply("el primero", options)
        )
        assertEquals(
            DisambiguationReply.Selected(options[1]),
            GuidedDialogParser.parseDisambiguationReply("el de trabajo", options)
        )
        assertEquals(
            NotFoundRecoveryReply.RetryWithQuery("mi vida"),
            GuidedDialogParser.parseNotFoundRecoveryReply("intenta con mi vida")
        )
        assertEquals(
            NotFoundRecoveryReply.ReadScreen,
            GuidedDialogParser.parseNotFoundRecoveryReply("lee la pantalla")
        )
    }

    @Test
    fun `guides user through two matching chats, message edit, and final send confirmation`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val tts = NoOpTts()
            val executed = mutableListOf<AgentAction>()

            val executor = object : DeviceActionExecutor {
                override suspend fun execute(action: AgentAction): ActionExecutionResult {
                    executed.add(action)
                    return when (action) {
                        is AgentAction.SearchInApp -> ActionExecutionResult(
                            success = false,
                            spokenFeedback = "Encontré 2 opciones para amor: 1, Amor ❤️; 2, Amor trabajo. ¿A cuál quieres entrar?",
                            interactionPrompt = InteractionPrompt.DisambiguateOptions(
                                query = "amor",
                                options = listOf(
                                    DisambiguationOption(0, "Amor ❤️"),
                                    DisambiguationOption(1, "Amor trabajo")
                                )
                            )
                        )

                        is AgentAction.SelectDisambiguatedOption ->
                            ActionExecutionResult(true, "Abrí Amor trabajo.")

                        else -> ActionExecutionResult(true, "OK")
                    }
                }
            }

            val settings = MutableStateFlow(
                AgentSettings(
                    wakeWord = "oye agente",
                    wakeWordEnabled = true,
                    guidedConfirmationEnabled = true,
                    continuousConversationEnabled = true,
                    ttsFeedbackEnabled = true
                )
            )

            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibility(),
                ttsGateway = tts,
                settingsFlow = settings
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))

            // 1. User gives full chained command; 2 chats match "amor" -> agent pauses and asks!
            engine.emit(
                SpeechEvent.FinalResult(
                    "oye agente abre WhatsApp, busca el chat amor, escribe hola y envíalo"
                )
            )
            advanceTimeBy(500L)
            runCurrent()
            val disambState = orchestrator.runtime.value.state
            assertTrue("Expected WaitingForUserResponse for disambiguation, was $disambState", disambState is AgentState.WaitingForUserResponse)
            assertTrue((disambState as AgentState.WaitingForUserResponse).quickReplies.contains("2. Amor trabajo"))

            // 2. User picks option #2 -> agent opens Amor trabajo, types "hola", then PAUSES to confirm send!
            engine.emit(SpeechEvent.FinalResult("el segundo"))
            advanceTimeBy(500L)
            runCurrent()
            val confirmState = orchestrator.runtime.value.state
            assertTrue("Expected WaitingForUserResponse for send confirmation, was $confirmState", confirmState is AgentState.WaitingForUserResponse)
            assertTrue(executed.contains(AgentAction.SelectDisambiguatedOption("amor", 1)))
            assertTrue(executed.contains(AgentAction.TypeText("hola", submit = false)))
            // Must NOT have clicked enviar yet!
            assertTrue(executed.none { it is AgentAction.ClickElement && it.query == "enviar" })

            // 3. User asks to edit the message before sending
            engine.emit(SpeechEvent.FinalResult("cambia por Hola mi vida ya voy llegando"))
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(orchestrator.runtime.value.state is AgentState.WaitingForUserResponse)
            assertTrue(executed.contains(AgentAction.TypeText("Hola mi vida ya voy llegando", submit = false, confirmed = true)))

            // 4. User confirms send -> now agent clicks enviar!
            engine.emit(SpeechEvent.FinalResult("sí envíalo"))
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(executed.contains(AgentAction.ClickElement("enviar", longClick = false, confirmed = true)))
        }

    @Test
    fun `guides user to retry with another name when chat is not found and resumes workflow`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = FakeEngine()
            val executed = mutableListOf<AgentAction>()

            val executor = object : DeviceActionExecutor {
                override suspend fun execute(action: AgentAction): ActionExecutionResult {
                    executed.add(action)
                    return when {
                        action is AgentAction.SearchInApp && action.query == "amor" -> ActionExecutionResult(
                            success = false,
                            spokenFeedback = "No encontré ningún resultado para \"amor\".",
                            interactionPrompt = InteractionPrompt.NotFoundRecovery(
                                query = "amor",
                                visibleSuggestions = listOf("Mi vida", "Mamá")
                            )
                        )

                        else -> ActionExecutionResult(true, "Abrí ${if (action is AgentAction.SearchInApp) action.query else "OK"}")
                    }
                }
            }

            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = RuleBasedSpanishInterpreter(),
                executor = executor,
                accessibilityGateway = FakeAccessibility(),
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
            engine.emit(SpeechEvent.FinalResult("busca el chat amor y escribe hola"))
            advanceTimeBy(500L)
            runCurrent()

            // Agent should ask user what to do instead of aborting
            assertTrue(orchestrator.runtime.value.state is AgentState.WaitingForUserResponse)

            // User suggests another contact name -> agent retries and types "hola"!
            engine.emit(SpeechEvent.FinalResult("intenta con mi vida"))
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(executed.contains(AgentAction.SearchInApp("mi vida", openMatch = true)))
            assertTrue(executed.contains(AgentAction.TypeText("hola", submit = false)))
        }
}
