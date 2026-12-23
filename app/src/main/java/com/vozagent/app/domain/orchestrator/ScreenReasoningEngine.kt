package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.executor.ScreenTargetResolver
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlin.math.abs

/**
 * Phase 1 Offline Screen Reasoning & Question-Answering Engine (<5 ms, 100% local).
 *
 * Instead of treating every utterance as a static command or falling back to "search this whole
 * question", this engine inspects the structured Accessibility UI tree (rows, unread badges,
 * message bubbles, active screen role) and answers natural Spanish questions with real screen
 * evidence + actionable follow-up choices.
 */
object ScreenReasoningEngine {

    data class SemanticRow(
        val title: String,
        val preview: String = "",
        val unreadCount: Int = 0,
        val centerY: Int = Int.MAX_VALUE,
        val isPreferredChatRow: Boolean = false
    )

    private val chromeNoisePhrases = setOf(
        "whatsapp", "whatsapp business", "telegram", "messenger", "instagram", "youtube",
        "nuevo chat", "nueva conversacion", "camara", "camera", "buscar", "search",
        "mas opciones", "more options", "chats", "novedades", "estados", "comunidades",
        "llamadas", "todos", "no leidos", "favoritos", "grupos", "archivados",
        "envia mensajes a tu asistente", "envia mensajes a tu asistente.",
        "preguntar a meta ai", "preguntar a meta ai o buscar", "meta ai",
        "atras", "back", "inicio", "home", "recientes", "navegar hacia arriba",
        "borrar todas las notificaciones", "silenciadas", "desactivado"
    )

    private val unreadDescRegex = Regex(
        """(\d+)\s*(?:mensajes?\s*(?:no\s*leidos?|nuevos?|sin\s*leer)|chats?\s*no\s*leidos?|notificaciones?|unread)""",
        RegexOption.IGNORE_CASE
    )

    private val standaloneTimeRegex = Regex("""^\d{1,2}:\d{2}(\s*[ap]\.?\s*m\.?)?$""", RegexOption.IGNORE_CASE)

    /**
     * Attempts to answer a natural question about the current screen using live UI evidence.
     * Returns `null` if the utterance is a normal imperative command (so rules/ML/LLM handle it).
     */
    fun tryReasonAboutScreen(
        utterance: String,
        snapshot: UiScreenSnapshot?,
        context: ScreenContext = ScreenContextAnalyzer.analyze(snapshot)
    ): AgentActionPlan? {
        val norm = SpanishTextNormalizer.normalize(utterance)
        if (norm.isBlank()) return null

        // 1. Conversational check-in ("me escuchas", "estas ahi")
        if (isPresenceCheck(norm)) {
            val location = if (context.isVozAgent) "estoy en VozAgent" else "veo ${context.appDisplayName}"
            return askPlan(
                utterance = utterance,
                summary = "Confirmación de escucha",
                question = "Sí, te escucho bien. Ahora mismo $location. ¿Qué necesitas hacer?",
                quickReplies = if (context.isVozAgent) listOf("Abrir WhatsApp", "Ir al inicio") else listOf("Leer pantalla", "Cancelar")
            )
        }

        // 2. Unread / new chats or messages question
        if (isUnreadOrNewChatsQuestion(norm)) {
            return answerUnreadChatsQuestion(utterance, snapshot, context)
        }

        // 3. Read latest messages in an open chat
        if (isLatestMessageQuestion(norm)) {
            return answerLatestMessageQuestion(utterance, snapshot, context)
        }

        // 4. Location / orientation question ("donde estoy", "en que app estoy")
        if (isLocationQuestion(norm)) {
            return answerLocationQuestion(utterance, snapshot, context)
        }

        // 5. Semantic content inspection ("que chats ves", "que opciones tengo", "que hay en esta app")
        if (isScreenContentQuestion(norm)) {
            return answerScreenContentQuestion(utterance, snapshot, context)
        }

        return null
    }

    /**
     * Detects conversational questions / observations that should NEVER be suggested as a literal
     * search query (e.g. "tengo chats nuevos en esta aplicación" or "se estabilizó y no tengo chats nuevos").
     */
    fun looksLikeConversationalQuestionOrStatement(utterance: String): Boolean {
        val norm = SpanishTextNormalizer.normalize(utterance)
        if (norm.isBlank()) return false
        val tokens = norm.split(" ").filter { it.isNotBlank() }
        if (tokens.size >= 5) {
            val questionStarters = setOf(
                "tengo", "hay", "quien", "quienes", "cuantos", "cuantas", "que", "cual", "cuales",
                "como", "donde", "porque", "por", "sabes", "puedes", "dime", "crees", "ves",
                "esta", "estan", "estoy", "me", "se", "no"
            )
            if (tokens.first() in questionStarters) return true
        }
        return norm.contains("tengo chats") ||
            norm.contains("mensajes nuevos") ||
            norm.contains("sin leer") ||
            norm.contains("esta aplicacion") ||
            norm.contains("en esta pantalla")
    }

    /**
     * Extracts clean, human-meaningful content rows from [snapshot], stripping app-bar chrome,
     * Meta AI prompts, filter chips, and VozAgent's own notifications.
     */
    fun extractContentRows(snapshot: UiScreenSnapshot?): List<SemanticRow> {
        val nodes = snapshot?.nodes.orEmpty()
        if (nodes.isEmpty()) return emptyList()
        val pkg = snapshot?.packageName

        val usefulNodes = nodes.filter { node ->
            if (node.isEditable) return@filter false
            val label = node.displayLabel.trim()
            if (label.isBlank()) return@filter false
            val norm = SpanishTextNormalizer.normalize(label)
            if (norm.isBlank() || norm in chromeNoisePhrases) return@filter false
            if (norm.startsWith("estado de ") ||
                norm.contains("actualizaciones nuevas") ||
                norm.startsWith("ejecutando:") ||
                norm.startsWith("vozagent activo") ||
                norm.contains("meta ai")
            ) {
                return@filter false
            }
            true
        }
        if (usefulNodes.isEmpty()) return emptyList()

        // Group nodes into horizontal visual rows using Y coordinate when bounds are available
        val grouped = mutableListOf<MutableList<UiNodeInfo>>()
        val rowBandPx = 95
        for (node in usefulNodes) {
            if (node.hasValidBounds) {
                val existing = grouped.firstOrNull { grp ->
                    val ref = grp.firstOrNull { it.hasValidBounds } ?: return@firstOrNull false
                    abs(ref.centerY - node.centerY) < rowBandPx
                }
                if (existing != null) {
                    existing.add(node)
                } else {
                    grouped.add(mutableListOf(node))
                }
            } else {
                grouped.add(mutableListOf(node))
            }
        }

        val rows = mutableListOf<SemanticRow>()
        for (group in grouped) {
            var unread = 0
            var titleNode: UiNodeInfo? = null
            var previewText = ""
            var preferredChat = false

            for (n in group) {
                val id = n.viewIdResourceName?.lowercase().orEmpty()
                val label = n.displayLabel.trim()
                val norm = SpanishTextNormalizer.normalize(label)

                // Check unread badge by resource ID
                if (id.contains("message_count") || id.contains("unread") || id.contains("badge_count")) {
                    unread = maxOf(unread, parseLeadingCount(label).coerceAtLeast(1))
                    continue
                }

                // Check unread count in contentDescription / text
                val regexMatch = unreadDescRegex.find(norm)
                if (regexMatch != null) {
                    unread = maxOf(unread, regexMatch.groupValues[1].toIntOrNull() ?: 1)
                } else if (norm.contains("no leido") || norm.contains("sin leer") || norm.contains("nuevo mensaje")) {
                    unread = maxOf(unread, 1)
                }

                // Standalone small numeric badge sitting alongside a contact title
                if (label.all { it.isDigit() } && label.length <= 3 && group.size >= 2) {
                    val num = label.toIntOrNull() ?: 0
                    if (num in 1..999) {
                        unread = maxOf(unread, num)
                        continue
                    }
                }

                if (standaloneTimeRegex.matches(label)) continue

                // Prefer explicit contact/chat name resource IDs
                val isTitleId = id.contains("contact_name") ||
                    id.contains("row_title") ||
                    id.contains("title") ||
                    id.contains("name")
                val isPreviewId = id.contains("single_msg") ||
                    id.contains("message_preview") ||
                    id.contains("subtitle") ||
                    id.contains("snippet")

                if (isTitleId) {
                    titleNode = n
                    if (id.contains("conversations_row_contact_name")) preferredChat = true
                } else if (isPreviewId && previewText.isBlank()) {
                    previewText = label
                } else if (titleNode == null && label.length <= 44) {
                    titleNode = n
                } else if (previewText.isBlank() && n !== titleNode) {
                    previewText = label
                }
            }

            val chosen = titleNode ?: continue
            val cleanTitle = ScreenTargetResolver.cleanOptionLabel(pkg, chosen.displayLabel)
                .replace(unreadDescRegex, "")
                .trim()
            if (cleanTitle.length < 2 || SpanishTextNormalizer.normalize(cleanTitle) in chromeNoisePhrases) {
                continue
            }
            val centerY = group.firstOrNull { it.hasValidBounds }?.centerY ?: Int.MAX_VALUE
            rows.add(
                SemanticRow(
                    title = cleanTitle,
                    preview = previewText.take(65),
                    unreadCount = unread,
                    centerY = centerY,
                    isPreferredChatRow = preferredChat
                )
            )
        }

        return rows
            .distinctBy { SpanishTextNormalizer.normalize(it.title) }
            .sortedBy { it.centerY }
    }

    private fun answerUnreadChatsQuestion(
        utterance: String,
        snapshot: UiScreenSnapshot?,
        context: ScreenContext
    ): AgentActionPlan {
        if (context.isVozAgent || context.category == ScreenAppCategory.LAUNCHER) {
            return askPlan(
                utterance = utterance,
                summary = "Revisar chats nuevos",
                question = "Ahora mismo estoy en ${context.appDisplayName}, no dentro de tus chats. ¿Quieres que abra WhatsApp para revisar si tienes mensajes sin leer?",
                quickReplies = listOf("Abrir WhatsApp", "Cancelar"),
                proposedActions = listOf(AgentAction.OpenApp("whatsapp"))
            )
        }

        val nodes = snapshot?.nodes.orEmpty()
        val waChatsTab = ScreenTargetResolver.findWhatsAppChatsTabIfNeeded(snapshot?.packageName, nodes)
        if (waChatsTab != null) {
            return askPlan(
                utterance = utterance,
                summary = "Ir a pestaña Chats",
                question = "En WhatsApp estás en otra pestaña y no en la lista de Chats. ¿Quieres que entre a Chats para revisar si tienes mensajes nuevos?",
                quickReplies = listOf("Toca Chats", "Cancelar"),
                proposedActions = listOf(AgentAction.ClickElement("Chats"))
            )
        }

        if (context.hasMessageComposer) {
            return askPlan(
                utterance = utterance,
                summary = "Dentro de un chat abierto",
                question = "Estás dentro de una conversación abierta en ${context.appDisplayName}, no en la lista de chats. ¿Quieres que vuelva atrás para revisar si tienes chats nuevos?",
                quickReplies = listOf("Volver atrás", "Leer últimos mensajes", "Cancelar"),
                proposedActions = listOf(AgentAction.GlobalNavigation(GlobalNavAction.BACK))
            )
        }

        val rows = extractContentRows(snapshot)
        val unreadRows = rows.filter { it.unreadCount > 0 }

        // Also check if the "Chats" bottom tab itself displays an unread badge count (e.g. "Chats, 3 mensajes no leídos")
        val tabUnreadTotal = detectTabUnreadCount(nodes)

        return when {
            unreadRows.isNotEmpty() -> {
                val listText = unreadRows.take(4).joinToString(", ") { row ->
                    val countLabel = if (row.unreadCount == 1) "1 nuevo" else "${row.unreadCount} nuevos"
                    "${row.title} ($countLabel)"
                }
                val first = unreadRows.first()
                val quick = unreadRows.take(2).map { "Abrir ${it.title}" } + "Cancelar"
                askPlan(
                    utterance = utterance,
                    summary = "${unreadRows.size} chats sin leer en ${context.appDisplayName}",
                    question = "En ${context.appDisplayName} veo ${unreadRows.size} ${if (unreadRows.size == 1) "chat con mensajes nuevos" else "chats con mensajes sin leer"}: $listText. ¿Quieres que abra el de ${first.title}?",
                    quickReplies = quick,
                    proposedActions = listOf(AgentAction.SearchInApp(first.title, openMatch = true))
                )
            }

            tabUnreadTotal > 0 -> {
                askPlan(
                    utterance = utterance,
                    summary = "$tabUnreadTotal sin leer fuera de vista",
                    question = "La pestaña de ${context.appDisplayName} indica $tabUnreadTotal sin leer, pero no aparecen en la parte superior visible. ¿Quieres que baje la pantalla o filtre por No leídos?",
                    quickReplies = listOf("Bajar", "Toca No leídos", "Cancelar"),
                    proposedActions = listOf(AgentAction.Scroll(ScrollDirection.DOWN))
                )
            }

            rows.isNotEmpty() -> {
                val visibleNames = rows.take(4).joinToString(", ") { it.title }
                val first = rows.first()
                askPlan(
                    utterance = utterance,
                    summary = "Sin chats nuevos visibles en ${context.appDisplayName}",
                    question = "Revisé los elementos visibles en ${context.appDisplayName} ($visibleNames) y no veo ningún mensaje nuevo sin leer en esta pantalla. ¿Quieres que baje para revisar más abajo o que abra ${first.title}?",
                    quickReplies = listOf("Bajar", "Abrir ${first.title}", "Cancelar"),
                    proposedActions = listOf(AgentAction.Scroll(ScrollDirection.DOWN))
                )
            }

            else -> {
                askPlan(
                    utterance = utterance,
                    summary = "Sin filas de chats visibles",
                    question = "Estoy en ${context.appDisplayName}, pero en esta vista no logro ver la lista de chats. ¿Quieres que baje, vuelva atrás o lea la pantalla completa?",
                    quickReplies = listOf("Volver atrás", "Bajar", "Leer pantalla"),
                    proposedActions = listOf(AgentAction.Scroll(ScrollDirection.DOWN))
                )
            }
        }
    }

    private fun answerLatestMessageQuestion(
        utterance: String,
        snapshot: UiScreenSnapshot?,
        context: ScreenContext
    ): AgentActionPlan {
        if (!context.hasMessageComposer) {
            return answerUnreadChatsQuestion(utterance, snapshot, context)
        }
        val nodes = snapshot?.nodes.orEmpty()
        val composerTopY = nodes.filter { it.isEditable && it.hasValidBounds }.minOfOrNull { it.boundsTop } ?: Int.MAX_VALUE

        val messages = nodes
            .filter { !it.isEditable }
            .filter { !it.hasValidBounds || it.boundsBottom < composerTopY }
            .map { it.displayLabel.trim() }
            .filter { lbl ->
                lbl.length in 2..180 &&
                    !standaloneTimeRegex.matches(lbl) &&
                    SpanishTextNormalizer.normalize(lbl) !in chromeNoisePhrases
            }
            .distinct()
            .takeLast(3)

        if (messages.isEmpty()) {
            return askPlan(
                utterance = utterance,
                summary = "Sin mensajes legibles",
                question = "Estoy dentro del chat en ${context.appDisplayName}, pero no veo texto de mensajes recientes en pantalla. ¿Quieres que suba un poco para leer mensajes anteriores?",
                quickReplies = listOf("Subir", "Cancelar"),
                proposedActions = listOf(AgentAction.Scroll(ScrollDirection.UP))
            )
        }

        val quoted = messages.joinToString(" · ") { "«$it»" }
        return askPlan(
            utterance = utterance,
            summary = "Últimos mensajes leídos",
            question = "Los últimos mensajes visibles dicen: $quoted. ¿Quieres que le escriba una respuesta o hacemos otra cosa?",
            quickReplies = listOf("Volver atrás", "Cancelar")
        )
    }

    private fun answerLocationQuestion(
        utterance: String,
        snapshot: UiScreenSnapshot?,
        context: ScreenContext
    ): AgentActionPlan {
        val role = when {
            context.isVozAgent -> "la pantalla principal de VozAgent"
            context.hasMessageComposer -> "una conversación abierta de ${context.appDisplayName}"
            context.category == ScreenAppCategory.MESSAGING -> "la lista de chats de ${context.appDisplayName}"
            context.category == ScreenAppCategory.LAUNCHER -> "la pantalla de inicio del celular"
            else -> context.appDisplayName
        }
        val rows = extractContentRows(snapshot).take(3).map { it.title }
        val details = if (rows.isNotEmpty()) " Veo: ${rows.joinToString(", ")}." else ""
        return askPlan(
            utterance = utterance,
            summary = "Ubicación actual: ${context.appDisplayName}",
            question = "Ahora mismo estás en $role.$details ¿Qué deseas hacer aquí?",
            quickReplies = listOf("Leer pantalla", "Ir al inicio", "Cancelar")
        )
    }

    private fun answerScreenContentQuestion(
        utterance: String,
        snapshot: UiScreenSnapshot?,
        context: ScreenContext
    ): AgentActionPlan {
        val rows = extractContentRows(snapshot)
        if (rows.isEmpty()) {
            val fallbackHighlights = context.visibleHighlights.take(4)
            val text = if (fallbackHighlights.isNotEmpty()) {
                "En ${context.appDisplayName} veo: ${fallbackHighlights.joinToString(", ")}. ¿Cuál quieres abrir o qué acción deseas hacer?"
            } else {
                "Estoy en ${context.appDisplayName}, pero no encuentro elementos legibles en esta vista. ¿Quieres que baje o vuelva atrás?"
            }
            return askPlan(
                utterance = utterance,
                summary = "Resumen de ${context.appDisplayName}",
                question = text,
                quickReplies = listOf("Bajar", "Volver atrás", "Cancelar")
            )
        }

        val summaryList = rows.take(5).joinToString(", ") { row ->
            if (row.unreadCount > 0) "${row.title} (${row.unreadCount} sin leer)" else row.title
        }
        val quick = rows.take(2).map { "Abrir ${it.title}" } + listOf("Bajar", "Cancelar")
        return askPlan(
            utterance = utterance,
            summary = "Contenido visible en ${context.appDisplayName}",
            question = "En ${context.appDisplayName} veo principalmente: $summaryList. ¿Cuál quieres abrir o qué deseas hacer?",
            quickReplies = quick,
            proposedActions = listOf(AgentAction.SearchInApp(rows.first().title, openMatch = true))
        )
    }

    private fun detectTabUnreadCount(nodes: List<UiNodeInfo>): Int {
        for (n in nodes) {
            val norm = SpanishTextNormalizer.normalize(n.displayLabel)
            if (norm.startsWith("chats")) {
                val m = unreadDescRegex.find(norm)
                if (m != null) return m.groupValues[1].toIntOrNull() ?: 1
                val digits = Regex("""\b(\d{1,3})\b""").find(norm)?.groupValues?.get(1)?.toIntOrNull()
                if (digits != null && digits > 0) return digits
            }
        }
        return 0
    }

    private fun parseLeadingCount(text: String): Int =
        Regex("""(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun isPresenceCheck(norm: String): Boolean =
        norm in setOf("me escuchas", "estas escuchando", "estas ahi", "hola agente", "sigues ahi", "funcionas")

    private fun isUnreadOrNewChatsQuestion(norm: String): Boolean =
        norm.contains("chats nuevos") ||
            norm.contains("chat nuevo") ||
            norm.contains("mensajes nuevos") ||
            norm.contains("mensaje nuevo") ||
            norm.contains("sin leer") ||
            norm.contains("no leidos") ||
            norm.contains("quien me escribio") ||
            norm.contains("alguien me escribio") ||
            norm.contains("hay mensajes") ||
            norm.contains("tengo mensajes") ||
            norm.contains("tengo notificaciones") ||
            norm.contains("hay algo nuevo")

    private fun isLatestMessageQuestion(norm: String): Boolean =
        norm.contains("ultimo mensaje") ||
            norm.contains("ultimos mensajes") ||
            norm.contains("que me escribio") ||
            norm.contains("que dijo") ||
            norm.contains("leeme el chat") ||
            norm.contains("lee los mensajes") ||
            norm.contains("que dice el mensaje")

    private fun isLocationQuestion(norm: String): Boolean =
        norm.contains("donde estoy") ||
            norm.contains("en que app estoy") ||
            norm.contains("en que aplicacion estoy") ||
            norm.contains("que app esta abierta") ||
            norm.contains("en que pantalla estoy")

    private fun isScreenContentQuestion(norm: String): Boolean =
        norm.contains("que chats ves") ||
            norm.contains("que chats hay") ||
            norm.contains("que ves en") ||
            norm.contains("que hay en esta") ||
            norm.contains("que opciones hay") ||
            norm.contains("que opciones tengo") ||
            norm.contains("que puedo hacer aqui") ||
            norm.contains("que aparece aqui") ||
            norm.contains("de que trata esta pantalla")

    private fun askPlan(
        utterance: String,
        summary: String,
        question: String,
        quickReplies: List<String>,
        proposedActions: List<AgentAction> = emptyList()
    ): AgentActionPlan = AgentActionPlan(
        actions = listOf(
            AgentAction.AskUser(
                question = question,
                quickReplies = quickReplies,
                proposedActions = proposedActions
            )
        ),
        source = InterpretationSource.EMBEDDED_ML,
        confidence = 0.94f,
        summary = summary,
        rawUtterance = utterance
    )
}
