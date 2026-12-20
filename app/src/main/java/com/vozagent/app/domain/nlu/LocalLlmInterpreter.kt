package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.memory.AdaptiveMemoryRepository
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.model.VolumeDirection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Plug-in contract for a 100% local on-device LLM runtime (MediaPipe GenAI with Gemma/Qwen `.task`
 * + optional custom LoRA adapter `.bin`). Everything stays strictly offline on the user's phone.
 */
interface LlmInferenceProvider {
    val providerName: String
    val isAvailable: Boolean

    suspend fun generate(systemPrompt: String, userPrompt: String): Result<String>
}

/**
 * Fallback placeholder provider used in unit tests or when no local `.task` model is loaded.
 */
class StubLocalLlmProvider : LlmInferenceProvider {
    override val providerName: String = "IA Local (sin modelo .task cargado — 100% offline)"
    override val isAvailable: Boolean = false

    override suspend fun generate(systemPrompt: String, userPrompt: String): Result<String> =
        Result.failure(
            IllegalStateException(
                "No hay ningún modelo LLM local cargado. Importa un modelo .task (Gemma/Qwen) en Ajustes."
            )
        )
}

/**
 * Builds rich, compact prompts combining:
 * 1. Live Accessibility UI tree of the active app
 * 2. Recent multi-turn conversation history
 * 3. Top matching personal examples retrieved from [AdaptiveMemoryRepository] (Local Few-Shot RAG!)
 *
 * Parses strict JSON plans using R8-safe `Json.parseToJsonElement` (supports `ask_user` so the local
 * LLM can question and converse freely across any app!).
 */
class LocalLlmInterpreter(
    private val provider: LlmInferenceProvider,
    private val adaptiveMemory: AdaptiveMemoryRepository? = null,
    private val recentConversationProvider: () -> List<String> = { emptyList() },
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true }
) : CommandInterpreter {

    val isAvailable: Boolean
        get() = provider.isAvailable

    val providerName: String
        get() = provider.providerName

    override suspend fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        if (!provider.isAvailable) return null

        val userPrompt = buildUserPrompt(utterance, screenSnapshot)
        val rawOutput = provider.generate(SYSTEM_PROMPT, userPrompt).getOrNull() ?: return null
        return parsePlan(rawOutput, utterance)
    }

    internal fun buildUserPrompt(utterance: String, snapshot: UiScreenSnapshot?): String = buildString {
        // 1. Inject top learned personal examples from Adaptive Memory (Local Few-Shot RAG)
        val fewShots = adaptiveMemory?.retrieveFewShotExamples(
            utterance = utterance,
            packageName = snapshot?.packageName,
            maxResults = 3
        ).orEmpty()
        if (fewShots.isNotEmpty()) {
            appendLine("Ejemplos aprendidos del usuario (prioriza estos hábitos):")
            fewShots.forEach { ex ->
                appendLine("- En ${ex.appDisplayName}: \"${ex.userUtterance}\" -> ${ex.expectedPlanJson}")
            }
            appendLine()
        }

        // 2. Inject recent conversation memory for multi-turn freedom
        val recentTurns = recentConversationProvider().takeLast(4)
        if (recentTurns.isNotEmpty()) {
            appendLine("Conversación reciente:")
            recentTurns.forEach { appendLine("  $it") }
            appendLine()
        }

        // 3. Current command + live visible screen
        appendLine("Petición actual del usuario: \"$utterance\"")
        if (snapshot != null && snapshot.nodes.isNotEmpty()) {
            appendLine("App activa: ${snapshot.packageName ?: "desconocida"}")
            appendLine("Elementos visibles interactivos:")
            snapshot.nodes
                .filter { it.displayLabel.isNotBlank() || it.isEditable }
                .take(28)
                .forEachIndexed { index, node ->
                    val flags = buildList {
                        if (node.isClickable) add("clickable")
                        if (node.isEditable) add("editable")
                        if (node.isScrollable) add("scrollable")
                        if (node.isFocused) add("focused")
                    }.joinToString(",")
                    appendLine("  ${index + 1}. \"${node.displayLabel}\" [$flags]")
                }
        } else {
            appendLine("Sin contexto visual de pantalla disponible.")
        }
    }

    internal fun parsePlan(rawOutput: String, originalUtterance: String): AgentActionPlan? {
        val jsonBlock = extractJsonObject(rawOutput) ?: return null
        val root = runCatching { json.parseToJsonElement(jsonBlock).jsonObject }.getOrNull() ?: return null

        val summary = root["summary"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "Acción interpretada por IA local"
        val confidence = root["confidence"]?.jsonPrimitive?.floatOrNull?.coerceIn(0f, 1f) ?: 0.80f
        val actionsArray = root["actions"] as? JsonArray ?: return null
        val mappedActions = actionsArray.mapNotNull { elem ->
            (elem as? JsonObject)?.let(::mapActionObject)
        }
        if (mappedActions.isEmpty()) return null

        return AgentActionPlan(
            actions = mappedActions,
            source = InterpretationSource.LOCAL_LLM,
            confidence = confidence,
            summary = summary,
            rawUtterance = originalUtterance
        )
    }

    private fun extractJsonObject(text: String): String? {
        val trimmed = text.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }

    private fun mapActionObject(obj: JsonObject): AgentAction? {
        val type = obj.str("type")?.lowercase() ?: return null
        return when (type) {
            "global_nav", "navigation" -> {
                val nav = obj.str("nav")?.uppercase()?.let { runCatching { GlobalNavAction.valueOf(it) }.getOrNull() }
                nav?.let { AgentAction.GlobalNavigation(it) }
            }
            "click", "tap" -> obj.str("target")?.let {
                AgentAction.ClickElement(query = it, longClick = obj.bool("longClick") ?: false)
            }
            "type", "input" -> obj.str("text")?.let {
                AgentAction.TypeText(text = it, submit = obj.bool("submit") ?: false)
            }
            "search_in_app" -> obj.str("target")?.let {
                AgentAction.SearchInApp(query = it, openMatch = true)
            }
            "wait" -> AgentAction.WaitForUi(durationMs = (obj.int("seconds") ?: 1).coerceIn(1, 5) * 1000L)
            "scroll", "swipe" -> {
                val dir = obj.str("direction")?.uppercase()?.let { runCatching { ScrollDirection.valueOf(it) }.getOrNull() }
                dir?.let { AgentAction.Scroll(it) }
            }
            "read_screen" -> AgentAction.ReadScreen
            "open_app" -> obj.str("target")?.let { AgentAction.OpenApp(it) }
            "volume" -> {
                val dir = obj.str("direction")?.uppercase()?.let { runCatching { VolumeDirection.valueOf(it) }.getOrNull() }
                dir?.let { AgentAction.AdjustVolume(it) }
            }
            "alarm" -> {
                val hour = obj.int("hour")
                if (hour != null && hour in 0..23) {
                    AgentAction.SetAlarm(hour, (obj.int("minute") ?: 0).coerceIn(0, 59), obj.str("text"))
                } else null
            }
            "timer" -> obj.int("seconds")?.takeIf { it > 0 }?.let { AgentAction.SetTimer(it, obj.str("text")) }
            "flashlight" -> AgentAction.ToggleFlashlight(obj.bool("enabled"))
            "web_search" -> obj.str("target")?.let { AgentAction.WebSearch(it) }
            "dial" -> obj.str("target")?.let { AgentAction.DialNumber(it) }
            "speak" -> obj.str("text")?.let { AgentAction.SpeakResponse(it) }
            "ask_user", "clarify" -> {
                val q = obj.str("question") ?: obj.str("text") ?: return null
                val options = (obj["options"] as? JsonArray ?: obj["quickReplies"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                    .orEmpty()
                val proposed = (obj["proposedActions"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.let(::mapActionObject) }
                    .orEmpty()
                AgentAction.AskUser(question = q, quickReplies = options, proposedActions = proposed)
            }
            else -> null
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        const val SYSTEM_PROMPT = """Eres VozAgent, un agente de IA 100% local en Android (sin root).
Analiza la pantalla actual, el historial reciente y la petición del usuario en español.
Devuelve SOLO un JSON estricto sin texto adicional ni markdown:
{"summary":"resumen breve","confidence":0.9,"actions":[{"type":"..."}]}

Acciones disponibles:
- open_app (target: "nombre de app")
- search_in_app (target: "texto a buscar en la app activa")
- click (target: "texto exacto visible en pantalla", longClick: false)
- type (text: "texto a escribir", submit: false)
- wait (seconds: 1-3)
- scroll (direction: UP|DOWN|LEFT|RIGHT)
- global_nav (nav: BACK|HOME|RECENTS|NOTIFICATIONS|QUICK_SETTINGS|SCREENSHOT|LOCK_SCREEN)
- read_screen
- web_search (target: "consulta en Google")
- volume (direction: UP|DOWN|MUTE|MAX)
- alarm (hour: 0-23, minute: 0-59, text: "opcional")
- timer (seconds: entero > 0)
- flashlight (enabled: true|false|null)
- dial (target: "numero")
- speak (text: "respuesta informativa")
- ask_user (question: "pregunta natural basada en la pantalla", options: ["Opción 1","Opción 2","Cancelar"])

Reglas críticas (Skill de Comprensión y Verificación Objetiva de Pantalla):
1. ANÁLISIS OBJETIVO: Antes de emitir acciones, verifica si la `App activa` y los `Elementos visibles interactivos` realmente corresponden a lo que pide el usuario.
2. NUNCA te auto-cliques: si `App activa` es `com.vozagent.app`, NO emitas `click` ni `search_in_app`; abre primero la app correcta con `open_app` o pregunta con `ask_user`.
3. NO envíes ni escribas mensajes si no existe un elemento `[editable]` o botón de envío visible en pantalla.
4. En WhatsApp/Telegram/Instagram, si el usuario pide un chat, IGNORA "Estado de...", "actualizaciones nuevas", "Novedades" o "Meta AI".
5. Si hay ambigüedad, falta contexto o la pantalla no coincide con la petición, usa `ask_user` citando 2 o 3 opciones reales visibles en pantalla.
6. Si el usuario dice "busca X" estando dentro de una app (WhatsApp, YouTube, Spotify, Ajustes), usa `search_in_app`; usa `web_search` solo para Google/internet."""

        /**
         * Serializes any [AgentActionPlan] into the exact training JSON schema expected by [LocalLlmInterpreter],
         * so real user actions and corrections build a ready-to-train LoRA dataset automatically.
         */
        fun serializePlanToJson(plan: AgentActionPlan): String = buildJsonObject {
            put("summary", plan.summary)
            put("confidence", plan.confidence)
            put("actions", buildJsonArray {
                plan.actions.forEach { action ->
                    actionToJson(action)?.let { add(it) }
                }
            })
        }.toString()

        private fun actionToJson(action: AgentAction): JsonObject? = when (action) {
            is AgentAction.OpenApp -> buildJsonObject {
                put("type", "open_app")
                put("target", action.appQuery)
            }
            is AgentAction.SearchInApp -> buildJsonObject {
                put("type", "search_in_app")
                put("target", action.query)
            }
            is AgentAction.ClickElement -> buildJsonObject {
                put("type", "click")
                put("target", action.query)
                if (action.longClick) put("longClick", true)
            }
            is AgentAction.SelectDisambiguatedOption -> buildJsonObject {
                put("type", "click")
                put("target", action.targetLabel)
            }
            is AgentAction.TypeText -> buildJsonObject {
                put("type", "type")
                put("text", action.text)
                if (action.submit) put("submit", true)
            }
            is AgentAction.WaitForUi -> buildJsonObject {
                put("type", "wait")
                put("seconds", (action.durationMs / 1000L).coerceIn(1L, 5L).toInt())
            }
            is AgentAction.Scroll -> buildJsonObject {
                put("type", "scroll")
                put("direction", action.direction.name)
            }
            is AgentAction.GlobalNavigation -> buildJsonObject {
                put("type", "global_nav")
                put("nav", action.action.name)
            }
            AgentAction.ReadScreen -> buildJsonObject { put("type", "read_screen") }
            is AgentAction.WebSearch -> buildJsonObject {
                put("type", "web_search")
                put("target", action.query)
            }
            is AgentAction.AdjustVolume -> buildJsonObject {
                put("type", "volume")
                put("direction", action.direction.name)
            }
            is AgentAction.SetAlarm -> buildJsonObject {
                put("type", "alarm")
                put("hour", action.hour)
                put("minute", action.minute)
                action.label?.let { put("text", it) }
            }
            is AgentAction.SetTimer -> buildJsonObject {
                put("type", "timer")
                put("seconds", action.seconds)
                action.label?.let { put("text", it) }
            }
            is AgentAction.ToggleFlashlight -> buildJsonObject {
                put("type", "flashlight")
                action.enabled?.let { put("enabled", it) }
            }
            is AgentAction.DialNumber -> buildJsonObject {
                put("type", "dial")
                put("target", action.query)
            }
            is AgentAction.SpeakResponse -> buildJsonObject {
                put("type", "speak")
                put("text", action.message)
            }
            is AgentAction.AskUser -> buildJsonObject {
                put("type", "ask_user")
                put("question", action.question)
                if (action.quickReplies.isNotEmpty()) {
                    put("options", buildJsonArray { action.quickReplies.forEach { add(JsonPrimitive(it)) } })
                }
            }
            else -> null
        }
    }
}
