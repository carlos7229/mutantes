package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.nlu.SpanishTextNormalizer

/**
 * Pure-Kotlin fuzzy matcher that selects the best on-screen [UiNodeInfo] for a spoken target.
 * Prioritizes exact text matches, clickable elements, substring matches, and token similarity.
 */
object UiNodeMatcher {

    data class MatchCandidate(
        val node: UiNodeInfo,
        val score: Double
    )

    fun findBestMatch(
        nodes: List<UiNodeInfo>,
        rawQuery: String,
        minimumScore: Double = 0.55
    ): MatchCandidate? {
        val query = SpanishTextNormalizer.normalize(rawQuery)
        if (query.isBlank()) return null

        val queryTokens = query.split(" ").filter { it.isNotBlank() }.toSet()

        return nodes
            .mapNotNull { node ->
                val score = scoreNode(node, query, queryTokens)
                if (score >= minimumScore) MatchCandidate(node, score) else null
            }
            .maxByOrNull { it.score }
    }

    private fun scoreNode(
        node: UiNodeInfo,
        normQuery: String,
        queryTokens: Set<String>
    ): Double {
        val candidates = listOfNotNull(
            node.text?.takeIf { it.isNotBlank() },
            node.contentDescription?.takeIf { it.isNotBlank() }
        ).map { SpanishTextNormalizer.normalize(it) }
            .filter { it.isNotBlank() }

        if (candidates.isEmpty()) return 0.0

        var bestBaseScore = 0.0
        for (label in candidates) {
            val base = when {
                label == normQuery -> 1.0
                label.startsWith(normQuery) -> 0.92
                label.contains(normQuery) -> 0.85
                normQuery.contains(label) && label.length >= 3 -> 0.78
                else -> {
                    val labelTokens = label.split(" ").filter { it.isNotBlank() }.toSet()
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

        // Small boost for directly clickable nodes so buttons win over nearby static headings
        val clickableBonus = if (node.isClickable) 0.06 else 0.0
        return (bestBaseScore + clickableBonus).coerceAtMost(1.06)
    }
}
