package com.vozagent.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vozagent.app.data.speech.ModelStatus
import com.vozagent.app.domain.model.AgentState
import com.vozagent.app.ui.VozAgentUiState
import com.vozagent.app.ui.components.VoiceOrb
import com.vozagent.app.ui.theme.EmeraldPulse
import com.vozagent.app.ui.theme.RoseError

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    uiState: VozAgentUiState,
    onStartListening: () -> Unit,
    onStopListening: () -> Unit,
    onPushToTalk: () -> Unit,
    onSubmitTextCommand: (String) -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppInfoSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenModelSetup: () -> Unit,
    modifier: Modifier = Modifier
) {
    var quickCommand by rememberSaveable { mutableStateOf("") }
    val runtime = uiState.runtime

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "VozAgent",
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(
                    text = runtime.activeSpeechEngineLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AssistChip(
                onClick = onOpenModelSetup,
                label = {
                    Text(
                        when {
                            uiState.runtime.onDeviceSttAvailable &&
                                uiState.settings.speechEngineMode != com.vozagent.app.domain.model.SpeechEngineMode.VOSK_ONLY ->
                                "On-Device ES"
                            uiState.modelStatus is ModelStatus.Installed -> "Vosk ES Listo"
                            uiState.modelStatus is ModelStatus.Preparing -> "Preparando..."
                            else -> "Configurar"
                        }
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            )
        }

        // Main Voice Orb Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                VoiceOrb(
                    state = runtime.state,
                    audioLevel = runtime.audioLevel,
                    onClick = onPushToTalk
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = statusHeadline(runtime.state),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )

                if (runtime.isServiceRunning) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Motor activo: ${runtime.activeSpeechEngineLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val levelPct = (runtime.audioLevel.coerceIn(0f, 1f) * 100).toInt()
                    Row(
                        modifier = Modifier.fillMaxWidth(0.85f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Mic",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { runtime.audioLevel.coerceIn(0.02f, 1f) },
                            modifier = Modifier
                                .weight(1f)
                                .height(6.dp),
                            color = if (levelPct > 8) EmeraldPulse else MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "$levelPct%",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (levelPct > 8) EmeraldPulse else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    runtime.audioHealthNote?.takeIf { it.isNotBlank() }?.let { note ->
                        Spacer(modifier = Modifier.height(4.dp))
                        val isWarning = note.contains("silenci", ignoreCase = true) ||
                            note.contains("error", ignoreCase = true) ||
                            note.contains("falló", ignoreCase = true) ||
                            note.contains("bloqueado", ignoreCase = true)
                        Text(
                            text = note,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isWarning) RoseError else MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                val transcript = runtime.partialTranscript.ifBlank { runtime.lastUtterance }
                if (transcript.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "«$transcript»",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center
                    )
                }

                if (runtime.lastFeedback.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = runtime.lastFeedback,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                if (runtime.state is AgentState.WaitingForUserResponse) {
                    val dialogState = runtime.state
                    Spacer(modifier = Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        dialogState.quickReplies.forEach { reply ->
                            FilledTonalButton(
                                onClick = { onSubmitTextCommand(reply) },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(reply)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (runtime.isServiceRunning) {
                        Button(
                            onClick = onPushToTalk,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Mic, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Hablar ahora")
                        }
                        OutlinedButton(
                            onClick = onStopListening,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = RoseError)
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Detener")
                        }
                    } else {
                        Button(
                            onClick = onStartListening,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Iniciar escucha local")
                        }
                    }
                }
            }
        }

        // Quick Text Command Sandbox
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Consola de comandos (prueba directa)",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Prueba órdenes simples o encadenadas con \"después\", \"luego\" o \"cuando esto pase\".",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = quickCommand,
                    onValueChange = { quickCommand = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    placeholder = { Text("Ej: abre WhatsApp, después busca el chat amor") },
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                if (quickCommand.isNotBlank()) {
                                    onSubmitTextCommand(quickCommand)
                                    quickCommand = ""
                                }
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Ejecutar comando")
                        }
                    }
                )
            }
        }

        // Minimal Non-root Permissions Checklist (NO INTERNET, NO OVERLAY)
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
                    text = "Estado del sistema (sin root · sin red)",
                    style = MaterialTheme.typography.titleMedium
                )

                ReadinessRow(
                    icon = Icons.Rounded.Mic,
                    title = "Permiso de micrófono",
                    subtitle = "Captura de audio local a 16 kHz",
                    ready = uiState.readiness.hasMicrophonePermission,
                    actionLabel = "Permitir",
                    onAction = onRequestMicPermission
                )

                ReadinessRow(
                    icon = Icons.Rounded.DownloadForOffline,
                    title = "Modelo offline Vosk (ES)",
                    subtitle = when (val st = uiState.modelStatus) {
                        is ModelStatus.Installed -> "Listo en almacenamiento privado (${st.sizeMb} MB)"
                        is ModelStatus.Preparing -> "${st.stage} (${st.progressPercent}%)"
                        is ModelStatus.Error -> st.message
                        ModelStatus.NotInstalled -> "Importa ZIP o restaura modelo integrado en Ajustes"
                    },
                    ready = uiState.modelStatus is ModelStatus.Installed,
                    actionLabel = "Ajustes",
                    onAction = onOpenModelSetup
                )

                ReadinessRow(
                    icon = Icons.Rounded.AccessibilityNew,
                    title = "Servicio de Accesibilidad",
                    subtitle = "Tocar UI, escribir, scroll y navegación global",
                    ready = runtime.isAccessibilityConnected,
                    actionLabel = "Activar",
                    onAction = onOpenAccessibilitySettings
                )

                if (!runtime.isAccessibilityConnected) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 34.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "¿Bloqueado por permiso restringido? Abre Info de la app → ⋮ → Permitir configuración restringida.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onOpenAppInfoSettings,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Info app")
                        }
                    }
                }

                ReadinessRow(
                    icon = Icons.Rounded.Notifications,
                    title = "Notificación y Acceso Rápido",
                    subtitle = "Control desde notificaciones o panel de Ajustes Rápidos",
                    ready = uiState.readiness.hasNotificationPermission,
                    actionLabel = "Permitir",
                    onAction = onRequestNotificationPermission
                )

                ReadinessRow(
                    icon = Icons.Rounded.Shield,
                    title = "Sin restricción de batería (ColorOS)",
                    subtitle = if (uiState.readiness.isIgnoringBatteryOptimizations) {
                        "Ejecución en segundo plano protegida"
                    } else {
                        "Evita que ColorOS cierre el micrófono en segundo plano"
                    },
                    ready = uiState.readiness.isIgnoringBatteryOptimizations,
                    actionLabel = "Ajustes",
                    onAction = onOpenBatterySettings
                )
            }
        }
    }
}

@Composable
private fun ReadinessRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (ready) EmeraldPulse else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!ready) {
            Spacer(modifier = Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(actionLabel)
            }
        }
    }
}

private fun statusHeadline(state: AgentState): String = when (state) {
    AgentState.Idle -> "Agente en reposo"
    is AgentState.LoadingModel -> state.message
    is AgentState.WaitingForWakeWord -> "Di \"${state.wakeWord}\" para activar"
    is AgentState.ListeningCommand ->
        if (state.isFollowUpSession) "Sesión activa · Di el siguiente paso o \"listo\""
        else "Escuchando tu comando..."
    is AgentState.WaitingForUserResponse -> "VozAgent te pregunta:"
    is AgentState.Processing -> "Interpretando localmente..."
    is AgentState.Executing -> state.actionSummary
    is AgentState.Error -> state.message
}
