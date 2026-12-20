package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HybridCommandInterpreterTest {

    private class FakeLlmProvider(
        override val isAvailable: Boolean = true,
        private val response: String = ""
    ) : LlmInferenceProvider {
        override val providerName: String = "FakeLocalLLM"
        var callCount: Int = 0

        override suspend fun generate(systemPrompt: String, userPrompt: String): Result<String> {
            callCount++
            return Result.success(response)
        }
    }

    @Test
    fun `fast path rules handle simple command without calling local LLM`() = runTest {
        val llm = FakeLlmProvider(isAvailable = true)
        val hybrid = HybridCommandInterpreter(
            ruleInterpreter = RuleBasedSpanishInterpreter(),
            llmInterpreter = LocalLlmInterpreter(llm),
            isLlmFallbackEnabled = { true }
        )

        val plan = hybrid.interpret("abre ajustes")
        assertNotNull(plan)
        assertEquals(InterpretationSource.RULE_ENGINE, plan?.source)
        assertEquals(0, llm.callCount)
    }

    @Test
    fun `falls back to local LLM and parses multi-step JSON plan inside markdown fence`() = runTest {
        val llmJson = """
            Aquí tienes el plan:
            ```json
            {
              "summary": "Abrir WhatsApp y tocar Nuevo chat",
              "confidence": 0.91,
              "actions": [
                {"type": "open_app", "target": "WhatsApp"},
                {"type": "click", "target": "Nuevo chat"}
              ]
            }
            ```
        """.trimIndent()
        val llm = FakeLlmProvider(isAvailable = true, response = llmJson)
        val hybrid = HybridCommandInterpreter(
            ruleInterpreter = RuleBasedSpanishInterpreter(),
            llmInterpreter = LocalLlmInterpreter(llm),
            isLlmFallbackEnabled = { true }
        )

        val snapshot = UiScreenSnapshot(
            packageName = "com.example.launcher",
            nodes = listOf(UiNodeInfo("n_0", text = "Nuevo chat", isClickable = true))
        )

        val plan = hybrid.interpret("quiero iniciar una conversación nueva en whatsapp", snapshot)
        assertNotNull(plan)
        assertEquals(InterpretationSource.LOCAL_LLM, plan?.source)
        assertEquals(1, llm.callCount)
        assertEquals(
            listOf(
                AgentAction.OpenApp("WhatsApp"),
                AgentAction.ClickElement("Nuevo chat", longClick = false)
            ),
            plan?.actions
        )
    }

    @Test
    fun `skips LLM fallback when disabled by user preference`() = runTest {
        val llm = FakeLlmProvider(isAvailable = true, response = """{"actions":[{"type":"read_screen"}]}""")
        val hybrid = HybridCommandInterpreter(
            ruleInterpreter = RuleBasedSpanishInterpreter(),
            llmInterpreter = LocalLlmInterpreter(llm),
            isLlmFallbackEnabled = { false }
        )

        val plan = hybrid.interpret("quiero saber que dice arriba del todo")
        assertNull(plan)
        assertEquals(0, llm.callCount)
    }
}
