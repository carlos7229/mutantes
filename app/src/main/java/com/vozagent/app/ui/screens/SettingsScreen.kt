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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Restore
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
    onPrepareBundledModel: () -> Unit,
    onPickLocalModelZip: () -> Unit,
    onDeleteModel: () -> Unit,
    onUpdateWakeWord: (String) -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onToggleTts: (Boolean) -> Unit,
    onToggleLlmFallback: (Boolean) -> Unit,
    onCommandWindowChanged: (Int) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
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

        // 1. Offline Vosk Spanish Model Card (100% air-gapped — NO INTERNET permission)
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
                    text = "VozAgent no solicita permiso de Internet. Usa el modelo integrado (${VoskModelManager.SPANISH_MODEL_NAME}) o importa cualquier modelo Vosk en formato .zip desde tu dispositivo.",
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
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth()
                        )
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

        // 3. Feedback & Hybrid LLM Settings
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
                    text = "Respuesta, Acceso Rápido y Motor Híbrido",
                    style = MaterialTheme.typography.titleMedium
                )

                SettingSwitchRow(
                    title = "Confirmación hablada (TTS local)",
                    subtitle = "VozAgent responde en voz alta con el motor TTS del dispositivo",
                    checked = settings.ttsFeedbackEnabled,
                    onCheckedChange = onToggleTts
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
                        text = "Puedes añadir el botón de VozAgent al panel de Ajustes Rápidos de Android para encender o apagar la escucha desde cualquier app sin permisos de superposición.",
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
