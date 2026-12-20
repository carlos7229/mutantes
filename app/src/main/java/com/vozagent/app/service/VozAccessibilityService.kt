package com.vozagent.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vozagent.app.domain.executor.AccessibilityGateway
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

    override fun clickMatchingOccurrence(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.clickDistinctOccurrence(query, occurrenceIndex)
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    fun activeWindowPackageName(): String? = rootInActiveWindow?.packageName?.toString()

    fun captureSnapshot(): UiScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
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
        val pkg = rootInActiveWindow?.packageName?.toString()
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
        val root = rootInActiveWindow
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }

        val indexed = collectIndexedNodes(root)
        val best = UiNodeMatcher.findBestMatch(
            nodes = indexed.map { it.info },
            rawQuery = query,
            minimumScore = minimumScore,
            excludeEditable = excludeEditable
        ) ?: return ActionExecutionResult(
            success = false,
            spokenFeedback = "No encontré \"$query\" en la pantalla.",
            interactionPrompt = InteractionPrompt.NotFoundRecovery(
                query = query,
                visibleSuggestions = topVisibleSuggestions(indexed)
            )
        )

        val targetEntry = indexed.firstOrNull { it.info.id == best.node.id }
            ?: return ActionExecutionResult(false, "El elemento \"$query\" ya no está visible.")

        val clicked = clickNodeOrGesture(targetEntry.rawNode, longClick)
        if (clicked) {
            val verb = if (longClick) "Mantuve presionado" else "Toqué"
            return ActionExecutionResult(true, "$verb ${best.node.displayLabel}.")
        }
        return ActionExecutionResult(false, "Encontré \"${best.node.displayLabel}\", pero no respondió al toque.")
    }

    /**
     * Taps the specific N-th distinct visual row matching [query] chosen by the user during disambiguation.
     */
    fun clickDistinctOccurrence(query: String, occurrenceIndex: Int): ActionExecutionResult {
        val root = rootInActiveWindow
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        checkActiveWindowBlocked(root)?.let { return it }

        val indexed = collectIndexedNodes(root)
        val distinct = findDistinctRowMatches(indexed, query, minimumScore = 0.60)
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

        val clicked = clickNodeOrGesture(chosen.entry.rawNode, longClick = false)
        return if (clicked) {
            ActionExecutionResult(true, "Abrí ${chosen.entry.info.displayLabel}.")
        } else {
            ActionExecutionResult(false, "No pude abrir ${chosen.entry.info.displayLabel}.")
        }
    }

    /**
     * Guided in-app search (ideal for WhatsApp, Telegram, Contacts, etc.):
     * - If 1 clear match is visible: opens it directly.
     * - If 2+ distinct matching rows are visible (e.g. "Amor ❤️" and "Amor trabajo"):
     *   pauses and returns [InteractionPrompt.DisambiguateOptions] so the agent asks the user!
     * - If 0 matches visible: opens the app's search bar, types [query], waits for filtered results,
     *   and applies the exact same 1 / 2+ / 0 guided check.
     */
    suspend fun searchInActiveApp(query: String, openMatch: Boolean): ActionExecutionResult {
        val initialRoot = rootInActiveWindow
            ?: return ActionExecutionResult(false, "No puedo leer la aplicación actual.")

        checkActiveWindowBlocked(initialRoot)?.let { return it }

        // Check visible matches first (score >= 0.72 so we catch multiple chats like "Amor" & "Amor casa")
        val initialIndexed = collectIndexedNodes(initialRoot)
        val initialMatches = findDistinctRowMatches(initialIndexed, query, minimumScore = 0.72)

        if (initialMatches.size > 1) {
            return buildDisambiguationResult(query, initialMatches)
        }
        if (initialMatches.size == 1 && openMatch) {
            val match = initialMatches.first()
            if (clickNodeOrGesture(match.entry.rawNode, longClick = false)) {
                return ActionExecutionResult(true, "Abrí ${match.entry.info.displayLabel}.")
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
            val currentRoot = rootInActiveWindow ?: return@repeat
            val indexed = collectIndexedNodes(currentRoot)
            val matches = findDistinctRowMatches(indexed, query, minimumScore = 0.62)

            if (matches.size > 1) {
                return buildDisambiguationResult(query, matches)
            }
            if (matches.size == 1) {
                val single = matches.first()
                if (clickNodeOrGesture(single.entry.rawNode, longClick = false)) {
                    return ActionExecutionResult(true, "Encontré y abrí ${single.entry.info.displayLabel}.")
                }
            }
        }

        val finalIndexed = rootInActiveWindow?.let { collectIndexedNodes(it) }.orEmpty()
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
        val root = rootInActiveWindow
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
        rootInActiveWindow?.let { root ->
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
        val root = rootInActiveWindow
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

    /**
     * Finds distinct visual rows matching [query], filtering out duplicate child/parent nodes
     * belonging to the same list row (same vertical band) and skipping long message preview snippets.
     */
    private fun findDistinctRowMatches(
        indexed: List<IndexedNode>,
        query: String,
        minimumScore: Double
    ): List<RowMatch> {
        val candidates = UiNodeMatcher.findMatches(
            nodes = indexed.map { it.info },
            rawQuery = query,
            minimumScore = minimumScore,
            excludeEditable = true,
            maxResults = 16
        )

        val rowMatches = mutableListOf<RowMatch>()
        val rowBandPx = (48 * resources.displayMetrics.density).toInt().coerceAtLeast(60)

        for (candidate in candidates) {
            val entry = indexed.firstOrNull { it.info.id == candidate.node.id } ?: continue
            val label = entry.info.displayLabel.trim()
            if (label.isBlank() || label.length > 52) continue

            val rect = Rect()
            entry.rawNode.getBoundsInScreen(rect)
            if (rect.isEmpty) continue

            // Ignore top search header/chips area when a search EditText is open
            val sameRowAlreadyAdded = rowMatches.any { existing ->
                abs(existing.centerY - rect.centerY()) < rowBandPx
            }
            if (!sameRowAlreadyAdded) {
                rowMatches.add(RowMatch(entry = entry, centerY = rect.centerY(), score = candidate.score))
            }
            if (rowMatches.size >= 4) break
        }

        // Order top-to-bottom on screen so "el primero" = top row, "el segundo" = second row
        return rowMatches.sortedBy { it.centerY }
    }

    private fun buildDisambiguationResult(
        query: String,
        matches: List<RowMatch>
    ): ActionExecutionResult {
        val options = matches.mapIndexed { idx, rowMatch ->
            DisambiguationOption(
                index = idx,
                label = rowMatch.entry.info.displayLabel.trim()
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

    private fun clickNodeOrGesture(target: AccessibilityNodeInfo, longClick: Boolean): Boolean {
        val actionType = if (longClick) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        }

        var current: AccessibilityNodeInfo? = target
        var depth = 0
        while (current != null && depth <= 5) {
            val supportsAction = if (longClick) current.isLongClickable else current.isClickable
            if (supportsAction && current.performAction(actionType)) {
                return true
            }
            current = current.parent
            depth++
        }

        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            return dispatchTapGesture(
                x = bounds.exactCenterX(),
                y = bounds.exactCenterY(),
                durationMs = if (longClick) 650L else 80L
            )
        }
        return false
    }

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
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)

        while (queue.isNotEmpty() && results.size < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            if (depth > MAX_DEPTH) continue

            if (node.isPassword) continue

            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()
            val interesting = !text.isNullOrBlank() ||
                !desc.isNullOrBlank() ||
                node.isClickable ||
                node.isEditable

            if (interesting && node.isVisibleToUser) {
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
                            isFocused = node.isFocused
                        ),
                        rawNode = node
                    )
                )
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { child ->
                    queue.add(child to depth + 1)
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
        val score: Double
    )

    private data class SwipeCoords(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val spoken: String
    )

    companion object {
        private const val MAX_NODES = 160
        private const val MAX_DEPTH = 18
    }
}
