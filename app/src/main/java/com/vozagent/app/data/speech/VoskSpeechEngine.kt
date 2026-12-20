package com.vozagent.app.data.speech

import com.vozagent.app.domain.engine.SpeechRecognitionEngine
import com.vozagent.app.domain.model.SpeechEvent
import com.vozagent.app.domain.nlu.SpanishPhoneticCorrector
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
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
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File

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
 * 100% offline Spanish Speech-to-Text engine backed by Alpha Cephei Vosk.
 *
 * - In passive wake-word mode (`wakeWordGrammar != null`): uses a constrained Kaldi grammar
 *   `["oye agente", "[unk]"]` for instant (<200 ms), ultra-accurate wake-word spotting.
 * - In active command mode (`wakeWordGrammar == null`): uses open-vocabulary Spanish with
 *   3-best alternatives and phonetic correction.
 */
class VoskSpeechEngine : SpeechRecognitionEngine {

    override val engineName: String = "Vosk Offline (16 kHz · Gramática + N-best)"

    private val mutex = Mutex()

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
    private var currentGrammarWakeWord: String? = null

    private val recognitionListener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val partial = VoskJsonParser.parsePartial(hypothesis)
            if (partial.isNotBlank()) {
                _events.tryEmit(SpeechEvent.PartialResult(partial))
            }
        }

        override fun onResult(hypothesis: String?) {
            emitFinal(hypothesis)
        }

        override fun onFinalResult(hypothesis: String?) {
            emitFinal(hypothesis)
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

    /**
     * Configures whether Vosk listens with a constrained wake-word grammar (non-null)
     * or open Spanish vocabulary (null). Restarts recognizer cleanly if already listening.
     */
    suspend fun configureWakeWordGrammar(wakeWord: String?) = mutex.withLock {
        val normalized = wakeWord?.trim()?.takeIf { it.isNotBlank() }
        if (currentGrammarWakeWord == normalized) return@withLock
        currentGrammarWakeWord = normalized
        if (_isListening.value && model != null) {
            withContext(Dispatchers.IO) {
                runCatching { startInternalLocked() }
            }
        }
    }

    override suspend fun startListening(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                if (_isListening.value && speechService != null) return@runCatching
                startInternalLocked()
            }.onFailure {
                _isListening.value = false
            }
        }
    }

    private fun startInternalLocked() {
        val activeModel = model
            ?: throw IllegalStateException("Debes cargar un modelo Vosk antes de escuchar.")

        stopInternal()

        val wakeGrammar = currentGrammarWakeWord
        val recognizer = if (!wakeGrammar.isNullOrBlank()) {
            val grammarJson = VoskJsonParser.buildWakeWordGrammarJson(wakeGrammar)
            runCatching { Recognizer(activeModel, SAMPLE_RATE_HZ, grammarJson) }
                .getOrElse { Recognizer(activeModel, SAMPLE_RATE_HZ) }
        } else {
            Recognizer(activeModel, SAMPLE_RATE_HZ).apply {
                runCatching { setMaxAlternatives(MAX_ALTERNATIVES) }
            }
        }

        val service = SpeechService(recognizer, SAMPLE_RATE_HZ)
        speechService = service
        service.startListening(recognitionListener)
        _isListening.value = true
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

    private fun emitFinal(rawJson: String?) {
        val candidates = VoskJsonParser.parseFinalCandidates(rawJson)
        if (candidates.isEmpty()) return
        _events.tryEmit(
            SpeechEvent.FinalResult(
                text = candidates.first(),
                alternatives = candidates.drop(1)
            )
        )
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16000.0f
        private const val MAX_ALTERNATIVES = 3
    }
}
