package com.vozagent.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vozagent.app.data.llm.LocalLlmStatus
import com.vozagent.app.data.speech.ModelStatus
import com.vozagent.app.data.speech.VoskModelManager
import com.vozagent.app.domain.memory.AdaptiveMemorySnapshot
import com.vozagent.app.domain.model.SpeechEngineMode
import com.vozagent.app.ui.InstalledAppItem
import com.vozagent.app.ui.VozAgentUiState
import com.vozagent.app.ui.theme.EmeraldPulse
import com.vozagent.app.ui.theme.RoseError
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    uiState: VozAgentUiState,
    onPrepareBundledModel: () -> Unit,
    onPickLocalModelZip: () -> Unit,
    onDeleteModel: () -> Unit,
    onPickLocalLlmModel: () -> Unit,
    onPickLoraAdapter: () -> Unit,
    onDeleteLocalLlmModel: () -> Unit,
    onDeleteLoraAdapter: () -> Unit,
    onExportTrainingDataset: () -> Unit,
    onDeleteLearnedAlias: (String) -> Unit,
    onDeleteLearnedRoutine: (String) -> Unit,
    onClearTrainingExamples: () -> Unit,
    onUpdateWakeWord: (String) -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onToggleContinuousConversation: (Boolean) -> Unit,
    onToggleGuidedConfirmation: (Boolean) -> Unit,
    onSelectSpeechEngineMode: (SpeechEngineMode) -> Unit,
    onTriggerSpanishPackDownload: () -> Unit,
    onToggleTts: (Boolean) -> Unit,
    onToggleLlmFallback: (Boolean) -> Unit,
    onToggleFinancialShield: (Boolean) -> Unit,
    onToggleStrictAllowlist: (Boolean) -> Unit,
    onToggleCustomBlockedPackage: (String) -> Unit,
    onToggleCustomAllowedPackage: (String) -> Unit,
    onRefreshInstalledApps: () -> Unit,
    onCommandWindowChanged: (Int) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onExportDiagnostics: () -> Unit,
    onClearDiagnostics: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings = uiState.settings
    var wakeWordInput by remember(settings.wakeWord) { mutableStateOf(settings.wakeWord) }
    var showAppGuardDialog by remember { mutableStateOf(false) }
    var showMemoryDialog by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Ajustes y Motor Local",
            style = MaterialTheme.typography.headlineMedium
        )

        // 1. Speech Recognition Engine Accuracy Selector
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Motor de Reconocimiento de Voz",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                Text(
                    text = if (uiState.runtime.onDeviceSttAvailable) {
                        "Reconocimiento neuronal On-Device de Android detectado en este teléfono (alta precisión en español)."
                    } else {
                        "Usando Vosk Offline integrado con N-best y corrección fonética."
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (uiState.runtime.onDeviceSttAvailable) EmeraldPulse else MaterialTheme.colorScheme.onSurfaceVariant
                )

                EngineOptionRow(
                    title = "Híbrido (Recomendado)",
                    subtitle = "Vosk escucha \"${settings.wakeWord}\" 24/7 sin pitidos; al activarse usa Android On-Device para dictado y comandos largos con alta precisión.",
                    selected = settings.speechEngineMode == SpeechEngineMode.HYBRID_ON_DEVICE,
                    onSelect = { onSelectSpeechEngineMode(SpeechEngineMode.HYBRID_ON_DEVICE) }
                )

                EngineOptionRow(
                    title = "Solo Android On-Device / Offline",
                    subtitle = "Máxima precisión en español de Colombia/LATAM para dictado y flujos encadenados.",
                    selected = settings.speechEngineMode == SpeechEngineMode.SYSTEM_OFFLINE_ONLY,
                    onSelect = { onSelectSpeechEngineMode(SpeechEngineMode.SYSTEM_OFFLINE_ONLY) }
                )

                EngineOptionRow(
                    title = "Solo Vosk Offline (N-best)",
                    subtitle = "100% independiente de servicios del sistema (incluye 3 hipótesis + corrector fonético).",
                    selected = settings.speechEngineMode == SpeechEngineMode.VOSK_ONLY,
                    onSelect = { onSelectSpeechEngineMode(SpeechEngineMode.VOSK_ONLY) }
                )

                FilledTonalButton(
                    onClick = onTriggerSpanishPackDownload,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Instalar paquete de voz español On-Device (Android)")
                }
            }
        }

        // 2. Wake Word & Continuous Chaining Session
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Activación y Encadenamiento",
                    style = MaterialTheme.typography.titleMedium
                )

                SettingSwitchRow(
                    title = "Conversación guiada (preguntar y confirmar)",
                    subtitle = "Si hay varios chats pregunta cuál abrir, si no encuentra algo pregunta qué hacer y confirma antes de enviar mensajes",
                    checked = settings.guidedConfirmationEnabled,
                    onCheckedChange = onToggleGuidedConfirmation
                )

                SettingSwitchRow(
                    title = "Conversación continua (encadenar pasos)",
                    subtitle = "Tras activarlo, sigue escuchando el siguiente paso sin repetir la palabra clave hasta decir \"listo\" o tras la pausa",
                    checked = settings.continuousConversationEnabled,
                    onCheckedChange = onToggleContinuousConversation
                )

                SettingSwitchRow(
                    title = "Requerir palabra clave",
                    subtitle = "Evita activaciones accidentales en escucha continua",
                    checked = settings.wakeWordEnabled,
                    onCheckedChange = onToggleWakeWord
                )

                OutlinedTextField(
                    value = wakeWordInput,
                    onValueChange = { wakeWordInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Frase de activación en español") },
                    shape = RoundedCornerShape(12.dp)
                )

                FilledTonalButton(
                    onClick = { onUpdateWakeWord(wakeWordInput) },
                    enabled = wakeWordInput.isNotBlank() && wakeWordInput.trim().lowercase() != settings.wakeWord
                ) {
                    Text("Guardar palabra clave")
                }

                Column {
                    Text(
                        text = "Ventana de sesión activa: ${settings.activeCommandWindowSeconds} s",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Slider(
                        value = settings.activeCommandWindowSeconds.toFloat(),
                        onValueChange = { onCommandWindowChanged(it.roundToInt()) },
                        valueRange = 5f..25f,
                        steps = 19
                    )
                }
            }
        }

        // 3. Financial & Privacy Shield Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = EmeraldPulse
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Escudo Financiero y Privacidad",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                Text(
                    text = "Bloquea automáticamente la lectura de pantalla, toques, dictado y capturas en bancos, billeteras (Nequi, Bancolombia, Daviplata, Nu, BBVA, etc.), autenticadores 2FA y campos de contraseña.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                SettingSwitchRow(
                    title = "Proteger apps financieras automáticamente",
                    subtitle = "VozAgent nunca inspecciona ni toca bancos o wallets (sí permite decir 'inicio' o 'atrás')",
                    checked = settings.financialShieldEnabled,
                    onCheckedChange = onToggleFinancialShield
                )

                SettingSwitchRow(
                    title = "Modo estricto (solo apps autorizadas)",
                    subtitle = "Desactiva VozAgent en todo el teléfono excepto en las apps que elijas",
                    checked = settings.strictAllowlistMode,
                    onCheckedChange = onToggleStrictAllowlist
                )

                val autoDetectedCount = uiState.installedApps.count { it.isAutoProtectedFinancial }
                val summaryText = if (settings.strictAllowlistMode) {
                    "Apps autorizadas: ${settings.customAllowedPackages.size}"
                } else {
                    "Financieras detectadas: $autoDetectedCount · Bloqueadas manualmente: ${settings.customBlockedPackages.size}"
                }

                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                FilledTonalButton(
                    onClick = {
                        onRefreshInstalledApps()
                        showAppGuardDialog = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        if (settings.strictAllowlistMode) {
                            "Elegir apps autorizadas"
                        } else {
                            "Gestionar apps protegidas"
                        }
                    )
                }
            }
        }

        // 4. Offline Vosk Spanish Model Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Modelo Vosk Offline (Wake-Word y Respaldo)",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "Modelo integrado: ${VoskModelManager.SPANISH_MODEL_NAME}. También puedes importar un modelo Vosk más grande (.zip) desde el dispositivo.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                when (val status = uiState.modelStatus) {
                    is ModelStatus.Preparing -> {
                        Text(
                            text = "${status.stage} (${status.progressPercent}%)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    is ModelStatus.Installed -> {
                        Text(
                            text = "Instalado y listo 100% offline (${status.sizeMb} MB).",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(
                                onClick = onPickLocalModelZip,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Importar ZIP")
                            }
                            OutlinedButton(
                                onClick = onDeleteModel,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = RoseError)
                            ) {
                                Icon(Icons.Rounded.Delete, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Borrar")
                            }
                        }
                    }

                    ModelStatus.NotInstalled, is ModelStatus.Error -> {
                        if (status is ModelStatus.Error) {
                            Text(
                                text = status.message,
                                style = MaterialTheme.typography.labelMedium,
                                color = RoseError
                            )
                        }
                        if (uiState.hasBundledModel) {
                            Button(
                                onClick = onPrepareBundledModel,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Rounded.Restore, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Instalar modelo español integrado (offline)")
                            }
                        }
                        OutlinedButton(
                            onClick = onPickLocalModelZip,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Importar ZIP desde el dispositivo")
                        }
                    }
                }
            }
        }

        // 5. 100% Offline Local LLM (MediaPipe GenAI + LoRA) Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Cerebro IA 100% Local (MediaPipe + LoRA)",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                Text(
                    text = "Carga gratis un modelo abierto en tu teléfono (.task como Gemma 3 1B o Gemma 2 2B) para razonar libremente sobre cualquier app sin internet ni API keys.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                SettingSwitchRow(
                    title = "Activar razonamiento con IA local",
                    subtitle = uiState.runtime.localLlmProviderName,
                    checked = settings.localLlmFallbackEnabled,
                    onCheckedChange = onToggleLlmFallback
                )

                when (val llm = uiState.localLlmStatus) {
                    is LocalLlmStatus.Loading -> {
                        Text(
                            text = "${llm.stage} (${llm.progressPercent}%)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    is LocalLlmStatus.Ready -> {
                        Text(
                            text = "Listo en ${llm.backendLabel}: ${llm.modelName} (${llm.sizeMb} MB)" +
                                (llm.loraAdapterName?.let { "\nLoRA activo: $it" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = EmeraldPulse
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = onPickLoraAdapter,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (llm.loraAdapterName == null) "Cargar LoRA (.bin)" else "Cambiar LoRA")
                            }
                            if (llm.loraAdapterName != null) {
                                OutlinedButton(
                                    onClick = onDeleteLoraAdapter,
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text("Quitar LoRA")
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onPickLocalLlmModel,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Cambiar modelo")
                            }
                            OutlinedButton(
                                onClick = onDeleteLocalLlmModel,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = RoseError),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Rounded.Delete, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Borrar")
                            }
                        }
                    }

                    LocalLlmStatus.NotInstalled, is LocalLlmStatus.Error -> {
                        if (llm is LocalLlmStatus.Error) {
                            Text(
                                text = llm.message,
                                style = MaterialTheme.typography.labelMedium,
                                color = RoseError
                            )
                        }
                        Button(
                            onClick = onPickLocalLlmModel,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Importar modelo local (.task / .litertlm)")
                        }
                    }
                }
            }
        }

        // 6. Adaptive Learning & Free LoRA Training Dataset Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.School,
                        contentDescription = null,
                        tint = EmeraldPulse
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Aprendizaje y Entrenamiento con tu Uso",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                Text(
                    text = "VozAgent aprende tus alias y rutinas al instante (di «recuerda que amor corona es Amorcito» o corrige cualquier tarjeta en Comandos) y recolecta ejemplos privados (nunca de bancos) para entrenar tu propio LoRA gratis.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val mem = uiState.adaptiveMemory
                Text(
                    text = "Alias aprendidos: ${mem.aliases.size} · Rutinas: ${mem.routines.size} · Ejemplos de entrenamiento: ${mem.trainingExamples.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { showMemoryDialog = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Ver lo aprendido")
                    }
                    FilledTonalButton(
                        onClick = onExportTrainingDataset,
                        enabled = mem.trainingExamples.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Exportar .jsonl")
                    }
                }
            }
        }

        // 7. Feedback & Accessibility Settings
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Respuesta y Acceso Rápido",
                    style = MaterialTheme.typography.titleMedium
                )

                SettingSwitchRow(
                    title = "Confirmación hablada (TTS local)",
                    subtitle = "VozAgent responde en voz alta con el motor TTS del dispositivo",
                    checked = settings.ttsFeedbackEnabled,
                    onCheckedChange = onToggleTts
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Añade el botón de VozAgent al panel de Ajustes Rápidos de Android para encender o pausar la escucha desde cualquier app.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onOpenAccessibilitySettings,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Abrir Ajustes de Accesibilidad de Android")
                }
            }
        }

        // Phase 0: Local Diagnostic Black Box Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Caja Negra Diagnóstica (100% local)",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "Registra audio/micrófono, wake-word, NLU y accesibilidad sin guardar datos financieros ni contraseñas (${uiState.diagnosticEvents.size} eventos).",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showDiagnosticsDialog = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Ver registros")
                    }
                    Button(
                        onClick = onExportDiagnostics,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Exportar .txt")
                    }
                }
            }
        }
    }

    if (showDiagnosticsDialog) {
        DiagnosticsLogDialog(
            events = uiState.diagnosticEvents,
            onExport = {
                showDiagnosticsDialog = false
                onExportDiagnostics()
            },
            onClear = onClearDiagnostics,
            onDismiss = { showDiagnosticsDialog = false }
        )
    }

    if (showMemoryDialog) {
        AdaptiveMemoryDialog(
            memory = uiState.adaptiveMemory,
            onDeleteAlias = onDeleteLearnedAlias,
            onDeleteRoutine = onDeleteLearnedRoutine,
            onClearExamples = onClearTrainingExamples,
            onDismiss = { showMemoryDialog = false }
        )
    }

    if (showAppGuardDialog) {
        AppGuardPickerDialog(
            apps = uiState.installedApps,
            strictAllowlistMode = settings.strictAllowlistMode,
            financialShieldEnabled = settings.financialShieldEnabled,
            selectedPackages = if (settings.strictAllowlistMode) {
                settings.customAllowedPackages
            } else {
                settings.customBlockedPackages
            },
            onTogglePackage = if (settings.strictAllowlistMode) {
                onToggleCustomAllowedPackage
            } else {
                onToggleCustomBlockedPackage
            },
            onDismiss = { showAppGuardDialog = false }
        )
    }
}

@Composable
private fun EngineOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AppGuardPickerDialog(
    apps: List<InstalledAppItem>,
    strictAllowlistMode: Boolean,
    financialShieldEnabled: Boolean,
    selectedPackages: Set<String>,
    onTogglePackage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val filtered = remember(apps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isBlank()) apps
        else apps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (strictAllowlistMode) "Apps autorizadas (Modo estricto)"
                else "Apps protegidas (Bloqueo de VozAgent)"
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Buscar aplicación...") },
                    shape = RoundedCornerShape(12.dp)
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        val autoProtected = !strictAllowlistMode &&
                            financialShieldEnabled &&
                            app.isAutoProtectedFinancial
                        val checked = autoProtected || (app.packageName.lowercase() in selectedPackages)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !autoProtected) {
                                    onTogglePackage(app.packageName)
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                enabled = !autoProtected,
                                onCheckedChange = {
                                    if (!autoProtected) onTogglePackage(app.packageName)
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = if (autoProtected) {
                                        "Financiera/Seguridad (protegida automáticamente)"
                                    } else {
                                        app.packageName
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (autoProtected) EmeraldPulse else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Listo")
            }
        }
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AdaptiveMemoryDialog(
    memory: AdaptiveMemorySnapshot,
    onDeleteAlias: (String) -> Unit,
    onDeleteRoutine: (String) -> Unit,
    onClearExamples: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aprendizaje local de VozAgent") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    Text(
                        text = "Alias aprendidos (${memory.aliases.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (memory.aliases.isEmpty()) {
                    item {
                        Text(
                            text = "Ningún alias aún. Di «recuerda que amor corona es Amorcito».",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(memory.aliases, key = { "a_${it.spokenPhrase}_${it.packageName}" }) { alias ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "«${alias.spokenPhrase}» → ${alias.targetLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { onDeleteAlias(alias.spokenPhrase) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Borrar alias", tint = RoseError)
                            }
                        }
                    }
                }

                item {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Rutinas y correcciones (${memory.routines.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (memory.routines.isEmpty()) {
                    item {
                        Text(
                            text = "Ninguna rutina aún. Di «cuando diga noticias haz buscar noticias en Google» o corrige una tarjeta en Comandos.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(memory.routines, key = { "r_${it.triggerPhrase}_${it.packageName}" }) { routine ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "«${routine.triggerPhrase}» → ${routine.targetCommand}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { onDeleteRoutine(routine.triggerPhrase) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Borrar rutina", tint = RoseError)
                            }
                        }
                    }
                }

                item {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Dataset LoRA: ${memory.trainingExamples.size} ejemplos",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (memory.trainingExamples.isNotEmpty()) {
                            TextButton(onClick = onClearExamples) {
                                Text("Limpiar dataset", color = RoseError)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cerrar")
            }
        }
    )
}

@Composable
private fun DiagnosticsLogDialog(
    events: List<com.vozagent.app.domain.diagnostics.DiagnosticEvent>,
    onExport: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val timeFmt = remember { java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Caja Negra (${events.size} eventos)") },
        text = {
            if (events.isEmpty()) {
                Text(
                    text = "Aún no hay eventos registrados en esta sesión. Inicia la escucha para ver telemetría de audio y voz en vivo.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(events.asReversed().take(80)) { ev ->
                        val ts = timeFmt.format(java.util.Date(ev.timestampMs))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                        ) {
                            Text(
                                text = "[$ts] ${ev.category.name} · ${ev.message}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (ev.detail.isNotBlank()) {
                                Text(
                                    text = ev.detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (events.isNotEmpty()) {
                    TextButton(onClick = onClear) {
                        Text("Limpiar", color = RoseError)
                    }
                    TextButton(onClick = onExport) {
                        Text("Exportar")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cerrar")
                }
            }
        }
    )
}
