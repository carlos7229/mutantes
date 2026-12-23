package com.vozagent.app.domain.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DiagnosticCategory {
    AUDIO,
    SPEECH,
    WAKE_WORD,
    NLU,
    ACCESSIBILITY,
    ORCHESTRATOR,
    SYSTEM
}

data class DiagnosticEvent(
    val timestampMs: Long,
    val category: DiagnosticCategory,
    val message: String,
    val detail: String = ""
)

/**
 * 100% local, privacy-safe ring-buffer Black Box recorder (Phase 0 Observability).
 *
 * Captures audio/mic health, AudioSource fallbacks, RMS diagnostics, speech engine transitions,
 * wake-word matches, NLU classification scores, and accessibility resolution outcomes so real-device
 * bugs (especially on ColorOS/Android 13-15) can be diagnosed and replayed in unit tests in seconds.
 *
 * Strictly offline and never stores data from Financial Shield apps or password fields.
 */
class DiagnosticBlackBox(
    private val maxEvents: Int = 250,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val buffer = ArrayDeque<DiagnosticEvent>(maxEvents)
    private val _events = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val events: StateFlow<List<DiagnosticEvent>> = _events.asStateFlow()

    fun log(
        category: DiagnosticCategory,
        message: String,
        detail: String = ""
    ) {
        val cleanMsg = sanitize(message, maxLen = 220)
        val cleanDetail = sanitize(detail, maxLen = 320)
        val event = DiagnosticEvent(
            timestampMs = clockMillis(),
            category = category,
            message = cleanMsg,
            detail = cleanDetail
        )
        synchronized(lock) {
            if (buffer.size >= maxEvents) {
                buffer.removeFirst()
            }
            buffer.addLast(event)
            _events.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _events.value = emptyList()
        }
    }

    fun formatReport(headerLines: List<String> = emptyList()): String {
        val snapshot = synchronized(lock) { buffer.toList() }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

        return buildString {
            appendLine("=== VozAgent Caja Negra Diagnóstica (100% Offline) ===")
            appendLine("Generado: ${fmt.format(Date(clockMillis()))}")
            headerLines.forEach { appendLine(it) }
            appendLine("Eventos registrados: ${snapshot.size}")
            appendLine("------------------------------------------------------")
            if (snapshot.isEmpty()) {
                appendLine("(Sin eventos registrados en esta sesión)")
            } else {
                for (ev in snapshot) {
                    val ts = fmt.format(Date(ev.timestampMs))
                    append("[$ts] [${ev.category.name}] ${ev.message}")
                    if (ev.detail.isNotBlank()) {
                        append(" | ${ev.detail}")
                    }
                    appendLine()
                }
            }
        }
    }

    private fun sanitize(raw: String, maxLen: Int): String {
        val singleLine = raw.replace('\n', ' ').replace('\r', ' ').trim()
        if (singleLine.isBlank()) return ""
        val redacted = singleLine.replace(
            Regex("""\b\d{4,8}\b"""),
            "[NUM]"
        )
        return if (redacted.length > maxLen) redacted.take(maxLen - 1) + "…" else redacted
    }
}
