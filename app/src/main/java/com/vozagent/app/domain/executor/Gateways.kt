package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.ActionExecutionResult
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiScreenSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * Decoupled gateway to the active non-root Android AccessibilityService.
 */
interface AccessibilityGateway {
    val isConnected: StateFlow<Boolean>

    fun currentPackageName(): String? = null
    fun captureScreenSnapshot(): UiScreenSnapshot?
    fun performGlobalNavigation(action: GlobalNavAction): ActionExecutionResult
    fun clickElementByQuery(query: String, longClick: Boolean = false): ActionExecutionResult
    suspend fun clickElementVerified(query: String, longClick: Boolean = false): ActionExecutionResult =
        clickElementByQuery(query, longClick)
    fun clickMatchingOccurrence(query: String, occurrenceIndex: Int): ActionExecutionResult =
        clickElementByQuery(query, longClick = false)
    suspend fun clickOccurrenceVerified(query: String, occurrenceIndex: Int): ActionExecutionResult =
        clickMatchingOccurrence(query, occurrenceIndex)
    fun typeTextInFocusedField(text: String, submit: Boolean = false): ActionExecutionResult
    suspend fun searchInCurrentApp(query: String, openMatch: Boolean = true): ActionExecutionResult
    fun performScroll(direction: ScrollDirection): ActionExecutionResult
    fun readScreenSummary(): ActionExecutionResult
}

/**
 * Executes any interpreted [AgentAction] via non-root Android APIs (AccessibilityService + Intents).
 */
interface DeviceActionExecutor {
    suspend fun execute(action: AgentAction): ActionExecutionResult
}

/**
 * Local Text-to-Speech feedback engine (Android native offline TTS).
 */
interface TtsGateway {
    fun speak(message: String)
    suspend fun speakAndAwait(message: String) {
        speak(message)
    }
    fun stop()
    fun shutdown()
}
