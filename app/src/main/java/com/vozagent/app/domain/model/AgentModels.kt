package com.vozagent.app.domain.model

import kotlinx.serialization.Serializable

/**
 * High-level lifecycle state of the local voice agent.
 */
sealed interface AgentState {
    data object Idle : AgentState
    data class LoadingModel(val message: String = "Cargando modelo local...") : AgentState
    data class WaitingForWakeWord(val wakeWord: String) : AgentState
    data class ListeningCommand(
        val partialText: String = "",
        val isFollowUpSession: Boolean = false
    ) : AgentState
    data class WaitingForUserResponse(
        val prompt: String,
        val quickReplies: List<String> = emptyList(),
        val partialText: String = ""
    ) : AgentState
    data class Processing(val utterance: String) : AgentState
    data class Executing(val actionSummary: String) : AgentState
    data class Error(val message: String) : AgentState
}

/**
 * Low-level events emitted by any decoupled [com.vozagent.app.domain.engine.SpeechRecognitionEngine].
 */
sealed interface SpeechEvent {
    data object Ready : SpeechEvent
    data class PartialResult(val text: String) : SpeechEvent
    data class FinalResult(
        val text: String,
        val alternatives: List<String> = emptyList()
    ) : SpeechEvent
    data class Error(val message: String) : SpeechEvent
    data object Stopped : SpeechEvent
}

@Serializable
enum class SpeechEngineMode {
    /** Vosk listens continuously for wake word; Android On-Device STT captures commands/dictation with high accuracy. */
    HYBRID_ON_DEVICE,
    /** Uses Android's built-in on-device/offline recognizer exclusively. */
    SYSTEM_OFFLINE_ONLY,
    /** Uses Alpha Cephei Vosk exclusively (100% independent of system speech services). */
    VOSK_ONLY
}

@Serializable
enum class GlobalNavAction {
    BACK,
    HOME,
    RECENTS,
    NOTIFICATIONS,
    QUICK_SETTINGS,
    SCREENSHOT,
    LOCK_SCREEN
}

@Serializable
enum class ScrollDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT
}

@Serializable
enum class VolumeDirection {
    UP,
    DOWN,
    MUTE,
    MAX
}

@Serializable
enum class InterpretationSource {
    RULE_ENGINE,
    EMBEDDED_ML,
    LOCAL_LLM
}

/**
 * Executable non-root actions supported by VozAgent.
 */
@Serializable
sealed interface AgentAction {
    @Serializable
    data class GlobalNavigation(val action: GlobalNavAction) : AgentAction

    @Serializable
    data class ClickElement(
        val query: String,
        val longClick: Boolean = false,
        val confirmed: Boolean = false
    ) : AgentAction

    @Serializable
    data class TypeText(
        val text: String,
        val submit: Boolean = false,
        val confirmed: Boolean = false
    ) : AgentAction

    @Serializable
    data class SearchInApp(val query: String, val openMatch: Boolean = true) : AgentAction

    @Serializable
    data class SelectDisambiguatedOption(val targetLabel: String, val occurrenceIndex: Int = 0) : AgentAction

    @Serializable
    data class WaitForUi(val durationMs: Long = 1500L, val reason: String = "Esperando pantalla") : AgentAction

    @Serializable
    data class Scroll(val direction: ScrollDirection) : AgentAction

    @Serializable
    data object ReadScreen : AgentAction

    @Serializable
    data class OpenApp(val appQuery: String) : AgentAction

    @Serializable
    data class AdjustVolume(val direction: VolumeDirection) : AgentAction

    @Serializable
    data class SetAlarm(val hour: Int, val minute: Int, val label: String? = null) : AgentAction

    @Serializable
    data class SetTimer(val seconds: Int, val label: String? = null) : AgentAction

    @Serializable
    data class ToggleFlashlight(val enabled: Boolean? = null) : AgentAction

    @Serializable
    data class WebSearch(val query: String) : AgentAction

    @Serializable
    data class DialNumber(val query: String) : AgentAction

    @Serializable
    data object EndConversationSession : AgentAction

    @Serializable
    data object PauseListening : AgentAction

    @Serializable
    data object StopAgent : AgentAction

    @Serializable
    data object RepeatLast : AgentAction

    @Serializable
    data object ShowHelp : AgentAction

    @Serializable
    data class SpeakResponse(val message: String) : AgentAction

    @Serializable
    data class AskUser(
        val question: String,
        val quickReplies: List<String> = emptyList(),
        val proposedActions: List<AgentAction> = emptyList()
    ) : AgentAction

    @Serializable
    data class LearnAlias(
        val spokenPhrase: String,
        val targetLabel: String
    ) : AgentAction

    @Serializable
    data class LearnRoutine(
        val triggerPhrase: String,
        val targetCommand: String
    ) : AgentAction
}

/**
 * A structured action plan produced by either the fast Spanish rule engine or an on-device LLM.
 */
data class AgentActionPlan(
    val actions: List<AgentAction>,
    val source: InterpretationSource,
    val confidence: Float,
    val summary: String,
    val rawUtterance: String
)

/**
 * Candidate on-screen option presented to the user during guided disambiguation.
 */
data class DisambiguationOption(
    val index: Int,
    val label: String,
    val subtitle: String = ""
) {
    val spokenLabel: String
        get() = if (subtitle.isNotBlank()) "$label ($subtitle)" else label
}

/**
 * Interactive prompt returned by an executor when user confirmation, disambiguation,
 * or recovery input is needed before continuing a workflow.
 */
sealed interface InteractionPrompt {
    data class DisambiguateOptions(
        val query: String,
        val options: List<DisambiguationOption>
    ) : InteractionPrompt

    data class NotFoundRecovery(
        val query: String,
        val visibleSuggestions: List<String> = emptyList()
    ) : InteractionPrompt
}

/**
 * Lightweight, privacy-preserving representation of an on-screen UI element
 * extracted via Android's AccessibilityService (no root required).
 */
@Serializable
data class UiNodeInfo(
    val id: String,
    val text: String? = null,
    val contentDescription: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isFocused: Boolean = false,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val hasClickableAncestor: Boolean = false
) {
    val displayLabel: String
        get() = listOfNotNull(text?.takeIf { it.isNotBlank() }, contentDescription?.takeIf { it.isNotBlank() })
            .firstOrNull()
            .orEmpty()

    val hasValidBounds: Boolean
        get() = boundsRight > boundsLeft && boundsBottom > boundsTop

    val centerX: Int
        get() = (boundsLeft + boundsRight) / 2

    val centerY: Int
        get() = (boundsTop + boundsBottom) / 2

    val heightPx: Int
        get() = (boundsBottom - boundsTop).coerceAtLeast(0)
}

@Serializable
data class UiScreenSnapshot(
    val packageName: String? = null,
    val nodes: List<UiNodeInfo> = emptyList(),
    val capturedAtMillis: Long = 0L
)

data class ActionExecutionResult(
    val success: Boolean,
    val spokenFeedback: String,
    val detail: String = "",
    val interactionPrompt: InteractionPrompt? = null
)

@Serializable
data class CommandExecutionRecord(
    val id: String,
    val utterance: String,
    val actionSummary: String,
    val source: InterpretationSource,
    val success: Boolean,
    val feedback: String,
    val latencyMs: Long,
    val timestampMs: Long
)

data class AgentSettings(
    val wakeWord: String = DEFAULT_WAKE_WORD,
    val wakeWordEnabled: Boolean = true,
    val continuousConversationEnabled: Boolean = true,
    val guidedConfirmationEnabled: Boolean = true,
    val speechEngineMode: SpeechEngineMode = SpeechEngineMode.HYBRID_ON_DEVICE,
    val ttsFeedbackEnabled: Boolean = true,
    val localLlmFallbackEnabled: Boolean = true,
    val activeCommandWindowSeconds: Int = 14,
    val financialShieldEnabled: Boolean = true,
    val strictAllowlistMode: Boolean = false,
    val customBlockedPackages: Set<String> = emptySet(),
    val customAllowedPackages: Set<String> = emptySet()
) {
    companion object {
        const val DEFAULT_WAKE_WORD = "oye agente"
    }
}

/**
 * Immutable runtime snapshot exposed by [com.vozagent.app.domain.orchestrator.AgentOrchestrator]
 * to Compose UI, ForegroundService notifications, and Quick Settings Tile.
 */
data class AgentRuntimeSnapshot(
    val state: AgentState = AgentState.Idle,
    val partialTranscript: String = "",
    val lastUtterance: String = "",
    val lastFeedback: String = "",
    val isServiceRunning: Boolean = false,
    val isAccessibilityConnected: Boolean = false,
    val activeSpeechEngineLabel: String = "Híbrido (Vosk + On-Device)",
    val onDeviceSttAvailable: Boolean = false,
    val audioLevel: Float = 0f,
    val audioHealthNote: String? = null,
    val localLlmAvailable: Boolean = false,
    val localLlmProviderName: String = "Sin modelo LLM cargado",
    val history: List<CommandExecutionRecord> = emptyList()
)
