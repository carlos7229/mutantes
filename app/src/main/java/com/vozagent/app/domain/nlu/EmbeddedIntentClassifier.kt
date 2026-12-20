package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.orchestrator.ScreenContextAnalyzer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 100% offline, ultra-fast (<3 ms) Spanish Intent Classifier bundled directly inside the APK
 * (`assets/models/vozagent_intent_model.json`).
 *
 * Uses Multinomial Logistic Regression (Softmax) over TF-IDF word unigrams/bigrams and
 * character 3/4-grams (tolerant to Spanish STT phonetic errors).
 *
 * Also supports on-device incremental online learning ([reinforceExample]) from the user's
 * own Adaptive Memory corrections so the model continuously adapts without internet or cloud!
 */
class EmbeddedIntentClassifier(
    val modelVersion: String,
    val trainedSamples: Int,
    val cvAccuracy: Double,
    private val intents: List<String>,
    private val vocabIndex: Map<String, Int>,
    private val idf: DoubleArray,
    private val bias: DoubleArray,
    private val weights: Array<DoubleArray>
) {

    data class Prediction(
        val intent: String,
        val confidence: Double,
        val secondBestIntent: String?,
        val secondBestConfidence: Double
    )

    private val lock = Any()

    fun predict(utterance: String): Prediction? {
        val vec = vectorize(utterance)
        if (vec.isEmpty()) return null

        val probs = synchronized(lock) { computeProbabilities(vec) }
        var bestIdx = 0
        var secondIdx = -1
        for (i in 1 until probs.size) {
            if (probs[i] > probs[bestIdx]) {
                secondIdx = bestIdx
                bestIdx = i
            } else if (secondIdx == -1 || probs[i] > probs[secondIdx]) {
                secondIdx = i
            }
        }
        return Prediction(
            intent = intents[bestIdx],
            confidence = probs[bestIdx],
            secondBestIntent = secondIdx.takeIf { it >= 0 }?.let { intents[it] },
            secondBestConfidence = secondIdx.takeIf { it >= 0 }?.let { probs[it] } ?: 0.0
        )
    }

    /**
     * Online on-device SGD reinforcement step so the embedded ML model learns directly
     * from the user's taught corrections & successful executions in Adaptive Memory.
     */
    fun reinforceExample(utterance: String, targetIntent: String, learningRate: Double = 0.28) {
        val targetIdx = intents.indexOf(targetIntent)
        if (targetIdx < 0) return
        val vec = vectorize(utterance)
        if (vec.isEmpty()) return

        synchronized(lock) {
            repeat(3) {
                val probs = computeProbabilities(vec)
                for (c in intents.indices) {
                    val grad = probs[c] - if (c == targetIdx) 1.0 else 0.0
                    bias[c] -= learningRate * grad
                    val row = weights[c]
                    for ((fIdx, fVal) in vec) {
                        row[fIdx] -= learningRate * grad * fVal
                    }
                }
            }
        }
    }

    /**
     * Classifies [utterance] and maps it into a concrete, screen-grounded [AgentActionPlan]
     * when confidence is strong enough.
     */
    fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot?,
        minimumConfidence: Double = 0.56
    ): AgentActionPlan? {
        val prediction = predict(utterance) ?: return null
        if (prediction.confidence < minimumConfidence) return null

        val screenContext = ScreenContextAnalyzer.analyze(screenSnapshot)
        val norm = SpanishTextNormalizer.normalize(utterance)
        val confFloat = prediction.confidence.toFloat().coerceIn(0f, 0.96f)

        return when (prediction.intent) {
            "OPEN_APP" -> {
                val app = extractTargetSlot(
                    utterance,
                    listOf("abre", "abrir", "metete a", "entra a", "quiero abrir", "pon", "lanzar", "inicia", "ve a la aplicacion de", "puedes abrir", "necesito entrar a")
                ) ?: return null
                AgentActionPlan(
                    actions = listOf(AgentAction.OpenApp(app)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Abrir $app (ML local)",
                    rawUtterance = utterance
                )
            }

            "OPEN_AND_SEARCH" -> {
                val match = Regex(
                    """^(?:abre|abrir|metete a|entra a|ve a|pon)\s+(.+?)\s+(?:y\s+)?(?:busca|buscar|ubica|abre el chat de|abre el chat|pon)\s+(.+)$""",
                    RegexOption.IGNORE_CASE
                ).find(norm) ?: return null
                val app = match.groupValues[1]
                    .removePrefix("el ")
                    .removePrefix("la ")
                    .trim()
                val rawTarget = match.groupValues[2]
                    .removePrefix("el chat de ")
                    .removePrefix("el chat ")
                    .removePrefix("chat de ")
                    .removePrefix("chat ")
                    .removePrefix("a ")
                    .trim()
                if (app.length < 2 || rawTarget.length < 2) return null
                AgentActionPlan(
                    actions = listOf(
                        AgentAction.OpenApp(app),
                        AgentAction.WaitForUi(1600L, "Esperando $app"),
                        AgentAction.SearchInApp(query = rawTarget, openMatch = true)
                    ),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Abrir $app y buscar «$rawTarget» (ML local)",
                    rawUtterance = utterance
                )
            }

            "SEARCH_IN_APP" -> {
                val query = extractTargetSlot(
                    utterance,
                    listOf(
                        "busca el chat de", "buscar el chat de", "busca el chat", "buscar el chat",
                        "entra al chat de", "metete al chat de", "abre el chat de", "abre el chat que dice",
                        "quiero entrar al chat de", "quiero ver el chat de", "abre la conversacion con",
                        "entra a la conversacion de", "encuentra el chat del", "encuentra el chat de",
                        "busca el contacto", "busca el grupo", "busca el video de", "busca el correo de",
                        "busca la cancion de", "busca el perfil de", "busca el canal de",
                        "buscar en esta app", "filtrar por", "ubica el chat de", "localiza a",
                        "busca a", "buscar a", "encuentra a", "busca", "buscar"
                    )
                )?.removeSuffix(" en los chats")?.removeSuffix(" aqui")?.trim()
                if (query.isNullOrBlank()) return null

                if (screenContext.isVozAgent || screenContext.category == com.vozagent.app.domain.orchestrator.ScreenAppCategory.LAUNCHER) {
                    return AgentActionPlan(
                        actions = listOf(
                            AgentAction.AskUser(
                                question = "Entendí que quieres buscar «$query», pero estoy en ${screenContext.appDisplayName}. ¿En qué aplicación lo busco (por ejemplo WhatsApp, YouTube o Google)?",
                                quickReplies = listOf("Abre WhatsApp y busca $query", "Busca $query en Google", "Cancelar")
                            )
                        ),
                        source = InterpretationSource.EMBEDDED_ML,
                        confidence = confFloat,
                        summary = "Confirmar app para buscar «$query»",
                        rawUtterance = utterance
                    )
                }

                AgentActionPlan(
                    actions = listOf(AgentAction.SearchInApp(query = query, openMatch = true)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Buscar «$query» en ${screenContext.appDisplayName}",
                    rawUtterance = utterance
                )
            }

            "CLICK_ELEMENT" -> {
                val target = extractTargetSlot(
                    utterance,
                    listOf(
                        "picale donde dice", "picale al boton de", "picale a", "picale al",
                        "toca donde dice", "toca el boton", "toca la pestana", "toca el icono de",
                        "metete donde dice", "entra en", "abre esa opcion de", "haz clic en",
                        "dale clic a", "dale en", "dale a", "pulsa el icono de", "pulsa",
                        "presiona el boton", "presiona", "selecciona", "escoge la opcion",
                        "escoge", "oprime", "toca"
                    )
                ) ?: return null

                if (screenContext.isVozAgent) return null
                AgentActionPlan(
                    actions = listOf(AgentAction.ClickElement(query = target, longClick = false)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Tocar «$target» (ML local)",
                    rawUtterance = utterance
                )
            }

            "TYPE_TEXT" -> {
                val text = extractTargetSlot(
                    utterance,
                    listOf(
                        "quiero escribir un mensaje que diga", "pon en el mensaje", "coloca el texto",
                        "dictame el texto", "redacta un correo diciendo", "escribele que",
                        "escribele", "escribe", "escribir", "dicta", "dictar", "redacta",
                        "anota", "ponle", "digita", "pon"
                    )
                ) ?: return null

                if (!screenContext.hasEditableField && !screenContext.isVozAgent && screenSnapshot != null) {
                    return AgentActionPlan(
                        actions = listOf(
                            AgentAction.AskUser(
                                question = "Entendí que quieres escribir «$text», pero en ${screenContext.appDisplayName} no veo ningún campo de texto abierto. ¿Quieres abrir un chat o tocar un buscador primero?",
                                quickReplies = listOf("Leer pantalla", "Cancelar")
                            )
                        ),
                        source = InterpretationSource.EMBEDDED_ML,
                        confidence = confFloat,
                        summary = "Sin campo de texto visible",
                        rawUtterance = utterance
                    )
                }

                AgentActionPlan(
                    actions = listOf(AgentAction.TypeText(text = text, submit = false)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Escribir «$text» (ML local)",
                    rawUtterance = utterance
                )
            }

            "SEND_MESSAGE" -> {
                // Critical screen check: NEVER blindly click "enviar" outside an app that actually has send/editable controls
                if (screenContext.isVozAgent || (!screenContext.hasSendButton && !screenContext.hasEditableField)) {
                    return AgentActionPlan(
                        actions = listOf(
                            AgentAction.AskUser(
                                question = "Escuché una orden de enviar, pero en ${screenContext.appDisplayName} no veo ningún mensaje listo ni botón de enviar. ¿Qué deseas hacer?",
                                quickReplies = listOf("Abre WhatsApp", "Leer pantalla", "Cancelar")
                            )
                        ),
                        source = InterpretationSource.EMBEDDED_ML,
                        confidence = confFloat,
                        summary = "Verificación antes de enviar",
                        rawUtterance = utterance
                    )
                }
                AgentActionPlan(
                    actions = listOf(AgentAction.ClickElement(query = "enviar", longClick = false)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Enviar mensaje (ML local)",
                    rawUtterance = utterance
                )
            }

            "SCROLL_DOWN" -> AgentActionPlan(
                actions = listOf(AgentAction.Scroll(ScrollDirection.DOWN)),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Deslizar abajo (ML local)",
                rawUtterance = utterance
            )

            "SCROLL_UP" -> AgentActionPlan(
                actions = listOf(AgentAction.Scroll(ScrollDirection.UP)),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Deslizar arriba (ML local)",
                rawUtterance = utterance
            )

            "NAV_BACK" -> AgentActionPlan(
                actions = listOf(AgentAction.GlobalNavigation(GlobalNavAction.BACK)),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Volver atrás (ML local)",
                rawUtterance = utterance
            )

            "NAV_HOME" -> AgentActionPlan(
                actions = listOf(AgentAction.GlobalNavigation(GlobalNavAction.HOME)),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Ir al inicio (ML local)",
                rawUtterance = utterance
            )

            "READ_SCREEN" -> AgentActionPlan(
                actions = listOf(AgentAction.ReadScreen),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Leer pantalla (ML local)",
                rawUtterance = utterance
            )

            "WEB_SEARCH" -> {
                val q = extractTargetSlot(
                    utterance,
                    listOf(
                        "quiero buscar en google", "busca en google", "buscar en google",
                        "busca en internet", "buscar en internet", "busca en la web",
                        "busca en chrome", "consulta en internet", "investiga en internet",
                        "googlea", "busca"
                    )
                )?.removeSuffix(" en google")?.removeSuffix(" en internet")?.trim()
                if (q.isNullOrBlank()) return null
                AgentActionPlan(
                    actions = listOf(AgentAction.WebSearch(q)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Buscar «$q» en Google (ML local)",
                    rawUtterance = utterance
                )
            }

            "CALL_CONTACT" -> {
                val target = extractTargetSlot(
                    utterance,
                    listOf(
                        "haz una llamada a", "quiero llamar a", "pon una llamada con",
                        "comunicame con", "marca el numero de", "marca al", "marcar a",
                        "llamale a", "llama a", "llamar a"
                    )
                ) ?: return null
                AgentActionPlan(
                    actions = listOf(AgentAction.DialNumber(target)),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Llamar a $target (ML local)",
                    rawUtterance = utterance
                )
            }

            "END_SESSION" -> AgentActionPlan(
                actions = listOf(AgentAction.EndConversationSession),
                source = InterpretationSource.EMBEDDED_ML,
                confidence = confFloat,
                summary = "Finalizar sesión (ML local)",
                rawUtterance = utterance
            )

            "ASK_CLARIFICATION" -> {
                val clarification = ScreenContextAnalyzer.buildCriticalClarification(utterance, screenContext)
                AgentActionPlan(
                    actions = listOf(
                        AgentAction.AskUser(
                            question = clarification.prompt,
                            quickReplies = clarification.quickReplies,
                            proposedActions = clarification.proposedActions.orEmpty()
                        )
                    ),
                    source = InterpretationSource.EMBEDDED_ML,
                    confidence = confFloat,
                    summary = "Análisis crítico de pantalla",
                    rawUtterance = utterance
                )
            }

            else -> null
        }
    }

    private fun computeProbabilities(vec: Map<Int, Double>): DoubleArray {
        val nClasses = intents.size
        val logits = DoubleArray(nClasses) { bias[it] }
        for ((fIdx, fVal) in vec) {
            for (c in 0 until nClasses) {
                logits[c] += weights[c][fIdx] * fVal
            }
        }
        var maxLogit = logits[0]
        for (c in 1 until nClasses) {
            if (logits[c] > maxLogit) maxLogit = logits[c]
        }
        val exps = DoubleArray(nClasses)
        var sum = 0.0
        for (c in 0 until nClasses) {
            val e = exp(logits[c] - maxLogit)
            exps[c] = e
            sum += e
        }
        for (c in 0 until nClasses) {
            exps[c] /= sum
        }
        return exps
    }

    private fun vectorize(rawText: String): Map<Int, Double> {
        val norm = normalizeForModel(rawText)
        if (norm.isBlank()) return emptyMap()

        val counts = HashMap<String, Double>(32)
        val words = norm.split(' ').filter { it.isNotBlank() }
        for (w in words) {
            val k = "w:$w"
            counts[k] = (counts[k] ?: 0.0) + 1.0
        }
        for (i in 0 until words.size - 1) {
            val k = "bg:${words[i]}_${words[i + 1]}"
            counts[k] = (counts[k] ?: 0.0) + 1.2
        }

        val padded = "^$norm$"
        for (n in intArrayOf(3, 4)) {
            if (padded.length >= n) {
                for (i in 0..padded.length - n) {
                    val gram = padded.substring(i, i + n)
                    if (gram.isNotBlank()) {
                        val k = "c$n:$gram"
                        counts[k] = (counts[k] ?: 0.0) + 0.35
                    }
                }
            }
        }

        val vec = HashMap<Int, Double>(counts.size)
        var sqNorm = 0.0
        for ((feat, tf) in counts) {
            val idx = vocabIndex[feat] ?: continue
            val value = tf * idf[idx]
            vec[idx] = value
            sqNorm += value * value
        }
        if (sqNorm > 0.0) {
            val inv = 1.0 / sqrt(sqNorm)
            for (entry in vec.entries) {
                entry.setValue(entry.value * inv)
            }
        }
        return vec
    }

    private fun normalizeForModel(text: String): String {
        val base = SpanishTextNormalizer.normalize(text)
            .replace('ñ', 'n')
        return base.replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun extractTargetSlot(rawUtterance: String, prefixes: List<String>): String? {
        val norm = SpanishTextNormalizer.normalize(rawUtterance)
        for (prefix in prefixes) {
            val normPrefix = SpanishTextNormalizer.normalize(prefix)
            if (norm.startsWith("$normPrefix ")) {
                val remainder = norm.removePrefix("$normPrefix ").trim()
                    .removePrefix("el ")
                    .removePrefix("la ")
                    .removePrefix("los ")
                    .removePrefix("las ")
                    .trim()
                if (remainder.length >= 2) return remainder
            }
        }
        return null
    }

    companion object {
        const val ASSET_MODEL_PATH = "models/vozagent_intent_model.json"

        /**
         * R8-safe JSON parser using [Json.parseToJsonElement] so release builds never strip fields.
         */
        fun fromJson(jsonText: String): EmbeddedIntentClassifier? {
            return runCatching {
                val root = Json.parseToJsonElement(jsonText).jsonObject
                val modelVersion = root["modelVersion"]?.jsonPrimitive?.content ?: "vozagent-intent-es-v1"
                val trainedSamples = root["trainedSamples"]?.jsonPrimitive?.intOrNull ?: 0
                val cvAccuracy = root["cvAccuracy"]?.jsonPrimitive?.doubleOrNull ?: 0.0

                val intents = root["intents"]?.jsonArray?.map { it.jsonPrimitive.content }
                    ?: return null
                val vocabList = root["vocab"]?.jsonArray?.map { it.jsonPrimitive.content }
                    ?: return null
                val idfList = root["idf"]?.jsonArray?.map { it.jsonPrimitive.doubleOrNull ?: 1.0 }
                    ?: return null
                val biasList = root["bias"]?.jsonArray?.map { it.jsonPrimitive.doubleOrNull ?: 0.0 }
                    ?: return null
                val weightsArr = root["weights"]?.jsonArray ?: return null

                val vocabSize = vocabList.size
                val vocabIndex = HashMap<String, Int>(vocabSize * 2)
                vocabList.forEachIndexed { index, feat -> vocabIndex[feat] = index }

                val weights = Array(intents.size) { c ->
                    val row = DoubleArray(vocabSize)
                    val obj = weightsArr[c].jsonObject
                    for ((k, v) in obj) {
                        val fIdx = k.toIntOrNull() ?: continue
                        if (fIdx in 0 until vocabSize) {
                            row[fIdx] = v.jsonPrimitive.doubleOrNull ?: 0.0
                        }
                    }
                    row
                }

                EmbeddedIntentClassifier(
                    modelVersion = modelVersion,
                    trainedSamples = trainedSamples,
                    cvAccuracy = cvAccuracy,
                    intents = intents,
                    vocabIndex = vocabIndex,
                    idf = idfList.toDoubleArray(),
                    bias = biasList.toDoubleArray(),
                    weights = weights
                )
            }.getOrNull()
        }

        fun mapActionToIntent(action: AgentAction): String? = when (action) {
            is AgentAction.OpenApp -> "OPEN_APP"
            is AgentAction.SearchInApp -> "SEARCH_IN_APP"
            is AgentAction.ClickElement -> if (SpanishTextNormalizer.normalize(action.query) == "enviar") "SEND_MESSAGE" else "CLICK_ELEMENT"
            is AgentAction.TypeText -> if (action.submit) "SEND_MESSAGE" else "TYPE_TEXT"
            is AgentAction.Scroll -> if (action.direction == ScrollDirection.UP) "SCROLL_UP" else "SCROLL_DOWN"
            is AgentAction.GlobalNavigation -> if (action.action == GlobalNavAction.HOME) "NAV_HOME" else "NAV_BACK"
            AgentAction.ReadScreen -> "READ_SCREEN"
            is AgentAction.WebSearch -> "WEB_SEARCH"
            is AgentAction.DialNumber -> "CALL_CONTACT"
            AgentAction.EndConversationSession, AgentAction.PauseListening -> "END_SESSION"
            is AgentAction.AskUser -> "ASK_CLARIFICATION"
            else -> null
        }
    }
}
