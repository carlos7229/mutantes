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
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
        title = "Flujos encadenados (multipaso)",
        examples = listOf(
            "abre WhatsApp, después busca el chat amor, dicta hola cómo estás y dale enviar",
            "abre ajustes y baja",
            "sube el volumen y enciende la linterna"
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
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text(
                text = "Comandos locales",
                style = MaterialTheme.typography.headlineMedium
            )
            Text(
                text = "Toca cualquier comando para probarlo ahora mismo en tu dispositivo.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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
                HistoryCard(record)
            }
        }
    }
}

@Composable
private fun HistoryCard(record: CommandExecutionRecord) {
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
                        InterpretationSource.LOCAL_LLM -> "LLM Local · ${record.latencyMs} ms"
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
        }
    }
}
