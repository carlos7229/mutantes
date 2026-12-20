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
 * Pure Kotlin fuzzy wake-word detector designed to run locally on Vosk / Android On-Device transcripts.
 * Preserves original punctuation (commas for chained commands) and capitalization in the extracted command.
 */
class WakeWordDetector(
    private val similarityThreshold: Double = 0.78
) {
    fun detect(utterance: String, wakeWord: String): WakeWordMatch {
        val rawTokens = utterance.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val normWake = SpanishTextNormalizer.normalize(wakeWord)
        if (rawTokens.isEmpty() || normWake.isBlank()) return WakeWordMatch.NotMatched

        val normTokens = rawTokens.map { SpanishTextNormalizer.normalize(it) }
        val wTokens = normWake.split(" ").filter { it.isNotBlank() }
        if (normTokens.size < wTokens.size) return WakeWordMatch.NotMatched

        for (start in 0..(normTokens.size - wTokens.size)) {
            val window = normTokens.subList(start, start + wTokens.size)
            val allTokensMatch = window.indices.all { idx ->
                val sim = SpanishTextNormalizer.similarity(window[idx], wTokens[idx])
                sim >= similarityThreshold
            }
            if (allTokensMatch) {
                val remainder = rawTokens
                    .drop(start + wTokens.size)
                    .joinToString(" ")
                    .trim()
                    .trimStart(',', ';', '.', ':', ' ')
                    .trim()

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
