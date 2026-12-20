package com.vozagent.app.data.speech

import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.SpeechEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File

@Serializable
private data class VoskHypothesis(
    val text: String = "",
    val partial: String = ""
)

/**
 * 100% offline Spanish Speech-to-Text engine backed by Alpha Cephei Vosk.
 * Zero dependency on Google Speech Services or network connectivity.
 */
class VoskSpeechEngine : SpeechRecognitionEngine {

    override val engineName: String = "Vosk Offline (16 kHz)"

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val _isModelLoaded = MutableStateFlow(false)
    override val isModelLoaded: StateFlow<Boolean> = _isModelLoaded.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _events = MutableSharedFlow<SpeechEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<SpeechEvent> = _events.asSharedFlow()

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var loadedModelPath: String? = null

    private val recognitionListener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val partial = parsePartial(hypothesis)
            if (partial.isNotBlank()) {
                _events.tryEmit(SpeechEvent.PartialResult(partial))
            }
        }

        override fun onResult(hypothesis: String?) {
            val text = parseText(hypothesis)
            if (text.isNotBlank()) {
                _events.tryEmit(SpeechEvent.FinalResult(text))
            }
        }

        override fun onFinalResult(hypothesis: String?) {
            val text = parseText(hypothesis)
            if (text.isNotBlank()) {
                _events.tryEmit(SpeechEvent.FinalResult(text))
            }
        }

        override fun onError(exception: Exception?) {
            _isListening.value = false
            _events.tryEmit(
                SpeechEvent.Error(exception?.message ?: "Error en el motor de voz Vosk")
            )
        }

        override fun onTimeout() {
            // Keep listening seamlessly on silence timeouts
        }
    }

    override suspend fun loadModel(modelDirectory: File): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                require(modelDirectory.exists() && modelDirectory.isDirectory) {
                    "La carpeta del modelo Vosk no existe: ${modelDirectory.absolutePath}"
                }
                if (loadedModelPath == modelDirectory.absolutePath && model != null) {
                    _isModelLoaded.value = true
                    return@runCatching
                }

                stopInternal()
                model?.close()
                model = null

                LibVosk.setLogLevel(LogLevel.WARNINGS)
                model = Model(modelDirectory.absolutePath)
                loadedModelPath = modelDirectory.absolutePath
                _isModelLoaded.value = true
                _events.tryEmit(SpeechEvent.Ready)
            }.onFailure {
                _isModelLoaded.value = false
            }
        }
    }

    override suspend fun startListening(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val activeModel = model
                    ?: throw IllegalStateException("Debes cargar un modelo Vosk antes de escuchar.")

                if (_isListening.value && speechService != null) return@runCatching

                stopInternal()
                val recognizer = Recognizer(activeModel, SAMPLE_RATE_HZ)
                val service = SpeechService(recognizer, SAMPLE_RATE_HZ)
                speechService = service
                service.startListening(recognitionListener)
                _isListening.value = true
            }.onFailure {
                _isListening.value = false
            }
        }
    }

    override suspend fun stopListening() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                stopInternal()
                _events.tryEmit(SpeechEvent.Stopped)
            }
        }
    }

    override fun release() {
        stopInternal()
        runCatching { model?.close() }
        model = null
        loadedModelPath = null
        _isModelLoaded.value = false
    }

    private fun stopInternal() {
        runCatching {
            speechService?.stop()
            speechService?.shutdown()
        }
        speechService = null
        _isListening.value = false
    }

    private fun parsePartial(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching { json.decodeFromString<VoskHypothesis>(rawJson).partial.trim() }
            .getOrDefault("")
    }

    private fun parseText(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching { json.decodeFromString<VoskHypothesis>(rawJson).text.trim() }
            .getOrDefault("")
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16000.0f
    }
}
