package com.vozagent.app.data.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.vozagent.app.domain.nlu.LlmInferenceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

sealed interface LocalLlmStatus {
    data object NotInstalled : LocalLlmStatus
    data class Loading(val stage: String, val progressPercent: Int = 0) : LocalLlmStatus
    data class Ready(
        val modelName: String,
        val sizeMb: Long,
        val backendLabel: String,
        val loraAdapterName: String? = null
    ) : LocalLlmStatus
    data class Error(val message: String) : LocalLlmStatus
}

/**
 * 100% offline, free on-device LLM engine powered by Google MediaPipe GenAI (`tasks-genai`).
 *
 * Supports:
 * - Free open-weights models in `.task` or `.litertlm` format (e.g., Gemma 3 1B, Gemma 2 2B, Qwen 2.5 1.5B)
 *   imported from local phone storage via Storage Access Framework (zero INTERNET permission required).
 * - Custom user-trained LoRA adapters (`.bin`) trained on VozAgent's exported `.jsonl` usage dataset!
 * - Automatic GPU -> CPU fallback and isolated per-turn [LlmInferenceSession] to prevent context leaks.
 */
class MediaPipeLocalLlmProvider(
    private val context: Context
) : LlmInferenceProvider {

    private val mutex = Mutex()
    private val modelsDir: File get() = File(context.filesDir, "llm_models").apply { mkdirs() }
    private val loraDir: File get() = File(context.filesDir, "llm_lora").apply { mkdirs() }

    private var llmInference: LlmInference? = null
    private var activeBackend: String = "CPU"

    private val _status = MutableStateFlow<LocalLlmStatus>(LocalLlmStatus.NotInstalled)
    val status: StateFlow<LocalLlmStatus> = _status.asStateFlow()

    override val isAvailable: Boolean
        get() = llmInference != null

    override val providerName: String
        get() = when (val st = _status.value) {
            is LocalLlmStatus.Ready -> {
                val loraSuffix = st.loraAdapterName?.let { " + LoRA ($it)" }.orEmpty()
                "MediaPipe Local (${st.modelName}, ${st.backendLabel})$loraSuffix"
            }
            is LocalLlmStatus.Loading -> "Cargando IA local: ${st.stage}"
            is LocalLlmStatus.Error -> "IA local con error (revisa Ajustes)"
            LocalLlmStatus.NotInstalled -> "IA Local (sin modelo .task cargado — 100% offline)"
        }

    fun findInstalledModelFile(): File? =
        modelsDir.listFiles()
            ?.filter { it.isFile && it.length() > 1_000_000L }
            ?.maxByOrNull { it.lastModified() }

    fun findInstalledLoraFile(): File? =
        loraDir.listFiles()
            ?.filter { it.isFile && it.length() > 1024L }
            ?.maxByOrNull { it.lastModified() }

    /**
     * Loads any previously imported `.task` model into memory asynchronously.
     */
    suspend fun initializeIfInstalled(): Result<Unit> = mutex.withLock {
        val modelFile = findInstalledModelFile()
        if (modelFile == null) {
            _status.value = LocalLlmStatus.NotInstalled
            return@withLock Result.success(Unit)
        }
        loadModelLocked(modelFile, findInstalledLoraFile())
    }

    /**
     * Streams a local `.task` / `.litertlm` model selected via Android SAF into app-private storage
     * and immediately initializes MediaPipe LLM Inference.
     */
    suspend fun importModelFromUri(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val displayName = resolveDisplayName(uri) ?: "vozagent_local_llm.task"
                _status.value = LocalLlmStatus.Loading("Copiando modelo local $displayName...", 10)

                // Release current model first to free RAM/storage before copying a new one
                closeLocked()
                modelsDir.listFiles()?.forEach { it.delete() }

                val targetFile = File(modelsDir, sanitizeFilename(displayName))
                copyStreamWithProgress(uri, targetFile, "Importando $displayName")

                if (targetFile.length() < 1_000_000L) {
                    targetFile.delete()
                    error("El archivo seleccionado es demasiado pequeño para ser un modelo LLM (.task).")
                }

                loadModelLocked(targetFile, findInstalledLoraFile()).getOrThrow()
                targetFile
            }.onFailure { err ->
                _status.value = LocalLlmStatus.Error(err.message ?: "No se pudo importar el modelo local.")
            }
        }
    }

    /**
     * Streams a user-trained LoRA adapter (`.bin` / `.tflite`) into private storage and reloads
     * MediaPipe with LoRA rank support enabled.
     */
    suspend fun importLoraFromUri(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val baseModel = findInstalledModelFile()
                    ?: error("Primero importa un modelo base (.task) antes de cargar un adaptador LoRA.")

                val displayName = resolveDisplayName(uri) ?: "vozagent_custom_lora.bin"
                _status.value = LocalLlmStatus.Loading("Cargando adaptador LoRA $displayName...", 25)

                closeLocked()
                loraDir.listFiles()?.forEach { it.delete() }

                val targetFile = File(loraDir, sanitizeFilename(displayName))
                copyStreamWithProgress(uri, targetFile, "Importando LoRA $displayName")

                loadModelLocked(baseModel, targetFile).getOrThrow()
                targetFile
            }.onFailure { err ->
                _status.value = LocalLlmStatus.Error(err.message ?: "No se pudo cargar el adaptador LoRA.")
            }
        }
    }

    suspend fun deleteLoraAdapter() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()
            loraDir.listFiles()?.forEach { it.delete() }
            val modelFile = findInstalledModelFile()
            if (modelFile != null) {
                loadModelLocked(modelFile, null)
            } else {
                _status.value = LocalLlmStatus.NotInstalled
            }
        }
    }

    suspend fun deleteLocalModel() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()
            modelsDir.listFiles()?.forEach { it.delete() }
            loraDir.listFiles()?.forEach { it.delete() }
            _status.value = LocalLlmStatus.NotInstalled
        }
    }

    override suspend fun generate(systemPrompt: String, userPrompt: String): Result<String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val engine = llmInference ?: return@withLock Result.failure(
                    IllegalStateException("No hay ningún modelo LLM local cargado.")
                )
                runCatching {
                    val loraFile = findInstalledLoraFile()
                    val sessionBuilder = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                        .setTopK(32)
                        .setTopP(0.90f)
                        .setTemperature(0.20f)

                    if (loraFile != null && loraFile.exists()) {
                        sessionBuilder.setLoraPath(loraFile.absolutePath)
                    }

                    val combinedPrompt = formatChatPrompt(systemPrompt, userPrompt)
                    val session = LlmInferenceSession.createFromOptions(engine, sessionBuilder.build())
                    try {
                        session.addQueryChunk(combinedPrompt)
                        session.generateResponse().orEmpty().trim()
                    } finally {
                        runCatching { session.close() }
                    }
                }
            }
        }

    fun close() {
        runCatching { llmInference?.close() }
        llmInference = null
    }

    private suspend fun loadModelLocked(modelFile: File, loraFile: File?): Result<Unit> =
        withContext(Dispatchers.IO) {
            closeLocked()
            val sizeMb = (modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L)
            _status.value = LocalLlmStatus.Loading("Inicializando ${modelFile.name}...", 80)

            val hasLora = loraFile != null && loraFile.exists()

            // Try GPU backend first (much faster on Snapdragon/Dimensity), then automatically fall back to CPU
            val gpuAttempt = runCatching {
                val builder = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelFile.absolutePath)
                    .setMaxTokens(1024)
                    .setPreferredBackend(LlmInference.Backend.GPU)
                if (hasLora) {
                    builder.setSupportedLoraRanks(listOf(4, 8, 16))
                }
                LlmInference.createFromOptions(context, builder.build())
            }

            if (gpuAttempt.isSuccess) {
                llmInference = gpuAttempt.getOrThrow()
                activeBackend = "GPU"
                _status.value = LocalLlmStatus.Ready(
                    modelName = modelFile.name,
                    sizeMb = sizeMb,
                    backendLabel = "GPU",
                    loraAdapterName = loraFile?.name
                )
                return@withContext Result.success(Unit)
            }

            val cpuAttempt = runCatching {
                val builder = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelFile.absolutePath)
                    .setMaxTokens(1024)
                    .setPreferredBackend(LlmInference.Backend.CPU)
                if (hasLora) {
                    builder.setSupportedLoraRanks(listOf(4, 8, 16))
                }
                LlmInference.createFromOptions(context, builder.build())
            }

            if (cpuAttempt.isSuccess) {
                llmInference = cpuAttempt.getOrThrow()
                activeBackend = "CPU"
                _status.value = LocalLlmStatus.Ready(
                    modelName = modelFile.name,
                    sizeMb = sizeMb,
                    backendLabel = "CPU",
                    loraAdapterName = loraFile?.name
                )
                Result.success(Unit)
            } else {
                val msg = cpuAttempt.exceptionOrNull()?.message
                    ?: gpuAttempt.exceptionOrNull()?.message
                    ?: "Error al inicializar MediaPipe con ${modelFile.name}"
                _status.value = LocalLlmStatus.Error(msg)
                Result.failure(IllegalStateException(msg))
            }
        }

    private fun closeLocked() {
        runCatching { llmInference?.close() }
        llmInference = null
    }

    private fun copyStreamWithProgress(uri: Uri, targetFile: File, stage: String) {
        val totalBytes = resolveFileSize(uri)
        var copied = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            targetFile.outputStream().use { output ->
                val buffer = ByteArray(1024 * 64)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    copied += read
                    if (totalBytes > 0L) {
                        val pct = ((copied * 75L) / totalBytes).toInt().coerceIn(5, 75)
                        _status.value = LocalLlmStatus.Loading(stage, pct)
                    }
                }
            }
        } ?: error("No se pudo abrir el archivo seleccionado.")
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun resolveFileSize(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private fun sanitizeFilename(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80).ifBlank { "local_llm.task" }

    /**
     * Gemma / Qwen instruction-compatible compact prompt framing.
     */
    private fun formatChatPrompt(systemPrompt: String, userPrompt: String): String = buildString {
        appendLine("<start_of_turn>user")
        appendLine(systemPrompt.trim())
        appendLine()
        appendLine(userPrompt.trim())
        appendLine("<end_of_turn>")
        append("<start_of_turn>model\n")
    }
}
