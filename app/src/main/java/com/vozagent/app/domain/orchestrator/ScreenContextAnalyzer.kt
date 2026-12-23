package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.nlu.SpanishTextNormalizer

enum class ScreenAppCategory {
    VOZ_AGENT,
    MESSAGING,
    BROWSER_OR_SEARCH,
    VIDEO_OR_MUSIC,
    SETTINGS_OR_SYSTEM,
    LAUNCHER,
    OTHER
}

/**
 * Structured understanding of what is ACTUALLY visible on the user's screen right now.
 */
data class ScreenContext(
    val packageName: String?,
    val appDisplayName: String,
    val category: ScreenAppCategory,
    val hasEditableField: Boolean,
    val hasMessageComposer: Boolean,
    val hasSendButton: Boolean,
    val hasSearchBar: Boolean,
    val visibleHighlights: List<String>
) {
    val isVozAgent: Boolean
        get() = category == ScreenAppCategory.VOZ_AGENT

    val supportsMessagingHere: Boolean
        get() = hasMessageComposer || (category == ScreenAppCategory.MESSAGING && (hasEditableField || hasSendButton))
}

/**
 * Critical proposal generated when the user's request does not match what is currently on screen
 * or is ambiguous/incomplete, so VozAgent asks a smart, grounded question instead of acting blindly.
 */
data class CriticalClarification(
    val prompt: String,
    val quickReplies: List<String>,
    val proposedActions: List<AgentAction>? = null,
    val proposedSummary: String? = null
)

/**
 * Pure-Kotlin screen context analyzer and critical conversational strategist.
 *
 * Inspects [UiScreenSnapshot] to understand the real app & visible UI controls,
 * preventing messaging-centric assumptions on non-chat apps and grounding follow-up
 * questions in what is actually on screen.
 */
object ScreenContextAnalyzer {

    private const val VOZ_AGENT_PACKAGE = "com.vozagent.app"

    private val messagingPackages = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.facebook.orca",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "org.thoughtcrime.securesms",
        "com.discord"
    )

    private val browserPackages = setOf(
        "com.android.chrome",
        "com.google.android.googlequicksearchbox",
        "com.brave.browser",
        "org.mozilla.firefox",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.sec.android.app.sbrowser",
        "com.duckduckgo.mobile.android"
    )

    private val mediaPackages = setOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.music",
        "com.spotify.music",
        "com.netflix.mediaclient",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.amazon.avod.thirdpartyclient"
    )

    private val friendlyNames: Map<String, String> = mapOf(
        VOZ_AGENT_PACKAGE to "VozAgent",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "com.facebook.orca" to "Messenger",
        "com.google.android.apps.messaging" to "Mensajes",
        "com.android.chrome" to "Chrome",
        "com.google.android.googlequicksearchbox" to "Google",
        "com.google.android.youtube" to "YouTube",
        "com.spotify.music" to "Spotify",
        "com.instagram.android" to "Instagram",
        "com.facebook.katana" to "Facebook",
        "com.google.android.gm" to "Gmail",
        "com.android.settings" to "Ajustes",
        "com.google.android.apps.maps" to "Google Maps",
        "com.google.android.contacts" to "Contactos"
    )

    private val knownAppKeywords: List<Pair<String, String>> = listOf(
        "whatsapp" to "WhatsApp",
        "telegram" to "Telegram",
        "google" to "Google",
        "chrome" to "Chrome",
        "youtube" to "YouTube",
        "spotify" to "Spotify",
        "instagram" to "Instagram",
        "facebook" to "Facebook",
        "messenger" to "Messenger",
        "gmail" to "Gmail",
        "ajustes" to "Ajustes",
        "configuracion" to "Ajustes",
        "camara" to "Cámara",
        "galeria" to "Galería",
        "maps" to "Google Maps",
        "mapas" to "Google Maps",
        "contactos" to "Contactos",
        "telefono" to "Teléfono"
    )

    private val messageComposerHints = listOf(
        "mensaje", "escribe un mensaje", "message", "type a message",
        "responder", "reply", "comentar", "comentario", "escribir mensaje"
    )

    private val searchBarHints = listOf(
        "buscar", "search", "direccion web", "url", "preguntar a meta",
        "escribe una direccion", "buscar en", "google"
    )

    private val sendButtonHints = setOf("enviar", "send", "enviar mensaje", "send message")

    private val uiNoiseLabels = setOf(
        "atras", "back", "navegar hacia arriba", "navigate up", "mas opciones", "more options",
        "inicio", "home", "recientes", "volver", "ok", "cerrar", "close",
        "whatsapp", "nuevo chat", "camara", "buscar", "chats", "novedades", "llamadas", "comunidades",
        "envia mensajes a tu asistente", "preguntar a meta ai", "preguntar a meta ai o buscar", "meta ai",
        "borrar todas las notificaciones", "silenciadas", "desactivado"
    )

    fun analyze(snapshot: UiScreenSnapshot?): ScreenContext {
        val pkg = snapshot?.packageName?.trim()?.takeIf { it.isNotBlank() }
        val nodes = snapshot?.nodes.orEmpty()
        val category = classifyPackage(pkg)
        val displayName = resolveDisplayName(pkg, category)

        val editableNodes = nodes.filter { it.isEditable }
        val hasEditableField = editableNodes.isNotEmpty()

        val hasSearchBar = nodes.any { node ->
            val label = SpanishTextNormalizer.normalize(node.displayLabel)
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            (node.isEditable || node.isClickable) && (
                searchBarHints.any { label.contains(it) } ||
                    resId.contains("search") ||
                    resId.contains("url_bar")
                )
        }

        val hasSendButton = nodes.any { node ->
            val label = SpanishTextNormalizer.normalize(node.displayLabel)
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            !node.isEditable && (
                label in sendButtonHints ||
                    resId.endsWith("/send") ||
                    resId.contains("send_button")
                )
        }

        val hasMessageComposer = editableNodes.any { node ->
            val label = SpanishTextNormalizer.normalize(node.displayLabel)
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            val isSearch = searchBarHints.any { label.contains(it) } ||
                resId.contains("search") ||
                resId.contains("url_bar")
            if (isSearch) {
                false
            } else {
                messageComposerHints.any { label.contains(it) } ||
                    resId.contains("entry") ||
                    resId.contains("compose") ||
                    resId.contains("message") ||
                    (category == ScreenAppCategory.MESSAGING && hasSendButton)
            }
        }

        val highlights = extractHighlights(nodes)

        return ScreenContext(
            packageName = pkg,
            appDisplayName = displayName,
            category = category,
            hasEditableField = hasEditableField,
            hasMessageComposer = hasMessageComposer,
            hasSendButton = hasSendButton,
            hasSearchBar = hasSearchBar,
            visibleHighlights = highlights
        )
    }

    /**
     * Generates a context-appropriate follow-up question after an action completes,
     * tailored to the ACTUAL app and UI elements on screen (never assuming messaging everywhere).
     */
    fun buildPostActionFollowUp(
        lastAction: AgentAction?,
        baseFeedback: String,
        postContext: ScreenContext,
        wasMultiStep: Boolean
    ): String {
        val cleanBase = baseFeedback.trim().ifBlank { "Listo." }

        return when (lastAction) {
            is AgentAction.OpenApp -> when (postContext.category) {
                ScreenAppCategory.MESSAGING ->
                    if (postContext.hasMessageComposer) {
                        "$cleanBase Veo el chat listo para escribir. ¿Qué mensaje quieres redactar o qué deseas hacer?"
                    } else {
                        "$cleanBase ¿Qué chat quieres buscar o abrir?"
                    }

                ScreenAppCategory.BROWSER_OR_SEARCH ->
                    "$cleanBase ¿Qué quieres buscar o leer?"

                ScreenAppCategory.VIDEO_OR_MUSIC ->
                    "$cleanBase ¿Qué video o canción quieres buscar?"

                ScreenAppCategory.SETTINGS_OR_SYSTEM ->
                    "$cleanBase ¿Qué ajuste quieres abrir o cambiar?"

                else -> {
                    val hint = formatHighlightsHint(postContext.visibleHighlights)
                    if (hint.isNotBlank()) {
                        "$cleanBase $hint ¿Qué quieres hacer?"
                    } else {
                        "$cleanBase ¿Qué deseas hacer aquí?"
                    }
                }
            }

            is AgentAction.WebSearch ->
                "$cleanBase ¿Quieres que abra algún resultado, lea la pantalla o baje?"

            is AgentAction.SearchInApp,
            is AgentAction.SelectDisambiguatedOption -> when {
                postContext.hasMessageComposer ->
                    "$cleanBase Veo el campo de mensaje listo. ¿Qué quieres escribirle o prefieres hacer otra cosa?"

                postContext.category == ScreenAppCategory.MESSAGING ->
                    "$cleanBase ¿Qué deseas hacer en esta conversación?"

                postContext.category == ScreenAppCategory.BROWSER_OR_SEARCH ->
                    "$cleanBase ¿Quieres que lea esta página, baje o busque otra cosa?"

                postContext.category == ScreenAppCategory.VIDEO_OR_MUSIC ->
                    "$cleanBase ¿Quieres reproducir esto, buscar otro título o bajar?"

                else -> {
                    val hint = formatHighlightsHint(postContext.visibleHighlights)
                    if (hint.isNotBlank()) {
                        "$cleanBase $hint ¿Qué quieres hacer ahora?"
                    } else {
                        "$cleanBase ¿Qué deseas hacer ahora?"
                    }
                }
            }

            is AgentAction.ClickElement -> {
                if (postContext.hasMessageComposer &&
                    SpanishTextNormalizer.normalize(lastAction.query) in sendButtonHints
                ) {
                    "Mensaje enviado. ¿Deseas hacer algo más?"
                } else if (postContext.hasMessageComposer) {
                    "$cleanBase Veo un campo para escribir. ¿Qué deseas hacer ahora?"
                } else {
                    cleanBase
                }
            }

            else -> {
                if (wasMultiStep) "$cleanBase ¿Qué deseas hacer ahora?" else cleanBase
            }
        }
    }

    /**
     * Checks whether a messaging/typing command makes sense on the current screen.
     * Returns a [CriticalClarification] if the screen clearly does NOT support typing/sending
     * (e.g., user says "enviar mensaje" while inside Google, YouTube, or VozAgent).
     */
    fun checkActionMismatchWithScreen(
        action: AgentAction,
        context: ScreenContext
    ): CriticalClarification? {
        if (context.packageName == null) return null

        val isSendClick = action is AgentAction.ClickElement &&
            SpanishTextNormalizer.normalize(action.query) in sendButtonHints

        if (isSendClick && !context.hasSendButton && !context.supportsMessagingHere) {
            return CriticalClarification(
                prompt = "En ${context.appDisplayName} no veo ningún botón de enviar ni un chat abierto. " +
                    "¿Quieres que abra WhatsApp o prefieres hacer algo aquí en ${context.appDisplayName}?",
                quickReplies = listOf("Abrir WhatsApp", "Leer pantalla", "Cancelar"),
                proposedActions = listOf(AgentAction.OpenApp("whatsapp")),
                proposedSummary = "Abrir WhatsApp"
            )
        }

        if (action is AgentAction.TypeText && context.isVozAgent) {
            return CriticalClarification(
                prompt = "Sigo dentro de VozAgent y aquí no hay un chat o formulario abierto para escribir «${action.text}». " +
                    "¿En qué aplicación quieres escribirlo (por ejemplo WhatsApp o Google)?",
                quickReplies = listOf("Abrir WhatsApp", "Buscar en Google", "Cancelar"),
                proposedActions = listOf(AgentAction.WebSearch(action.text)),
                proposedSummary = "Buscar «${action.text}» en Google"
            )
        }

        if (action is AgentAction.TypeText && !context.hasEditableField && !context.hasSearchBar) {
            return CriticalClarification(
                prompt = "En ${context.appDisplayName} no veo ningún campo de texto abierto para escribir «${action.text}». " +
                    "¿Quieres que abra el buscador aquí, abra WhatsApp o cancelamos?",
                quickReplies = listOf("Buscar aquí", "Abrir WhatsApp", "Cancelar"),
                proposedActions = listOf(AgentAction.SearchInApp(action.text, openMatch = false)),
                proposedSummary = "Buscar «${action.text}» en ${context.appDisplayName}"
            )
        }

        return null
    }

    /**
     * Critically analyzes an utterance that did NOT match a direct deterministic command,
     * comparing what the user said against what is actually visible on screen to ask a smart,
     * helpful question instead of blindly clicking or repeating a generic error.
     */
    fun buildCriticalClarification(
        utterance: String,
        context: ScreenContext
    ): CriticalClarification {
        val norm = SpanishTextNormalizer.normalize(utterance)
        val mentionedApp = detectMentionedApp(norm)

        // 1. User says an app was NOT opened (e.g. "no abriste whatsapp", "no se abrio google")
        val isComplaintAboutNotOpening = (
            norm.contains("no abriste") ||
                norm.contains("no se abrio") ||
                norm.contains("no abrio") ||
                norm.contains("no entraste")
            )
        if (isComplaintAboutNotOpening && mentionedApp != null) {
            val (appKey, appLabel) = mentionedApp
            return CriticalClarification(
                prompt = "Tienes razón, ahora mismo sigo viendo ${context.appDisplayName} y no $appLabel. " +
                    "¿Quieres que intente abrir $appLabel ahora o prefieres hacer otra cosa?",
                quickReplies = listOf("Abrir $appLabel", "Leer pantalla", "Cancelar"),
                proposedActions = listOf(AgentAction.OpenApp(appKey)),
                proposedSummary = "Abrir $appLabel"
            )
        }

        // 2. Utterance mentions messaging + an app/person without clear structure
        // (e.g. "whatsapp y amor enviale un mensaje")
        val mentionsMessageIntent = norm.contains("mensaje") ||
            norm.contains("enviale") ||
            norm.contains("mandale") ||
            norm.contains("escribele")
        if (mentionsMessageIntent) {
            val extractedContact = extractLooseContactForMessaging(norm)
            if (extractedContact != null) {
                val targetApp = mentionedApp?.first ?: "whatsapp"
                val targetAppLabel = mentionedApp?.second ?: "WhatsApp"
                val alreadyInTarget = context.category == ScreenAppCategory.MESSAGING &&
                    SpanishTextNormalizer.normalize(context.appDisplayName).contains(targetApp)
                val proposed = if (alreadyInTarget) {
                    listOf(AgentAction.SearchInApp(extractedContact, openMatch = true))
                } else {
                    listOf(
                        AgentAction.OpenApp(targetApp),
                        AgentAction.WaitForUi(2000L, "Esperando a que abra $targetAppLabel"),
                        AgentAction.SearchInApp(extractedContact, openMatch = true)
                    )
                }
                val locationNote = if (alreadyInTarget) {
                    "Estoy en ${context.appDisplayName}."
                } else {
                    "Ahora mismo estoy en ${context.appDisplayName}, no en $targetAppLabel."
                }
                return CriticalClarification(
                    prompt = "$locationNote Entendí que quieres escribirle a «$extractedContact», pero aún no tengo el texto. " +
                        "¿Quieres que abra el chat de «$extractedContact» en $targetAppLabel y luego me dictas el mensaje?",
                    quickReplies = listOf("Sí, abrir chat", "Cancelar"),
                    proposedActions = proposed,
                    proposedSummary = "Abrir $targetAppLabel y buscar «$extractedContact»"
                )
            }

            if (!context.supportsMessagingHere) {
                return CriticalClarification(
                    prompt = "Ahora mismo estoy en ${context.appDisplayName} y aquí no hay un chat abierto. " +
                        "¿Quieres que abra WhatsApp o me dices a qué contacto quieres escribirle?",
                    quickReplies = listOf("Abrir WhatsApp", "Leer pantalla", "Cancelar"),
                    proposedActions = listOf(AgentAction.OpenApp("whatsapp")),
                    proposedSummary = "Abrir WhatsApp"
                )
            }
        }

        // 3. Utterance mentions another app that is NOT currently in foreground
        if (mentionedApp != null) {
            val (appKey, appLabel) = mentionedApp
            val alreadyInApp = SpanishTextNormalizer.normalize(context.appDisplayName).contains(appKey)
            if (!alreadyInApp) {
                val searchRemainder = extractLooseSearchTopic(norm, appKey)
                if (searchRemainder != null && appKey in setOf("google", "chrome")) {
                    return CriticalClarification(
                        prompt = "Estoy en ${context.appDisplayName}. ¿Quieres que busque «$searchRemainder» en Google?",
                        quickReplies = listOf("Sí, buscar en Google", "Solo abrir $appLabel", "Cancelar"),
                        proposedActions = listOf(AgentAction.WebSearch(searchRemainder)),
                        proposedSummary = "Buscar «$searchRemainder» en Google"
                    )
                }
                return CriticalClarification(
                    prompt = "Ahora mismo estoy en ${context.appDisplayName}, no en $appLabel. " +
                        "¿Quieres que abra $appLabel o prefieres hacer algo en ${context.appDisplayName}?",
                    quickReplies = listOf("Abrir $appLabel", "Leer pantalla", "Cancelar"),
                    proposedActions = listOf(AgentAction.OpenApp(appKey)),
                    proposedSummary = "Abrir $appLabel"
                )
            }
        }

        // 4. Context-grounded question based on the ACTUAL foreground app
        return when (context.category) {
            ScreenAppCategory.VOZ_AGENT -> CriticalClarification(
                prompt = "Sigo dentro de VozAgent y no estoy seguro de qué acción realizar con «$utterance». " +
                    "¿Quieres que abra una aplicación (como WhatsApp o Google) o busque eso en internet?",
                quickReplies = listOf("Buscar en Google", "Abrir WhatsApp", "Cancelar"),
                proposedActions = listOf(AgentAction.WebSearch(utterance)),
                proposedSummary = "Buscar «$utterance» en Google"
            )

            ScreenAppCategory.BROWSER_OR_SEARCH -> CriticalClarification(
                prompt = "Estoy en ${context.appDisplayName}. No entendí un comando directo para «$utterance». " +
                    "¿Quieres que busque «$utterance» en Google, lea la pantalla o baje?",
                quickReplies = listOf("Buscar eso", "Leer pantalla", "Cancelar"),
                proposedActions = listOf(AgentAction.WebSearch(utterance)),
                proposedSummary = "Buscar «$utterance» en Google"
            )

            ScreenAppCategory.VIDEO_OR_MUSIC -> CriticalClarification(
                prompt = "Estoy en ${context.appDisplayName}. ¿Quieres que busque «$utterance» aquí o prefieres hacer otra cosa?",
                quickReplies = listOf("Buscar aquí", "Leer pantalla", "Cancelar"),
                proposedActions = listOf(AgentAction.SearchInApp(utterance, openMatch = true)),
                proposedSummary = "Buscar «$utterance» en ${context.appDisplayName}"
            )

            ScreenAppCategory.MESSAGING -> {
                val hint = formatHighlightsHint(context.visibleHighlights)
                val isQuestionLike = ScreenReasoningEngine.looksLikeConversationalQuestionOrStatement(utterance)
                if (isQuestionLike) {
                    val prompt = if (hint.isNotBlank()) {
                        "Estoy en ${context.appDisplayName}. $hint ¿Quieres que revise los mensajes, abra alguno de esos chats o baje la pantalla?"
                    } else {
                        "Estoy en ${context.appDisplayName}. ¿Quieres que lea los chats visibles, baje la pantalla o abra una conversación?"
                    }
                    return CriticalClarification(
                        prompt = prompt,
                        quickReplies = listOf("Leer pantalla", "Bajar", "Cancelar"),
                        proposedActions = listOf(AgentAction.ReadScreen),
                        proposedSummary = "Leer pantalla de ${context.appDisplayName}"
                    )
                }
                val prompt = if (context.hasMessageComposer) {
                    "Estoy en un chat de ${context.appDisplayName}. No estoy seguro si «$utterance» es un comando o un mensaje. " +
                        "¿Quieres que lo escriba como borrador o prefieres otra acción?"
                } else {
                    "Estoy en ${context.appDisplayName}. $hint ¿Quieres que busque «$utterance», lea la pantalla o cancelamos?"
                }
                val proposed = if (context.hasMessageComposer) {
                    listOf(AgentAction.TypeText(utterance, submit = false))
                } else {
                    listOf(AgentAction.SearchInApp(utterance, openMatch = true))
                }
                CriticalClarification(
                    prompt = prompt.replace("  ", " ").trim(),
                    quickReplies = if (context.hasMessageComposer) {
                        listOf("Escribir borrador", "Cancelar")
                    } else {
                        listOf("Buscar en chats", "Leer pantalla", "Cancelar")
                    },
                    proposedActions = proposed,
                    proposedSummary = if (context.hasMessageComposer) {
                        "Escribir «$utterance»"
                    } else {
                        "Buscar «$utterance»"
                    }
                )
            }

            else -> {
                val hint = formatHighlightsHint(context.visibleHighlights)
                val prompt = if (hint.isNotBlank()) {
                    "Estoy en ${context.appDisplayName}. $hint No entendí bien «$utterance», ¿qué acción quieres que haga aquí o cambiamos de app?"
                } else {
                    "Estoy en ${context.appDisplayName} y no entendí bien «$utterance». ¿Quieres que lea la pantalla, abra otra app o busque en internet?"
                }
                CriticalClarification(
                    prompt = prompt,
                    quickReplies = listOf("Leer pantalla", "Ir al inicio", "Cancelar"),
                    proposedActions = null,
                    proposedSummary = null
                )
            }
        }
    }

    private fun classifyPackage(pkg: String?): ScreenAppCategory {
        if (pkg.isNullOrBlank()) return ScreenAppCategory.OTHER
        val lower = pkg.lowercase()
        return when {
            lower == VOZ_AGENT_PACKAGE || lower.startsWith("$VOZ_AGENT_PACKAGE.") ->
                ScreenAppCategory.VOZ_AGENT

            lower in messagingPackages ->
                ScreenAppCategory.MESSAGING

            lower in browserPackages || lower.contains("browser") || lower.contains("chrome") ->
                ScreenAppCategory.BROWSER_OR_SEARCH

            lower in mediaPackages ->
                ScreenAppCategory.VIDEO_OR_MUSIC

            lower == "com.android.settings" || lower.contains(".settings") ->
                ScreenAppCategory.SETTINGS_OR_SYSTEM

            lower.contains("launcher") ||
                lower.contains("trebuchet") ||
                lower.contains("nexuslauncher") ||
                lower.contains("flowerfree") ||
                lower.contains("oplus.home") ||
                lower.contains("coloros.home") ->
                ScreenAppCategory.LAUNCHER

            else -> ScreenAppCategory.OTHER
        }
    }

    private fun resolveDisplayName(pkg: String?, category: ScreenAppCategory): String {
        if (pkg.isNullOrBlank()) return "la pantalla actual"
        friendlyNames[pkg]?.let { return it }
        if (category == ScreenAppCategory.LAUNCHER) return "la pantalla de inicio"
        val lastSegment = pkg.substringAfterLast('.')
            .replace('_', ' ')
            .trim()
        return if (lastSegment.length >= 2) {
            lastSegment.replaceFirstChar { it.uppercase() }
        } else {
            "la aplicación actual"
        }
    }

    private fun extractHighlights(nodes: List<UiNodeInfo>): List<String> =
        nodes.asSequence()
            .filter { !it.isEditable }
            .map { it.displayLabel.trim() }
            .filter { label ->
                if (label.length !in 2..40) return@filter false
                val norm = SpanishTextNormalizer.normalize(label)
                norm.isNotBlank() && norm !in uiNoiseLabels && norm.any { it.isLetter() }
            }
            .distinctBy { SpanishTextNormalizer.normalize(it) }
            .take(4)
            .toList()

    private fun formatHighlightsHint(highlights: List<String>): String =
        if (highlights.isNotEmpty()) {
            "Veo en pantalla: ${highlights.take(3).joinToString(", ")}."
        } else {
            ""
        }

    private fun detectMentionedApp(norm: String): Pair<String, String>? {
        val padded = " $norm "
        return knownAppKeywords.firstOrNull { (keyword, _) ->
            padded.contains(" $keyword ")
        }
    }

    private fun extractLooseContactForMessaging(norm: String): String? {
        // Pattern 1: "... a <contacto> ..." (e.g. "enviale un mensaje a amor")
        Regex("""(?:mensaje|escrib\w*|mand\w*|envi\w*)\s+(?:un\s+mensaje\s+)?a\s+([a-z0-9\s]{2,25})""")
            .find(norm)
            ?.groupValues
            ?.getOrNull(1)
            ?.let { raw ->
                val cleaned = cleanContactCandidate(raw)
                if (cleaned.isNotBlank()) return cleaned
            }

        // Pattern 2: "whatsapp y <contacto> enviale..."
        Regex("""(?:whatsapp|telegram|messenger)\s+(?:y\s+|a\s+|con\s+)?([a-z0-9\s]{2,20}?)\s+(?:envi\w*|mand\w*|escrib\w*|dile|mensaje)""")
            .find(norm)
            ?.groupValues
            ?.getOrNull(1)
            ?.let { raw ->
                val cleaned = cleanContactCandidate(raw)
                if (cleaned.isNotBlank()) return cleaned
            }

        return null
    }

    private fun cleanContactCandidate(raw: String): String {
        val stopWords = setOf(
            "en", "por", "con", "que", "diciendo", "whatsapp", "telegram", "messenger",
            "un", "una", "el", "la", "mensaje", "chat", "contacto"
        )
        return raw.trim()
            .split(" ")
            .takeWhile { it !in setOf("en", "por", "diciendo", "que") }
            .filter { it.isNotBlank() && it !in stopWords }
            .joinToString(" ")
            .trim()
    }

    private fun extractLooseSearchTopic(norm: String, appKey: String): String? {
        val match = Regex("""(?:busca|buscar|noticias|info|informacion|sobre)\s+(.+)""").find(norm)
            ?: return null
        val candidate = match.groupValues[1]
            .replace(Regex("""\ben\s+$appKey\b"""), "")
            .trim()
        return candidate.takeIf { it.length >= 2 }
    }
}
