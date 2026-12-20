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
 * Preserves original punctuation (commas for chained commands) and capitalization in the extracted command,
 * and tolerates common Spanish/LATAM phonetic variations (e.g., "oye gente", "hoy agente", "oye ajente").
 */
class WakeWordDetector(
    private val tokenSimilarityThreshold: Double = 0.70,
    private val phraseSimilarityThreshold: Double = 0.76
) {
    fun detect(utterance: String, wakeWord: String): WakeWordMatch {
        val rawTokens = utterance.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val normWake = SpanishTextNormalizer.normalize(wakeWord)
        if (rawTokens.isEmpty() || normWake.isBlank()) return WakeWordMatch.NotMatched

        val normTokens = rawTokens.map { SpanishTextNormalizer.normalize(it) }
        val wTokens = normWake.split(" ").filter { it.isNotBlank() }
        if (normTokens.size < wTokens.size) return WakeWordMatch.NotMatched

        // 1. Token-window fuzzy match (handles leading filler words & minor phonetic typos)
        for (start in 0..(normTokens.size - wTokens.size)) {
            val window = normTokens.subList(start, start + wTokens.size)
            val allTokensMatch = window.indices.all { idx ->
                SpanishTextNormalizer.similarity(window[idx], wTokens[idx]) >= tokenSimilarityThreshold
            }
            val joinedWindow = window.joinToString(" ")
            val phraseMatch = SpanishTextNormalizer.similarity(joinedWindow, normWake) >= phraseSimilarityThreshold

            if (allTokensMatch || phraseMatch) {
                return buildMatch(rawTokens, start + wTokens.size)
            }
        }

        // 2. Tolerate a single inserted filler article like "oye la gente" for "oye agente"
        if (wTokens.size == 2 && normTokens.size >= 3) {
            for (start in 0..(normTokens.size - 3)) {
                val threeWordPhrase = normTokens.subList(start, start + 3).joinToString(" ")
                if (SpanishTextNormalizer.similarity(threeWordPhrase, normWake) >= 0.72) {
                    return buildMatch(rawTokens, start + 3)
                }
            }
        }

        return WakeWordMatch.NotMatched
    }

    private fun buildMatch(rawTokens: List<String>, remainderStartIndex: Int): WakeWordMatch {
        val remainder = rawTokens
            .drop(remainderStartIndex)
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
