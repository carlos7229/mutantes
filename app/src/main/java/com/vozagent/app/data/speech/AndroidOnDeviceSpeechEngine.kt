package com.vozagent.app.data.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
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
 * Automatically probes installed on-device Spanish locales (es-CO → es-419 → es-US → es-ES)
 * and retries transient AudioRecord handoff errors before reporting failure.
 */
class AndroidOnDeviceSpeechEngine(
    private val context: Context
) : SpeechRecognitionEngine {

    private val mainHandler = Handler(Looper.getMainLooper())

    override val isOnDeviceSystemAvailable: Boolean
        get() = checkAvailability()

    @Volatile
    private var activeLanguageTag: String = defaultSpanishLocaleTag()
    private val spanishFallbacks = listOf("es-CO", "es-419", "es-MX", "es-US", "es-ES")
    private var fallbackLocaleIndex: Int = 0
    private var consecutiveAudioErrors: Int = 0

    override val engineName: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            "Android On-Device ($activeLanguageTag)"
        } else {
            "Android Offline ($activeLanguageTag)"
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

    init {
        probeInstalledSpanishOnDeviceLocale()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveAudioErrors = 0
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
            consecutiveAudioErrors = 0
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
                scheduleRestart(delayMs = 320L)
            } else {
                _isListening.value = false
            }
        }

        override fun onError(error: Int) {
            if (!shouldKeepListening) {
                _isListening.value = false
                return
            }

            // 1. If the requested Spanish dialect isn't installed on-device, cycle through other Spanish packs
            if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
            ) {
                if (fallbackLocaleIndex < spanishFallbacks.size) {
                    val nextTag = spanishFallbacks[fallbackLocaleIndex++]
                    if (nextTag != activeLanguageTag) {
                        activeLanguageTag = nextTag
                        destroyRecognizerOnMain()
                        scheduleRestart(delayMs = 200L)
                        return
                    }
                }
            }

            // 2. Transient AudioRecord handoff error right after Vosk stops: retry up to 2 times cleanly
            if (error == SpeechRecognizer.ERROR_AUDIO && consecutiveAudioErrors < 2) {
                consecutiveAudioErrors++
                destroyRecognizerOnMain()
                scheduleRestart(delayMs = 380L)
                return
            }

            // 3. Normal recoverable silence / busy errors
            val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY

            if (recoverable) {
                val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 500L else 280L
                scheduleRestart(delayMs = backoff)
            } else {
                _isListening.value = false
                _events.tryEmit(SpeechEvent.Error(describeError(error)))
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    override suspend fun loadModel(modelDirectory: File): Result<Unit> {
        probeInstalledSpanishOnDeviceLocale()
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
            consecutiveAudioErrors = 0
            fallbackLocaleIndex = 0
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

    /**
     * On Android 13+ (API 33+), inspects which Spanish on-device language packs are already installed
     * (e.g. es-US or es-ES) so we pick a guaranteed working neural offline model instead of failing on es-CO.
     */
    private fun probeInstalledSpanishOnDeviceLocale() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return

        mainHandler.post {
            runCatching {
                val probe = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                val probeIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                probe.checkRecognitionSupport(
                    probeIntent,
                    context.mainExecutor,
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                            val installed = recognitionSupport.installedOnDeviceLanguages
                            val bestInstalled = spanishFallbacks.firstOrNull { candidate ->
                                installed.any { it.equals(candidate, ignoreCase = true) }
                            } ?: installed.firstOrNull { it.startsWith("es", ignoreCase = true) }

                            if (bestInstalled != null) {
                                activeLanguageTag = bestInstalled
                            }
                            runCatching { probe.destroy() }
                        }

                        override fun onError(error: Int) {
                            runCatching { probe.destroy() }
                        }
                    }
                )
            }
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

    private fun buildRecognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLanguageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, activeLanguageTag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
        }

    private fun defaultSpanishLocaleTag(): String {
        val deviceLocale = Locale.getDefault()
        return if (deviceLocale.language.equals("es", ignoreCase = true)) {
            deviceLocale.toLanguageTag()
        } else {
            "es-CO"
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
        SpeechRecognizer.ERROR_AUDIO -> "Conflicto de audio del micrófono."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Idioma español offline ($activeLanguageTag) no descargado."
        else -> "Error en el motor de voz de Android ($code)."
    }
}
