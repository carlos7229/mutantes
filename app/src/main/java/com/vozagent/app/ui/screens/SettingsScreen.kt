package com.vozagent.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vozagent.app.data.speech.ModelStatus
import com.vozagent.app.data.speech.VoskModelManager
import com.vozagent.app.ui.VozAgentUiState
import com.vozagent.app.ui.theme.RoseError
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    uiState: VozAgentUiState,
    onDownloadSpanishModel: () -> Unit,
    onPickLocalModelZip: () -> Unit,
    onDeleteModel: () -> Unit,
    onUpdateWakeWord: (String) -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onToggleTts: (Boolean) -> Unit,
    onToggleLlmFallback: (Boolean) -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
    onCommandWindowChanged: (Int) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings = uiState.settings
    var wakeWordInput by remember(settings.wakeWord) { mutableStateOf(settings.wakeWord) }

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

        // 1. Offline Vosk Spanish Model Card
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
                    text = "Modelo de voz offline (Vosk Español)",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "Modelo recomendado: ${VoskModelManager.SPANISH_MODEL_NAME} (~39 MB). Una vez instalado, VozAgent funciona 100% sin Internet ni servicios de Google.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                when (val status = uiState.modelStatus) {
                    is ModelStatus.Downloading -> {
                        Text(
                            text = "${status.stage} (${status.progressPercent}%)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(
                            progress = { status.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    is ModelStatus.Installed -> {
                        Text(
                            text = "Instalado en almacenamiento privado (${status.sizeMb} MB).",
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
                                Text("Cambiar ZIP")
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
                        Button(
                            onClick = onDownloadSpanishModel,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Descargar modelo español (~39 MB)")
                        }
                        OutlinedButton(
                            onClick = onPickLocalModelZip,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Importar ZIP desde el dispositivo (offline)")
                        }
                    }
                }
            }
        }

        // 2. Wake Word & Listening Behavior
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
                    text = "Activación por voz (Wake Word)",
                    style = MaterialTheme.typography.titleMedium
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
                        text = "Ventana de escucha tras activación: ${settings.activeCommandWindowSeconds} s",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Slider(
                        value = settings.activeCommandWindowSeconds.toFloat(),
                        onValueChange = { onCommandWindowChanged(it.roundToInt()) },
                        valueRange = 4f..20f,
                        steps = 15
                    )
                }
            }
        }

        // 3. Feedback, Overlay & Hybrid LLM Settings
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
                    text = "Respuesta, Overlay y Motor Híbrido",
                    style = MaterialTheme.typography.titleMedium
                )

                SettingSwitchRow(
                    title = "Confirmación hablada (TTS local)",
                    subtitle = "VozAgent responde en voz alta con el motor TTS del dispositivo",
                    checked = settings.ttsFeedbackEnabled,
                    onCheckedChange = onToggleTts
                )

                SettingSwitchRow(
                    title = "Burbuja flotante sobre otras apps",
                    subtitle = if (uiState.readiness.hasOverlayPermission) {
                        "Muestra un botón flotante al escuchar"
                    } else {
                        "Requiere permiso de superposición"
                    },
                    checked = settings.floatingOverlayEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled && !uiState.readiness.hasOverlayPermission) {
                            onOpenOverlaySettings()
                        } else {
                            onToggleOverlay(enabled)
                        }
                    }
                )

                SettingSwitchRow(
                    title = "Respaldo con LLM on-device (Híbrido)",
                    subtitle = uiState.runtime.localLlmProviderName,
                    checked = settings.localLlmFallbackEnabled,
                    onCheckedChange = onToggleLlmFallback
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Implementa LlmInferenceProvider (MediaPipe GenAI o llama.cpp) en AppContainer para activar planes multipaso con lenguaje natural libre.",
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
    }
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
