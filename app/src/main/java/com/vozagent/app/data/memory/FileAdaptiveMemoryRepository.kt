package com.vozagent.app.data.memory

import android.content.Context
import android.net.Uri
import com.vozagent.app.domain.memory.AdaptiveMemoryRepository
import com.vozagent.app.domain.memory.AdaptiveMemorySnapshot
import com.vozagent.app.domain.memory.LearnedAlias
import com.vozagent.app.domain.memory.LearnedRoutine
import com.vozagent.app.domain.memory.TrainingExample
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 100% local JSON-backed [AdaptiveMemoryRepository] persisted inside app-private storage.
 * Stores learned personal aliases, custom voice routines, and privacy-filtered training examples
 * for instant personalization and free LoRA fine-tuning export.
 */
class FileAdaptiveMemoryRepository(
    private val context: Context
) : AdaptiveMemoryRepository {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val mutex = Mutex()
    private val storageFile: File
        get() = File(context.filesDir, "voz_adaptive_memory_v1.json")

    private val _snapshot = MutableStateFlow(loadFromDiskSafe())
    override val snapshot: StateFlow<AdaptiveMemorySnapshot> = _snapshot.asStateFlow()

    override suspend fun learnAlias(spokenPhrase: String, targetLabel: String, packageName: String?) {
        val normSpoken = SpanishTextNormalizer.normalize(spokenPhrase)
        if (normSpoken.isBlank() || targetLabel.isBlank()) return
        mutateAndPersist { current ->
            val filtered = current.aliases.filterNot {
                SpanishTextNormalizer.normalize(it.spokenPhrase) == normSpoken && it.packageName == packageName
            }
            current.copy(
                aliases = (listOf(
                    LearnedAlias(
                        spokenPhrase = spokenPhrase.trim(),
                        targetLabel = targetLabel.trim(),
                        packageName = packageName,
                        createdAtMs = System.currentTimeMillis()
                    )
                ) + filtered).take(MAX_ALIASES)
            )
        }
    }

    override suspend fun learnRoutine(triggerPhrase: String, targetCommand: String, packageName: String?) {
        val normTrigger = SpanishTextNormalizer.normalize(triggerPhrase)
        if (normTrigger.isBlank() || targetCommand.isBlank()) return
        mutateAndPersist { current ->
            val filtered = current.routines.filterNot {
                SpanishTextNormalizer.normalize(it.triggerPhrase) == normTrigger && it.packageName == packageName
            }
            current.copy(
                routines = (listOf(
                    LearnedRoutine(
                        triggerPhrase = triggerPhrase.trim(),
                        targetCommand = targetCommand.trim(),
                        packageName = packageName,
                        createdAtMs = System.currentTimeMillis()
                    )
                ) + filtered).take(MAX_ROUTINES)
            )
        }
    }

    override suspend fun recordTrainingExample(example: TrainingExample) {
        mutateAndPersist { current ->
            val normUtterance = SpanishTextNormalizer.normalize(example.userUtterance)
            val filtered = current.trainingExamples.filterNot {
                SpanishTextNormalizer.normalize(it.userUtterance) == normUtterance &&
                    it.packageName == example.packageName
            }
            current.copy(trainingExamples = (listOf(example) + filtered).take(MAX_EXAMPLES))
        }
    }

    override suspend fun deleteAlias(spokenPhrase: String) {
        val norm = SpanishTextNormalizer.normalize(spokenPhrase)
        mutateAndPersist { current ->
            current.copy(
                aliases = current.aliases.filterNot { SpanishTextNormalizer.normalize(it.spokenPhrase) == norm }
            )
        }
    }

    override suspend fun deleteRoutine(triggerPhrase: String) {
        val norm = SpanishTextNormalizer.normalize(triggerPhrase)
        mutateAndPersist { current ->
            current.copy(
                routines = current.routines.filterNot { SpanishTextNormalizer.normalize(it.triggerPhrase) == norm }
            )
        }
    }

    override suspend fun clearTrainingExamples() {
        mutateAndPersist { current -> current.copy(trainingExamples = emptyList()) }
    }

    suspend fun exportDatasetToUri(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val examples = _snapshot.value.trainingExamples
            val content = exportTrainingDatasetJsonl()
            context.contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            } ?: error("No se pudo abrir el destino para guardar el dataset.")
            examples.size
        }
    }

    private suspend fun mutateAndPersist(transform: (AdaptiveMemorySnapshot) -> AdaptiveMemorySnapshot) {
        mutex.withLock {
            val next = transform(_snapshot.value)
            _snapshot.value = next
            withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(context.filesDir, "voz_adaptive_memory_v1.tmp")
                    tmp.writeText(json.encodeToString(next), Charsets.UTF_8)
                    if (storageFile.exists()) storageFile.delete()
                    tmp.renameTo(storageFile)
                }
            }
        }
    }

    private fun loadFromDiskSafe(): AdaptiveMemorySnapshot = runCatching {
        val file = storageFile
        if (!file.exists()) return AdaptiveMemorySnapshot()
        json.decodeFromString<AdaptiveMemorySnapshot>(file.readText(Charsets.UTF_8))
    }.getOrDefault(AdaptiveMemorySnapshot())

    companion object {
        private const val MAX_ALIASES = 100
        private const val MAX_ROUTINES = 100
        private const val MAX_EXAMPLES = 500
    }
}
