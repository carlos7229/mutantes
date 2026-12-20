package com.vozagent.app.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vozagent.app.domain.model.AgentSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.agentSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voz_agent_settings"
)

/**
 * Local-only DataStore repository for VozAgent preferences.
 */
class AgentSettingsRepository(
    private val context: Context,
    scope: CoroutineScope
) {
    private object Keys {
        val WAKE_WORD = stringPreferencesKey("wake_word")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("wake_word_enabled")
        val TTS_FEEDBACK_ENABLED = booleanPreferencesKey("tts_feedback_enabled")
        val LOCAL_LLM_FALLBACK_ENABLED = booleanPreferencesKey("local_llm_fallback_enabled")
        val FLOATING_OVERLAY_ENABLED = booleanPreferencesKey("floating_overlay_enabled")
        val COMMAND_WINDOW_SECONDS = intPreferencesKey("command_window_seconds")
    }

    val settings: StateFlow<AgentSettings> = context.agentSettingsDataStore.data
        .map { prefs ->
            AgentSettings(
                wakeWord = prefs[Keys.WAKE_WORD]?.takeIf { it.isNotBlank() }
                    ?: AgentSettings.DEFAULT_WAKE_WORD,
                wakeWordEnabled = prefs[Keys.WAKE_WORD_ENABLED] ?: true,
                ttsFeedbackEnabled = prefs[Keys.TTS_FEEDBACK_ENABLED] ?: true,
                localLlmFallbackEnabled = prefs[Keys.LOCAL_LLM_FALLBACK_ENABLED] ?: true,
                floatingOverlayEnabled = prefs[Keys.FLOATING_OVERLAY_ENABLED] ?: false,
                activeCommandWindowSeconds = (prefs[Keys.COMMAND_WINDOW_SECONDS] ?: 8).coerceIn(3, 30)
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

    suspend fun setTtsFeedbackEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.TTS_FEEDBACK_ENABLED] = enabled }
    }

    suspend fun setLocalLlmFallbackEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.LOCAL_LLM_FALLBACK_ENABLED] = enabled }
    }

    suspend fun setFloatingOverlayEnabled(enabled: Boolean) {
        context.agentSettingsDataStore.edit { it[Keys.FLOATING_OVERLAY_ENABLED] = enabled }
    }

    suspend fun setActiveCommandWindowSeconds(seconds: Int) {
        context.agentSettingsDataStore.edit {
            it[Keys.COMMAND_WINDOW_SECONDS] = seconds.coerceIn(3, 30)
        }
    }
}
