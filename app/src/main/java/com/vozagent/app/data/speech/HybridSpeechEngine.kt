package com.vozagent.app.data.speech

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import com.vozagent.app.domain.diagnostics.DiagnosticBlackBox
import com.vozagent.app.domain.diagnostics.DiagnosticCategory
import com.vozagent.app.domain.engine.ListeningProfile
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.SpeechEngineMode
import com.vozagent.app.domain.model.SpeechEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Phase 0 Audio Supervisor & Dual-Engine Coordinator:
 * - **Vosk Offline (direct AudioRecord + live RMS + ColorOS zero-frame recovery)**
 * - **Android On-Device Neural STT (Tier 1 SODA + Tier 2 System)**
 *
 * Guarantees:
 * - Strictly releases the previous microphone owner BEFORE opening the next one.
 * - Monitors Android 10+ `AudioRecordingCallback.isClientSilenced` (zero extra permissions)
 *   so ColorOS/call/mic preemption is immediately visible in UI & [DiagnosticBlackBox].
 * - Runs a 3.5 s startup Watchdog on Android STT so a hung system recognizer never leaves
 *   the app silently deaf — it automatically falls back to Vosk.
 */
class HybridSpeechEngine(
    private val scope: CoroutineScope,
    private val voskEngine: VoskSpeechEngine,
    private val onDeviceEngine: AndroidOnDeviceSpeechEngine,
    private val settingsFlow: StateFlow<AgentSettings>,
    private val context: Context? = null,
    private val blackBox: DiagnosticBlackBox? = null
) : SpeechRecognitionEngine {

    private val mutex = Mutex()

    override val isOnDeviceSystemAvailable: Boolean
        get() = onDeviceEngine.isOnDeviceSystemAvailable

    private enum class ActiveBackend { NONE, VOSK, ON_DEVICE }

    @Volatile
    private var activeBackend: ActiveBackend = ActiveBackend.NONE
    private var desiredProfile: ListeningProfile = ListeningProfile.PASSIVE_WAKE_WORD
    private var sessionActive: Boolean = false
    @Volatile
    private var isMutedForTts: Boolean = false
    private var lastFallbackNotice: String? = null
    private var onDeviceWatchdogJob: Job? = null
    @Volatile
    private var onDeviceResponded: Boolean = false

    override val engineName: String
        get() = when {
            activeBackend == ActiveBackend.ON_DEVICE -> onDeviceEngine.engineName
            activeBackend == ActiveBackend.VOSK && desiredProfile == ListeningProfile.PASSIVE_WAKE_WORD ->
                if (settingsFlow.value.speechEngineMode == SpeechEngineMode.HYBRID_ON_DEVICE && isOnDeviceSystemAvailable) {
                    "Híbrido · Vosk → ${onDeviceEngine.engineName}"
                } else {
                    voskEngine.engineName
                }
            activeBackend == ActiveBackend.VOSK && lastFallbackNotice != null ->
                "Vosk Respaldo (${lastFallbackNotice})"
            settingsFlow.value.speechEngineMode == SpeechEngineMode.HYBRID_ON_DEVICE && isOnDeviceSystemAvailable ->
                "Híbrido · Vosk + ${onDeviceEngine.engineName}"
            settingsFlow.value.speechEngineMode == SpeechEngineMode.SYSTEM_OFFLINE_ONLY ->
                onDeviceEngine.engineName
            else -> voskEngine.engineName
        }

    private val _isModelLoaded = MutableStateFlow(false)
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

    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    init {
        registerRecordingMonitor()

        scope.launch {
            voskEngine.events.collect { event ->
                if (activeBackend == ActiveBackend.VOSK && !isMutedForTts) {
                    if (event !is SpeechEvent.Stopped || !sessionActive) {
                        _events.tryEmit(event)
                    }
                }
            }
        }
        scope.launch {
            onDeviceEngine.events.collect { event ->
                if (activeBackend == ActiveBackend.ON_DEVICE && !isMutedForTts) {
                    if (event is SpeechEvent.Ready ||
                        event is SpeechEvent.PartialResult ||
                        event is SpeechEvent.FinalResult
                    ) {
                        onDeviceResponded = true
                        onDeviceWatchdogJob?.cancel()
                    }
                    if (event is SpeechEvent.Error && sessionActive && voskEngine.isModelLoaded.value) {
                        lastFallbackNotice = event.message
                        blackBox?.log(
                            DiagnosticCategory.AUDIO,
                            "Fallback automático Android STT -> Vosk",
                            event.message
                        )
                        _audioHealthNote.value = "Android STT falló (${event.message}) · usando Vosk"
                        switchBackendLocked(ActiveBackend.VOSK)
                    } else if (event !is SpeechEvent.Stopped || !sessionActive) {
                        _events.tryEmit(event)
                    }
                }
            }
        }
        scope.launch {
            voskEngine.audioLevel.collect { level ->
                if (activeBackend == ActiveBackend.VOSK && !isMutedForTts) {
                    _audioLevel.value = level
                }
            }
        }
        scope.launch {
            onDeviceEngine.audioLevel.collect { level ->
                if (activeBackend == ActiveBackend.ON_DEVICE && !isMutedForTts) {
                    _audioLevel.value = level
                }
            }
        }
        scope.launch {
            voskEngine.audioHealthNote.collect { note ->
                if (activeBackend == ActiveBackend.VOSK && note != null) {
                    _audioHealthNote.value = note
                }
            }
        }
        scope.launch {
            onDeviceEngine.audioHealthNote.collect { note ->
                if (activeBackend == ActiveBackend.ON_DEVICE && note != null) {
                    _audioHealthNote.value = note
                }
            }
        }
        scope.launch {
            settingsFlow.collect { settings ->
                mutex.withLock {
                    if (!sessionActive) return@withLock
                    val target = resolveBackend(desiredProfile)
                    if (target == ActiveBackend.VOSK && activeBackend == ActiveBackend.VOSK) {
                        applyVoskGrammarForProfile(desiredProfile, settings)
                    } else if (target != activeBackend) {
                        switchBackendInternal(target)
                    }
                }
            }
        }
    }

    private fun registerRecordingMonitor() {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val audioManager = ctx.getSystemService(AudioManager::class.java) ?: return
        val callback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                if (!sessionActive) return
                val anySilenced = configs.any { it.isClientSilenced }
                if (anySilenced) {
                    val note = "Micrófono silenciado por Android u otra app (llamada/audio)"
                    _audioHealthNote.value = note
                    blackBox?.log(
                        DiagnosticCategory.AUDIO,
                        "AudioRecordingCallback: isClientSilenced=true",
                        "configs=${configs.size}"
                    )
                } else if (configs.isNotEmpty() && _audioHealthNote.value?.contains("silenciado") == true) {
                    _audioHealthNote.value = "Micrófono reactivado ($engineName)"
                    blackBox?.log(DiagnosticCategory.AUDIO, "AudioRecordingCallback: micrófono recuperado")
                }
            }
        }
        recordingCallback = callback
        runCatching { audioManager.registerAudioRecordingCallback(callback, null) }
    }

    fun triggerSpanishOnDeviceDownload(): Boolean = onDeviceEngine.triggerSpanishModelDownload()

    override suspend fun setMutedForTts(muted: Boolean) {
        isMutedForTts = muted
        if (muted) {
            _audioLevel.value = 0f
            onDeviceWatchdogJob?.cancel()
        }
        mutex.withLock {
            if (!sessionActive) return
            if (muted) {
                if (activeBackend == ActiveBackend.ON_DEVICE) {
                    onDeviceEngine.stopListening()
                    activeBackend = ActiveBackend.NONE
                } else if (activeBackend == ActiveBackend.VOSK) {
                    val nextTarget = resolveBackend(desiredProfile)
                    if (nextTarget != ActiveBackend.VOSK) {
                        voskEngine.stopListening()
                        activeBackend = ActiveBackend.NONE
                    }
                }
            } else {
                val target = resolveBackend(desiredProfile)
                if (target != activeBackend) {
                    delay(120L)
                    switchBackendInternal(target)
                }
            }
        }
    }

    override suspend fun loadModel(modelDirectory: File): Result<Unit> = mutex.withLock {
        val mode = settingsFlow.value.speechEngineMode
        if (mode == SpeechEngineMode.SYSTEM_OFFLINE_ONLY && isOnDeviceSystemAvailable) {
            if (modelDirectory.exists()) {
                voskEngine.loadModel(modelDirectory)
            }
            _isModelLoaded.value = true
            return@withLock Result.success(Unit)
        }

        val voskResult = voskEngine.loadModel(modelDirectory)
        if (voskResult.isSuccess) {
            _isModelLoaded.value = true
            Result.success(Unit)
        } else if (isOnDeviceSystemAvailable) {
            _isModelLoaded.value = true
            Result.success(Unit)
        } else {
            _isModelLoaded.value = false
            voskResult
        }
    }

    override suspend fun startListening(): Result<Unit> = mutex.withLock {
        sessionActive = true
        lastFallbackNotice = null
        val target = resolveBackend(desiredProfile)
        blackBox?.log(
            DiagnosticCategory.AUDIO,
            "Iniciando sesión de escucha",
            "mode=${settingsFlow.value.speechEngineMode}, profile=$desiredProfile, target=$target"
        )
        switchBackendInternal(target)
    }

    override suspend fun setListeningProfile(profile: ListeningProfile) {
        mutex.withLock {
            desiredProfile = profile
            if (!sessionActive) return
            if (isMutedForTts) return

            val target = resolveBackend(profile)
            if (target != activeBackend) {
                switchBackendInternal(target)
            } else if (target == ActiveBackend.VOSK) {
                applyVoskGrammarForProfile(profile, settingsFlow.value)
            }
        }
    }

    override suspend fun stopListening() {
        onDeviceWatchdogJob?.cancel()
        mutex.withLock {
            sessionActive = false
            isMutedForTts = false
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            onDeviceEngine.stopListening()
            _isListening.value = false
            _audioLevel.value = 0f
            _audioHealthNote.value = null
            blackBox?.log(DiagnosticCategory.AUDIO, "Sesión de escucha detenida")
            _events.tryEmit(SpeechEvent.Stopped)
        }
    }

    override fun release() {
        onDeviceWatchdogJob?.cancel()
        recordingCallback?.let { cb ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    context?.getSystemService(AudioManager::class.java)
                        ?.unregisterAudioRecordingCallback(cb)
                }
            }
        }
        recordingCallback = null
        sessionActive = false
        isMutedForTts = false
        activeBackend = ActiveBackend.NONE
        voskEngine.release()
        onDeviceEngine.release()
        _isListening.value = false
        _audioLevel.value = 0f
        _audioHealthNote.value = null
        _isModelLoaded.value = false
    }

    private suspend fun applyVoskGrammarForProfile(profile: ListeningProfile, settings: AgentSettings) {
        val grammarWakeWord = if (profile == ListeningProfile.PASSIVE_WAKE_WORD && settings.wakeWordEnabled) {
            settings.wakeWord
        } else {
            null
        }
        voskEngine.configureWakeWordGrammar(grammarWakeWord)
    }

    private fun resolveBackend(profile: ListeningProfile): ActiveBackend {
        val mode = settingsFlow.value.speechEngineMode
        val hasVosk = voskEngine.isModelLoaded.value
        val hasSystem = isOnDeviceSystemAvailable

        return when (mode) {
            SpeechEngineMode.VOSK_ONLY ->
                if (hasVosk) ActiveBackend.VOSK else if (hasSystem) ActiveBackend.ON_DEVICE else ActiveBackend.NONE

            SpeechEngineMode.SYSTEM_OFFLINE_ONLY ->
                if (hasSystem) ActiveBackend.ON_DEVICE else if (hasVosk) ActiveBackend.VOSK else ActiveBackend.NONE

            SpeechEngineMode.HYBRID_ON_DEVICE -> when (profile) {
                ListeningProfile.PASSIVE_WAKE_WORD ->
                    if (hasVosk) ActiveBackend.VOSK else if (hasSystem) ActiveBackend.ON_DEVICE else ActiveBackend.NONE

                ListeningProfile.ACTIVE_COMMAND ->
                    if (hasSystem) ActiveBackend.ON_DEVICE else if (hasVosk) ActiveBackend.VOSK else ActiveBackend.NONE
            }
        }
    }

    private suspend fun switchBackendLocked(target: ActiveBackend) = mutex.withLock {
        if (sessionActive && !isMutedForTts) {
            switchBackendInternal(target)
        }
    }

    private suspend fun switchBackendInternal(target: ActiveBackend): Result<Unit> {
        onDeviceWatchdogJob?.cancel()
        onDeviceResponded = false
        _audioLevel.value = 0f

        if (target == ActiveBackend.NONE) {
            _isListening.value = false
            return Result.failure(IllegalStateException("No hay ningún motor de reconocimiento de voz disponible."))
        }

        // Release current mic holder completely BEFORE starting the other engine
        if (activeBackend == ActiveBackend.VOSK && target != ActiveBackend.VOSK) {
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            delay(260L)
        } else if (activeBackend == ActiveBackend.ON_DEVICE && target != ActiveBackend.ON_DEVICE) {
            activeBackend = ActiveBackend.NONE
            onDeviceEngine.stopListening()
            delay(260L)
        }

        if (target == ActiveBackend.VOSK) {
            applyVoskGrammarForProfile(desiredProfile, settingsFlow.value)
        } else {
            lastFallbackNotice = null
        }

        activeBackend = target
        val startResult = when (target) {
            ActiveBackend.VOSK -> voskEngine.startListening()
            ActiveBackend.ON_DEVICE -> onDeviceEngine.startListening()
            ActiveBackend.NONE -> Result.failure(IllegalStateException("Motor no disponible"))
        }

        if (startResult.isFailure && target == ActiveBackend.ON_DEVICE && voskEngine.isModelLoaded.value) {
            lastFallbackNotice = startResult.exceptionOrNull()?.message ?: "Fallback a Vosk"
            blackBox?.log(DiagnosticCategory.AUDIO, "Android STT falló al arrancar -> Vosk", lastFallbackNotice.orEmpty())
            applyVoskGrammarForProfile(desiredProfile, settingsFlow.value)
            activeBackend = ActiveBackend.VOSK
            val fallback = voskEngine.startListening()
            _isListening.value = fallback.isSuccess
            return fallback
        }

        // Start 3.5 s Watchdog when using Android STT so a hung recognizer never leaves the app silently deaf
        if (startResult.isSuccess && target == ActiveBackend.ON_DEVICE && voskEngine.isModelLoaded.value) {
            onDeviceWatchdogJob = scope.launch {
                delay(ON_DEVICE_WATCHDOG_MS)
                if (!onDeviceResponded &&
                    activeBackend == ActiveBackend.ON_DEVICE &&
                    sessionActive &&
                    !isMutedForTts
                ) {
                    blackBox?.log(
                        DiagnosticCategory.AUDIO,
                        "Watchdog: Android STT sin respuesta en ${ON_DEVICE_WATCHDOG_MS}ms -> fallback a Vosk"
                    )
                    lastFallbackNotice = "Watchdog sin respuesta"
                    _audioHealthNote.value = "Android STT no respondió · cambiando a Vosk"
                    switchBackendLocked(ActiveBackend.VOSK)
                }
            }
        }

        _isListening.value = startResult.isSuccess
        return startResult
    }

    companion object {
        private const val ON_DEVICE_WATCHDOG_MS = 3500L
    }
}
