package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.executor.ScreenTargetResolver
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.nlu.SpanishTextNormalizer

/**
 * Specialized Offline Skill: **Objective Intent & Screen Grounding Verifier**.
 *
 * Serves two complementary roles:
 * 1. Supplies the structured, critical [GROUNDING_SKILL_SYSTEM_PROMPT] for any local on-device
 *    LLM (MediaPipe Gemma/Qwen `.task` + LoRA) so the model evaluates whether the visible UI
 *    objectively matches the user's request before emitting actions.
 * 2. Runs a deterministic, zero-latency objective alignment check ([verifyPlanAgainstScreen])
 *    on EVERY plan (from rules, embedded ML, or local LLM) so VozAgent NEVER executes blind
 *    actions on the wrong screen (e.g. self-clicking VozAgent, clicking WhatsApp Statuses when
 *    a chat was requested, or typing/sending where no composer exists).
 */
object ScreenGroundingSkill {

    enum class AlignmentVerdict {
        /** Screen evidence objectively supports executing the plan. */
        ALIGNED,
        /** Screen does NOT support the requested action; ask user with real visible options. */
        MISMATCH,
        /** Multiple plausible targets exist or app context is ambiguous. */
        NEEDS_USER_DECISION
    }

    data class GroundingReport(
        val verdict: AlignmentVerdict,
        val reason: String,
        val question: String = "",
        val quickReplies: List<String> = emptyList(),
        val proposedActions: List<AgentAction> = emptyList(),
        val proposedSummary: String? = null
    )

    /**
     * Specialized Skill Prompt (100% offline, Spanish) engineered for local LLMs (Gemma 3 1B / Qwen 2.5)
     * to force objective, critical verification of what the user asked vs. what is actually on screen.
     */
    const val GROUNDING_SKILL_SYSTEM_PROMPT: String = """
Eres VozAgent (Skill de Comprensión y Verificación Objetiva de Pantalla), un agente conversacional 100% local que controla Android sin root.

PROTOCOLO OBLIGATORIO EN 4 PASOS ANTES DE RESPONDER:
1. INTENCIÓN REAL: Identifica qué quiere lograr el usuario (abrir una app, entrar a un chat/elemento concreto, escribir texto, enviar, desplazarse, volver o consultar).
2. EVIDENCIA EN PANTALLA: Revisa `App activa` y la lista real de `Elementos visibles interactivos`. Distingue contenido real (chats, videos, botones) de ruido (Estados/Novedades de WhatsApp, Meta AI, pestañas inferiores o la propia pantalla de VozAgent).
3. JUICIO OBJETIVO:
   - ¿La pantalla actual realmente corresponde a lo que pide el usuario?
   - NUNCA intentes tocar elementos de una app externa si `App activa` es `com.vozagent.app`. Primero abre la app correcta (`open_app`) o pregunta al usuario.
   - NUNCA envíes ni escribas un mensaje si no existe un campo `[editable]` o botón de envío visible en la pantalla actual.
   - En WhatsApp, si el usuario pide un chat, IGNORA resultados que digan "Estado de...", "actualizaciones nuevas", "Novedades" o "Meta AI".
   - Si la petición es ambigua o no coincide objetivamente con lo que hay en pantalla, usa `ask_user` mencionando 2 o 3 elementos REALES visibles en pantalla.
4. SALIDA ESTRICTA: Responde ÚNICAMENTE con un objeto JSON válido (sin texto ni markdown fuera del JSON):
{"summary":"resumen corto","confidence":0.88,"grounding":"aligned|mismatch|ambiguous","actions":[...]}

Acciones permitidas:
- {"type":"open_app","app":"WhatsApp"}
- {"type":"search_in_app","query":"Amor","open_match":true}
- {"type":"click","query":"Enviar","long_click":false}
- {"type":"type_text","text":"Hola","submit":false}
- {"type":"scroll","direction":"down|up|left|right"}
- {"type":"global_nav","action":"back|home|recents|notifications|quick_settings|screenshot"}
- {"type":"read_screen"}
- {"type":"web_search","query":"clima hoy"}
- {"type":"dial","query":"Mamá"}
- {"type":"wait","duration_ms":1400}
- {"type":"ask_user","question":"Pregunta clara basada en lo que ves en pantalla","quick_replies":["Opción 1","Opción 2","Cancelar"]}
- {"type":"speak","message":"Respuesta breve al usuario"}
"""

    /**
     * Objective pre-execution verification comparing [plan] against the live [snapshot].
     * Returns [AlignmentVerdict.ALIGNED] when execution should proceed, or a critical
     * [AlignmentVerdict.MISMATCH] / [AlignmentVerdict.NEEDS_USER_DECISION] with a real
     * screen-grounded question.
     */
    fun verifyPlanAgainstScreen(
        plan: AgentActionPlan,
        snapshot: UiScreenSnapshot?,
        screenContext: ScreenContext = ScreenContextAnalyzer.analyze(snapshot)
    ): GroundingReport {
        val firstAction = plan.actions.firstOrNull()
            ?: return GroundingReport(AlignmentVerdict.ALIGNED, "empty_plan")

        // Actions that navigate away or don't depend on current screen controls are always aligned
        when (firstAction) {
            is AgentAction.OpenApp,
            is AgentAction.GlobalNavigation,
            is AgentAction.WebSearch,
            is AgentAction.DialNumber,
            is AgentAction.AdjustVolume,
            is AgentAction.SetAlarm,
            is AgentAction.SetTimer,
            is AgentAction.ToggleFlashlight,
            is AgentAction.ReadScreen,
            is AgentAction.AskUser,
            is AgentAction.SpeakResponse,
            is AgentAction.LearnAlias,
            is AgentAction.LearnRoutine,
            is AgentAction.SelectDisambiguatedOption,
            is AgentAction.WaitForUi,
            AgentAction.EndConversationSession,
            AgentAction.PauseListening,
            AgentAction.StopAgent,
            AgentAction.RepeatLast,
            AgentAction.ShowHelp -> {
                return GroundingReport(AlignmentVerdict.ALIGNED, "screen_independent_action")
            }

            is AgentAction.Scroll -> {
                if (screenContext.isVozAgent) {
                    return GroundingReport(
                        verdict = AlignmentVerdict.MISMATCH,
                        reason = "scroll_inside_vozagent",
                        question = "Estoy viendo la pantalla de VozAgent. ¿En qué aplicación quieres que me desplace?",
                        quickReplies = listOf("Abre WhatsApp", "Ir al inicio", "Cancelar")
                    )
                }
                return GroundingReport(AlignmentVerdict.ALIGNED, "scroll_external_app")
            }

            is AgentAction.SearchInApp -> {
                if (screenContext.isVozAgent || screenContext.category == ScreenAppCategory.LAUNCHER) {
                    return GroundingReport(
                        verdict = AlignmentVerdict.MISMATCH,
                        reason = "search_in_vozagent_or_launcher",
                        question = "Quieres buscar «${firstAction.query}», pero estoy en ${screenContext.appDisplayName}. ¿Lo busco en WhatsApp o en Google?",
                        quickReplies = listOf(
                            "Abre WhatsApp y busca ${firstAction.query}",
                            "Busca ${firstAction.query} en Google",
                            "Cancelar"
                        )
                    )
                }
                return GroundingReport(AlignmentVerdict.ALIGNED, "search_in_external_app")
            }

            is AgentAction.ClickElement -> {
                if (firstAction.confirmed) {
                    return GroundingReport(AlignmentVerdict.ALIGNED, "user_confirmed_click")
                }
                if (screenContext.isVozAgent) {
                    return GroundingReport(
                        verdict = AlignmentVerdict.MISMATCH,
                        reason = "click_inside_vozagent",
                        question = "Sigo dentro de VozAgent, así que no voy a tocar «${firstAction.query}» aquí. ¿Qué aplicación quieres abrir primero?",
                        quickReplies = listOf("Abre WhatsApp", "Abre YouTube", "Cancelar")
                    )
                }
                // Check WhatsApp/messaging status-only trap before clicking
                val pkg = snapshot?.packageName
                val nodes = snapshot?.nodes.orEmpty()
                if (nodes.isNotEmpty()) {
                    val normQuery = SpanishTextNormalizer.normalize(firstAction.query)
                    val resolved = ScreenTargetResolver.resolveDistinctTargets(
                        packageName = pkg,
                        nodes = nodes,
                        rawQuery = firstAction.query,
                        mode = ScreenTargetResolver.TargetMode.GENERAL_ELEMENT,
                        minimumScore = 0.55,
                        maxResults = 3
                    )
                    if (resolved.isEmpty() && normQuery != "enviar" && normQuery != "buscar") {
                        // Delegate to existing ScreenContextAnalyzer mismatch check (e.g. send without composer)
                        ScreenContextAnalyzer.checkActionMismatchWithScreen(firstAction, screenContext)?.let { mismatch ->
                            return GroundingReport(
                                verdict = AlignmentVerdict.MISMATCH,
                                reason = "context_mismatch",
                                question = mismatch.prompt,
                                quickReplies = mismatch.quickReplies,
                                proposedActions = mismatch.proposedActions.orEmpty(),
                                proposedSummary = mismatch.proposedSummary
                            )
                        }
                    }
                }
                ScreenContextAnalyzer.checkActionMismatchWithScreen(firstAction, screenContext)?.let { mismatch ->
                    return GroundingReport(
                        verdict = AlignmentVerdict.MISMATCH,
                        reason = "action_mismatch",
                        question = mismatch.prompt,
                        quickReplies = mismatch.quickReplies,
                        proposedActions = mismatch.proposedActions.orEmpty(),
                        proposedSummary = mismatch.proposedSummary
                    )
                }
                return GroundingReport(AlignmentVerdict.ALIGNED, "click_aligned")
            }

            is AgentAction.TypeText -> {
                if (firstAction.confirmed) {
                    return GroundingReport(AlignmentVerdict.ALIGNED, "user_confirmed_type")
                }
                ScreenContextAnalyzer.checkActionMismatchWithScreen(firstAction, screenContext)?.let { mismatch ->
                    return GroundingReport(
                        verdict = AlignmentVerdict.MISMATCH,
                        reason = "type_mismatch",
                        question = mismatch.prompt,
                        quickReplies = mismatch.quickReplies,
                        proposedActions = mismatch.proposedActions.orEmpty(),
                        proposedSummary = mismatch.proposedSummary
                    )
                }
                return GroundingReport(AlignmentVerdict.ALIGNED, "type_aligned")
            }
        }
    }
}
