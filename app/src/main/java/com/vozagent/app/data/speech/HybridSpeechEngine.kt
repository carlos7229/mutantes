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
 * - **Vosk Offline (constrained wake-word grammar)**: 24/7 beep-free wake-word detection.
 * - **Android On-Device Neural STT**: High-accuracy Spanish command, chaining & dictation capture.
 *
 * Strictly releases the previous microphone owner BEFORE opening the next one (zero AudioRecord collision),
 * pauses the active mic cleanly during TTS prompts, and exposes the real live active backend label.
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

    private enum class ActiveBackend { NONE, VOSK, ON_DEVICE }

    @Volatile
    private var activeBackend: ActiveBackend = ActiveBackend.NONE
    private var desiredProfile: ListeningProfile = ListeningProfile.PASSIVE_WAKE_WORD
    private var sessionActive: Boolean = false
    @Volatile
    private var isMutedForTts: Boolean = false
    private var lastFallbackNotice: String? = null

    override val engineName: String
        get() = when {
            activeBackend == ActiveBackend.ON_DEVICE -> onDeviceEngine.engineName
            activeBackend == ActiveBackend.VOSK && desiredProfile == ListeningProfile.PASSIVE_WAKE_WORD ->
                if (settingsFlow.value.speechEngineMode == SpeechEngineMode.HYBRID_ON_DEVICE && isOnDeviceSystemAvailable) {
                    "Híbrido · Vosk (Wake-Word) → ${onDeviceEngine.engineName}"
                } else {
                    "Vosk Offline (Wake-Word)"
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

    private val _events = MutableSharedFlow<SpeechEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<SpeechEvent> = _events.asSharedFlow()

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
                        lastFallbackNotice = event.message
                        switchBackendLocked(ActiveBackend.VOSK)
                    } else if (event !is SpeechEvent.Stopped || !sessionActive) {
                        _events.tryEmit(event)
                    }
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

    fun triggerSpanishOnDeviceDownload(): Boolean = onDeviceEngine.triggerSpanishModelDownload()

    override suspend fun setMutedForTts(muted: Boolean) {
        isMutedForTts = muted
        mutex.withLock {
            if (!sessionActive) return
            if (muted) {
                if (activeBackend == ActiveBackend.ON_DEVICE) {
                    onDeviceEngine.stopListening()
                    activeBackend = ActiveBackend.NONE
                } else if (activeBackend == ActiveBackend.VOSK) {
                    val nextTarget = resolveBackend(desiredProfile)
                    // Only stop Vosk if we are about to hand off to Android STT (otherwise keep Vosk warm for 0ms latency!)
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
        switchBackendInternal(target)
    }

    override suspend fun setListeningProfile(profile: ListeningProfile) {
        mutex.withLock {
            desiredProfile = profile
            if (!sessionActive) return
            if (isMutedForTts) return // Will start with the right backend as soon as TTS unmutes!

            val target = resolveBackend(profile)
            if (target != activeBackend) {
                switchBackendInternal(target)
            } else if (target == ActiveBackend.VOSK) {
                applyVoskGrammarForProfile(profile, settingsFlow.value)
            }
        }
    }

    override suspend fun stopListening() {
        mutex.withLock {
            sessionActive = false
            isMutedForTts = false
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            onDeviceEngine.stopListening()
            _isListening.value = false
            _events.tryEmit(SpeechEvent.Stopped)
        }
    }

    override fun release() {
        sessionActive = false
        isMutedForTts = false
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
        if (sessionActive && !isMutedForTts) {
            switchBackendInternal(target)
        }
    }

    private suspend fun switchBackendInternal(target: ActiveBackend): Result<Unit> {
        if (target == ActiveBackend.NONE) {
            _isListening.value = false
            return Result.failure(IllegalStateException("No hay ningún motor de reconocimiento de voz disponible."))
        }

        // Release current mic holder completely BEFORE starting the other engine
        if (activeBackend == ActiveBackend.VOSK && target != ActiveBackend.VOSK) {
            activeBackend = ActiveBackend.NONE
            voskEngine.stopListening()
            delay(280L)
        } else if (activeBackend == ActiveBackend.ON_DEVICE && target != ActiveBackend.ON_DEVICE) {
            activeBackend = ActiveBackend.NONE
            onDeviceEngine.stopListening()
            delay(280L)
        }

        // Configure Vosk grammar ONLY when Vosk is actually the target backend (never restart Vosk before handing off to On-Device!)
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
            applyVoskGrammarForProfile(desiredProfile, settingsFlow.value)
            activeBackend = ActiveBackend.VOSK
            val fallback = voskEngine.startListening()
            _isListening.value = fallback.isSuccess
            return fallback
        }

        _isListening.value = startResult.isSuccess
        return startResult
    }
}
