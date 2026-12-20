package com.vozagent.app.data.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoskJsonParserTest {

    @Test
    fun `parses partial result and strips unk tokens`() {
        assertEquals("oye agente", VoskJsonParser.parsePartial("""{"partial" : "[unk] oye agente"}"""))
        assertEquals("", VoskJsonParser.parsePartial("""{"partial" : "[unk]"}"""))
    }

    @Test
    fun `parses both direct text and N-best alternatives JSON formats`() {
        assertEquals(
            listOf("oye agente"),
            VoskJsonParser.parseFinalCandidates("""{"text" : "oye agente"}""")
        )

        val nBestJson = """
            {
              "alternatives" : [
                { "confidence" : 120.5, "text" : "abre guasa" },
                { "confidence" : 118.2, "text" : "abre whatsapp" }
              ]
            }
        """.trimIndent()
        assertEquals(
            listOf("abre whatsapp"),
            VoskJsonParser.parseFinalCandidates(nBestJson)
        )
    }

    @Test
    fun `builds constrained wake-word grammar including phonetic neighbors and unk`() {
        val grammar = VoskJsonParser.buildWakeWordGrammarJson("Oye Agente")
        assertTrue(grammar.contains("\"oye agente\""))
        assertTrue(grammar.contains("\"oye gente\""))
        assertTrue(grammar.contains("\"[unk]\""))
    }
}
