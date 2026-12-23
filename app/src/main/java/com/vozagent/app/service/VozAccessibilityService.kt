package com.vozagent.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.vozagent.app.domain.executor.AccessibilityGateway
import com.vozagent.app.domain.executor.ScreenTargetResolver
import com.vozagent.app.domain.executor.UiNodeMatcher
import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.DisambiguationOption
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InteractionPrompt
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.security.GuardDecision
import com.vozagent.app.domain.security.SensitiveAppGuard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Singleton bridge allowing the domain layer ([AccessibilityGateway]) to interact with the
 * active [VozAccessibilityService] while enforcing [SensitiveAppGuard] fail-safe rules.
 */
object AccessibilityBridge : AccessibilityGateway {

    private var serviceRef: WeakReference<VozAccessibilityService>? = null
    private var sensitiveAppGuard: SensitiveAppGuard = SensitiveAppGuard()
    private var settingsProvider: () -> AgentSettings = { AgentSettings() }

    private val _isConnected = MutableStateFlow(false)
    override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    fun configureGuard(
        guard: SensitiveAppGuard,
        settings: () -> AgentSettings
    ) {
        sensitiveAppGuard = guard
        settingsProvider = settings
    }

    internal fun currentGuard(): SensitiveAppGuard = sensitiveAppGuard
    internal fun currentSettings(): AgentSettings = settingsProvider()

    internal fun attach(service: VozAccessibilityService) {
        serviceRef = WeakReference(service)
        _isConnected.value = true
    }

    internal fun detach(service: VozAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            _isConnected.value = false
        }
    }

    override fun currentPackageName(): String? =
        serviceRef?.get()?.activeWindowPackageName()

    override fun captureScreenSnapshot(): UiScreenSnapshot? =
        serviceRef?.get()?.captureSnapshot()

    override fun performGlobalNavigation(action: GlobalNavAction): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.executeGlobalNavigation(action)
    }

    override fun clickElementByQuery(query: String, longClick: Boolean): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.clickMatchingNode(query, longClick)
    }

    override suspend fun clickElementVerified(query: String, longClick: Boolean): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.clickMatchingNodeVerified(query, longClick)
    }

    override fun clickMatchingOccurrence(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.clickDistinctOccurrence(query, occurrenceIndex)
    }

    override suspend fun clickOccurrenceVerified(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.clickDistinctOccurrenceVerified(query, occurrenceIndex)
    }

    override fun typeTextInFocusedField(text: String, submit: Boolean): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.typeIntoFocusedNode(text, submit)
    }

    override suspend fun searchInCurrentApp(query: String, openMatch: Boolean): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.searchInActiveApp(query, openMatch)
    }

    override fun performScroll(direction: ScrollDirection): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.performSwipeScroll(direction)
    }

    override fun readScreenSummary(): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.describeVisibleScreen()
    }

    /**
     * Launches an Activity intent using the active [VozAccessibilityService] context when connected,
     * which qualifies for Android's AccessibilityService background-activity-launch exemption.
     */
    fun launchActivityViaAccessibility(intent: android.content.Intent): Boolean {
        val service = serviceRef?.get() ?: return false
        return runCatching {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            service.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun notConnectedResult() = ActionExecutionResult(
        success = false,
        spokenFeedback = "El servicio de accesibilidad de VozAgent no está activado. Actívalo en Ajustes."
    )
}

/**
 * Non-root AccessibilityService providing:
 * - Fail-safe Financial & Privacy Shield ([SensitiveAppGuard])
 * - Universal password-field exclusion (`isPassword == true`)
 * - Guided ambiguity detection (multiple chat rows -> asks user which one to open)
 * - Guided not-found recovery (returns visible suggestions so user can retry or pick)
 */
class VozAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastUiMutationMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (isIgnoredSystemOverlayPackage(pkg)) return
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        ) {
            lastUiMutationMs = System.currentTimeMillis()
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    /**
     * Phase 1 Multi-Window Perception:
     * Selects the topmost visible interactive APPLICATION window via `windows`,
     * ignoring SystemUI notification shades (`com.android.systemui`) and soft keyboards (IME)
     * so VozAgent never confuses its own notification or keyboard keys with the active app.
     */
    private fun resolveActiveAppRoot(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        val activePkg = activeRoot?.packageName?.toString()
        if (activeRoot != null && !isIgnoredSystemOverlayPackage(activePkg)) {
            return activeRoot
        }

        val appWindowRoot = runCatching {
            windows
                .asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isActive }
                        .thenByDescending { it.isFocused }
                        .thenByDescending { it.layer }
                )
                .mapNotNull { win ->
                    val r = win.root ?: return@mapNotNull null
                    val pkg = r.packageName?.toString()
                    if (isIgnoredSystemOverlayPackage(pkg)) null else r
                }
                .firstOrNull()
        }.getOrNull()

        return appWindowRoot ?: activeRoot
    }

    private fun isIgnoredSystemOverlayPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val lower = pkg.lowercase()
        return lower == "com.android.systemui" ||
            lower.contains("inputmethod") ||
            lower.contains("honeyboard") ||
            lower.contains("swiftkey") ||
            lower.contains("gboard")
    }

    fun activeWindowPackageName(): String? = resolveActiveAppRoot()?.packageName?.toString()

    fun captureSnapshot(): UiScreenSnapshot? {
        val root = resolveActiveAppRoot() ?: return null
        val pkg = root.packageName?.toString()
        val decision = AccessibilityBridge.currentGuard()
            .checkUiInteraction(pkg, AccessibilityBridge.currentSettings())
        if (decision is GuardDecision.Blocked) {
            return null
        }

        val collected = collectIndexedNodes(root)
        return UiScreenSnapshot(
            packageName = pkg,
            nodes = collected.map { it.info },
            capturedAtMillis = System.currentTimeMillis()
        )
    }

    fun executeGlobalNavigation(action: GlobalNavAction): ActionExecutionResult {
        val pkg = resolveActiveAppRoot()?.packageName?.toString()
        val decision = AccessibilityBridge.currentGuard()
            .checkGlobalNavigation(action, pkg, AccessibilityBridge.currentSettings())
        if (decision is GuardDecision.Blocked) {
            return ActionExecutionResult(false, decision.spokenReason)
        }

        val (globalActionId, label) = when (action) {
            GlobalNavAction.BACK -> GLOBAL_ACTION_BACK to "Atrás"
            GlobalNavAction.HOME -> GLOBAL_ACTION_HOME to "Inicio"
            GlobalNavAction.RECENTS -> GLOBAL_ACTION_RECENTS to "Aplicaciones recientes"
            GlobalNavAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS to "Notificaciones"
            GlobalNavAction.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS to "Ajustes rápidos"
            GlobalNavAction.SCREENSHOT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_TAKE_SCREENSHOT to "Captura de pantalla"
                } else {
                    return ActionExecutionResult(
                        false,
                        "La captura por accesibilidad requiere Android 9 o superior."
                    )
                }
            }

            GlobalNavAction.LOCK_SCREEN -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_LOCK_SCREEN to "Pantalla bloqueada"
                } else {
                    return ActionExecutionResult(
                        false,
                        "Bloquear pantalla requiere Android 9 o superior."
                    )
                }
            }
        }

        val ok = performGlobalAction(globalActionId)
        return if (ok) {
            ActionExecutionResult(true, label)
        } else {
            ActionExecutionResult(false, "No se pudo ejecutar $label.")
        }
    }

    fun clickMatchingNode(
        query: String,
        longClick: Boolean,
        excludeEditable: Boolean = false,
        minimumScore: Double = 0.55
    ): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }
        val pkg = root.packageName?.toString()
        if (isVozAgentPackage(pkg)) {
            return ActionExecutionResult(
                false,
                "Sigo dentro de VozAgent. Abre primero la aplicación donde quieres tocar \"$query\"."
            )
        }

        val indexed = collectIndexedNodes(root)
        val best = resolveSingleClickCandidate(pkg, indexed, query, excludeEditable, minimumScore)
            ?: return ActionExecutionResult(
                success = false,
                spokenFeedback = "No encontré \"$query\" en la pantalla.",
                interactionPrompt = InteractionPrompt.NotFoundRecovery(
                    query = query,
                    visibleSuggestions = topVisibleSuggestions(indexed)
                )
            )

        val clicked = clickNodeOrGesture(best.entry.rawNode, longClick, preferGesture = best.preferGesture)
        if (clicked) {
            val cleanLabel = ScreenTargetResolver.cleanOptionLabel(pkg, best.entry.info.displayLabel)
            val verb = if (longClick) "Mantuve presionado" else "Toqué"
            return ActionExecutionResult(true, "$verb $cleanLabel.")
        }
        return ActionExecutionResult(false, "Encontré \"${best.entry.info.displayLabel}\", pero no respondió al toque.")
    }

    suspend fun clickMatchingNodeVerified(
        query: String,
        longClick: Boolean,
        excludeEditable: Boolean = false,
        minimumScore: Double = 0.55
    ): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }
        val pkg = root.packageName?.toString()
        if (isVozAgentPackage(pkg)) {
            return ActionExecutionResult(
                false,
                "Sigo dentro de VozAgent. Abre primero la aplicación donde quieres tocar \"$query\"."
            )
        }

        val indexed = collectIndexedNodes(root)
        val best = resolveSingleClickCandidate(pkg, indexed, query, excludeEditable, minimumScore)
            ?: return ActionExecutionResult(
                success = false,
                spokenFeedback = "No encontré \"$query\" en la pantalla.",
                interactionPrompt = InteractionPrompt.NotFoundRecovery(
                    query = query,
                    visibleSuggestions = topVisibleSuggestions(indexed)
                )
            )

        val cleanLabel = ScreenTargetResolver.cleanOptionLabel(pkg, best.entry.info.displayLabel)
        val outcome = tapNodeAndVerifyChange(
            target = best.entry.rawNode,
            longClick = longClick,
            preferGesture = best.preferGesture,
            beforeSignature = buildScreenSignature(pkg, indexed)
        )
        return when {
            outcome.screenChanged -> {
                val verb = if (longClick) "Mantuve presionado" else "Toqué y entré en"
                ActionExecutionResult(true, "$verb $cleanLabel.")
            }

            outcome.dispatched -> {
                val verb = if (longClick) "Mantuve presionado" else "Toqué"
                ActionExecutionResult(true, "$verb $cleanLabel.")
            }

            else -> ActionExecutionResult(
                false,
                "Encontré \"$cleanLabel\", pero no pude simular el toque sobre ese elemento."
            )
        }
    }

    /**
     * Taps the specific N-th distinct visual row matching [query] chosen by the user during disambiguation.
     */
    fun clickDistinctOccurrence(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }
        val pkg = root.packageName?.toString()
        if (isVozAgentPackage(pkg)) {
            return ActionExecutionResult(
                false,
                "Sigo dentro de VozAgent y no puedo tocar resultados de otra app aquí."
            )
        }

        val indexed = collectIndexedNodes(root)
        val distinct = findDistinctRowMatches(pkg, indexed, query, minimumScore = 0.58)
        val chosen = distinct.getOrNull(occurrenceIndex)
            ?: distinct.firstOrNull()
            ?: return ActionExecutionResult(
                success = false,
                spokenFeedback = "Ya no encuentro \"$query\" en pantalla.",
                interactionPrompt = InteractionPrompt.NotFoundRecovery(
                    query = query,
                    visibleSuggestions = topVisibleSuggestions(indexed)
                )
            )

        val cleanLabel = ScreenTargetResolver.cleanOptionLabel(pkg, chosen.entry.info.displayLabel)
        val clicked = clickNodeOrGesture(chosen.entry.rawNode, longClick = false, preferGesture = chosen.preferGesture)
        return if (clicked) {
            ActionExecutionResult(true, "Abrí $cleanLabel.")
        } else {
            ActionExecutionResult(false, "No pude abrir $cleanLabel.")
        }
    }

    suspend fun clickDistinctOccurrenceVerified(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }
        val pkg = root.packageName?.toString()
        if (isVozAgentPackage(pkg)) {
            return ActionExecutionResult(
                false,
                "Sigo dentro de VozAgent y no puedo tocar resultados de otra app aquí."
            )
        }

        val indexed = collectIndexedNodes(root)
        val distinct = findDistinctRowMatches(pkg, indexed, query, minimumScore = 0.58)
        val chosen = distinct.getOrNull(occurrenceIndex)
            ?: distinct.firstOrNull()
            ?: return ActionExecutionResult(
                success = false,
                spokenFeedback = "Ya no encuentro \"$query\" en pantalla.",
                interactionPrompt = InteractionPrompt.NotFoundRecovery(
                    query = query,
                    visibleSuggestions = topVisibleSuggestions(indexed)
                )
            )

        val cleanLabel = ScreenTargetResolver.cleanOptionLabel(pkg, chosen.entry.info.displayLabel)
        val outcome = tapNodeAndVerifyChange(
            target = chosen.entry.rawNode,
            longClick = false,
            preferGesture = true,
            beforeSignature = buildScreenSignature(pkg, indexed)
        )
        return when {
            outcome.screenChanged -> ActionExecutionResult(true, "Abrí $cleanLabel.")
            outcome.dispatched -> ActionExecutionResult(
                false,
                "Simulé el toque sobre $cleanLabel, pero la pantalla no cambió. ¿Quieres que intente otra opción o lea la pantalla?"
            )
            else -> ActionExecutionResult(false, "No pude abrir $cleanLabel.")
        }
    }

    /**
     * Guided universal in-app search (WhatsApp, Telegram, Instagram, Messenger, YouTube, Contacts, etc.):
     * - Blocks self-clicking VozAgent UI.
     * - On WhatsApp, ensures the "Chats" tab is active before searching (never stays in Updates/Statuses).
     * - Filters out statuses ("Estado de..."), channels, and Meta AI via [ScreenTargetResolver].
     * - Uses real touch gesture simulation (`dispatchGesture`) + post-tap screen-change verification
     *   so opening a chat or list row works reliably across any app.
     */
    suspend fun searchInActiveApp(query: String, openMatch: Boolean): ActionExecutionResult {
        var initialRoot = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo leer la aplicación actual.")

        checkActiveWindowBlocked(initialRoot)?.let { return it }
        var pkg = initialRoot.packageName?.toString()
        if (isVozAgentPackage(pkg)) {
            return ActionExecutionResult(
                false,
                "Sigo dentro de VozAgent. Dime primero qué aplicación quieres abrir para buscar \"$query\"."
            )
        }

        var initialIndexed = collectIndexedNodes(initialRoot)

        // WhatsApp guard: if user is on Novedades/Estados/Llamadas tab, tap "Chats" first!
        val chatsTab = ScreenTargetResolver.findWhatsAppChatsTabIfNeeded(pkg, initialIndexed.map { it.info })
        if (chatsTab != null) {
            val tabEntry = initialIndexed.firstOrNull { it.info.id == chatsTab.id }
            if (tabEntry != null) {
                clickNodeOrGesture(tabEntry.rawNode, longClick = false, preferGesture = false)
                delay(420L)
                resolveActiveAppRoot()?.let { refreshed ->
                    initialRoot = refreshed
                    pkg = refreshed.packageName?.toString()
                    initialIndexed = collectIndexedNodes(refreshed)
                }
            }
        }

        // Check visible matches first (excluding statuses/updates/Meta AI via ScreenTargetResolver)
        val initialMatches = findDistinctRowMatches(pkg, initialIndexed, query, minimumScore = 0.72)

        if (initialMatches.size > 1) {
            return buildDisambiguationResult(pkg, query, initialMatches)
        }
        if (initialMatches.size == 1 && openMatch) {
            val match = initialMatches.first()
            val cleanLabel = ScreenTargetResolver.cleanOptionLabel(pkg, match.entry.info.displayLabel)
            val outcome = tapNodeAndVerifyChange(
                target = match.entry.rawNode,
                longClick = false,
                preferGesture = true,
                beforeSignature = buildScreenSignature(pkg, initialIndexed)
            )
            if (outcome.screenChanged) {
                return ActionExecutionResult(true, "Abrí $cleanLabel.")
            }
        }

        // Open in-app search bar if not already focused/editable
        val hasEditableAlready = initialIndexed.any { it.info.isEditable }
        if (!hasEditableAlready) {
            val tappedSearch = clickMatchingNode("buscar", longClick = false, minimumScore = 0.58)
            if (!tappedSearch.success) {
                return ActionExecutionResult(
                    success = false,
                    spokenFeedback = "No encontré \"$query\" ni un buscador en esta pantalla.",
                    interactionPrompt = InteractionPrompt.NotFoundRecovery(
                        query = query,
                        visibleSuggestions = topVisibleSuggestions(initialIndexed)
                    )
                )
            }
            delay(520L)
        }

        // Type search query
        val typed = typeIntoFocusedNode(query, submit = false)
        if (!typed.success) {
            return ActionExecutionResult(false, "Abrí la búsqueda, pero no pude escribir \"$query\".")
        }

        if (!openMatch) {
            return ActionExecutionResult(true, "Buscando $query.")
        }

        // Poll up to 3 times for filtered results
        repeat(3) { attempt ->
            delay(if (attempt == 0) 680L else 480L)
            val currentRoot = resolveActiveAppRoot() ?: return@repeat
            val currentPkg = currentRoot.packageName?.toString()
            val indexed = collectIndexedNodes(currentRoot)
            val matches = findDistinctRowMatches(currentPkg, indexed, query, minimumScore = 0.62)

            if (matches.size > 1) {
                return buildDisambiguationResult(currentPkg, query, matches)
            }
            if (matches.size == 1) {
                val single = matches.first()
                val cleanLabel = ScreenTargetResolver.cleanOptionLabel(currentPkg, single.entry.info.displayLabel)
                val outcome = tapNodeAndVerifyChange(
                    target = single.entry.rawNode,
                    longClick = false,
                    preferGesture = true,
                    beforeSignature = buildScreenSignature(currentPkg, indexed)
                )
                if (outcome.screenChanged) {
                    return ActionExecutionResult(true, "Encontré y abrí $cleanLabel.")
                }
                if (outcome.dispatched && attempt == 2) {
                    return ActionExecutionResult(
                        false,
                        "Encontré $cleanLabel e intenté tocarlo, pero la pantalla no entró al resultado. ¿Quieres que lea la pantalla o intente de nuevo?"
                    )
                }
            }
        }

        val finalIndexed = resolveActiveAppRoot()?.let { collectIndexedNodes(it) }.orEmpty()
        return ActionExecutionResult(
            success = false,
            spokenFeedback = "No encontré ningún resultado para \"$query\".",
            interactionPrompt = InteractionPrompt.NotFoundRecovery(
                query = query,
                visibleSuggestions = topVisibleSuggestions(finalIndexed)
            )
        )
    }

    fun typeIntoFocusedNode(text: String, submit: Boolean): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No puedo acceder al campo de texto actual.")

        checkActiveWindowBlocked(root)?.let { return it }

        val rawFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (rawFocused != null && rawFocused.isPassword) {
            return ActionExecutionResult(
                false,
                "Por seguridad, VozAgent no escribe ni lee campos de contraseña."
            )
        }

        val indexed = collectIndexedNodes(root)
        val focusedEditable = rawFocused
            ?.takeIf { it.isEditable && !it.isPassword }
            ?: indexed.firstOrNull { it.info.isEditable && it.info.isFocused }?.rawNode
            ?: indexed.firstOrNull { it.info.isEditable }?.rawNode
            ?: return ActionExecutionResult(false, "No hay ningún campo de texto activo en pantalla.")

        if (focusedEditable.isPassword) {
            return ActionExecutionResult(
                false,
                "Por seguridad, VozAgent no escribe ni lee campos de contraseña."
            )
        }

        focusedEditable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        focusedEditable.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val typed = focusedEditable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            return ActionExecutionResult(false, "No pude escribir en el campo de texto.")
        }

        if (submit) {
            val clickedSend = clickMatchingNode("enviar", longClick = false, excludeEditable = true)
            if (!clickedSend.success && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focusedEditable.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
            }
            return ActionExecutionResult(true, "Escribí y envié: $text")
        }

        return ActionExecutionResult(true, "Escribí: $text")
    }

    fun performSwipeScroll(direction: ScrollDirection): ActionExecutionResult {
        resolveActiveAppRoot()?.let { root ->
            checkActiveWindowBlocked(root)?.let { return it }
        }

        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()

        val (startX, startY, endX, endY, spoken) = when (direction) {
            ScrollDirection.DOWN -> SwipeCoords(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.25f, "Bajando")
            ScrollDirection.UP -> SwipeCoords(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.75f, "Subiendo")
            ScrollDirection.LEFT -> SwipeCoords(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f, "Deslizando a la izquierda")
            ScrollDirection.RIGHT -> SwipeCoords(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f, "Deslizando a la derecha")
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()

        val dispatched = dispatchGesture(gesture, null, null)
        return if (dispatched) {
            ActionExecutionResult(true, spoken)
        } else {
            ActionExecutionResult(false, "No se pudo realizar el desplazamiento.")
        }
    }

    fun describeVisibleScreen(): ActionExecutionResult {
        val root = resolveActiveAppRoot()
            ?: return ActionExecutionResult(false, "No pude inspeccionar la pantalla.")

        checkActiveWindowBlocked(root)?.let { return it }

        val snapshot = captureSnapshot()
            ?: return ActionExecutionResult(false, "No pude inspeccionar la pantalla.")

        val visibleLabels = snapshot.nodes
            .mapNotNull { it.displayLabel.takeIf { lbl -> lbl.isNotBlank() } }
            .distinct()
            .take(8)

        if (visibleLabels.isEmpty()) {
            return ActionExecutionResult(true, "No hay texto legible en la pantalla actual.")
        }

        val summary = "En pantalla veo: ${visibleLabels.joinToString(", ")}."
        return ActionExecutionResult(true, summary, detail = visibleLabels.joinToString(" | "))
    }

    private fun resolveSingleClickCandidate(
        packageName: String?,
        indexed: List<IndexedNode>,
        query: String,
        excludeEditable: Boolean,
        minimumScore: Double
    ): RowMatch? {
        val nodes = if (excludeEditable) indexed.filterNot { it.info.isEditable } else indexed
        val rowBandPx = (48 * resources.displayMetrics.density).toInt().coerceAtLeast(60)
        val resolved = ScreenTargetResolver.resolveDistinctTargets(
            packageName = packageName,
            nodes = nodes.map { it.info },
            rawQuery = query,
            mode = ScreenTargetResolver.TargetMode.GENERAL_ELEMENT,
            minimumScore = minimumScore,
            rowBandPx = rowBandPx,
            maxResults = 1
        ).firstOrNull()

        if (resolved != null) {
            val entry = indexed.firstOrNull { it.info.id == resolved.node.id } ?: return null
            return RowMatch(
                entry = entry,
                centerY = resolved.centerY,
                score = resolved.score,
                preferGesture = resolved.preferGestureTap
            )
        }

        // Fallback to raw UiNodeMatcher for non-standard buttons/icons
        val fallback = UiNodeMatcher.findBestMatch(
            nodes = nodes.map { it.info },
            rawQuery = query,
            minimumScore = minimumScore,
            excludeEditable = excludeEditable
        ) ?: return null
        val entry = indexed.firstOrNull { it.info.id == fallback.node.id } ?: return null
        return RowMatch(
            entry = entry,
            centerY = entry.info.centerY,
            score = fallback.score,
            preferGesture = !entry.info.isClickable && entry.info.hasValidBounds
        )
    }

    /**
     * Finds distinct visual rows matching [query] using [ScreenTargetResolver],
     * automatically excluding WhatsApp statuses ("Estado de..."), updates, channels,
     * Meta AI prompts, and navigation chrome across all apps.
     */
    private fun findDistinctRowMatches(
        packageName: String?,
        indexed: List<IndexedNode>,
        query: String,
        minimumScore: Double
    ): List<RowMatch> {
        val rowBandPx = (48 * resources.displayMetrics.density).toInt().coerceAtLeast(60)
        val resolved = ScreenTargetResolver.resolveDistinctTargets(
            packageName = packageName,
            nodes = indexed.map { it.info },
            rawQuery = query,
            mode = ScreenTargetResolver.TargetMode.IN_APP_ITEM,
            minimumScore = minimumScore,
            rowBandPx = rowBandPx,
            maxResults = 4
        )

        return resolved.mapNotNull { target ->
            val entry = indexed.firstOrNull { it.info.id == target.node.id } ?: return@mapNotNull null
            RowMatch(
                entry = entry,
                centerY = target.centerY,
                score = target.score,
                preferGesture = target.preferGestureTap
            )
        }
    }

    private fun buildDisambiguationResult(
        packageName: String?,
        query: String,
        matches: List<RowMatch>
    ): ActionExecutionResult {
        val options = matches.mapIndexed { idx, rowMatch ->
            DisambiguationOption(
                index = idx,
                label = ScreenTargetResolver.cleanOptionLabel(packageName, rowMatch.entry.info.displayLabel)
            )
        }
        val spokenList = options.joinToString("; ") { "${it.index + 1}, ${it.label}" }
        val spoken = "Encontré ${options.size} opciones para $query: $spokenList. ¿A cuál quieres entrar?"
        return ActionExecutionResult(
            success = false,
            spokenFeedback = spoken,
            interactionPrompt = InteractionPrompt.DisambiguateOptions(
                query = query,
                options = options
            )
        )
    }

    private fun topVisibleSuggestions(indexed: List<IndexedNode>): List<String> =
        indexed
            .filterNot { it.info.isEditable }
            .mapNotNull { it.info.displayLabel.takeIf { lbl -> lbl.length in 2..36 } }
            .distinct()
            .take(5)

    /**
     * Executes a tap on [target] and objectively verifies whether the screen changed.
     * - When [preferGesture] is true (e.g. chat/list rows in WhatsApp, Telegram, Instagram, YouTube),
     *   simulates a real touch gesture (`dispatchGesture`) at the clickable row center first,
     *   and falls back to Accessibility `ACTION_CLICK` if the screen didn't change.
     * - Otherwise tries `ACTION_CLICK` first, and if the screen didn't change, automatically
     *   retries with a real touch gesture (`dispatchGesture`) at the exact row coordinates!
     */
    private suspend fun tapNodeAndVerifyChange(
        target: AccessibilityNodeInfo,
        longClick: Boolean,
        preferGesture: Boolean,
        beforeSignature: ScreenSignature
    ): TapOutcome {
        val durationMs = if (longClick) 650L else 65L
        val firstDispatched = if (preferGesture && !longClick) {
            dispatchTouchOnRowBounds(target, durationMs) || performAccessibilityClick(target, longClick)
        } else {
            performAccessibilityClick(target, longClick) || dispatchTouchOnRowBounds(target, durationMs)
        }

        if (!firstDispatched) {
            return TapOutcome(dispatched = false, screenChanged = false)
        }

        delay(420L)
        if (hasScreenChanged(beforeSignature)) {
            return TapOutcome(dispatched = true, screenChanged = true)
        }

        // First method did not change the UI -> automatically retry with the opposite method!
        val secondDispatched = if (preferGesture && !longClick) {
            performAccessibilityClick(target, longClick)
        } else {
            dispatchTouchOnRowBounds(target, durationMs)
        }

        if (secondDispatched) {
            delay(450L)
            if (hasScreenChanged(beforeSignature)) {
                return TapOutcome(dispatched = true, screenChanged = true)
            }
        }

        return TapOutcome(dispatched = true, screenChanged = false)
    }

    private fun clickNodeOrGesture(
        target: AccessibilityNodeInfo,
        longClick: Boolean,
        preferGesture: Boolean = false
    ): Boolean {
        val durationMs = if (longClick) 650L else 65L
        return if (preferGesture && !longClick) {
            dispatchTouchOnRowBounds(target, durationMs) || performAccessibilityClick(target, longClick)
        } else {
            performAccessibilityClick(target, longClick) || dispatchTouchOnRowBounds(target, durationMs)
        }
    }

    private fun performAccessibilityClick(target: AccessibilityNodeInfo, longClick: Boolean): Boolean {
        val actionType = if (longClick) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        }

        var current: AccessibilityNodeInfo? = target
        var depth = 0
        while (current != null && depth <= 6) {
            val supportsAction = if (longClick) current.isLongClickable else current.isClickable
            if (supportsAction && current.performAction(actionType)) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    /**
     * Simulates a real human touch gesture (`dispatchGesture`) at the center of the target node
     * (or its nearest clickable row container when the text node itself has tiny/degenerate bounds).
     */
    private fun dispatchTouchOnRowBounds(target: AccessibilityNodeInfo, durationMs: Long): Boolean {
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)

        val nodeRect = Rect()
        target.getBoundsInScreen(nodeRect)

        val tapRect = if (!nodeRect.isEmpty && nodeRect.width() >= 12 && nodeRect.height() >= 12) {
            nodeRect
        } else {
            findClickableAncestorBounds(target) ?: nodeRect
        }

        if (tapRect.isEmpty) return false

        val tapX = tapRect.exactCenterX().coerceIn(8f, (screenW - 8).toFloat())
        val tapY = tapRect.exactCenterY().coerceIn(8f, (screenH - 8).toFloat())
        return dispatchTapGesture(x = tapX, y = tapY, durationMs = durationMs)
    }

    private fun findClickableAncestorBounds(target: AccessibilityNodeInfo): Rect? {
        var current: AccessibilityNodeInfo? = target.parent
        var depth = 0
        while (current != null && depth <= 5) {
            if (current.isClickable) {
                val rect = Rect()
                current.getBoundsInScreen(rect)
                if (!rect.isEmpty) return rect
            }
            current = current.parent
            depth++
        }
        return null
    }

    private fun buildScreenSignature(packageName: String?, indexed: List<IndexedNode>): ScreenSignature {
        val labels = indexed
            .mapNotNull { it.info.displayLabel.takeIf { lbl -> lbl.isNotBlank() } }
            .distinct()
            .take(14)
        val editableCount = indexed.count { it.info.isEditable }
        val focusedIds = indexed.filter { it.info.isFocused }.map { it.info.viewIdResourceName.orEmpty() }
        return ScreenSignature(
            packageName = packageName,
            editableCount = editableCount,
            topLabels = labels,
            focusedIds = focusedIds
        )
    }

    private fun hasScreenChanged(before: ScreenSignature): Boolean {
        val afterRoot = resolveActiveAppRoot() ?: return false
        val afterPkg = afterRoot.packageName?.toString()
        if (afterPkg != before.packageName) return true

        val afterIndexed = collectIndexedNodes(afterRoot)
        val after = buildScreenSignature(afterPkg, afterIndexed)

        if (after.editableCount != before.editableCount) return true
        if (after.focusedIds != before.focusedIds) return true
        if (after.topLabels != before.topLabels) {
            // Confirm at least 2 labels differ (ignore minor clock/timestamp ticks)
            val beforeSet = before.topLabels.toSet()
            val afterSet = after.topLabels.toSet()
            val changedCount = (beforeSet - afterSet).size + (afterSet - beforeSet).size
            if (changedCount >= 2) return true
        }
        return false
    }

    private fun isVozAgentPackage(packageName: String?): Boolean =
        packageName != null && packageName.startsWith("com.vozagent.app")

    private fun checkActiveWindowBlocked(root: AccessibilityNodeInfo): ActionExecutionResult? {
        val pkg = root.packageName?.toString()
        val decision = AccessibilityBridge.currentGuard()
            .checkUiInteraction(pkg, AccessibilityBridge.currentSettings())
        return if (decision is GuardDecision.Blocked) {
            ActionExecutionResult(false, decision.spokenReason)
        } else {
            null
        }
    }

    private fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun collectIndexedNodes(root: AccessibilityNodeInfo): List<IndexedNode> {
        val results = ArrayList<IndexedNode>(64)
        // Queue entries: Triple(node, depth, hasClickableAncestor)
        val queue = ArrayDeque<Triple<AccessibilityNodeInfo, Int, Boolean>>()
        queue.add(Triple(root, 0, root.isClickable))

        while (queue.isNotEmpty() && results.size < MAX_NODES) {
            val (node, depth, clickableAncestor) = queue.removeFirst()
            if (depth > MAX_DEPTH) continue

            if (node.isPassword) continue

            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()
            val interesting = !text.isNullOrBlank() ||
                !desc.isNullOrBlank() ||
                node.isClickable ||
                node.isEditable

            if (interesting && node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val id = "n_${results.size}"
                results.add(
                    IndexedNode(
                        info = UiNodeInfo(
                            id = id,
                            text = text,
                            contentDescription = desc,
                            viewIdResourceName = node.viewIdResourceName,
                            className = node.className?.toString(),
                            isClickable = node.isClickable,
                            isEditable = node.isEditable,
                            isScrollable = node.isScrollable,
                            isFocused = node.isFocused,
                            boundsLeft = rect.left,
                            boundsTop = rect.top,
                            boundsRight = rect.right,
                            boundsBottom = rect.bottom,
                            hasClickableAncestor = clickableAncestor
                        ),
                        rawNode = node
                    )
                )
            }

            val nextClickableAncestor = clickableAncestor || node.isClickable
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { child ->
                    queue.add(Triple(child, depth + 1, nextClickableAncestor))
                }
            }
        }
        return results
    }

    private data class IndexedNode(
        val info: UiNodeInfo,
        val rawNode: AccessibilityNodeInfo
    )

    private data class RowMatch(
        val entry: IndexedNode,
        val centerY: Int,
        val score: Double,
        val preferGesture: Boolean = false
    )

    private data class TapOutcome(
        val dispatched: Boolean,
        val screenChanged: Boolean
    )

    private data class ScreenSignature(
        val packageName: String?,
        val editableCount: Int,
        val topLabels: List<String>,
        val focusedIds: List<String>
    )

    private data class SwipeCoords(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val spoken: String
    )

    companion object {
        private const val MAX_NODES = 260
        private const val MAX_DEPTH = 22
    }
}
