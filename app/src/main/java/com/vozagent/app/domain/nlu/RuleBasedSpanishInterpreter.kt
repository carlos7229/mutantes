package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.model.VolumeDirection

/**
 * Fast (<5ms) deterministic Spanish NLU engine with **multi-step command chaining**.
 *
 * Supports both single commands ("abre whatsapp") and chained natural Spanish workflows such as:
 * "abre WhatsApp, cuando esto pase busca el chat amor, después dicta hola cómo estás y dale enviar"
 */
class RuleBasedSpanishInterpreter : CommandInterpreter {

    private val alarmRegex = Regex(
        """^(?:pon|poner|crea|crear|configura|configurar|programa|programar)?\s*(?:una\s+)?alarma\s+(?:a\s+las?|para\s+las?)\s+([a-z0-9:\s]+?)(?:\s+(?:de\s+la\s+)?(manana|mañana|tarde|noche|am|pm))?(?:\s+(?:con\s+etiqueta|llamada|para)\s+(.+))?$"""
    )

    private val timerRegex = Regex(
        """^(?:pon|poner|inicia|iniciar|crea|crear)?\s*(?:un\s+)?(?:temporizador|cuenta\s+regresiva|cronometro)\s+(?:de|por)\s+([a-z0-9\s]+?)\s*(segundos?|minutos?|horas?)(?:\s+(?:para|llamado)\s+(.+))?$"""
    )

    // Explicit multi-step delimiters in natural Spanish
    private val strongChainDelimiters = Regex(
        """(?i)(?:\s*[,;.]\s*|\s+)(?:y\s+cuando\s+esto\s+pase|cuando\s+esto\s+pase|cuando\s+abra|cuando\s+se\s+abra|cuando\s+cargue|y\s+despu[eé]s|despu[eé]s|y\s+luego|luego|y\s+entonces|entonces|a\s+continuaci[oó]n|seguido\s+de|y\s+finalmente|finalmente)\s+"""
    )

    // Comma or semicolon directly followed by a command verb (e.g. "abre WhatsApp, busca el chat amor, escribe hola")
    private val commaActionSplitter = Regex(
        """(?i)\s*[,;]\s+(?=(?:dale\s+a?\s*enviar|env[ií]a(?:lo)?|mand[aá](?:lo)?|abre|abrir|busca|buscar|encuentra|toca|tocar|pulsa|pulsar|presiona|escribe|escribir|escr[ií]bele|dicta|dictar|d[ií]ctale|dictarle|baja|sube|vuelve|volver|atr[aá]s|inicio|lee|leer|silencia)\b)"""
    )

    // Action-introducing conjunctions like "... y dale enviar", "... y busca el chat amor", "... y escribe hola"
    private val actionConjunctionSplitter = Regex(
        """(?i)\s+y\s+(?=(?:dale\s+a?\s*enviar|env[ií]a(?:lo)?|mand[aá](?:lo)?|abre|abrir|busca|buscar|encuentra|toca|tocar|pulsa|pulsar|presiona|escribe|escribir|escr[ií]bele|dicta|dictar|d[ií]ctale|dictarle|baja|sube|vuelve|volver|atras|atr[aá]s|inicio|lee|leer|silencia)\b)"""
    )

    override suspend fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        val correctedRaw = stripLeadingFillers(SpanishPhoneticCorrector.correct(utterance))
        if (correctedRaw.isBlank()) return null

        // 0. Check composite single-intent phrases first (e.g. "google y busca noticias de mañana",
        //    "envíale un mensaje a amor diciendo hola") before splitting on "y"
        matchCompositeNaturalIntent(correctedRaw, screenSnapshot)?.let { return it }

        // 1. Try multi-step split when chain connectors or comma-separated actions are present
        val clauses = splitChainedClauses(correctedRaw)
        if (clauses.size > 1) {
            val combinedActions = mutableListOf<AgentAction>()
            val summaries = mutableListOf<String>()

            for ((index, clause) in clauses.withIndex()) {
                val subPlan = interpretSingleClause(clause, screenSnapshot) ?: return null
                combinedActions.addAll(subPlan.actions)
                summaries.add(subPlan.summary)

                val hasNext = index < clauses.lastIndex
                if (hasNext) {
                    val lastAction = subPlan.actions.lastOrNull()
                    when (lastAction) {
                        is AgentAction.OpenApp -> combinedActions.add(
                            AgentAction.WaitForUi(
                                durationMs = 2000L,
                                reason = "Esperando a que abra ${lastAction.appQuery}"
                            )
                        )

                        is AgentAction.SearchInApp,
                        is AgentAction.ClickElement -> combinedActions.add(
                            AgentAction.WaitForUi(
                                durationMs = 900L,
                                reason = "Esperando carga de pantalla"
                            )
                        )

                        else -> Unit
                    }
                }
            }

            if (combinedActions.isNotEmpty()) {
                return AgentActionPlan(
                    actions = combinedActions,
                    source = InterpretationSource.RULE_ENGINE,
                    confidence = 0.96f,
                    summary = summaries.joinToString(" → "),
                    rawUtterance = correctedRaw
                )
            }
        }

        // 2. Single command fast-path
        return interpretSingleClause(correctedRaw, screenSnapshot)
    }

    internal fun splitChainedClauses(raw: String): List<String> {
        val primary = strongChainDelimiters.split(raw)
            .map { it.trim().trim(',', ';', '.') }
            .filter { it.isNotBlank() }

        val commaExpanded = primary.flatMap { segment ->
            commaActionSplitter.split(segment)
                .map { it.trim().trim(',', ';', '.') }
                .filter { it.isNotBlank() }
        }

        val expanded = mutableListOf<String>()
        for (segment in commaExpanded) {
            val normSeg = SpanishTextNormalizer.normalize(segment)
            if (normSeg.startsWith("escribe y envia ") || normSeg.startsWith("escribir y enviar ")) {
                expanded.add(segment)
            } else {
                val sub = actionConjunctionSplitter.split(segment)
                    .map { it.trim().trim(',', ';', '.') }
                    .filter { it.isNotBlank() }
                expanded.addAll(sub)
            }
        }
        return expanded
    }

    private val leadingFillers = listOf(
        "por favor ", "hola ", "oye ", "oiga ", "mira ", "bueno ", "ahora ",
        "a ver ", "entonces ", "pues ", "eh ", "este "
    )

    private fun matchCompositeNaturalIntent(
        raw: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        val norm = SpanishTextNormalizer.normalize(raw)
        if (norm.isBlank()) return null

        // 0. Voice teaching: "recuerda que amor corona es Amorcito" / "cuando diga noticias abre google y busca noticias"
        matchVoiceTeaching(norm, raw)?.let { return it }

        val hasMultiStepChaining = Regex(
            """(?i)(?:[,;]|\b(?:despu[eé]s|luego|escribe|escribir|dicta|dictar|dale\s+a?\s*enviar|env[ií]alo|m[aá]ndalo)\b)"""
        ).containsMatchIn(raw)

        if (!hasMultiStepChaining) {
            // 1. Natural Google / Chrome web search:
            //    "google y busca noticias de mañana", "abre google y busca clima", "en google busca clima", "busca clima en google"
            val webSearchPatterns = listOf(
                Regex("""^(?:abre\s+|abrir\s+|ve\s+a\s+|entra\s+a\s+)?(?:google|chrome)\s+(?:y\s+|para\s+)?(?:busca|buscar|investiga|consulta)\s+(.+)$"""),
                Regex("""^en\s+(?:google|chrome|internet)\s+(?:busca|buscar|investiga)\s+(.+)$"""),
                Regex("""^(?:busca|buscar)\s+(.+?)\s+en\s+(?:google|chrome|internet)$""")
            )
            for (regex in webSearchPatterns) {
                val match = regex.find(norm)
                if (match != null) {
                    val query = match.groupValues[1].trim()
                    if (query.isNotBlank()) {
                        return plan(AgentAction.WebSearch(query), "Buscar \"$query\" en Google", raw)
                    }
                }
            }

            // 2. Natural in-app search: "youtube y busca salsa", "busca del amor corona en whatsapp", "en spotify busca rock"
            val appSearchPatterns = listOf(
                Regex("""^(?:abre\s+|abrir\s+|ve\s+a\s+|entra\s+a\s+)?(whatsapp|telegram|messenger|youtube|spotify|instagram|facebook|maps|mapas|gmail|contactos)\s+(?:y\s+|para\s+)?(?:busca|buscar|pon|reproduce)\s+(.+)$"""),
                Regex("""^en\s+(whatsapp|telegram|messenger|youtube|spotify|instagram|facebook|maps|mapas|gmail|contactos)\s+(?:busca|buscar|pon|reproduce)\s+(.+)$""")
            )
            for (regex in appSearchPatterns) {
                val match = regex.find(norm)
                if (match != null) {
                    val appName = match.groupValues[1].trim()
                    val query = cleanInAppSearchQuery(match.groupValues[2])
                    if (query.isNotBlank()) {
                        val alreadyInApp = screenSnapshot?.packageName?.lowercase()?.contains(appName) == true
                        val actions = if (alreadyInApp) {
                            listOf(AgentAction.SearchInApp(query = query, openMatch = true))
                        } else {
                            listOf(
                                AgentAction.OpenApp(appName),
                                AgentAction.WaitForUi(2000L, "Esperando a que abra $appName"),
                                AgentAction.SearchInApp(query = query, openMatch = true)
                            )
                        }
                        return AgentActionPlan(
                            actions = actions,
                            source = InterpretationSource.RULE_ENGINE,
                            confidence = 0.96f,
                            summary = if (alreadyInApp) "Buscar \"$query\"" else "Abrir \"$appName\" → Buscar \"$query\"",
                            rawUtterance = raw
                        )
                    }
                }
            }

            val reverseAppSearch = Regex("""^(?:busca|buscar)\s+(.+?)\s+en\s+(whatsapp|telegram|messenger|youtube|spotify|instagram|facebook|maps|mapas|gmail|contactos)$""")
                .find(norm)
            if (reverseAppSearch != null) {
                val query = cleanInAppSearchQuery(reverseAppSearch.groupValues[1])
                val appName = reverseAppSearch.groupValues[2].trim()
                if (query.isNotBlank()) {
                    val alreadyInApp = screenSnapshot?.packageName?.lowercase()?.contains(appName) == true
                    val actions = if (alreadyInApp) {
                        listOf(AgentAction.SearchInApp(query = query, openMatch = true))
                    } else {
                        listOf(
                            AgentAction.OpenApp(appName),
                            AgentAction.WaitForUi(2000L, "Esperando a que abra $appName"),
                            AgentAction.SearchInApp(query = query, openMatch = true)
                        )
                    }
                    return AgentActionPlan(
                        actions = actions,
                        source = InterpretationSource.RULE_ENGINE,
                        confidence = 0.96f,
                        summary = if (alreadyInApp) "Buscar \"$query\"" else "Abrir \"$appName\" → Buscar \"$query\"",
                        rawUtterance = raw
                    )
                }
            }
        }

        // 3. Natural direct message with explicit recipient AND message text:
        //    "envíale un mensaje a amor diciendo ya voy llegando"
        val directMsgMatch = Regex(
            """^(?:envia(?:le)?|manda(?:le)?|escribe(?:le)?)\s+(?:un\s+mensaje\s+)?a\s+(.+?)\s+(?:por\s+(whatsapp|telegram)\s+)?(?:diciendo|que\s+diga|con\s+el\s+texto)\s+(.+)$"""
        ).find(norm)
        if (directMsgMatch != null) {
            val contact = directMsgMatch.groupValues[1]
                .replace(Regex("""\ben\s+(whatsapp|telegram)$"""), "")
                .trim()
                .removeLeadingArticles()
            val explicitApp = directMsgMatch.groupValues[2].trim().ifBlank {
                if (norm.contains("telegram")) "telegram" else "whatsapp"
            }
            val messageText = directMsgMatch.groupValues[3].trim()
            if (contact.isNotBlank() && messageText.isNotBlank()) {
                val alreadyInMessaging = screenSnapshot?.packageName?.lowercase()?.contains(explicitApp) == true
                val actions = buildList {
                    if (!alreadyInMessaging) {
                        add(AgentAction.OpenApp(explicitApp))
                        add(AgentAction.WaitForUi(2000L, "Esperando a que abra $explicitApp"))
                    }
                    add(AgentAction.SearchInApp(query = contact, openMatch = true))
                    add(AgentAction.WaitForUi(900L, "Esperando chat de $contact"))
                    add(AgentAction.TypeText(text = messageText, submit = true))
                }
                return AgentActionPlan(
                    actions = actions,
                    source = InterpretationSource.RULE_ENGINE,
                    confidence = 0.95f,
                    summary = "Mensaje a \"$contact\": \"$messageText\"",
                    rawUtterance = raw
                )
            }
        }

        return null
    }

    private fun interpretSingleClause(
        rawClause: String,
        screenSnapshot: UiScreenSnapshot? = null
    ): AgentActionPlan? {
        val raw = stripLeadingFillers(rawClause.trim())
        val norm = SpanishTextNormalizer.normalize(raw)
        if (norm.isBlank()) return null

        // 1. Agent meta-commands & end-of-conversation phrases
        matchAgentControl(norm, raw)?.let { return it }

        // 2. Global navigation (AccessibilityService global actions)
        matchGlobalNavigation(norm, raw)?.let { return it }

        // 3. Scroll & swipe gestures
        matchScroll(norm, raw)?.let { return it }

        // 4. Screen reading
        if (norm in setOf(
                "lee la pantalla", "leer pantalla", "leer la pantalla",
                "que hay en pantalla", "que hay en la pantalla",
                "describe la pantalla", "describir pantalla"
            )
        ) {
            return plan(AgentAction.ReadScreen, "Leer elementos en pantalla", raw)
        }

        // 5. Volume control
        matchVolume(norm, raw)?.let { return it }

        // 6. Flashlight
        matchFlashlight(norm, raw)?.let { return it }

        // 7. Alarm & Timer
        matchAlarm(norm, raw)?.let { return it }
        matchTimer(norm, raw)?.let { return it }

        // 8. Quick "enviar / dale enviar" command
        matchQuickSend(norm, raw)?.let { return it }

        // 9. In-app chat / contact / item search (including "busca el chat amor en whatsapp" and "al chat amor")
        matchSearchInApp(norm, raw)?.let { return it }

        // 10. Type / dictate text into focused input (preserve original capitalization from raw)
        matchTypeText(norm, raw)?.let { return it }

        // 11. Click / tap / long-press UI elements by label
        matchClickElement(norm, raw)?.let { return it }

        // 12. Open installed application
        matchOpenApp(norm, raw)?.let { return it }

        // 13. Web / in-app search & Dialer (context-aware: bare "busca X" searches active non-browser app!)
        matchSearchOrDial(norm, raw, screenSnapshot)?.let { return it }

        return null
    }

    private fun matchVoiceTeaching(norm: String, raw: String): AgentActionPlan? {
        // Routine teaching: "cuando diga noticias abre google y busca noticias de colombia"
        val routineRegex = Regex(
            """^(?:cuando\s+(?:yo\s+)?diga|aprende\s+que\s+cuando\s+diga|ensena\s+que\s+cuando\s+diga)\s+(.+?)\s+(?:haz|hacer|ejecuta|significa|quiero\s+que)\s+(.+)$"""
        )
        routineRegex.find(norm)?.let { match ->
            val trigger = match.groupValues[1].trim()
            val command = match.groupValues[2].trim()
            if (trigger.length >= 2 && command.length >= 2) {
                return plan(
                    AgentAction.LearnRoutine(triggerPhrase = trigger, targetCommand = command),
                    "Aprender rutina \"$trigger\" → \"$command\"",
                    raw
                )
            }
        }

        // Alias teaching: "recuerda que amor corona es Amorcito" / "aprende que mi jefe es Carlos"
        val aliasRegex = Regex(
            """^(?:recuerda\s+que|aprende\s+que|guarda\s+que|alias)\s+(.+?)\s+(?:es|se\s+llama|significa)\s+(.+)$"""
        )
        aliasRegex.find(norm)?.let { match ->
            val spoken = match.groupValues[1].trim().removeLeadingArticles()
            val target = match.groupValues[2].trim()
            if (spoken.length >= 2 && target.length >= 2) {
                return plan(
                    AgentAction.LearnAlias(spokenPhrase = spoken, targetLabel = target),
                    "Recordar alias \"$spoken\" → \"$target\"",
                    raw
                )
            }
        }

        return null
    }

    private fun cleanInAppSearchQuery(rawTarget: String): String {
        var result = rawTarget.trim()
        val extraPrefixes = listOf(
            "el chat de ", "el chat ", "un chat de ", "un chat ",
            "la conversacion de ", "la conversacion ", "al contacto ",
            "el contacto ", "dicha ", "dicho ", "del ", "de la ", "de ", "al ", "a "
        )
        var changed = true
        while (changed) {
            changed = false
            for (p in extraPrefixes) {
                if (result.startsWith(p) && result.length > p.length + 1) {
                    result = result.removePrefix(p).trim()
                    changed = true
                    break
                }
            }
        }
        return result.removeChatDescriptorFillers().removeLeadingArticles().trim()
    }

    private fun stripLeadingFillers(raw: String): String {
        var current = raw.trim().trimStart(',', ';', '.', ' ')
        var changed = true
        while (changed) {
            changed = false
            val normCurrent = SpanishTextNormalizer.normalize(current)
            for (filler in leadingFillers) {
                if (normCurrent.startsWith(filler)) {
                    val wordsToDrop = filler.trim().split(" ").size
                    val tokens = current.split(Regex("\\s+"))
                    if (tokens.size > wordsToDrop) {
                        current = tokens.drop(wordsToDrop).joinToString(" ").trimStart(',', ';', ' ')
                        changed = true
                        break
                    }
                }
            }
        }
        return current.trim()
    }

    private fun matchAgentControl(norm: String, raw: String): AgentActionPlan? = when (norm) {
        "listo", "gracias", "eso es todo", "nada mas", "termina", "terminar", "fin", "cerrar sesion" ->
            plan(AgentAction.EndConversationSession, "Finalizar sesión activa", raw)

        "pausa", "pausar", "pausa escucha", "deja de escuchar", "silencio agente" ->
            plan(AgentAction.PauseListening, "Pausar escucha", raw)

        "detente", "detener", "apagate", "cerrar agente", "detener agente" ->
            plan(AgentAction.StopAgent, "Detener VozAgent", raw)

        "repite", "repetir", "repite el ultimo comando", "ultimo comando" ->
            plan(AgentAction.RepeatLast, "Repetir último comando", raw)

        "ayuda", "comandos", "que puedes hacer", "lista de comandos" ->
            plan(AgentAction.ShowHelp, "Mostrar comandos disponibles", raw)

        else -> null
    }

    private fun matchQuickSend(norm: String, raw: String): AgentActionPlan? = when (norm) {
        "enviar", "envia", "envialo", "mandar", "manda", "mandalo",
        "dale enviar", "dale a enviar", "darle enviar", "darle a enviar",
        "envia el mensaje", "enviar mensaje", "manda el mensaje" ->
            plan(AgentAction.ClickElement("enviar", longClick = false), "Enviar mensaje", raw)

        else -> null
    }

    private fun matchSearchInApp(norm: String, raw: String): AgentActionPlan? {
        val prefixes = listOf(
            "busca el chat de ",
            "buscar el chat de ",
            "busca un chat de ",
            "buscar un chat de ",
            "busca el chat ",
            "buscar el chat ",
            "busca un chat ",
            "buscar un chat ",
            "abre el chat de ",
            "abrir el chat de ",
            "abre un chat de ",
            "abrir un chat de ",
            "abre el chat ",
            "abrir el chat ",
            "abre un chat ",
            "abrir un chat ",
            "entra al chat de ",
            "entra al chat ",
            "entra a un chat ",
            "al chat de ",
            "al chat ",
            "el chat de ",
            "el chat ",
            "chat de ",
            "chat ",
            "busca la conversacion de ",
            "busca la conversacion ",
            "busca una conversacion ",
            "busca al contacto ",
            "busca el contacto ",
            "busca un contacto ",
            "busca a ",
            "encuentra el chat ",
            "encuentra un chat ",
            "encuentra a ",
            "busca aqui ",
            "buscar aqui ",
            "busca en la app "
        )
        for (prefix in prefixes) {
            if (norm.startsWith(prefix)) {
                var remainder = norm.removePrefix(prefix).trim()

                // Handle "busca el chat amor en whatsapp" -> OpenApp("whatsapp") + WaitForUi + SearchInApp("amor")
                val inAppMatch = Regex("""^(.+?)\s+en\s+(whatsapp|telegram|instagram|messenger|facebook|contactos|gmail|spotify|youtube)$""")
                    .find(remainder)
                if (inAppMatch != null) {
                    val chatTarget = inAppMatch.groupValues[1]
                        .removeChatDescriptorFillers()
                        .removeLeadingArticles()
                    val appName = inAppMatch.groupValues[2].trim()
                    if (chatTarget.isNotBlank()) {
                        return AgentActionPlan(
                            actions = listOf(
                                AgentAction.OpenApp(appName),
                                AgentAction.WaitForUi(2000L, "Esperando a que abra $appName"),
                                AgentAction.SearchInApp(query = chatTarget, openMatch = true)
                            ),
                            source = InterpretationSource.RULE_ENGINE,
                            confidence = 0.98f,
                            summary = "Abrir \"$appName\" → Buscar y abrir \"$chatTarget\"",
                            rawUtterance = raw
                        )
                    }
                }

                val target = remainder
                    .removeChatDescriptorFillers()
                    .removeLeadingArticles()
                if (target.isNotBlank()) {
                    return plan(
                        AgentAction.SearchInApp(query = target, openMatch = true),
                        "Buscar y abrir \"$target\"",
                        raw
                    )
                }
            }
        }
        return null
    }

    private fun String.removeChatDescriptorFillers(): String {
        val fillers = listOf(
            "que inicia por ",
            "que inicia con ",
            "que inicie con ",
            "que empieza por ",
            "que empieza con ",
            "que empiece con ",
            "que comienza por ",
            "que comienza con ",
            "que comience con ",
            "que se llama ",
            "que se llame ",
            "que dice ",
            "que contenga ",
            "que contiene ",
            "llamado ",
            "llamada ",
            "con nombre ",
            "con el nombre ",
            "con la palabra ",
            "con "
        )
        var result = this.trim()
        for (filler in fillers) {
            if (result.startsWith(filler)) {
                result = result.removePrefix(filler).trim()
                break
            }
        }
        return result
    }

    private fun matchGlobalNavigation(norm: String, raw: String): AgentActionPlan? = when {
        norm in setOf("atras", "volver", "regresa", "regresar", "ir atras", "ve atras") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.BACK), "Navegar atrás", raw)

        norm in setOf("inicio", "home", "pantalla de inicio", "pantalla principal", "ir a inicio", "ve al inicio") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.HOME), "Ir al inicio", raw)

        norm in setOf("recientes", "apps recientes", "aplicaciones recientes", "multitarea", "abrir recientes") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.RECENTS), "Abrir apps recientes", raw)

        norm in setOf("notificaciones", "abrir notificaciones", "baja notificaciones", "ver notificaciones", "panel de notificaciones") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.NOTIFICATIONS), "Abrir notificaciones", raw)

        norm in setOf("ajustes rapidos", "configuracion rapida", "panel rapido", "abre ajustes rapidos") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.QUICK_SETTINGS), "Abrir ajustes rápidos", raw)

        norm in setOf("captura", "captura de pantalla", "toma una captura", "tomar captura", "hacer captura", "screenshot") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.SCREENSHOT), "Tomar captura de pantalla", raw)

        norm in setOf("bloquea", "bloquear", "bloquea la pantalla", "bloquear pantalla", "apaga la pantalla") ->
            plan(AgentAction.GlobalNavigation(GlobalNavAction.LOCK_SCREEN), "Bloquear pantalla", raw)

        else -> null
    }

    private fun matchScroll(norm: String, raw: String): AgentActionPlan? = when {
        norm in setOf("baja", "bajar", "scroll abajo", "desliza abajo", "desliza hacia abajo", "desplaza abajo", "mas abajo") ->
            plan(AgentAction.Scroll(ScrollDirection.DOWN), "Desplazar hacia abajo", raw)

        norm in setOf("sube", "subir", "scroll arriba", "desliza arriba", "desliza hacia arriba", "desplaza arriba", "mas arriba") ->
            plan(AgentAction.Scroll(ScrollDirection.UP), "Desplazar hacia arriba", raw)

        norm in setOf("desliza a la izquierda", "desliza izquierda", "izquierda", "siguiente pagina") ->
            plan(AgentAction.Scroll(ScrollDirection.LEFT), "Deslizar a la izquierda", raw)

        norm in setOf("desliza a la derecha", "desliza derecha", "derecha", "pagina anterior") ->
            plan(AgentAction.Scroll(ScrollDirection.RIGHT), "Deslizar a la derecha", raw)

        else -> null
    }

    private fun matchVolume(norm: String, raw: String): AgentActionPlan? = when {
        norm in setOf("sube el volumen", "subir volumen", "mas volumen", "sube volumen", "aumenta el volumen") ->
            plan(AgentAction.AdjustVolume(VolumeDirection.UP), "Subir volumen", raw)

        norm in setOf("baja el volumen", "bajar volumen", "menos volumen", "baja volumen", "disminuye el volumen") ->
            plan(AgentAction.AdjustVolume(VolumeDirection.DOWN), "Bajar volumen", raw)

        norm in setOf("silencia", "silenciar", "silencia el volumen", "pon en silencio", "modo silencio", "quitar volumen") ->
            plan(AgentAction.AdjustVolume(VolumeDirection.MUTE), "Silenciar volumen", raw)

        norm in setOf("volumen maximo", "volumen al maximo", "todo el volumen") ->
            plan(AgentAction.AdjustVolume(VolumeDirection.MAX), "Volumen al máximo", raw)

        else -> null
    }

    private fun matchFlashlight(norm: String, raw: String): AgentActionPlan? = when {
        norm in setOf("enciende la linterna", "encender linterna", "prende la linterna", "activar linterna", "activa la linterna") ->
            plan(AgentAction.ToggleFlashlight(true), "Encender linterna", raw)

        norm in setOf("apaga la linterna", "apagar linterna", "desactiva la linterna", "desactivar linterna") ->
            plan(AgentAction.ToggleFlashlight(false), "Apagar linterna", raw)

        norm in setOf("linterna", "alternar linterna", "cambia la linterna") ->
            plan(AgentAction.ToggleFlashlight(null), "Alternar linterna", raw)

        else -> null
    }

    private fun matchAlarm(norm: String, raw: String): AgentActionPlan? {
        val match = alarmRegex.find(norm) ?: return null
        val timeText = match.groupValues[1].trim()
        val period = match.groupValues[2].trim()
        val label = match.groupValues[3].trim().takeIf { it.isNotBlank() }

        val parsed = parseHourMinute(timeText, period) ?: return null
        val (hour, minute) = parsed
        val formatted = "%02d:%02d".format(hour, minute)
        return plan(
            AgentAction.SetAlarm(hour = hour, minute = minute, label = label),
            "Programar alarma a las $formatted",
            raw
        )
    }

    private fun matchTimer(norm: String, raw: String): AgentActionPlan? {
        val match = timerRegex.find(norm) ?: return null
        val qtyText = match.groupValues[1].trim()
        val unit = match.groupValues[2].trim()
        val label = match.groupValues[3].trim().takeIf { it.isNotBlank() }

        val amount = SpanishTextNormalizer.parseSpanishNumber(qtyText) ?: return null
        if (amount <= 0) return null

        val seconds = when {
            unit.startsWith("hora") -> amount * 3600
            unit.startsWith("minuto") -> amount * 60
            else -> amount
        }
        return plan(
            AgentAction.SetTimer(seconds = seconds, label = label),
            "Temporizador de $amount $unit",
            raw
        )
    }

    private fun matchTypeText(norm: String, raw: String): AgentActionPlan? {
        val prefixes = listOf(
            "escribe y envia ",
            "escribir y enviar ",
            "dicta y envia ",
            "dictarle el texto ",
            "dictale el texto ",
            "dicta el texto ",
            "escribe el texto ",
            "escribele ",
            "escribele ",
            "dictale ",
            "dictarle ",
            "escribe ",
            "escribir ",
            "dicta ",
            "dictar ",
            "dile ",
            "ingresa ",
            "teclea "
        )
        for (prefix in prefixes) {
            if (norm.startsWith(prefix)) {
                val submit = prefix.contains("envia")
                val payload = extractOriginalPayload(raw, prefix.trim().split(" ").size)
                if (payload.isNotBlank()) {
                    val label = if (submit) "Escribir y enviar \"$payload\"" else "Escribir \"$payload\""
                    return plan(AgentAction.TypeText(text = payload, submit = submit), label, raw)
                }
            }
        }
        return null
    }

    private fun matchClickElement(norm: String, raw: String): AgentActionPlan? {
        val longPressPrefixes = listOf(
            "manten presionado ",
            "mantener presionado ",
            "pulsacion larga en ",
            "pulsa largo "
        )
        for (prefix in longPressPrefixes) {
            if (norm.startsWith(prefix)) {
                val target = norm.removePrefix(prefix).removeLeadingArticles()
                if (target.isNotBlank()) {
                    return plan(
                        AgentAction.ClickElement(query = target, longClick = true),
                        "Mantener presionado \"$target\"",
                        raw
                    )
                }
            }
        }

        val clickPrefixes = listOf(
            "haz clic en ",
            "hacer clic en ",
            "haz click en ",
            "dale en ",
            "dale a ",
            "dale ",
            "darle a ",
            "darle ",
            "toca en ",
            "toca ",
            "tocar ",
            "pulsa en ",
            "pulsa ",
            "pulsar ",
            "presiona en ",
            "presiona ",
            "presionar ",
            "selecciona ",
            "seleccionar ",
            "aprieta ",
            "clic en ",
            "click en "
        )
        for (prefix in clickPrefixes) {
            if (norm.startsWith(prefix)) {
                val target = norm.removePrefix(prefix).removeLeadingArticles()
                if (target.isNotBlank()) {
                    return plan(
                        AgentAction.ClickElement(query = target, longClick = false),
                        "Tocar \"$target\"",
                        raw
                    )
                }
            }
        }
        return null
    }

    private fun matchOpenApp(norm: String, raw: String): AgentActionPlan? {
        val prefixes = listOf(
            "abre la aplicacion ",
            "abrir la aplicacion ",
            "abre la app ",
            "abrir la app ",
            "abre ",
            "abrir ",
            "inicia ",
            "iniciar ",
            "lanza ",
            "lanzar "
        )
        for (prefix in prefixes) {
            if (norm.startsWith(prefix)) {
                val target = norm.removePrefix(prefix).removeLeadingArticles()
                if (target.isNotBlank()) {
                    return plan(
                        AgentAction.OpenApp(appQuery = target),
                        "Abrir aplicación \"$target\"",
                        raw
                    )
                }
            }
        }
        return null
    }

    private fun matchSearchOrDial(
        norm: String,
        raw: String,
        screenSnapshot: UiScreenSnapshot?
    ): AgentActionPlan? {
        val explicitWebPrefixes = listOf("busca en internet ", "busca en google ", "buscar en internet ", "buscar en google ")
        for (prefix in explicitWebPrefixes) {
            if (norm.startsWith(prefix)) {
                val query = extractOriginalPayload(raw, prefix.trim().split(" ").size)
                if (query.isNotBlank()) {
                    return plan(AgentAction.WebSearch(query), "Buscar \"$query\" en Google", raw)
                }
            }
        }

        val genericSearchPrefixes = listOf("busca ", "buscar ")
        for (prefix in genericSearchPrefixes) {
            if (norm.startsWith(prefix)) {
                val rawQuery = extractOriginalPayload(raw, prefix.trim().split(" ").size)
                if (rawQuery.isNotBlank()) {
                    val context = com.vozagent.app.domain.orchestrator.ScreenContextAnalyzer.analyze(screenSnapshot)
                    val isExternalSearchableApp = screenSnapshot?.packageName != null &&
                        context.category !in setOf(
                            com.vozagent.app.domain.orchestrator.ScreenAppCategory.VOZ_AGENT,
                            com.vozagent.app.domain.orchestrator.ScreenAppCategory.BROWSER_OR_SEARCH,
                            com.vozagent.app.domain.orchestrator.ScreenAppCategory.LAUNCHER
                        )
                    return if (isExternalSearchableApp) {
                        val cleanedTarget = cleanInAppSearchQuery(SpanishTextNormalizer.normalize(rawQuery))
                            .ifBlank { rawQuery }
                        plan(
                            AgentAction.SearchInApp(query = cleanedTarget, openMatch = true),
                            "Buscar \"$cleanedTarget\" en ${context.appDisplayName}",
                            raw
                        )
                    } else {
                        plan(AgentAction.WebSearch(rawQuery), "Buscar \"$rawQuery\" en Google", raw)
                    }
                }
            }
        }

        val dialPrefixes = listOf("llama a ", "llamar a ", "marca ", "marcar ")
        for (prefix in dialPrefixes) {
            if (norm.startsWith(prefix)) {
                val target = norm.removePrefix(prefix).trim()
                if (target.isNotBlank()) {
                    return plan(AgentAction.DialNumber(target), "Marcar \"$target\"", raw)
                }
            }
        }
        return null
    }

    private fun parseHourMinute(timeText: String, period: String): Pair<Int, Int>? {
        val hour: Int
        val minute: Int

        if (timeText.contains(":")) {
            val parts = timeText.split(":")
            if (parts.size != 2) return null
            hour = parts[0].trim().toIntOrNull() ?: return null
            minute = parts[1].trim().toIntOrNull() ?: return null
        } else if (timeText.contains(" y ")) {
            val idx = timeText.indexOf(" y ")
            val hourPart = timeText.substring(0, idx).trim()
            val minPart = timeText.substring(idx + 3).trim()
            hour = SpanishTextNormalizer.parseSpanishNumber(hourPart) ?: return null
            minute = SpanishTextNormalizer.parseSpanishNumber(minPart) ?: return null
        } else {
            val tokens = timeText.split(" ").filter { it.isNotBlank() }
            if (tokens.size == 2 && tokens[0].toIntOrNull() != null && tokens[1].toIntOrNull() != null) {
                hour = tokens[0].toInt()
                minute = tokens[1].toInt()
            } else {
                hour = SpanishTextNormalizer.parseSpanishNumber(timeText) ?: return null
                minute = 0
            }
        }

        var adjustedHour = hour
        if (period in setOf("tarde", "noche", "pm") && adjustedHour in 1..11) {
            adjustedHour += 12
        } else if (period in setOf("manana", "mañana", "am") && adjustedHour == 12) {
            adjustedHour = 0
        }

        if (adjustedHour !in 0..23 || minute !in 0..59) return null
        return adjustedHour to minute
    }

    private fun extractOriginalPayload(raw: String, prefixWordCount: Int): String {
        val tokens = raw.trim().split(Regex("\\s+"))
        if (tokens.size <= prefixWordCount) return ""
        return tokens.drop(prefixWordCount).joinToString(" ").trim()
    }

    private fun String.removeLeadingArticles(): String {
        val articles = listOf("el boton ", "la opcion ", "el icono ", "el ", "la ", "los ", "las ")
        var result = this.trim()
        for (article in articles) {
            if (result.startsWith(article)) {
                result = result.removePrefix(article).trim()
                break
            }
        }
        return result
    }

    private fun plan(action: AgentAction, summary: String, raw: String): AgentActionPlan =
        AgentActionPlan(
            actions = listOf(action),
            source = InterpretationSource.RULE_ENGINE,
            confidence = 1.0f,
            summary = summary,
            rawUtterance = raw
        )
}
