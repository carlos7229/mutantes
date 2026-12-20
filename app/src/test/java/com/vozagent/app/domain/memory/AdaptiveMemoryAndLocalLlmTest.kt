package com.vozagent.app.domain.memory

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
import com.vozagent.app.domain.nlu.HybridCommandInterpreter
import com.vozagent.app.domain.nlu.LlmInferenceProvider
import com.vozagent.app.domain.nlu.LocalLlmInterpreter
import com.vozagent.app.domain.nlu.RuleBasedSpanishInterpreter
import com.vozagent.app.domain.orchestrator.AgentOrchestrator
import com.vozagent.app.domain.orchestrator.ScreenAppCategory
import com.vozagent.app.domain.orchestrator.ScreenContextAnalyzer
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AdaptiveMemoryAndLocalLlmTest {

    private class FakeEngine : SpeechRecognitionEngine {
        override val engineName = "FakeSTT"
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

    private class FakeAccessibility(var snap: UiScreenSnapshot) : AccessibilityGateway {
        override val isConnected: StateFlow<Boolean> = MutableStateFlow(true)
        override fun currentPackageName(): String? = snap.packageName
        override fun captureScreenSnapshot(): UiScreenSnapshot = snap
        override fun performGlobalNavigation(action: GlobalNavAction) = ActionExecutionResult(true, "OK")
        override fun clickElementByQuery(query: String, longClick: Boolean) = ActionExecutionResult(true, "OK")
        override fun typeTextInFocusedField(text: String, submit: Boolean) = ActionExecutionResult(true, "OK")
        override suspend fun searchInCurrentApp(query: String, openMatch: Boolean) = ActionExecutionResult(true, "OK")
        override fun performScroll(direction: ScrollDirection) = ActionExecutionResult(true, "OK")
        override fun readScreenSummary() = ActionExecutionResult(true, "Pantalla")
    }

    private class RecordingExecutor : DeviceActionExecutor {
        val executed = mutableListOf<AgentAction>()
        override suspend fun execute(action: AgentAction): ActionExecutionResult {
            executed.add(action)
            return ActionExecutionResult(true, "Ejecutado")
        }
    }

    private class NoOpTts : TtsGateway {
        override fun speak(message: String) = Unit
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Test
    fun `matches spoken emoji names like amor corona corona against Estado de Amor with crown emojis`() {
        val nodes = listOf(
            UiNodeInfo(id = "1", text = "Estado de Amor 👑👑", isClickable = true),
            UiNodeInfo(id = "2", text = "Trabajo", isClickable = true)
        )
        val best = UiNodeMatcher.findBestMatch(nodes, "amor corona corona", minimumScore = 0.60)
        assertNotNull("Expected match for spoken emoji query", best)
        assertEquals("Estado de Amor 👑👑", best!!.node.text)
    }

    @Test
    fun `busca del amor corona corona en whatsapp opens WhatsApp and never goes to Google`() = runTest {
        val interpreter = RuleBasedSpanishInterpreter()
        val plan = interpreter.interpret("busca del amor corona corona en whatsapp")
        assertNotNull(plan)
        assertEquals(AgentAction.OpenApp("whatsapp"), plan!!.actions[0])
        assertEquals(AgentAction.SearchInApp("amor corona corona", openMatch = true), plan.actions[2])
    }

    @Test
    fun `bare busca X searches inside WhatsApp or YouTube instead of kicking out to Google`() = runTest {
        val interpreter = RuleBasedSpanishInterpreter()
        val waSnap = UiScreenSnapshot(packageName = "com.whatsapp")
        val waPlan = interpreter.interpret("busca dicha amor corona corona", waSnap)
        assertEquals(
            listOf(AgentAction.SearchInApp("amor corona corona", openMatch = true)),
            waPlan?.actions
        )

        val ytSnap = UiScreenSnapshot(packageName = "com.google.android.youtube")
        val ytPlan = interpreter.interpret("busca salsa romantica", ytSnap)
        assertEquals(
            listOf(AgentAction.SearchInApp("salsa romantica", openMatch = true)),
            ytPlan?.actions
        )
    }

    @Test
    fun `recognizes ColorOS Flowerfree launcher as home screen`() {
        val ctx = ScreenContextAnalyzer.analyze(UiScreenSnapshot(packageName = "com.oplus.flowerfree"))
        assertEquals(ScreenAppCategory.LAUNCHER, ctx.category)
        assertEquals("la pantalla de inicio", ctx.appDisplayName)
    }

    @Test
    fun `voice teaching learns personal aliases and routines and exports valid LoRA JSONL`() =
        runTest(UnconfinedTestDispatcher()) {
            val memory = InMemoryAdaptiveMemoryRepository()
            val engine = FakeEngine()
            val executor = RecordingExecutor()
            val accessibility = FakeAccessibility(
                UiScreenSnapshot(
                    packageName = "com.whatsapp",
                    nodes = listOf(UiNodeInfo(id = "c1", text = "Amorcito", isClickable = true))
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
                        guidedConfirmationEnabled = false,
                        ttsFeedbackEnabled = false
                    )
                ),
                adaptiveMemory = memory
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))

            // 1. Teach an alias by voice
            engine.emit(SpeechEvent.FinalResult("recuerda que amor corona es Amorcito"))
            advanceTimeBy(300L)
            runCurrent()
            assertEquals(1, memory.snapshot.value.aliases.size)

            // 2. Use the learned alias naturally -> automatically rewrites to amorcito!
            engine.emit(SpeechEvent.FinalResult("busca el chat amor corona"))
            advanceTimeBy(300L)
            runCurrent()
            assertTrue(executor.executed.contains(AgentAction.SearchInApp("amorcito", openMatch = true)))

            // 3. Teach a custom routine via teachCorrection (simulating HistoryCard button)
            val feedback = orchestrator.teachCorrection("noticias de hoy", "google y busca noticias de colombia")
            assertTrue(feedback.contains("Aprendido"))
            assertEquals(1, memory.snapshot.value.routines.size)

            // 4. Saying the trigger runs the taught command!
            engine.emit(SpeechEvent.FinalResult("noticias de hoy"))
            advanceTimeBy(300L)
            runCurrent()
            assertTrue(executor.executed.contains(AgentAction.WebSearch("noticias de colombia")))

            // 5. Export JSONL dataset for free LoRA fine-tuning
            val jsonl = memory.exportTrainingDatasetJsonl()
            assertTrue(jsonl.contains("\"messages\""))
            assertTrue(jsonl.contains("noticias de hoy"))
        }

    @Test
    fun `local LLM interpreter injects personal few-shot examples and handles AskUser action`() =
        runTest(UnconfinedTestDispatcher()) {
            val memory = InMemoryAdaptiveMemoryRepository()
            memory.recordTrainingExample(
                TrainingExample(
                    id = "ex1",
                    timestampMs = 1L,
                    packageName = "com.spotify.music",
                    appDisplayName = "Spotify",
                    visibleNodes = listOf("Buscar", "Tu biblioteca"),
                    userUtterance = "pon mi playlist favorita",
                    expectedSummary = "Buscar playlist",
                    expectedPlanJson = """{"summary":"Buscar playlist","confidence":0.95,"actions":[{"type":"search_in_app","target":"favoritas"}]}""",
                    source = TrainingExampleSource.USER_CORRECTION
                )
            )

            var capturedPrompt = ""
            val fakeLocalLlm = object : LlmInferenceProvider {
                override val providerName = "FakeMediaPipeGemma"
                override val isAvailable = true
                override suspend fun generate(systemPrompt: String, userPrompt: String): Result<String> {
                    capturedPrompt = userPrompt
                    return Result.success(
                        """{"summary":"Preguntar género musical","confidence":0.9,"actions":[{"type":"ask_user","question":"Estoy en Spotify. ¿Prefieres salsa, rock o tu playlist favoritas?","options":["Salsa","Favoritas","Cancelar"]}]}"""
                    )
                }
            }

            val llmInterpreter = LocalLlmInterpreter(
                provider = fakeLocalLlm,
                adaptiveMemory = memory,
                recentConversationProvider = { listOf("Usuario: abre spotify") }
            )
            val hybrid = HybridCommandInterpreter(
                ruleInterpreter = RuleBasedSpanishInterpreter(),
                llmInterpreter = llmInterpreter,
                isLlmFallbackEnabled = { true }
            )

            val engine = FakeEngine()
            val orchestrator = AgentOrchestrator(
                scope = backgroundScope,
                speechEngine = engine,
                interpreter = hybrid,
                executor = RecordingExecutor(),
                accessibilityGateway = FakeAccessibility(
                    UiScreenSnapshot(
                        packageName = "com.spotify.music",
                        nodes = listOf(UiNodeInfo(id = "s1", text = "Buscar", isClickable = true))
                    )
                ),
                ttsGateway = NoOpTts(),
                settingsFlow = MutableStateFlow(
                    AgentSettings(
                        wakeWordEnabled = false,
                        guidedConfirmationEnabled = true,
                        localLlmFallbackEnabled = true,
                        ttsFeedbackEnabled = false
                    )
                ),
                adaptiveMemory = memory
            )

            orchestrator.startVoiceSession(File("/tmp/fake"))
            engine.emit(SpeechEvent.FinalResult("quiero escuchar algo bueno para entrenar"))
            advanceTimeBy(300L)
            runCurrent()

            // Verify Few-Shot RAG + Conversation history were injected into local LLM prompt
            assertTrue("Prompt should include learned example", capturedPrompt.contains("pon mi playlist favorita"))
            assertTrue("Prompt should include recent conversation", capturedPrompt.contains("abre spotify"))

            // Verify AskUser transitioned orchestrator into interactive WaitingForUserResponse
            val state = orchestrator.runtime.value.state
            assertTrue("Expected WaitingForUserResponse, got $state", state is AgentState.WaitingForUserResponse)
            val waiting = state as AgentState.WaitingForUserResponse
            assertTrue(waiting.prompt.contains("Spotify"))
            assertEquals(listOf("Salsa", "Favoritas", "Cancelar"), waiting.quickReplies)
        }
}
