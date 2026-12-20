package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.model.DisambiguationOption
import com.vozagent.app.domain.nlu.SpanishTextNormalizer

sealed interface ConfirmationReply {
    data object Confirm : ConfirmationReply
    data object Cancel : ConfirmationReply
    data class EditMessage(val newText: String) : ConfirmationReply
    data object Unrecognized : ConfirmationReply
}

sealed interface DisambiguationReply {
    data class Selected(val option: DisambiguationOption) : DisambiguationReply
    data object Cancel : DisambiguationReply
    data object Unrecognized : DisambiguationReply
}

sealed interface NotFoundRecoveryReply {
    data class RetryWithQuery(val newQuery: String) : NotFoundRecoveryReply
    data object ReadScreen : NotFoundRecoveryReply
    data object Cancel : NotFoundRecoveryReply
}

sealed interface ClarificationReply {
    data object AcceptProposal : ClarificationReply
    data object ReadScreen : ClarificationReply
    data object Cancel : ClarificationReply
    data class NewCommand(val text: String) : ClarificationReply
}

/**
 * Pure-Kotlin natural Spanish reply interpreter for VozAgent's guided conversation turns
 * (disambiguation, send confirmation/editing, and not-found recovery).
 */
object GuidedDialogParser {

    private val cancelWords = setOf(
        "no", "cancelar", "cancela", "cancelalo", "no enviar", "no lo envies",
        "dejalo asi", "olvidalo", "ninguno", "ninguna", "nada", "detente", "parar"
    )

    private val confirmWords = setOf(
        "si", "si enviar", "si envialo", "envia", "enviar", "envialo",
        "dale", "dale enviar", "mandalo", "manda", "confirmo", "confirmar",
        "claro", "ok", "okay", "vale", "de acuerdo", "hazlo", "adelante", "perfecto"
    )

    private val ordinalIndexes = mapOf(
        "1" to 0, "uno" to 0, "el uno" to 0, "primero" to 0, "el primero" to 0, "primera" to 0, "la primera" to 0, "opcion 1" to 0, "opcion uno" to 0,
        "2" to 1, "dos" to 1, "el dos" to 1, "segundo" to 1, "el segundo" to 1, "segunda" to 1, "la segunda" to 1, "opcion 2" to 1, "opcion dos" to 1,
        "3" to 2, "tres" to 2, "el tres" to 2, "tercero" to 2, "el tercero" to 2, "tercera" to 2, "la tercera" to 2, "opcion 3" to 2, "opcion tres" to 2,
        "4" to 3, "cuatro" to 3, "el cuatro" to 3, "cuarto" to 3, "el cuarto" to 3, "cuarta" to 3, "la cuarta" to 3, "opcion 4" to 3, "opcion cuatro" to 3
    )

    fun parseConfirmationReply(rawUtterance: String): ConfirmationReply {
        val raw = rawUtterance.trim()
        val norm = SpanishTextNormalizer.normalize(raw)
        if (norm.isBlank()) return ConfirmationReply.Unrecognized

        // Check edit/replace phrasing BEFORE plain "no" so "no, mejor escribe X" triggers EditMessage
        val editPrefixes = listOf(
            "no mejor escribe ",
            "no mejor pon ",
            "no escribe ",
            "no pon ",
            "cambialo por ",
            "cambia el texto por ",
            "cambia por ",
            "cambiar por ",
            "corrige por ",
            "corrige a ",
            "mejor escribe ",
            "mejor dicta ",
            "mejor pon ",
            "escribe ",
            "dicta ",
            "pon "
        )
        for (prefix in editPrefixes) {
            if (norm.startsWith(prefix)) {
                val payload = extractOriginalPayload(raw, prefix.trim().split(" ").size)
                if (payload.isNotBlank()) {
                    return ConfirmationReply.EditMessage(payload)
                }
            }
        }

        if (norm in confirmWords || norm.startsWith("si ")) {
            return ConfirmationReply.Confirm
        }
        if (norm in cancelWords || norm.startsWith("no ") || norm.startsWith("cancel")) {
            return ConfirmationReply.Cancel
        }

        return ConfirmationReply.Unrecognized
    }

    fun parseDisambiguationReply(
        rawUtterance: String,
        options: List<DisambiguationOption>
    ): DisambiguationReply {
        val norm = SpanishTextNormalizer.normalize(rawUtterance)
        if (norm.isBlank()) return DisambiguationReply.Unrecognized

        if (norm in cancelWords || norm.startsWith("cancel")) {
            return DisambiguationReply.Cancel
        }

        // Handle quick-reply chip format like "1. Amor ❤️" or "2. Amor trabajo"
        val leadingDigit = Regex("^([1-4])\\b").find(norm)?.groupValues?.get(1)?.toIntOrNull()
        if (leadingDigit != null) {
            options.getOrNull(leadingDigit - 1)?.let { return DisambiguationReply.Selected(it) }
        }

        // Handle spoken ordinals ("el primero", "el segundo", "dos", "la segunda")
        ordinalIndexes[norm]?.let { idx ->
            options.getOrNull(idx)?.let { return DisambiguationReply.Selected(it) }
        }
        for ((phrase, idx) in ordinalIndexes) {
            if (phrase.length >= 4 && norm.contains(phrase)) {
                options.getOrNull(idx)?.let { return DisambiguationReply.Selected(it) }
            }
        }

        // Fuzzy match against option labels (e.g., "el de trabajo", "amor casa")
        val cleaned = norm
            .removePrefix("al de ")
            .removePrefix("el de ")
            .removePrefix("la de ")
            .removePrefix("a ")
            .removePrefix("el ")
            .removePrefix("la ")
            .trim()

        val bestOption = options.map { opt ->
            val optNorm = SpanishTextNormalizer.normalize(opt.label)
            val score = when {
                optNorm == cleaned -> 1.0
                optNorm.contains(cleaned) && cleaned.length >= 2 -> 0.90
                cleaned.contains(optNorm) && optNorm.length >= 2 -> 0.85
                else -> SpanishTextNormalizer.similarity(optNorm, cleaned)
            }
            opt to score
        }.maxByOrNull { it.second }

        if (bestOption != null && bestOption.second >= 0.55) {
            return DisambiguationReply.Selected(bestOption.first)
        }

        return DisambiguationReply.Unrecognized
    }

    fun parseNotFoundRecoveryReply(rawUtterance: String): NotFoundRecoveryReply {
        val raw = rawUtterance.trim()
        val norm = SpanishTextNormalizer.normalize(raw)

        if (norm.isBlank() || norm in cancelWords || norm == "listo" || norm.startsWith("cancel")) {
            return NotFoundRecoveryReply.Cancel
        }

        if (norm in setOf(
                "lee la pantalla", "leer pantalla", "leer la pantalla",
                "que hay", "que ves", "que hay en pantalla", "muestrame", "lee"
            )
        ) {
            return NotFoundRecoveryReply.ReadScreen
        }

        val retryPrefixes = listOf(
            "intenta con el chat ",
            "intenta con ",
            "intentar con ",
            "prueba con el chat ",
            "prueba con ",
            "busca el chat ",
            "busca un chat ",
            "busca a ",
            "busca ",
            "abre el chat ",
            "abre ",
            "mejor con ",
            "mejor busca ",
            "mejor "
        )
        var target = norm
        for (prefix in retryPrefixes) {
            if (target.startsWith(prefix)) {
                target = target.removePrefix(prefix).trim()
                break
            }
        }
        return if (target.isNotBlank()) {
            NotFoundRecoveryReply.RetryWithQuery(target)
        } else {
            NotFoundRecoveryReply.Cancel
        }
    }

    fun parseClarificationReply(rawUtterance: String): ClarificationReply {
        val raw = rawUtterance.trim()
        val norm = SpanishTextNormalizer.normalize(raw)
        if (norm.isBlank() || norm in cancelWords || norm == "listo" || norm.startsWith("cancel")) {
            return ClarificationReply.Cancel
        }
        if (norm in setOf(
                "lee la pantalla", "leer pantalla", "leer la pantalla",
                "que hay", "que ves", "que hay en pantalla", "lee"
            )
        ) {
            return ClarificationReply.ReadScreen
        }
        val acceptPhrases = setOf(
            "si", "claro", "dale", "hazlo", "ok", "okay", "vale", "de acuerdo", "adelante",
            "perfecto", "si por favor", "por favor", "si abre", "si abrir", "si abrir chat",
            "si buscar", "si buscar en google", "buscar eso", "buscar aqui", "buscar en chats",
            "escribir borrador"
        )
        if (norm in acceptPhrases || norm.startsWith("si ")) {
            return ClarificationReply.AcceptProposal
        }
        return ClarificationReply.NewCommand(raw)
    }

    private fun extractOriginalPayload(raw: String, prefixWordCount: Int): String {
        val tokens = raw.trim().split(Regex("\\s+"))
        if (tokens.size <= prefixWordCount) return ""
        return tokens.drop(prefixWordCount).joinToString(" ").trim()
    }
}
