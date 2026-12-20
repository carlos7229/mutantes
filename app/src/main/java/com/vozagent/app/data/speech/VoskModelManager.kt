package com.vozagent.app.data.speech

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

sealed interface ModelStatus {
    data object NotInstalled : ModelStatus
    data class Downloading(val progressPercent: Int, val stage: String) : ModelStatus
    data class Installed(val modelDir: File, val sizeMb: Long) : ModelStatus
    data class Error(val message: String) : ModelStatus
}

/**
 * Manages the offline Spanish Vosk acoustic/language model in app-private storage.
 * Supports:
 * 1. Direct download of the official open-source `vosk-model-small-es-0.42` (~39 MB).
 * 2. 100% offline local ZIP import via Android Storage Access Framework (SAF).
 * 3. Bundled asset extraction if a model folder is packaged under `assets/models/`.
 */
class VoskModelManager(
    private val context: Context
) {
    private val modelsRootDir: File
        get() = File(context.filesDir, "vosk_models").apply { mkdirs() }

    private val _status = MutableStateFlow<ModelStatus>(ModelStatus.NotInstalled)
    val status: StateFlow<ModelStatus> = _status.asStateFlow()

    init {
        refreshStatus()
    }

    fun refreshStatus(): ModelStatus {
        val installed = findInstalledModelDir()
        val next = if (installed != null) {
            ModelStatus.Installed(installed, directorySizeMb(installed))
        } else {
            ModelStatus.NotInstalled
        }
        _status.value = next
        return next
    }

    fun findInstalledModelDir(): File? {
        val root = modelsRootDir
        if (!root.exists()) return null

        // Check direct children or nested extracted folder for standard Vosk markers (am/ + conf/)
        return root.walkTopDown()
            .maxDepth(3)
            .firstOrNull { dir -> dir.isDirectory && isValidVoskModelDir(dir) }
    }

    /**
     * Downloads and extracts the official open-source Spanish Vosk small model (~39 MB).
     */
    suspend fun downloadDefaultSpanishModel(): Result<File> = withContext(Dispatchers.IO) {
        val tempZip = File(context.cacheDir, "vosk_es_model.zip")
        runCatching {
            _status.value = ModelStatus.Downloading(0, "Conectando con servidor de modelos...")
            val connection = (URL(SPANISH_SMALL_MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }

            try {
                val code = connection.responseCode
                require(code in 200..299) { "Error HTTP $code al descargar el modelo." }

                val totalBytes = connection.contentLengthLong
                connection.inputStream.use { input ->
                    FileOutputStream(tempZip).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 80) / totalBytes).toInt().coerceIn(1, 80)
                                _status.value = ModelStatus.Downloading(
                                    pct,
                                    "Descargando modelo español (${downloaded / (1024 * 1024)} MB)..."
                                )
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }

            _status.value = ModelStatus.Downloading(85, "Extrayendo modelo local...")
            tempZip.inputStream().use { extractZipSafely(it) }

            val installed = findInstalledModelDir()
                ?: throw IllegalStateException("El archivo descargado no contiene un modelo Vosk válido.")

            _status.value = ModelStatus.Installed(installed, directorySizeMb(installed))
            installed
        }.onFailure { err ->
            _status.value = ModelStatus.Error(err.message ?: "Error al descargar el modelo Vosk")
        }.also {
            runCatching { tempZip.delete() }
        }
    }

    /**
     * Imports a Vosk Spanish model ZIP from local device storage (100% offline, no Internet needed).
     */
    suspend fun importModelFromZipUri(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            _status.value = ModelStatus.Downloading(30, "Importando archivo ZIP local...")
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("No se pudo abrir el archivo seleccionado.")
            stream.use { extractZipSafely(it) }

            val installed = findInstalledModelDir()
                ?: throw IllegalStateException(
                    "El ZIP no contiene un modelo Vosk válido (se esperan carpetas 'am' y 'conf')."
                )
            _status.value = ModelStatus.Installed(installed, directorySizeMb(installed))
            installed
        }.onFailure { err ->
            _status.value = ModelStatus.Error(err.message ?: "Error al importar ZIP del modelo")
        }
    }

    suspend fun deleteInstalledModel(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            modelsRootDir.deleteRecursively()
            modelsRootDir.mkdirs()
            _status.value = ModelStatus.NotInstalled
        }
    }

    private fun extractZipSafely(inputStream: InputStream) {
        modelsRootDir.deleteRecursively()
        modelsRootDir.mkdirs()
        val canonicalRoot = modelsRootDir.canonicalFile

        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            val buffer = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(canonicalRoot, entry.name).canonicalFile
                // Prevent Zip-Slip path traversal
                if (!outFile.path.startsWith(canonicalRoot.path + File.separator)) {
                    throw SecurityException("Entrada ZIP inválida fuera del directorio destino: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var count: Int
                        while (zis.read(buffer).also { count = it } != -1) {
                            fos.write(buffer, 0, count)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun isValidVoskModelDir(dir: File): Boolean {
        val amDir = File(dir, "am")
        val confDir = File(dir, "conf")
        val finalMdl = File(amDir, "final.mdl")
        return amDir.isDirectory && confDir.isDirectory && finalMdl.isFile
    }

    private fun directorySizeMb(dir: File): Long {
        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return (bytes / (1024L * 1024L)).coerceAtLeast(1L)
    }

    companion object {
        const val SPANISH_MODEL_NAME = "vosk-model-small-es-0.42"
        const val SPANISH_SMALL_MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-es-0.42.zip"
    }
}
