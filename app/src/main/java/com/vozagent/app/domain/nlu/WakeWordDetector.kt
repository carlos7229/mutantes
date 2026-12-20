package com.vozagent.app.domain.nlu

/**
 * Result of checking an incoming ASR utterance against the configured local wake word.
 */
sealed interface WakeWordMatch {
    data object NotMatched : WakeWordMatch
    data object TriggeredOnly : WakeWordMatch
    data class TriggeredWithCommand(val commandText: String) : WakeWordMatch
}

/**
 * Pure Kotlin fuzzy wake-word detector designed to run locally on Vosk partial/final transcripts.
 * Supports multi-word wake phrases (e.g. "oye agente") and inline commands ("oye agente abre camara").
 */
class WakeWordDetector(
    private val similarityThreshold: Double = 0.78
) {
    fun detect(utterance: String, wakeWord: String): WakeWordMatch {
        val normUtterance = SpanishTextNormalizer.normalize(utterance)
        val normWake = SpanishTextNormalizer.normalize(wakeWord)
        if (normUtterance.isBlank() || normWake.isBlank()) return WakeWordMatch.NotMatched

        val uTokens = normUtterance.split(" ").filter { it.isNotBlank() }
        val wTokens = normWake.split(" ").filter { it.isNotBlank() }
        if (uTokens.size < wTokens.size) return WakeWordMatch.NotMatched

        // Sliding window search over tokens to tolerate leading noise ("eh oye agente ...")
        for (start in 0..(uTokens.size - wTokens.size)) {
            val window = uTokens.subList(start, start + wTokens.size)
            val allTokensMatch = window.indices.all { idx ->
                val sim = SpanishTextNormalizer.similarity(window[idx], wTokens[idx])
                sim >= similarityThreshold
            }
            if (allTokensMatch) {
                val remainderTokens = uTokens.drop(start + wTokens.size)
                val remainder = remainderTokens.joinToString(" ").trim()
                return if (remainder.isEmpty()) {
                    WakeWordMatch.TriggeredOnly
                } else {
                    WakeWordMatch.TriggeredWithCommand(remainder)
                }
            }
        }
        return WakeWordMatch.NotMatched
    }
}
