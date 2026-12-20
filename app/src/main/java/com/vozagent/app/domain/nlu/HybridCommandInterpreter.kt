package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.UiScreenSnapshot

/**
 * 3-tier 100% offline Hybrid NLU coordinator:
 * 1. Fast-path deterministic Spanish rule engine (<2ms, zero battery overhead).
 * 2. Bundled offline Spanish Intent ML Classifier (<3ms, trained & packaged inside APK,
 *    with on-device incremental online learning from Adaptive Memory).
 * 3. Optional local on-device LLM fallback (MediaPipe Gemma/Qwen `.task` + LoRA) for
 *    free-form natural language and complex multi-step UI plans.
 */
class HybridCommandInterpreter(
    private val ruleInterpreter: RuleBasedSpanishInterpreter,
    private val llmInterpreter: LocalLlmInterpreter,
    private val isLlmFallbackEnabled: () -> Boolean,
    private val embeddedClassifier: EmbeddedIntentClassifier? = null,
    private val adaptiveMemory: com.vozagent.app.domain.memory.AdaptiveMemoryRepository? = null
) : CommandInterpreter {

    override suspend fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        ruleInterpreter.interpret(utterance, screenSnapshot)?.let { return it }

        embeddedClassifier?.interpret(utterance, screenSnapshot)?.let { return it }

        // Fast <5ms k-NN RAG match against user + seed Adaptive Memory
        val memoryMatch = adaptiveMemory?.findBestMatchingExample(
            utterance = utterance,
            packageName = screenSnapshot?.packageName,
            minScore = 0.80
        )
        if (memoryMatch != null) {
            llmInterpreter.parsePlan(memoryMatch.expectedPlanJson, utterance)?.let { parsed ->
                return parsed.copy(source = com.vozagent.app.domain.model.InterpretationSource.EMBEDDED_ML)
            }
        }

        if (isLlmFallbackEnabled() && llmInterpreter.isAvailable) {
            return llmInterpreter.interpret(utterance, screenSnapshot)
        }
        return null
    }
}
