package com.vozagent.app.data.speech

import com.vozagent.app.domain.engine.ListeningProfile
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.SpeechEngineMode
import com.vozagent.app.domain.model.SpeechEvent
import kotlinx.coroutines.CoroutineScope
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
 * Dual-engine coordinator that combines:
 * - **Vosk Offline (with constrained wake-word grammar)**: 24/7 beep-free, ultra-fast wake-word spotting.
 * - **Android On-Device Neural STT**: High-accuracy Spanish command, chaining & dictation capture.
 *
 * Guarantees strict mutual exclusion on the Android microphone and automatically reacts to
 * live settings changes (wake word phrase or engine mode).
 */
class HybridSpeechEngine(
    scope: CoroutineScope,
    private val voskEngine: VoskSpeechEngine,
    private val onDeviceEngine: AndroidOnDeviceSpeechEngine,
    private val settingsFlow: StateFlow<AgentSettings>
) : SpeechRecognitionEngine {

    private val mutex = Mutex()

    override val isOnDeviceSystemAvailable: Boolean
        get() = onDeviceEngine.isOnDeviceSystemAvailable

    override val engineName: String
        get() = when (settingsFlow.value.speechEngineMode) {
            SpeechEngineMode.HYBRID_ON_DEVICE ->
                if (isOnDeviceSystemAvailable) "Híbrido (Vosk Wake-Word + Android On-Device)" else "Vosk Offline (Gramática + N-best)"
            SpeechEngineMode.SYSTEM_OFFLINE_ONLY -> onDeviceEngine.engineName
            SpeechEngineMode.VOSK_ONLY -> voskEngine.engineName
        }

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

    private enum class ActiveBackend { NONE, VOSK, ON_DEVICE }

    private var activeBackend: ActiveBackend = ActiveBackend.NONE
    private var desiredProfile: ListeningProfile = ListeningProfile.PASSIVE_WAKE_WORD
    private var sessionActive: Boolean = false
    @Volatile
    private var isMutedForTts: Boolean = false
    private var lastModelDir: File? = null

    init {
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
                    if (event is SpeechEvent.Error && sessionActive && voskEngine.isModelLoaded.value) {
                        switchBackendLocked(ActiveBackend.VOSK)
                    } else if (event !is SpeechEvent.Stopped || !sessionActive) {
                        _events.tryEmit(event)
                    }
                }
            }
        }
        // Automatically update Vosk wake-word grammar or switch backend if settings change mid-session
        scope.launch {
            settingsFlow.collect { settings ->
                mutex.withLock {
                    if (!sessionActive) return@withLock
                    applyVoskGrammarForProfile(desiredProfile, settings)
                    val target = resolveBackend(desiredProfile)
                    if (target != activeBackend) {
                        switchBackendInternal(target)
                    }
                }
            }
        }
    }

    override suspend fun setMutedForTts(muted: Boolean) {
        isMutedForTts = muted
        mutex.withLock {
            if (!sessionActive) return
            if (activeBackend == ActiveBackend.ON_DEVICE) {
                if (muted) {
                    onDeviceEngine.stopListening()
                } else {
                    delay(120L)
                    onDeviceEngine.startListening()
                }
            }
        }
    }

    override suspend fun loadModel(modelDirectory: File): Result<Unit> = mutex.withLock {
        lastModelDir = modelDirectory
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
        applyVoskGrammarForProfile(desiredProfile, settingsFlow.value)
        val target = resolveBackend(desiredProfile)
        switchBackendInternal(target)
    }

    override suspend fun setListeningProfile(profile: ListeningProfile) {
        mutex.withLock {
            desiredProfile = profile
            applyVoskGrammarForProfile(profile, settingsFlow.value)
            if (!sessionActive) return
            val target = resolveBackend(profile)
            if (target != activeBackend) {
                switchBackendInternal(target)
            }
        }
    }

    override suspend fun stopListening() {
        mutex.withLock {
            sessionActive = false
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            onDeviceEngine.stopListening()
            _isListening.value = false
            _events.tryEmit(SpeechEvent.Stopped)
        }
    }

    override fun release() {
        sessionActive = false
        activeBackend = ActiveBackend.NONE
        voskEngine.release()
        onDeviceEngine.release()
        _isListening.value = false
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
        if (sessionActive) {
            switchBackendInternal(target)
        }
    }

    private suspend fun switchBackendInternal(target: ActiveBackend): Result<Unit> {
        if (target == ActiveBackend.NONE) {
            _isListening.value = false
            return Result.failure(IllegalStateException("No hay ningún motor de reconocimiento de voz disponible."))
        }

        if (activeBackend == ActiveBackend.VOSK && target != ActiveBackend.VOSK) {
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            delay(140L)
        } else if (activeBackend == ActiveBackend.ON_DEVICE && target != ActiveBackend.ON_DEVICE) {
            activeBackend = ActiveBackend.NONE
            onDeviceEngine.stopListening()
            delay(140L)
        }

        activeBackend = target
        val startResult = when (target) {
            ActiveBackend.VOSK -> voskEngine.startListening()
            ActiveBackend.ON_DEVICE -> onDeviceEngine.startListening()
            ActiveBackend.NONE -> Result.failure(IllegalStateException("Motor no disponible"))
        }

        if (startResult.isFailure && target == ActiveBackend.ON_DEVICE && voskEngine.isModelLoaded.value) {
            activeBackend = ActiveBackend.VOSK
            val fallback = voskEngine.startListening()
            _isListening.value = fallback.isSuccess
            return fallback
        }

        _isListening.value = startResult.isSuccess
        return startResult
    }
}
