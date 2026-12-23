package com.vozagent.app.domain.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticBlackBoxTest {

    @Test
    fun `ring buffer keeps latest events up to maxEvents and formats clean report`() {
        var now = 1_700_000_000_000L
        val box = DiagnosticBlackBox(maxEvents = 3, clockMillis = { now++ })

        box.log(DiagnosticCategory.AUDIO, "Evento 1")
        box.log(DiagnosticCategory.SPEECH, "Evento 2", "source=MIC")
        box.log(DiagnosticCategory.WAKE_WORD, "Evento 3")
        box.log(DiagnosticCategory.NLU, "Evento 4", "conf=92%")

        val events = box.events.value
        assertEquals(3, events.size)
        assertEquals("Evento 2", events.first().message)
        assertEquals("Evento 4", events.last().message)

        val report = box.formatReport(listOf("Dispositivo: OPPO ColorOS"))
        assertTrue(report.contains("VozAgent Caja Negra Diagnóstica"))
        assertTrue(report.contains("Dispositivo: OPPO ColorOS"))
        assertTrue(report.contains("[NLU] Evento 4 | conf=92%"))
        assertFalse(report.contains("Evento 1"))
    }

    @Test
    fun `sanitizes numeric PIN-like codes and clears cleanly`() {
        val box = DiagnosticBlackBox(maxEvents = 10)
        box.log(DiagnosticCategory.SYSTEM, "Código ingresado 482910 en pantalla")

        val msg = box.events.value.single().message
        assertFalse(msg.contains("482910"))
        assertTrue(msg.contains("[NUM]"))

        box.clear()
        assertTrue(box.events.value.isEmpty())
    }
}
