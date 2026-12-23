package com.vozagent.app.data.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import com.vozagent.app.domain.diagnostics.DiagnosticBlackBox
import com.vozagent.app.domain.diagnostics.DiagnosticCategory
import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.nlu.SpanishPhoneticCorrector
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure JSON parser for Alpha Cephei Vosk responses using [Json.parseToJsonElement].
 * Requires zero `@Serializable` classes (100% immune to R8/ProGuard minification in Release builds)
 * and supports both standard (`text`) and N-best (`alternatives`) outputs while stripping `[unk]`.
 */
internal object VoskJsonParser {

    fun parsePartial(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching {
            val obj = Json.parseToJsonElement(rawJson).jsonObject
            val raw = obj["partial"]?.jsonPrimitive?.contentOrNull.orEmpty()
            cleanVoskText(raw)
        }.getOrDefault("")
    }

    fun parseFinalCandidates(rawJson: String?): List<String> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val obj = Json.parseToJsonElement(rawJson).jsonObject
            val results = mutableListOf<String>()

            val directText = cleanVoskText(obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
            if (directText.isNotBlank()) {
                results.add(directText)
            }

            val alts = obj["alternatives"]?.jsonArray
            if (alts != null) {
                for (element in alts) {
                    val altText = cleanVoskText(
                        element.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                    if (altText.isNotBlank()) {
                        results.add(altText)
                    }
                }
            }
            results.distinct()
        }.getOrDefault(emptyList())
    }

    fun buildWakeWordGrammarJson(wakeWord: String): String {
        val norm = SpanishTextNormalizer.normalize(wakeWord)
        val phrases = linkedSetOf<String>()
        if (norm.isNotBlank()) {
            phrases.add(norm)
            val tokens = norm.split(" ").filter { it.isNotBlank() }
            if (tokens.size >= 2) {
                if (tokens.first() == "oye") {
                    phrases.add("hola ${tokens.drop(1).joinToString(" ")}")
                    phrases.add("oiga ${tokens.drop(1).joinToString(" ")}")
                }
                if (tokens.last() == "agente") {
                    phrases.add("${tokens.dropLast(1).joinToString(" ")} gente")
                }
            }
        }
        phrases.add("[unk]")
        return JsonArray(phrases.map { JsonPrimitive(it) }).toString()
    }

    private fun cleanVoskText(raw: String): String {
        val withoutUnk = raw.replace("[unk]", " ", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
        if (withoutUnk.isBlank()) return ""
        return SpanishPhoneticCorrector.correct(withoutUnk)
    }
}

/**
 * 100% offline Spanish Speech-to-Text engine backed by Alpha Cephei Vosk + direct [AudioRecord] loop.
 *
 * Phase 0 reliability upgrades:
 * - Real-time PCM RMS metering ([audioLevel] 0f..1f) so the UI shows live microphone activity.
 * - Automatic ColorOS-safe AudioSource fallback (`VOICE_RECOGNITION` → `MIC`) on init failure
 *   OR when consecutive all-zero PCM buffers indicate a muted/locked audio route.
 * - Deterministic synchronous `AudioRecord.stop()/release()` to eliminate handoff collisions.
 * - Full [DiagnosticBlackBox] telemetry.
 */
class VoskSpeechEngine(
    private val blackBox: DiagnosticBlackBox? = null
) : SpeechRecognitionEngine {

    override val engineName: String
        get() = "Vosk Offline (16 kHz · $activeAudioSourceLabel)"

    private val mutex = Mutex()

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

    private var model: Model? = null
    private var loadedModelPath: String? = null
    private var currentGrammarWakeWord: String? = null

    private val isCapturing = AtomicBoolean(false)
    private var captureThread: Thread? = null
    @Volatile
    private var activeAudioRecord: AudioRecord? = null
    @Volatile
    private var preferMicSource: Boolean = false
    @Volatile
    private var activeAudioSourceLabel: String = "VOICE_RECOGNITION"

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
                blackBox?.log(DiagnosticCategory.SPEECH, "Modelo Vosk cargado", modelDirectory.name)
                _events.tryEmit(SpeechEvent.Ready)
            }.onFailure { err ->
                _isModelLoaded.value = false
                blackBox?.log(DiagnosticCategory.SPEECH, "Error cargando modelo Vosk", err.message.orEmpty())
            }
        }
    }

    suspend fun configureWakeWordGrammar(wakeWord: String?) = mutex.withLock {
        currentGrammarWakeWord = wakeWord?.trim()?.takeIf { it.isNotBlank() }
    }

    override suspend fun startListening(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                if (_isListening.value && isCapturing.get()) return@runCatching
                try {
                    startInternalLocked()
                } catch (firstErr: Exception) {
                    blackBox?.log(
                        DiagnosticCategory.AUDIO,
                        "Reintentando apertura de AudioRecord tras fallo inicial",
                        firstErr.message.orEmpty()
                    )
                    delay(320L)
                    startInternalLocked()
                }
            }.onFailure { err ->
                _isListening.value = false
                _audioLevel.value = 0f
                _audioHealthNote.value = "Error de micrófono: ${err.message ?: "no disponible"}"
                blackBox?.log(DiagnosticCategory.AUDIO, "Fallo al iniciar Vosk AudioRecord", err.message.orEmpty())
            }
        }
    }

    private fun startInternalLocked() {
        val activeModel = model
            ?: throw IllegalStateException("Debes cargar un modelo Vosk antes de escuchar.")

        stopInternal()

        val initialSource = if (preferMicSource) {
            MediaRecorder.AudioSource.MIC
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val (record, usedSource, bufferShorts) = openAudioRecordWithFallback(initialSource)
        activeAudioRecord = record
        activeAudioSourceLabel = audioSourceName(usedSource)
        _audioHealthNote.value = "Micrófono activo ($activeAudioSourceLabel)"

        val recognizer = Recognizer(activeModel, SAMPLE_RATE_HZ.toFloat()).apply {
            runCatching { setMaxAlternatives(MAX_ALTERNATIVES) }
        }

        isCapturing.set(true)
        _isListening.value = true
        blackBox?.log(
            DiagnosticCategory.AUDIO,
            "Vosk AudioRecord iniciado",
            "source=$activeAudioSourceLabel, bufShorts=$bufferShorts"
        )
        _events.tryEmit(SpeechEvent.Ready)

        val thread = Thread(
            {
                runCaptureLoop(
                    initialRecord = record,
                    initialSource = usedSource,
                    initialBufferShorts = bufferShorts,
                    activeModel = activeModel,
                    initialRecognizer = recognizer
                )
            },
            "VozAgent-VoskCapture"
        )
        captureThread = thread
        thread.start()
    }

    private fun runCaptureLoop(
        initialRecord: AudioRecord,
        initialSource: Int,
        initialBufferShorts: Int,
        activeModel: Model,
        initialRecognizer: Recognizer
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }

        var record = initialRecord
        var currentSource = initialSource
        var recognizer = initialRecognizer
        var pcmBuffer = ShortArray(initialBufferShorts.coerceAtLeast(1600))
        var smoothedLevel = 0f
        var lastPartial = ""
        var consecutiveZeroBuffers = 0
        var hasRecoveredZeroSource = false

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord no entró en estado RECORDING (${audioSourceName(currentSource)}).")
            }

            while (isCapturing.get()) {
                val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                if (read < 0) {
                    blackBox?.log(DiagnosticCategory.AUDIO, "Error de lectura AudioRecord", "code=$read")
                    if (!isCapturing.get()) break
                    _audioHealthNote.value = "Lectura de micrófono interrumpida (código $read)"
                    _events.tryEmit(SpeechEvent.Error("Error de captura de audio ($read)"))
                    break
                }
                if (read == 0) continue

                // Compute live RMS level + detect ColorOS silent-buffer lockup
                var sumSq = 0.0
                var maxAbs = 0
                for (i in 0 until read) {
                    val sample = pcmBuffer[i].toInt()
                    val absVal = abs(sample)
                    if (absVal > maxAbs) maxAbs = absVal
                    sumSq += sample.toDouble() * sample.toDouble()
                }
                val rms = sqrt(sumSq / read.toDouble())
                val rawLevel = (rms / 3200.0).coerceIn(0.0, 1.0).toFloat()
                smoothedLevel = smoothedLevel * 0.45f + rawLevel * 0.55f
                _audioLevel.value = smoothedLevel

                if (maxAbs == 0) {
                    consecutiveZeroBuffers++
                    if (consecutiveZeroBuffers == ZERO_BUFFER_SWITCH_THRESHOLD &&
                        !hasRecoveredZeroSource &&
                        isCapturing.get()
                    ) {
                        val altSource = if (currentSource == MediaRecorder.AudioSource.VOICE_RECOGNITION) {
                            MediaRecorder.AudioSource.MIC
                        } else {
                            MediaRecorder.AudioSource.VOICE_RECOGNITION
                        }
                        blackBox?.log(
                            DiagnosticCategory.AUDIO,
                            "Detectados $consecutiveZeroBuffers buffers en cero — cambiando fuente de audio",
                            "${audioSourceName(currentSource)} -> ${audioSourceName(altSource)}"
                        )
                        _audioHealthNote.value = "Sin señal en ${audioSourceName(currentSource)} — probando ${audioSourceName(altSource)}..."
                        hasRecoveredZeroSource = true
                        consecutiveZeroBuffers = 0
                        runCatching {
                            record.stop()
                            record.release()
                        }
                        val reopened = runCatching { openAudioRecordWithFallback(altSource) }.getOrNull()
                        if (reopened != null && isCapturing.get()) {
                            record = reopened.first
                            currentSource = reopened.second
                            activeAudioRecord = record
                            preferMicSource = (currentSource == MediaRecorder.AudioSource.MIC)
                            activeAudioSourceLabel = audioSourceName(currentSource)
                            pcmBuffer = ShortArray(reopened.third.coerceAtLeast(1600))
                            record.startRecording()
                            _audioHealthNote.value = "Micrófono recuperado ($activeAudioSourceLabel)"
                            blackBox?.log(
                                DiagnosticCategory.AUDIO,
                                "AudioRecord reabierto tras silencio digital",
                                "source=$activeAudioSourceLabel"
                            )
                            continue
                        } else {
                            _audioHealthNote.value = "Micrófono bloqueado o silenciado por Android/ColorOS"
                        }
                    } else if (consecutiveZeroBuffers == ZERO_BUFFER_WARNING_THRESHOLD) {
                        _audioHealthNote.value = "El micrófono entrega silencio absoluto (verifica permiso o app usando micro)"
                        blackBox?.log(
                            DiagnosticCategory.AUDIO,
                            "Micrófono sigue entregando ceros absolutos",
                            "source=${audioSourceName(currentSource)}"
                        )
                    }
                } else {
                    if (consecutiveZeroBuffers >= ZERO_BUFFER_SWITCH_THRESHOLD) {
                        _audioHealthNote.value = "Micrófono activo ($activeAudioSourceLabel)"
                    }
                    consecutiveZeroBuffers = 0
                }

                // Feed PCM directly into Vosk Recognizer
                val isFinal = recognizer.acceptWaveForm(pcmBuffer, read)
                if (isFinal) {
                    lastPartial = ""
                    emitFinal(recognizer.result)
                } else {
                    val partial = VoskJsonParser.parsePartial(recognizer.partialResult)
                    if (partial.isNotBlank() && partial != lastPartial) {
                        lastPartial = partial
                        _events.tryEmit(SpeechEvent.PartialResult(partial))
                    }
                }
            }

            // Flush any pending final hypothesis on clean stop
            runCatching { emitFinal(recognizer.finalResult) }
        } catch (err: Exception) {
            if (isCapturing.get()) {
                blackBox?.log(DiagnosticCategory.AUDIO, "Excepción en bucle Vosk", err.message.orEmpty())
                _audioHealthNote.value = "Error de micrófono: ${err.message ?: "interrumpido"}"
                _events.tryEmit(SpeechEvent.Error(err.message ?: "Error en captura de voz Vosk"))
            }
        } finally {
            isCapturing.set(false)
            _isListening.value = false
            _audioLevel.value = 0f
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            runCatching { record.release() }
            if (activeAudioRecord === record) {
                activeAudioRecord = null
            }
            runCatching { recognizer.close() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecordWithFallback(preferredSource: Int): Triple<AudioRecord, Int, Int> {
        val sourcesToTry = if (preferredSource == MediaRecorder.AudioSource.MIC) {
            listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        } else {
            listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        }

        val minBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        // ~100 ms chunks at 16 kHz 16-bit mono = 3200 bytes = 1600 shorts; double minBytes for jitter safety
        val bufferBytes = maxOf(minBytes * 2, 6400)
        val chunkShorts = 1600

        var lastError: Throwable? = null
        for (source in sourcesToTry) {
            try {
                val rec = AudioRecord(
                    source,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(rec, source, chunkShorts)
                }
                rec.release()
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException(
            "No se pudo inicializar el micrófono (AudioRecord): ${lastError?.message ?: "sin acceso"}"
        )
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
        isCapturing.set(false)
        runCatching {
            activeAudioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
        }
        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(450L) }
        }
        runCatching { activeAudioRecord?.release() }
        activeAudioRecord = null
        _isListening.value = false
        _audioLevel.value = 0f
    }

    private fun emitFinal(rawJson: String?) {
        val candidates = VoskJsonParser.parseFinalCandidates(rawJson)
        if (candidates.isEmpty()) return
        blackBox?.log(
            DiagnosticCategory.SPEECH,
            "Vosk final: «${candidates.first()}»",
            if (candidates.size > 1) "alts=${candidates.drop(1).joinToString(" | ")}" else ""
        )
        _events.tryEmit(
            SpeechEvent.FinalResult(
                text = candidates.first(),
                alternatives = candidates.drop(1)
            )
        )
    }

    private fun audioSourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "SRC_$source"
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16000
        private const val MAX_ALTERNATIVES = 3
        /** ~2.5 s of 100 ms chunks of pure zeros triggers ColorOS AudioSource switch. */
        private const val ZERO_BUFFER_SWITCH_THRESHOLD = 25
        /** ~5.0 s of pure zeros after switch warns the user clearly in UI & Black Box. */
        private const val ZERO_BUFFER_WARNING_THRESHOLD = 50
    }
}
