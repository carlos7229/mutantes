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
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * Singleton bridge allowing the domain layer ([AccessibilityGateway]) to interact with the
 * active [VozAccessibilityService] without leaking Android Service references.
 */
object AccessibilityBridge : AccessibilityGateway {

    private var serviceRef: WeakReference<VozAccessibilityService>? = null

    private val _isConnected = MutableStateFlow(false)
    override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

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

    override fun typeTextInFocusedField(text: String, submit: Boolean): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.typeIntoFocusedNode(text, submit)
    }

    override fun performScroll(direction: ScrollDirection): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.performSwipeScroll(direction)
    }

    override fun readScreenSummary(): ActionExecutionResult {
        val service = serviceRef?.get() ?: return notConnectedResult()
        return service.describeVisibleScreen()
    }

    private fun notConnectedResult() = ActionExecutionResult(
        success = false,
        spokenFeedback = "El servicio de accesibilidad de VozAgent no está activado. Actívalo en Ajustes."
    )
}

/**
 * Non-root AccessibilityService providing:
 * - Global navigation (Back, Home, Recents, Notifications, Quick Settings, Screenshot, Lock)
 * - Semantic UI tree capture for hybrid NLU / local LLM
 * - Fuzzy tap & long-click on UI elements by spoken text (with gesture fallback)
 * - Dictation into focused editable fields
 * - Smooth directional swipe gestures
 */
class VozAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand tree inspection keeps CPU & battery overhead near zero
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    fun captureSnapshot(): UiScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val collected = collectIndexedNodes(root)
        return UiScreenSnapshot(
            packageName = root.packageName?.toString(),
            nodes = collected.map { it.info },
            capturedAtMillis = System.currentTimeMillis()
        )
    }

    fun executeGlobalNavigation(action: GlobalNavAction): ActionExecutionResult {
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

    fun clickMatchingNode(query: String, longClick: Boolean): ActionExecutionResult {
        val root = rootInActiveWindow
            ?: return ActionExecutionResult(false, "No puedo leer la pantalla actual.")

        val indexed = collectIndexedNodes(root)
        val best = UiNodeMatcher.findBestMatch(indexed.map { it.info }, query)
            ?: return ActionExecutionResult(false, "No encontré \"$query\" en la pantalla.")

        val targetEntry = indexed.firstOrNull { it.info.id == best.node.id }
            ?: return ActionExecutionResult(false, "El elemento \"$query\" ya no está visible.")

        val actionType = if (longClick) {
            AccessibilityNodeInfo.ACTION_LONG_CLICK
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        }

        // 1. Try clicking the node itself or walking up to a clickable parent container
        var current: AccessibilityNodeInfo? = targetEntry.rawNode
        var depth = 0
        while (current != null && depth <= 4) {
            val supportsAction = if (longClick) current.isLongClickable else current.isClickable
            if (supportsAction && current.performAction(actionType)) {
                val verb = if (longClick) "Mantuve presionado" else "Toqué"
                return ActionExecutionResult(true, "$verb ${best.node.displayLabel}.")
            }
            current = current.parent
            depth++
        }

        // 2. Fallback: dispatch an exact tap/long-press gesture at the node's screen center
        val bounds = Rect()
        targetEntry.rawNode.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            val tapped = dispatchTapGesture(
                x = bounds.exactCenterX(),
                y = bounds.exactCenterY(),
                durationMs = if (longClick) 650L else 80L
            )
            if (tapped) {
                val verb = if (longClick) "Mantuve presionado" else "Toqué"
                return ActionExecutionResult(true, "$verb ${best.node.displayLabel}.")
            }
        }

        return ActionExecutionResult(false, "Encontré \"${best.node.displayLabel}\", pero no respondió al toque.")
    }

    fun typeIntoFocusedNode(text: String, submit: Boolean): ActionExecutionResult {
        val root = rootInActiveWindow
            ?: return ActionExecutionResult(false, "No puedo acceder al campo de texto actual.")

        val focusedEditable = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.takeIf { it.isEditable }
            ?: collectIndexedNodes(root)
                .firstOrNull { it.info.isEditable && it.info.isFocused }?.rawNode
            ?: collectIndexedNodes(root)
                .firstOrNull { it.info.isEditable }?.rawNode
            ?: return ActionExecutionResult(false, "No hay ningún campo de texto activo en pantalla.")

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val typed = focusedEditable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            return ActionExecutionResult(false, "No pude escribir en el campo de texto.")
        }

        if (submit) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val imeSubmitted = focusedEditable.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
                if (!imeSubmitted) {
                    clickMatchingNode("enviar", longClick = false)
                }
            } else {
                clickMatchingNode("enviar", longClick = false)
            }
            return ActionExecutionResult(true, "Escribí y envié: $text")
        }

        return ActionExecutionResult(true, "Escribí: $text")
    }

    fun performSwipeScroll(direction: ScrollDirection): ActionExecutionResult {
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
