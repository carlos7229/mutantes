package com.vozagent.app.domain.memory

import com.vozagent.app.domain.nlu.LocalLlmInterpreter
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class LearnedAlias(
    val spokenPhrase: String,
    val targetLabel: String,
    val packageName: String? = null,
    val createdAtMs: Long = 0L
)

@Serializable
data class LearnedRoutine(
    val triggerPhrase: String,
    val targetCommand: String,
    val packageName: String? = null,
    val createdAtMs: Long = 0L
)

@Serializable
enum class TrainingExampleSource {
    SEED_INITIAL,
    VOICE_TEACH,
    USER_CORRECTION,
    DISAMBIGUATION_CHOICE,
    SUCCESSFUL_EXECUTION
}

/**
 * Privacy-filtered local training sample (never recorded from Financial Shield apps or password fields).
 * Used both for instant on-device Few-Shot RAG injection into the local LLM and for `.jsonl` export
 * to fine-tune custom Gemma/Qwen LoRA adapters for free.
 */
@Serializable
data class TrainingExample(
    val id: String,
    val timestampMs: Long,
    val packageName: String?,
    val appDisplayName: String,
    val visibleNodes: List<String>,
    val userUtterance: String,
    val expectedSummary: String,
    val expectedPlanJson: String,
    val source: TrainingExampleSource
)

@Serializable
data class AdaptiveMemorySnapshot(
    val aliases: List<LearnedAlias> = emptyList(),
    val routines: List<LearnedRoutine> = emptyList(),
    val trainingExamples: List<TrainingExample> = emptyList()
)

interface AdaptiveMemoryRepository {
    val snapshot: StateFlow<AdaptiveMemorySnapshot>

    suspend fun learnAlias(spokenPhrase: String, targetLabel: String, packageName: String? = null)
    suspend fun learnRoutine(triggerPhrase: String, targetCommand: String, packageName: String? = null)
    suspend fun recordTrainingExample(example: TrainingExample)
    suspend fun deleteAlias(spokenPhrase: String)
    suspend fun deleteRoutine(triggerPhrase: String)
    suspend fun clearTrainingExamples()

    /** Rewrites user utterances by replacing learned personal aliases (e.g., "amor corona" -> "Amorcito"). */
    fun applyAliases(utterance: String, packageName: String?): String =
        AdaptiveMemoryEngine.applyAliases(snapshot.value.aliases, utterance, packageName)

    /** Finds a personal voice routine matching [utterance] (e.g., "noticias" -> "busca noticias en google"). */
    fun findMatchingRoutine(utterance: String, packageName: String?): LearnedRoutine? =
        AdaptiveMemoryEngine.findMatchingRoutine(snapshot.value.routines, utterance, packageName)

    /** Local Personal RAG: retrieves the most relevant real user examples for local LLM few-shot prompting. */
    fun retrieveFewShotExamples(utterance: String, packageName: String?, maxResults: Int = 4): List<TrainingExample> =
        AdaptiveMemoryEngine.retrieveFewShotExamples(snapshot.value.trainingExamples, utterance, packageName, maxResults)

    /** Fast <5ms k-NN RAG match against user + seed memory for instant zero-LLM generalization. */
    fun findBestMatchingExample(utterance: String, packageName: String?, minScore: Double = 0.78): TrainingExample? =
        AdaptiveMemoryEngine.findBestMatchingExample(snapshot.value.trainingExamples, utterance, packageName, minScore)

    /** Exports collected examples as Chat/SFT JSONL compatible with Unsloth / Gemma / Qwen LoRA fine-tuning. */
    fun exportTrainingDatasetJsonl(): String =
        AdaptiveMemoryEngine.exportTrainingDatasetJsonl(snapshot.value.trainingExamples)
}

/**
 * Pure-Kotlin retrieval, alias expansion, and LoRA JSONL dataset formatting engine.
 */
object AdaptiveMemoryEngine {

    fun applyAliases(
        aliases: List<LearnedAlias>,
        utterance: String,
        packageName: String?
    ): String {
        if (aliases.isEmpty() || utterance.isBlank()) return utterance
        val normUtterance = SpanishTextNormalizer.normalize(utterance)
        // Prefer package-specific aliases first, then longer spoken phrases
        val ordered = aliases.sortedWith(
            compareByDescending<LearnedAlias> { it.packageName != null && it.packageName == packageName }
                .thenByDescending { it.spokenPhrase.length }
        )

        var current = utterance
        var currentNorm = normUtterance
        for (alias in ordered) {
            if (alias.packageName != null && packageName != null && alias.packageName != packageName) {
                continue
            }
            val normSpoken = SpanishTextNormalizer.normalize(alias.spokenPhrase)
            if (normSpoken.length < 2) continue

            if (currentNorm == normSpoken) {
                return alias.targetLabel
            }
            val regex = Regex("""(?i)\b${Regex.escape(normSpoken)}\b""")
            if (regex.containsMatchIn(currentNorm)) {
                current = regex.replace(currentNorm, Regex.escapeReplacement(alias.targetLabel))
                currentNorm = SpanishTextNormalizer.normalize(current)
            }
        }
        return current
    }

    fun findMatchingRoutine(
        routines: List<LearnedRoutine>,
        utterance: String,
        packageName: String?
    ): LearnedRoutine? {
        if (routines.isEmpty()) return null
        val norm = SpanishTextNormalizer.normalize(utterance)
        if (norm.isBlank()) return null

        return routines
            .filter { it.packageName == null || packageName == null || it.packageName == packageName }
            .map { routine ->
                val normTrigger = SpanishTextNormalizer.normalize(routine.triggerPhrase)
                val score = when {
                    norm == normTrigger -> 1.0
                    SpanishTextNormalizer.similarity(norm, normTrigger) >= 0.86 ->
                        SpanishTextNormalizer.similarity(norm, normTrigger)
                    else -> 0.0
                }
                routine to score
            }
            .filter { it.second >= 0.86 }
            .maxByOrNull { it.second }
            ?.first
    }

    fun retrieveFewShotExamples(
        examples: List<TrainingExample>,
        utterance: String,
        packageName: String?,
        maxResults: Int = 4
    ): List<TrainingExample> {
        if (examples.isEmpty()) return emptyList()
        val normQuery = SpanishTextNormalizer.normalize(utterance)
        val queryTokens = normQuery.split(" ").filter { it.length >= 2 }.toSet()

        return examples
            .map { ex ->
                var score = 0.0
                if (packageName != null && ex.packageName == packageName) score += 0.40
                if (ex.source == TrainingExampleSource.USER_CORRECTION || ex.source == TrainingExampleSource.VOICE_TEACH) {
                    score += 0.35
                } else if (ex.source == TrainingExampleSource.DISAMBIGUATION_CHOICE) {
                    score += 0.25
                }
                val exNorm = SpanishTextNormalizer.normalize(ex.userUtterance)
                val exTokens = exNorm.split(" ").filter { it.length >= 2 }.toSet()
                val overlap = if (queryTokens.isEmpty() || exTokens.isEmpty()) {
                    0.0
                } else {
                    queryTokens.intersect(exTokens).size.toDouble() /
                        maxOf(queryTokens.size, exTokens.size).toDouble()
                }
                score += overlap * 0.65
                score += SpanishTextNormalizer.similarity(normQuery, exNorm) * 0.25
                ex to score
            }
            .sortedByDescending { it.second }
            .take(maxResults)
            .map { it.first }
    }

    fun findBestMatchingExample(
        examples: List<TrainingExample>,
        utterance: String,
        packageName: String?,
        minScore: Double = 0.78
    ): TrainingExample? {
        if (examples.isEmpty()) return null
        val normQuery = SpanishTextNormalizer.normalize(utterance)
        val queryTokens = normQuery.split(" ").filter { it.length >= 2 }.toSet()
        if (normQuery.isBlank()) return null

        return examples
            .map { ex ->
                val exNorm = SpanishTextNormalizer.normalize(ex.userUtterance)
                val exTokens = exNorm.split(" ").filter { it.length >= 2 }.toSet()
                val overlap = if (queryTokens.isEmpty() || exTokens.isEmpty()) {
                    0.0
                } else {
                    queryTokens.intersect(exTokens).size.toDouble() /
                        maxOf(queryTokens.size, exTokens.size).toDouble()
                }
                val sim = SpanishTextNormalizer.similarity(normQuery, exNorm)
                var score = maxOf(sim, overlap * 0.65 + sim * 0.35)
                if (packageName != null && ex.packageName == packageName) score += 0.08
                if (ex.source == TrainingExampleSource.USER_CORRECTION || ex.source == TrainingExampleSource.VOICE_TEACH) {
                    score += 0.06
                }
                ex to score
            }
            .filter { it.second >= minScore }
            .maxByOrNull { it.second }
            ?.first
    }

    fun exportTrainingDatasetJsonl(examples: List<TrainingExample>): String =
        examples.joinToString("\n") { ex ->
            val userContent = buildString {
                appendLine("Comando del usuario: \"${ex.userUtterance}\"")
                appendLine("App activa: ${ex.appDisplayName} (${ex.packageName ?: "desconocida"})")
                if (ex.visibleNodes.isNotEmpty()) {
                    appendLine("Elementos visibles: ${ex.visibleNodes.take(15).joinToString(" | ")}")
                }
            }.trim()

            buildJsonObject {
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", LocalLlmInterpreter.SYSTEM_PROMPT)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", userContent)
                    })
                    add(buildJsonObject {
                        put("role", "assistant")
                        put("content", ex.expectedPlanJson)
                    })
                })
                put("source", ex.source.name)
                put("timestamp_ms", ex.timestampMs)
            }.toString()
        }
}

/**
 * In-memory implementation for fast JVM unit tests.
 */
class InMemoryAdaptiveMemoryRepository(
    initial: AdaptiveMemorySnapshot = AdaptiveMemorySnapshot()
) : AdaptiveMemoryRepository {
    private val _snapshot = MutableStateFlow(initial)
    override val snapshot: StateFlow<AdaptiveMemorySnapshot> = _snapshot.asStateFlow()

    override suspend fun learnAlias(spokenPhrase: String, targetLabel: String, packageName: String?) {
        val normSpoken = SpanishTextNormalizer.normalize(spokenPhrase)
        if (normSpoken.isBlank() || targetLabel.isBlank()) return
        val updated = _snapshot.value.aliases
            .filterNot { SpanishTextNormalizer.normalize(it.spokenPhrase) == normSpoken && it.packageName == packageName } +
            LearnedAlias(spokenPhrase.trim(), targetLabel.trim(), packageName, System.currentTimeMillis())
        _snapshot.value = _snapshot.value.copy(aliases = updated)
    }

    override suspend fun learnRoutine(triggerPhrase: String, targetCommand: String, packageName: String?) {
        val normTrigger = SpanishTextNormalizer.normalize(triggerPhrase)
        if (normTrigger.isBlank() || targetCommand.isBlank()) return
        val updated = _snapshot.value.routines
            .filterNot { SpanishTextNormalizer.normalize(it.triggerPhrase) == normTrigger && it.packageName == packageName } +
            LearnedRoutine(triggerPhrase.trim(), targetCommand.trim(), packageName, System.currentTimeMillis())
        _snapshot.value = _snapshot.value.copy(routines = updated)
    }

    override suspend fun recordTrainingExample(example: TrainingExample) {
        val existing = _snapshot.value.trainingExamples
            .filterNot {
                SpanishTextNormalizer.normalize(it.userUtterance) == SpanishTextNormalizer.normalize(example.userUtterance) &&
                    it.packageName == example.packageName
            }
        _snapshot.value = _snapshot.value.copy(trainingExamples = (listOf(example) + existing).take(500))
    }

    override suspend fun deleteAlias(spokenPhrase: String) {
        val norm = SpanishTextNormalizer.normalize(spokenPhrase)
        _snapshot.value = _snapshot.value.copy(
            aliases = _snapshot.value.aliases.filterNot { SpanishTextNormalizer.normalize(it.spokenPhrase) == norm }
        )
    }

    override suspend fun deleteRoutine(triggerPhrase: String) {
        val norm = SpanishTextNormalizer.normalize(triggerPhrase)
        _snapshot.value = _snapshot.value.copy(
            routines = _snapshot.value.routines.filterNot { SpanishTextNormalizer.normalize(it.triggerPhrase) == norm }
        )
    }

    override suspend fun clearTrainingExamples() {
        _snapshot.value = _snapshot.value.copy(trainingExamples = emptyList())
    }
}
