package com.vozagent.app.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.SpeechEngineMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.agentSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voz_agent_settings"
)

/**
 * Local-only DataStore repository for VozAgent preferences, Speech Engine mode,
 * Continuous Conversation Chaining, and Financial/Privacy Shield rules.
 */
class AgentSettingsRepository(
    private val context: Context,
    scope: CoroutineScope
) {
    private object Keys {
        val WAKE_WORD = stringPreferencesKey("wake_word")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("wake_word_enabled")
        val CONTINUOUS_CONVERSATION_ENABLED = booleanPreferencesKey("continuous_conversation_enabled")
        val GUIDED_CONFIRMATION_ENABLED = booleanPreferencesKey("guided_confirmation_enabled")
        val SPEECH_ENGINE_MODE = stringPreferencesKey("speech_engine_mode")
        val TTS_FEEDBACK_ENABLED = booleanPreferencesKey("tts_feedback_enabled")
        val LOCAL_LLM_FALLBACK_ENABLED = booleanPreferencesKey("local_llm_fallback_enabled")
        val COMMAND_WINDOW_SECONDS = intPreferencesKey("command_window_seconds")
        val FINANCIAL_SHIELD_ENABLED = booleanPreferencesKey("financial_shield_enabled")
        val STRICT_ALLOWLIST_MODE = booleanPreferencesKey("strict_allowlist_mode")
        val CUSTOM_BLOCKED_PACKAGES = stringSetPreferencesKey("custom_blocked_packages")
        val CUSTOM_ALLOWED_PACKAGES = stringSetPreferencesKey("custom_allowed_packages")
    }

    val settings: StateFlow<AgentSettings> = context.agentSettingsDataStore.data
        .map { prefs ->
            val engineMode = prefs[Keys.SPEECH_ENGINE_MODE]
                ?.let { runCatching { SpeechEngineMode.valueOf(it) }.getOrNull() }
                ?: SpeechEngineMode.HYBRID_ON_DEVICE

            AgentSettings(
                wakeWord = prefs[Keys.WAKE_WORD]?.takeIf { it.isNotBlank() }
                    ?: AgentSettings.DEFAULT_WAKE_WORD,
                wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: true,
                continuousConversationEnabled = prefs[Keys.CONTINUOUS_CONVERSATION_ENABLED] ?: true,
                guidedConfirmationEnabled = prefs[Keys.GUIDED_CONFIRMATION_ENABLED] ?: true,
                speechEngineMode = engineMode,
                ttsFeedbackEnabled = prefs[Keys.TTS_FEEDBACK_ENABLED] ?: true,
                localLlmFallbackEnabled = prefs[Keys.LOCAL_LLM_FALLBACK_ENABLED] ?: true,
                activeCommandWindowSeconds = (prefs[Keys.COMMAND_WINDOW_SECONDS] ?: 14).coerceIn(4, 30),
                financialShieldEnabled = prefs[Keys.FINANCIAL_SHIELD_ENABLED] ?: true,
                strictAllowlistMode = prefs[Keys.STRICT_ALLOWLIST_MODE] ?: false,
                customBlockedPackages = prefs[Keys.CUSTOM_BLOCKED_PACKAGES] ?: emptySet(),
                customAllowedPackages = prefs[Keys.CUSTOM_ALLOWED_PACKAGES] ?: emptySet()
            )
        }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = AgentSettings()
        )

    suspend fun updateWakeWord(wakeWord: String) {
        val cleaned = wakeWord.trim().lowercase()
        if (cleaned.isBlank()) return
        context.agentSettingsDataStore.edit { it[Keys.WAKE_WORD] = cleaned }
    }

    suspend fun setWakeWordEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.WAKE_WORD_ENABLED] = enabled }
    }

    suspend fun setContinuousConversationEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.CONTINUOUS_CONVERSATION_ENABLED] = enabled }
    }

    suspend fun setGuidedConfirmationEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.GUIDED_CONFIRMATION_ENABLED] = enabled }
    }

    suspend fun setSpeechEngineMode(mode: SpeechEngineMode) {
        context.agentSettingsDataStore.edit { it[Keys.SPEECH_ENGINE_MODE] = mode.name }
    }

    suspend fun setTtsFeedbackEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.TTS_FEEDBACK_ENABLED] = enabled }
    }

    suspend fun setLocalLlmFallbackEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.LOCAL_LLM_FALLBACK_ENABLED] = enabled }
    }

    suspend fun setActiveCommandWindowSeconds(seconds: Int) {
        context.agentSettingsDataStore.edit {
            it[Keys.COMMAND_WINDOW_SECONDS] = seconds.coerceIn(4, 30)
        }
    }

    suspend fun setFinancialShieldEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.FINANCIAL_SHIELD_ENABLED] = enabled }
    }

    suspend fun setStrictAllowlistMode(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.STRICT_ALLOWLIST_MODE] = enabled }
    }

    suspend fun toggleCustomBlockedPackage(packageName: String) {
        val pkg = packageName.trim().lowercase()
        if (pkg.isBlank()) return
        context.agentSettingsDataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_BLOCKED_PACKAGES] ?: emptySet()
            prefs[Keys.CUSTOM_BLOCKED_PACKAGES] = if (pkg in current) current - pkg else current + pkg
        }
    }

    suspend fun toggleCustomAllowedPackage(packageName: String) {
        val pkg = packageName.trim().lowercase()
        if (pkg.isBlank()) return
        context.agentSettingsDataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_ALLOWED_PACKAGES] ?: emptySet()
            prefs[Keys.CUSTOM_ALLOWED_PACKAGES] = if (pkg in current) current - pkg else current + pkg
        }
    }
}
