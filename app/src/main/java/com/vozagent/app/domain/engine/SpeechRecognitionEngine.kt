package com.vozagent.app.domain.engine

import com.vozagent.app.domain.model.SpeechEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

enum class ListeningProfile {
    /** Low-power continuous listening waiting for the local wake word. */
    PASSIVE_WAKE_WORD,
    /** High-accuracy listening for active commands, chained steps, and dictation. */
    ACTIVE_COMMAND
}

/**
 * Decoupled speech-to-text contract so Vosk, Android On-Device SpeechRecognizer,
 * Sherpa-ONNX, or Whisper can be swapped or combined cleanly.
 */
interface SpeechRecognitionEngine {
    val engineName: String
    val isModelLoaded: StateFlow<Boolean>
    val isListening: StateFlow<Boolean>
    val isOnDeviceSystemAvailable: Boolean
        get() = false
    val events: Flow<SpeechEvent>

    suspend fun loadModel(modelDirectory: File): Result<Unit>
    suspend fun startListening(): Result<Unit>
    suspend fun setListeningProfile(profile: ListeningProfile) = Unit
    suspend fun setMutedForTts(muted: Boolean) = Unit
    suspend fun stopListening()
    fun release()
}
