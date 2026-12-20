package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.model.VolumeDirection
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Plug-in contract for an on-device LLM runtime (e.g., MediaPipe LLM Inference with Gemma 2B/3,
 * llama.cpp JNI with Qwen2.5/Llama-3.2, or MLC-LLM).
 * Everything stays 100% local without cloud calls.
 */
interface LlmInferenceProvider {
    val providerName: String
    val isAvailable: Boolean

    suspend fun generate(systemPrompt: String, userPrompt: String): Result<String>
}

/**
 * Default placeholder provider shipped in the base APK so the binary stays lightweight
 * while keeping the hybrid architecture ready for an on-device GGUF/Task model.
 */
class StubLocalLlmProvider : LlmInferenceProvider {
    override val providerName: String = "LLM Local (no configurado — listo para MediaPipe/llama.cpp)"
    override val isAvailable: Boolean = false

    override suspend fun generate(systemPrompt: String, userPrompt: String): Result<String> =
        Result.failure(
            IllegalStateException(
                "No hay ningún modelo LLM on-device cargado. Integra MediaPipe LLM Inference o llama.cpp en LlmInferenceProvider."
            )
        )
}

@Serializable
internal data class LlmActionDto(
    val type: String,
    val target: String? = null,
    val text: String? = null,
    val direction: String? = null,
    val nav: String? = null,
    val hour: Int? = null,
    val minute: Int? = null,
    val seconds: Int? = null,
    val enabled: Boolean? = null,
    val submit: Boolean = false,
    val longClick: Boolean = false
)

@Serializable
internal data class LlmPlanDto(
    val summary: String = "Plan generado por LLM local",
    val confidence: Float = 0.75f,
    val actions: List<LlmActionDto> = emptyList()
)

/**
 * Builds compact prompts with the current Accessibility UI tree and parses strict JSON plans
 * returned by any on-device [LlmInferenceProvider].
 */
class LocalLlmInterpreter(
    private val provider: LlmInferenceProvider,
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
        appendLine("Comando del usuario: \"$utterance\"")
        if (snapshot != null && snapshot.nodes.isNotEmpty()) {
            appendLine("App activa: ${snapshot.packageName ?: "desconocida"}")
            appendLine("Elementos visibles interactivos:")
            snapshot.nodes
                .filter { it.displayLabel.isNotBlank() || it.isEditable }
                .take(25)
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
        val dto = runCatching { json.decodeFromString<LlmPlanDto>(jsonBlock) }.getOrNull() ?: return null
        val mappedActions = dto.actions.mapNotNull(::mapAction)
        if (mappedActions.isEmpty()) return null

        return AgentActionPlan(
            actions = mappedActions,
            source = InterpretationSource.LOCAL_LLM,
            confidence = dto.confidence.coerceIn(0f, 1f),
            summary = dto.summary.ifBlank { "Acción interpretada por LLM local" },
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

    private fun mapAction(dto: LlmActionDto): AgentAction? = when (dto.type.lowercase()) {
        "global_nav", "navigation" -> {
            val nav = dto.nav?.uppercase()?.let { runCatching { GlobalNavAction.valueOf(it) }.getOrNull() }
            nav?.let { AgentAction.GlobalNavigation(it) }
        }
        "click", "tap" -> dto.target?.takeIf { it.isNotBlank() }?.let {
            AgentAction.ClickElement(query = it, longClick = dto.longClick)
        }
        "type", "input" -> dto.text?.takeIf { it.isNotBlank() }?.let {
            AgentAction.TypeText(text = it, submit = dto.submit)
        }
        "search_in_app" -> dto.target?.takeIf { it.isNotBlank() }?.let {
            AgentAction.SearchInApp(query = it, openMatch = true)
        }
        "wait" -> AgentAction.WaitForUi(durationMs = (dto.seconds ?: 1).coerceIn(1, 5) * 1000L)
        "scroll", "swipe" -> {
            val dir = dto.direction?.uppercase()?.let { runCatching { ScrollDirection.valueOf(it) }.getOrNull() }
            dir?.let { AgentAction.Scroll(it) }
        }
        "read_screen" -> AgentAction.ReadScreen
        "open_app" -> dto.target?.takeIf { it.isNotBlank() }?.let { AgentAction.OpenApp(it) }
        "volume" -> {
            val dir = dto.direction?.uppercase()?.let { runCatching { VolumeDirection.valueOf(it) }.getOrNull() }
            dir?.let { AgentAction.AdjustVolume(it) }
        }
        "alarm" -> if (dto.hour != null && dto.hour in 0..23) {
            AgentAction.SetAlarm(dto.hour, (dto.minute ?: 0).coerceIn(0, 59), dto.text)
        } else null
        "timer" -> dto.seconds?.takeIf { it > 0 }?.let { AgentAction.SetTimer(it, dto.text) }
        "flashlight" -> AgentAction.ToggleFlashlight(dto.enabled)
        "web_search" -> dto.target?.takeIf { it.isNotBlank() }?.let { AgentAction.WebSearch(it) }
        "dial" -> dto.target?.takeIf { it.isNotBlank() }?.let { AgentAction.DialNumber(it) }
        "speak" -> dto.text?.takeIf { it.isNotBlank() }?.let { AgentAction.SpeakResponse(it) }
        else -> null
    }

    companion object {
        const val SYSTEM_PROMPT = """Eres VozAgent, un agente de control Android 100% local sin root.
Convierte el comando en español y el árbol de pantalla en un JSON estricto sin texto adicional.
Esquema:
{"summary":"resumen breve","confidence":0.9,"actions":[{"type":"..."}]}
Tipos válidos:
- global_nav (nav: BACK|HOME|RECENTS|NOTIFICATIONS|QUICK_SETTINGS|SCREENSHOT|LOCK_SCREEN)
- click (target: "texto visible", longClick: false)
- type (text: "texto a escribir", submit: false)
- scroll (direction: UP|DOWN|LEFT|RIGHT)
- read_screen
- open_app (target: "nombre de app")
- volume (direction: UP|DOWN|MUTE|MAX)
- alarm (hour: 0-23, minute: 0-59, text: "etiqueta opcional")
- timer (seconds: entero > 0)
- flashlight (enabled: true|false|null)
- web_search (target: "consulta")
- dial (target: "numero")
- speak (text: "respuesta al usuario")"""
    }
}
