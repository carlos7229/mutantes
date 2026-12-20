package com.vozagent.app.domain.engine

import com.vozagent.app.domain.model.SpeechEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Decoupled speech-to-text contract so Vosk, Sherpa-ONNX, Whisper, or system offline STT
 * can be swapped without modifying domain or UI layers.
 */
interface SpeechRecognitionEngine {
    val engineName: String
    val isModelLoaded: StateFlow<Boolean>
    val isListening: StateFlow<Boolean>
    val events: Flow<SpeechEvent>

    suspend fun loadModel(modelDirectory: File): Result<Unit>
    suspend fun startListening(): Result<Unit>
    suspend fun stopListening()
    fun release()
}
