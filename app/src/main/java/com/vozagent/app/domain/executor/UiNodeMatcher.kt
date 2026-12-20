package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.nlu.SpanishTextNormalizer

/**
 * Pure-Kotlin fuzzy matcher that finds one or multiple on-screen [UiNodeInfo] matches for a spoken target.
 * Supports bilingual UI aliases (Spanish/English), clickable boosts, and editable-node exclusion.
 */
object UiNodeMatcher {

    data class MatchCandidate(
        val node: UiNodeInfo,
        val score: Double
    )

    private val queryAliases: Map<String, List<String>> = mapOf(
        "enviar" to listOf("enviar", "send"),
        "buscar" to listOf("buscar", "search", "preguntar a meta ai o buscar", "buscar..."),
        "atras" to listOf("atras", "navegar hacia arriba", "back", "navigate up"),
        "aceptar" to listOf("aceptar", "ok", "confirmar", "accept"),
        "cancelar" to listOf("cancelar", "cancel"),
        "mensaje" to listOf("mensaje", "escribe un mensaje", "message", "type a message")
    )

    fun findBestMatch(
        nodes: List<UiNodeInfo>,
        rawQuery: String,
        minimumScore: Double = 0.55,
        excludeEditable: Boolean = false
    ): MatchCandidate? = findMatches(
        nodes = nodes,
        rawQuery = rawQuery,
        minimumScore = minimumScore,
        excludeEditable = excludeEditable,
        maxResults = 1
    ).firstOrNull()

    /**
     * Returns ranked matching candidates so the agent can detect ambiguity
     * (e.g., two chats containing "amor" like "Amor ❤️" and "Amor trabajo") and ask the user.
     */
    fun findMatches(
        nodes: List<UiNodeInfo>,
        rawQuery: String,
        minimumScore: Double = 0.60,
        excludeEditable: Boolean = false,
        maxResults: Int = 5
    ): List<MatchCandidate> {
        val normQuery = SpanishTextNormalizer.normalize(rawQuery)
        if (normQuery.isBlank()) return emptyList()

        val expandedQueries = queryAliases[normQuery] ?: listOf(normQuery)
        val filteredNodes = if (excludeEditable) nodes.filterNot { it.isEditable } else nodes

        return filteredNodes
            .mapNotNull { node ->
                val bestScore = expandedQueries.maxOfOrNull { q ->
                    val qTokens = q.split(" ").filter { it.isNotBlank() }.toSet()
                    scoreNode(node, q, qTokens)
                } ?: 0.0
                if (bestScore >= minimumScore) MatchCandidate(node, bestScore) else null
            }
            .sortedByDescending { it.score }
            .take(maxResults)
    }

    private val emojiSpokenMap: Map<String, String> = mapOf(
        "👑" to " corona ",
        "❤" to " corazon ",
        "❤️" to " corazon ",
        "🧡" to " corazon ",
        "💛" to " corazon ",
        "💚" to " corazon ",
        "💙" to " corazon ",
        "💜" to " corazon ",
        "🖤" to " corazon ",
        "🤍" to " corazon ",
        "💕" to " corazones ",
        "💖" to " corazon ",
        "😍" to " amor ",
        "🥰" to " amor ",
        "😘" to " beso ",
        "🔥" to " fuego ",
        "⭐" to " estrella ",
        "🌟" to " estrella ",
        "✨" to " brillo ",
        "🙏" to " bendicion ",
        "🌹" to " rosa ",
        "🌸" to " flor ",
        "🦋" to " mariposa ",
        "🏠" to " casa ",
        "💼" to " trabajo "
    )

    private fun expandEmojisToSpanish(raw: String): String {
        var expanded = raw
        for ((emoji, word) in emojiSpokenMap) {
            if (expanded.contains(emoji)) {
                expanded = expanded.replace(emoji, word)
            }
        }
        return expanded
    }

    private fun scoreNode(
        node: UiNodeInfo,
        normQuery: String,
        queryTokens: Set<String>
    ): Double {
        val rawLabels = listOfNotNull(
            node.text?.takeIf { it.isNotBlank() },
            node.contentDescription?.takeIf { it.isNotBlank() }
        )
        val candidates = rawLabels
            .flatMap { raw ->
                val plain = SpanishTextNormalizer.normalize(raw)
                val withEmojis = SpanishTextNormalizer.normalize(expandEmojisToSpanish(raw))
                listOf(plain, withEmojis)
            }
            .filter { it.isNotBlank() }
            .distinct()

        if (candidates.isEmpty()) return 0.0

        var bestBaseScore = 0.0
        for (label in candidates) {
            val labelTokens = label.split(" ").filter { it.isNotBlank() }.toSet()
            val tokenCoverage = if (queryTokens.isEmpty()) 0.0 else {
                labelTokens.size.toDouble() / queryTokens.size.toDouble()
            }
            val charCoverage = if (normQuery.isEmpty()) 0.0 else {
                label.length.toDouble() / normQuery.length.toDouble()
            }
            val base = when {
                label == normQuery -> 1.0
                label.startsWith(normQuery) -> 0.92
                label.contains(normQuery) -> 0.85
                normQuery.contains(label) && label.length >= 3 && (tokenCoverage >= 0.50 || charCoverage >= 0.55) -> 0.78
                else -> {
                    val overlap = if (queryTokens.isEmpty() || labelTokens.isEmpty()) {
                        0.0
                    } else {
                        queryTokens.intersect(labelTokens).size.toDouble() /
                            maxOf(queryTokens.size, labelTokens.size).toDouble()
                    }
                    val lev = SpanishTextNormalizer.similarity(label, normQuery)
                    maxOf(overlap * 0.85, lev * 0.9)
                }
            }
            if (base > bestBaseScore) bestBaseScore = base
        }

        val clickableBonus = if (node.isClickable) 0.06 else 0.0
        return (bestBaseScore + clickableBonus).coerceAtMost(1.06)
    }
}
