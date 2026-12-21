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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.School
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import com.vozagent.app.domain.model.CommandExecutionRecord
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.ui.theme.EmeraldPulse
import com.vozagent.app.ui.theme.RoseError

private data class CommandCategory(
    val title: String,
    val examples: List<String>
)

private val defaultCommandCatalog = listOf(
    CommandCategory(
        title = "Enseñar a VozAgent (aprendizaje local)",
        examples = listOf(
            "recuerda que amor corona es Amorcito",
            "cuando diga noticias haz buscar noticias de Colombia en Google"
        )
    ),
    CommandCategory(
        title = "Flujos encadenados (multipaso)",
        examples = listOf(
            "abre WhatsApp, después busca el chat amor, dicta hola cómo estás y dale enviar",
            "youtube y busca salsa",
            "google y busca noticias de mañana"
        )
    ),
    CommandCategory(
        title = "Navegación global (sin root)",
        examples = listOf("atrás", "inicio", "recientes", "notificaciones", "ajustes rápidos", "captura de pantalla")
    ),
    CommandCategory(
        title = "Control de pantalla (Accesibilidad)",
        examples = listOf("busca el chat amor", "lee la pantalla", "baja", "sube", "toca enviar", "escribe hola mundo", "dale enviar")
    ),
    CommandCategory(
        title = "Apps y sistema",
        examples = listOf("abre ajustes", "sube el volumen", "baja el volumen", "linterna", "alarma a las 7 y media", "temporizador de 5 minutos")
    ),
    CommandCategory(
        title = "Control del agente",
        examples = listOf("listo", "ayuda", "repite", "pausa", "detente")
    )
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CommandsScreen(
    history: List<CommandExecutionRecord>,
    onRunCommand: (String) -> Unit,
    onTeachCorrection: (originalUtterance: String, correctedCommand: String, executeAfterSave: Boolean) -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    var teachingRecord by remember { mutableStateOf<CommandExecutionRecord?>(null) }
    var manualSpokenTrigger by remember { mutableStateOf("") }
    var manualTargetAction by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text(
                text = "Comandos y Entrenamiento",
                style = MaterialTheme.typography.headlineMedium
            )
            Text(
                text = "Enseña nuevas órdenes manualmente, ejecútalas al instante para probarlas o corrige cualquier comando del historial.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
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
                            tint = EmeraldPulse,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Enseñar y ejecutar manualmente",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    OutlinedTextField(
                        value = manualSpokenTrigger,
                        onValueChange = { manualSpokenTrigger = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Cuando yo diga...") },
                        placeholder = { Text("Ej: escríbele a mi amor") },
                        shape = RoundedCornerShape(12.dp)
                    )
                    OutlinedTextField(
                        value = manualTargetAction,
                        onValueChange = { manualTargetAction = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("VozAgent debe hacer...") },
                        placeholder = { Text("Ej: abre WhatsApp y busca el chat Amor") },
                        shape = RoundedCornerShape(12.dp)
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val templates = listOf(
                            "WhatsApp + chat" to "abre WhatsApp y busca el chat ",
                            "Abrir app" to "abre ",
                            "Tocar botón" to "toca ",
                            "Escribir texto" to "escribe ",
                            "Google" to "busca en Google "
                        )
                        templates.forEach { (label, prefix) ->
                            AssistChip(
                                onClick = { manualTargetAction = prefix },
                                label = { Text(label) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        androidx.compose.material3.OutlinedButton(
                            onClick = {
                                onTeachCorrection(manualSpokenTrigger, manualTargetAction, false)
                                manualSpokenTrigger = ""
                                manualTargetAction = ""
                            },
                            enabled = manualSpokenTrigger.isNotBlank() && manualTargetAction.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Solo guardar")
                        }
                        Button(
                            onClick = {
                                val trig = manualSpokenTrigger
                                val act = manualTargetAction
                                manualSpokenTrigger = ""
                                manualTargetAction = ""
                                onTeachCorrection(trig, act, true)
                            },
                            enabled = manualSpokenTrigger.isNotBlank() && manualTargetAction.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Guardar y ejecutar")
                        }
                    }
                }
            }
        }

        items(defaultCommandCatalog) { category ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = category.title,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        category.examples.forEach { cmd ->
                            AssistChip(
                                onClick = { onRunCommand(cmd) },
                                label = { Text(cmd) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Historial reciente (${history.size})",
                    style = MaterialTheme.typography.titleLarge
                )
                if (history.isNotEmpty()) {
                    IconButton(onClick = onClearHistory) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Limpiar historial")
                    }
                }
            }
        }

        if (history.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Text(
                        text = "Aún no se han ejecutado comandos en esta sesión.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(history, key = { it.id }) { record ->
                HistoryCard(
                    record = record,
                    onTeachClick = { teachingRecord = record }
                )
            }
        }
    }

    teachingRecord?.let { rec ->
        TeachCorrectionDialog(
            originalUtterance = rec.utterance,
            onDismiss = { teachingRecord = null },
            onSave = { corrected, executeNow ->
                onTeachCorrection(rec.utterance, corrected, executeNow)
                teachingRecord = null
            }
        )
    }
}

@Composable
private fun HistoryCard(
    record: CommandExecutionRecord,
    onTeachClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (record.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = if (record.success) EmeraldPulse else RoseError,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "«${record.utterance}»",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    val engineBadge = when (record.source) {
                        InterpretationSource.RULE_ENGINE -> "Reglas · ${record.latencyMs} ms"
                        InterpretationSource.EMBEDDED_ML -> "ML Local · ${record.latencyMs} ms"
                        InterpretationSource.LOCAL_LLM -> "IA Local · ${record.latencyMs} ms"
                    }
                    Text(
                        text = engineBadge,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${record.actionSummary} — ${record.feedback}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onTeachClick) {
                    Icon(
                        imageVector = Icons.Rounded.School,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Enseñar acción correcta")
                }
            }
        }
    }
}

@Composable
private fun TeachCorrectionDialog(
    originalUtterance: String,
    onDismiss: () -> Unit,
    onSave: (String, Boolean) -> Unit
) {
    var targetCommand by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enseñar a VozAgent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Cuando digas «$originalUtterance», ¿qué quieres que haga VozAgent?",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = targetCommand,
                    onValueChange = { targetCommand = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Comando o acción deseada") },
                    placeholder = { Text("Ej: abre WhatsApp y busca el chat Amorcito") },
                    shape = RoundedCornerShape(12.dp)
                )
                Text(
                    text = "Se aprende de inmediato en el modelo ML local, en tu memoria adaptativa y en tu dataset .jsonl.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { onSave(targetCommand, false) },
                    enabled = targetCommand.isNotBlank()
                ) {
                    Text("Solo guardar")
                }
                Button(
                    onClick = { onSave(targetCommand, true) },
                    enabled = targetCommand.isNotBlank()
                ) {
                    Text("Guardar y ejecutar")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar")
            }
        }
    )
}
