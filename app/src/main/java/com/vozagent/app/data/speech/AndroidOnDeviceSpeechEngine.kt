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
import com.vozagent.app.domain.diagnostics.DiagnosticBlackBox
import com.vozagent.app.domain.diagnostics.DiagnosticCategory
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
 * High-accuracy local Speech-to-Text engine backed by Android's SpeechRecognizer:
 *
 * Tier 1: `SpeechRecognizer.createOnDeviceSpeechRecognizer` (Android 12+ SODA neural on-device)
 *         with automatic probing of installed Spanish packs (`es-CO` → `es-419` → `es-MX` → `es-US` → `es-ES`).
 * Tier 2: `SpeechRecognizer.createSpeechRecognizer` (device's built-in RecognitionService with
 *         `EXTRA_PREFER_OFFLINE = true`) if SODA on-device pack isn't downloaded yet on the phone.
 *
 * Also exposes [triggerSpanishModelDownload] (Android 13+) so the user can install the offline
 * Spanish neural pack in 1 tap without granting INTERNET permission to VozAgent.
 */
class AndroidOnDeviceSpeechEngine(
    private val context: Context,
    private val blackBox: DiagnosticBlackBox? = null
) : SpeechRecognitionEngine {

    private val mainHandler = Handler(Looper.getMainLooper())

    override val isOnDeviceSystemAvailable: Boolean
        get() = checkAvailability()

    @Volatile
    private var activeLanguageTag: String = defaultSpanishLocaleTag()
    @Volatile
    private var useSystemServiceFallback: Boolean = false
    @Volatile
    private var installedOnDeviceSpanishFound: Boolean = false

    private val spanishFallbacks = listOf("es-CO", "es-419", "es-MX", "es-US", "es-ES")
    private var fallbackLocaleIndex: Int = 0
    private var consecutiveAudioErrors: Int = 0

    override val engineName: String
        get() = when {
            !useSystemServiceFallback &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
                "Android On-Device ($activeLanguageTag)"

            SpeechRecognizer.isRecognitionAvailable(context) ->
                "Android Voz Sistema ($activeLanguageTag)"

            else -> "Android STT no disponible"
        }

    private val _isModelLoaded = MutableStateFlow(true)
    override val isModelLoaded: StateFlow<Boolean> = _isModelLoaded.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _audioHealthNote = MutableStateFlow<String?>(null)
    override val audioHealthNote: StateFlow<String?> = _audioHealthNote.asStateFlow()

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

    /**
     * Triggers Android 13+'s built-in system download of the offline Spanish speech pack
     * inside Google Speech Services (VozAgent itself still requires zero INTERNET permission).
     */
    fun triggerSpanishModelDownload(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return false
        return runCatching {
            mainHandler.post {
                runCatching {
                    val downloader = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CO")
                    }
                    downloader.triggerModelDownload(intent)
                    // Also request es-US/es-ES fallback if device uses generic LATAM pack
                    val esUsIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-US")
                    }
                    downloader.triggerModelDownload(esUsIntent)
                    mainHandler.postDelayed({ runCatching { downloader.destroy() } }, 1500L)
                }
            }
            true
        }.getOrDefault(false)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveAudioErrors = 0
            _isListening.value = true
            _audioHealthNote.value = "Micrófono activo ($engineName)"
            blackBox?.log(DiagnosticCategory.SPEECH, "Android STT listo", engineName)
            _events.tryEmit(SpeechEvent.Ready)
        }

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) {
            _audioLevel.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            _audioLevel.value = 0f
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty()
            if (best.isNotBlank()) {
                _events.tryEmit(SpeechEvent.PartialResult(SpanishPhoneticCorrector.correct(best)))
            }
        }

        override fun onResults(results: Bundle?) {
            consecutiveAudioErrors = 0
            _audioLevel.value = 0f
            val matches = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { SpanishPhoneticCorrector.correct(it) }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                .orEmpty()

            if (matches.isNotEmpty()) {
                blackBox?.log(DiagnosticCategory.SPEECH, "Android STT final: «${matches.first()}»", engineName)
                _events.tryEmit(
                    SpeechEvent.FinalResult(
                        text = matches.first(),
                        alternatives = matches.drop(1)
                    )
                )
            }
            if (shouldKeepListening) {
                scheduleRestart(delayMs = 260L)
            } else {
                _isListening.value = false
            }
        }

        override fun onError(error: Int) {
            _audioLevel.value = 0f
            if (!shouldKeepListening) {
                _isListening.value = false
                return
            }

            blackBox?.log(DiagnosticCategory.SPEECH, "Android STT onError($error)", describeError(error))

            // 1. On-Device SODA failed with language/server/support error -> cycle Spanish locales,
            //    and if none are installed on-device, seamlessly drop to Tier 2 (Android System RecognitionService)!
            if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT
            ) {
                if (!useSystemServiceFallback && fallbackLocaleIndex < spanishFallbacks.size) {
                    val nextTag = spanishFallbacks[fallbackLocaleIndex++]
                    if (nextTag != activeLanguageTag) {
                        activeLanguageTag = nextTag
                        destroyRecognizerOnMain()
                        scheduleRestart(delayMs = 150L)
                        return
                    }
                }
                if (!useSystemServiceFallback && SpeechRecognizer.isRecognitionAvailable(context)) {
                    useSystemServiceFallback = true
                    activeLanguageTag = defaultSpanishLocaleTag()
                    _audioHealthNote.value = "Cambiando a Reconocimiento de Voz del Sistema"
                    blackBox?.log(DiagnosticCategory.SPEECH, "Android STT Tier 1 -> Tier 2 fallback", activeLanguageTag)
                    destroyRecognizerOnMain()
                    scheduleRestart(delayMs = 180L)
                    return
                }
            }

            // 2. Transient AudioRecord / Client / Busy errors: retry briefly, then hand back to Vosk!
            if (error == SpeechRecognizer.ERROR_AUDIO ||
                error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
            ) {
                consecutiveAudioErrors++
                if (consecutiveAudioErrors <= 2) {
                    destroyRecognizerOnMain()
                    scheduleRestart(delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 420L else 300L)
                } else {
                    _isListening.value = false
                    _audioHealthNote.value = "${describeError(error)} — cambiando a Vosk"
                    _events.tryEmit(SpeechEvent.Error(describeError(error)))
                }
                return
            }

            // 3. Normal recoverable silence / no-match timeouts
            val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

            if (recoverable) {
                scheduleRestart(delayMs = 220L)
            } else {
                _isListening.value = false
                _audioHealthNote.value = describeError(error)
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
            Result.failure(IllegalStateException("El motor de voz de Android no está disponible en este dispositivo."))
        }
    }

    override suspend fun startListening(): Result<Unit> = withContext(Dispatchers.Main.immediate) {
        runCatching {
            require(checkAvailability()) {
                "Reconocimiento de voz de Android no disponible."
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
        _audioLevel.value = 0f
    }

    override fun release() {
        mainHandler.post {
            shouldKeepListening = false
            cancelPendingRestart()
            destroyRecognizerOnMain()
            _isListening.value = false
        }
    }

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
                                installedOnDeviceSpanishFound = true
                                useSystemServiceFallback = false
                            } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
                                // No SODA Spanish pack installed yet -> immediately use Tier 2 System Recognizer
                                // instead of failing and falling back to tiny Vosk!
                                installedOnDeviceSpanishFound = false
                                useSystemServiceFallback = true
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
        return if (!useSystemServiceFallback &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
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
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Sin paquete offline de español en Android."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Idioma español ($activeLanguageTag) no descargado."
        else -> "Error del motor Android ($code)."
    }
}
