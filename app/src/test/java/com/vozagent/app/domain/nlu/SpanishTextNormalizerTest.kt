package com.vozagent.app.domain.nlu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpanishTextNormalizerTest {

    @Test
    fun `normalize removes diacritics and punctuation while preserving enie`() {
        assertEquals(
            "mañana abre configuracion",
            SpanishTextNormalizer.normalize("  ¡Mañana, abre Configuración! ")
        )
    }

    @Test
    fun `parseSpanishNumber handles digits simple words and compound numbers`() {
        assertEquals(7, SpanishTextNormalizer.parseSpanishNumber("siete"))
        assertEquals(30, SpanishTextNormalizer.parseSpanishNumber("media"))
        assertEquals(15, SpanishTextNormalizer.parseSpanishNumber("cuarto"))
        assertEquals(35, SpanishTextNormalizer.parseSpanishNumber("treinta y cinco"))
        assertEquals(42, SpanishTextNormalizer.parseSpanishNumber("42"))
    }

    @Test
    fun `similarity scores close Spanish words high and unrelated words low`() {
        assertTrue(SpanishTextNormalizer.similarity("agente", "ajente") >= 0.8)
        assertTrue(SpanishTextNormalizer.similarity("whatsapp", "linterna") < 0.3)
    }
}
