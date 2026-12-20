package com.vozagent.app.data.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.nlu.SpanishPhoneticCorrector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * High-accuracy local Speech-to-Text engine backed by Android's On-Device SpeechRecognizer
 * (`createOnDeviceSpeechRecognizer` on Android 12+ / API 31+, or offline-preferred recognizer on API 26–30).
 *
 * Requires ZERO INTERNET permission in VozAgent and achieves dramatically higher accuracy
 * for Colombian/LATAM Spanish dictation, names, and multi-step chained voice requests.
 */
class AndroidOnDeviceSpeechEngine(
    private val context: Context
) : SpeechRecognitionEngine {

    private val mainHandler = Handler(Looper.getMainLooper())

    override val isOnDeviceSystemAvailable: Boolean
        get() = checkAvailability()

    override val engineName: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            "Android On-Device Neural STT (es-CO)"
        } else {
            "Android Offline SpeechRecognizer"
        }

    private val _isModelLoaded = MutableStateFlow(true)
    override val isModelLoaded: StateFlow<Boolean> = _isModelLoaded.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _events = MutableSharedFlow<SpeechEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<SpeechEvent> = _events.asSharedFlow()

    private var recognizer: SpeechRecognizer? = null
    private var shouldKeepListening: Boolean = false
    private var restartRunnable: Runnable? = null

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            _isListening.value = true
            _events.tryEmit(SpeechEvent.Ready)
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty()
            if (best.isNotBlank()) {
                _events.tryEmit(SpeechEvent.PartialResult(SpanishPhoneticCorrector.correct(best)))
            }
        }

        override fun onResults(results: Bundle?) {
            val matches = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { SpanishPhoneticCorrector.correct(it) }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                .orEmpty()

            if (matches.isNotEmpty()) {
                _events.tryEmit(
                    SpeechEvent.FinalResult(
                        text = matches.first(),
                        alternatives = matches.drop(1)
                    )
                )
            }
            if (shouldKeepListening) {
                scheduleRestart(delayMs = 300L)
            } else {
                _isListening.value = false
            }
        }

        override fun onError(error: Int) {
            val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY

            if (recoverable && shouldKeepListening) {
                val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 550L else 280L
                scheduleRestart(delayMs = backoff)
            } else if (!recoverable) {
                _isListening.value = false
                _events.tryEmit(SpeechEvent.Error(describeError(error)))
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    override suspend fun loadModel(modelDirectory: File): Result<Unit> {
        _isModelLoaded.value = checkAvailability()
        return if (_isModelLoaded.value) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("El motor de voz offline de Android no está disponible en este dispositivo."))
        }
    }

    override suspend fun startListening(): Result<Unit> = withContext(Dispatchers.Main.immediate) {
        runCatching {
            require(checkAvailability()) {
                "Reconocimiento de voz offline de Android no disponible."
            }
            shouldKeepListening = true
            cancelPendingRestart()
            startRecognizerOnMain()
        }
    }

    override suspend fun stopListening() = withContext(Dispatchers.Main.immediate) {
        shouldKeepListening = false
        cancelPendingRestart()
        destroyRecognizerOnMain()
        _isListening.value = false
    }

    override fun release() {
        mainHandler.post {
            shouldKeepListening = false
            cancelPendingRestart()
            destroyRecognizerOnMain()
            _isListening.value = false
        }
    }

    private fun checkAvailability(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return true
        }
        return SpeechRecognizer.isRecognitionAvailable(context)
    }

    private fun startRecognizerOnMain() {
        if (recognizer == null) {
            recognizer = createRecognizer()
            recognizer?.setRecognitionListener(listener)
        }
        val intent = buildRecognizerIntent()
        runCatching {
            recognizer?.startListening(intent)
            _isListening.value = true
        }.onFailure {
            destroyRecognizerOnMain()
            recognizer = createRecognizer()
            recognizer?.setRecognitionListener(listener)
            recognizer?.startListening(intent)
            _isListening.value = true
        }
    }

    private fun createRecognizer(): SpeechRecognizer {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
    }

    private fun buildRecognizerIntent(): Intent {
        val deviceLocale = Locale.getDefault()
        val langTag = if (deviceLocale.language.equals("es", ignoreCase = true)) {
            deviceLocale.toLanguageTag()
        } else {
            "es-CO"
        }

        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        cancelPendingRestart()
        val task = Runnable {
            if (shouldKeepListening) {
                startRecognizerOnMain()
            }
        }
        restartRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelPendingRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
    }

    private fun destroyRecognizerOnMain() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }

    private fun describeError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta el permiso de micrófono."
        SpeechRecognizer.ERROR_AUDIO -> "Error de audio del micrófono."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Idioma español offline no descargado en el sistema."
        else -> "Error en el motor de voz de Android ($code)."
    }
}
