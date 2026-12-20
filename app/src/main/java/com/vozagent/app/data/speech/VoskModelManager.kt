package com.vozagent.app.data.speech

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

sealed interface ModelStatus {
    data object NotInstalled : ModelStatus
    data class Preparing(val progressPercent: Int, val stage: String) : ModelStatus
    data class Installed(val modelDir: File, val sizeMb: Long) : ModelStatus
    data class Error(val message: String) : ModelStatus
}

/**
 * 100% air-gapped offline model manager (zero network code / zero INTERNET permission).
 * Supports:
 * 1. Automatic one-time extraction of the Spanish Vosk model bundled in APK `assets/models/`.
 * 2. Offline local `.zip` import via Android Storage Access Framework (SAF) with Zip-Slip protection.
 */
class VoskModelManager(
    private val context: Context
) {
    private val mutex = Mutex()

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

    fun hasBundledSpanishModel(): Boolean = runCatching {
        val entries = context.assets.list("$ASSETS_MODELS_ROOT/$SPANISH_MODEL_NAME")
        entries != null && entries.contains("am") && entries.contains("conf")
    }.getOrDefault(false)

    fun findInstalledModelDir(): File? {
        val root = modelsRootDir
        if (!root.exists()) return null

        return root.walkTopDown()
            .maxDepth(3)
            .firstOrNull { dir -> dir.isDirectory && isValidVoskModelDir(dir) }
    }

    /**
     * Extracts the bundled Spanish Vosk model from APK assets into private storage on first run.
     * Completely offline — no Internet permission or downloads required.
     */
    suspend fun ensureBundledModelInstalled(): Result<File> = mutex.withLock {
        withContext(Dispatchers.IO) {
            findInstalledModelDir()?.let { existing ->
                _status.value = ModelStatus.Installed(existing, directorySizeMb(existing))
                return@withContext Result.success(existing)
            }

            if (!hasBundledSpanishModel()) {
                return@withContext Result.failure(
                    IllegalStateException("Este build no incluye modelo embebido. Importa un ZIP de Vosk en Ajustes.")
                )
            }

            runCatching {
                _status.value = ModelStatus.Preparing(10, "Preparando modelo español offline integrado...")
                val targetDir = File(modelsRootDir, SPANISH_MODEL_NAME)
                targetDir.deleteRecursively()
                targetDir.mkdirs()

                copyAssetFolder("$ASSETS_MODELS_ROOT/$SPANISH_MODEL_NAME", targetDir)

                val installed = findInstalledModelDir()
                    ?: throw IllegalStateException("Error al verificar el modelo integrado.")

                _status.value = ModelStatus.Installed(installed, directorySizeMb(installed))
                installed
            }.onFailure { err ->
                _status.value = ModelStatus.Error(err.message ?: "Error al extraer el modelo integrado")
            }
        }
    }

    /**
     * Imports a custom Vosk model ZIP from local device storage (100% offline via SAF).
     */
    suspend fun importModelFromZipUri(uri: Uri): Result<File> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                _status.value = ModelStatus.Preparing(30, "Importando archivo ZIP local...")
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
    }

    suspend fun deleteInstalledModel(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                modelsRootDir.deleteRecursively()
                modelsRootDir.mkdirs()
                _status.value = ModelStatus.NotInstalled
            }
        }
    }

    private fun copyAssetFolder(assetPath: String, destDir: File) {
        val assetManager = context.assets
        val children = assetManager.list(assetPath) ?: return
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assetManager.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output ->
                    input.copyTo(output, bufferSize = 16 * 1024)
                }
            }
        } else {
            destDir.mkdirs()
            for (child in children) {
                copyAssetFolder("$assetPath/$child", File(destDir, child))
            }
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
        const val ASSETS_MODELS_ROOT = "models"
        const val SPANISH_MODEL_NAME = "vosk-model-small-es-0.42"
    }
}
