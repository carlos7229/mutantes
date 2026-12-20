package com.vozagent.app.domain.nlu

import java.text.Normalizer
import java.util.Locale

/**
 * Fast, deterministic Spanish text normalization & similarity utilities.
 * Keeps recognition resilient against ASR artifacts, missing accents, and spoken numerals.
 */
object SpanishTextNormalizer {

    private val combiningDiacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val nonAlphanumericRegex = Regex("[^a-z0-9ñ\\s:]")
    private val multiWhitespaceRegex = Regex("\\s+")

    private val spanishNumberWords = mapOf(
        "cero" to 0,
        "un" to 1, "uno" to 1, "una" to 1,
        "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5,
        "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9,
        "diez" to 10, "once" to 11, "doce" to 12, "trece" to 13,
        "catorce" to 14, "quince" to 15, "dieciseis" to 16, "diecisiete" to 17,
        "dieciocho" to 18, "diecinueve" to 19, "veinte" to 20,
        "veintiuno" to 21, "veintidos" to 22, "veintitres" to 23,
        "veinticuatro" to 24, "veinticinco" to 25, "veintiseis" to 26,
        "veintisiete" to 27, "veintiocho" to 28, "veintinueve" to 29,
        "treinta" to 30, "cuarenta" to 40, "cincuenta" to 50, "sesenta" to 60
    )

    /**
     * Normalizes Spanish text for matching: lowercased, accents removed (preserving ñ),
     * punctuation stripped except ':', and whitespace collapsed.
     */
    fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        val lower = raw.trim().lowercase(Locale("es", "ES"))
        // Temporarily protect 'ñ' before NFD decomposition so it doesn't become 'n'
        val protected = lower.replace("ñ", "\u0001")
        val decomposed = Normalizer.normalize(protected, Normalizer.Form.NFD)
        val withoutAccents = combiningDiacriticsRegex.replace(decomposed, "")
            .replace("\u0001", "ñ")
        val cleaned = nonAlphanumericRegex.replace(withoutAccents, " ")
        return multiWhitespaceRegex.replace(cleaned, " ").trim()
    }

    /**
     * Parses a Spanish spoken number (0..60) or numeric string.
     * Supports compound forms like "treinta y cinco" or "cuarenta y dos".
     */
    fun parseSpanishNumber(raw: String): Int? {
        val cleaned = normalize(raw)
        cleaned.toIntOrNull()?.let { return it }
        spanishNumberWords[cleaned]?.let { return it }

        if (cleaned == "media") return 30
        if (cleaned == "cuarto") return 15

        val parts = cleaned.split(" y ")
        if (parts.size == 2) {
            val tens = spanishNumberWords[parts[0].trim()]
            val ones = spanishNumberWords[parts[1].trim()]
            if (tens != null && ones != null && tens >= 30 && ones in 1..9) {
                return tens + ones
            }
        }
        return null
    }

    /**
     * Normalized Levenshtein similarity in [0.0, 1.0].
     */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val distance = levenshteinDistance(a, b)
        val maxLen = maxOf(a.length, b.length)
        return (1.0 - distance.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    fun levenshteinDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m

        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)

        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}
