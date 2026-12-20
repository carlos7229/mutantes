package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.UiScreenSnapshot

/**
 * Hybrid NLU coordinator:
 * 1. Fast-path deterministic Spanish rule engine (<5ms, zero battery overhead).
 * 2. Optional local on-device LLM fallback for free-form natural language and multi-step UI plans.
 */
class HybridCommandInterpreter(
    private val ruleInterpreter: RuleBasedSpanishInterpreter,
    private val llmInterpreter: LocalLlmInterpreter,
    private val isLlmFallbackEnabled: () -> Boolean
) : CommandInterpreter {

    override suspend fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        ruleInterpreter.interpret(utterance, screenSnapshot)?.let { return it }

        if (isLlmFallbackEnabled() && llmInterpreter.isAvailable) {
            return llmInterpreter.interpret(utterance, screenSnapshot)
        }
        return null
    }
}
