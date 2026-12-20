package com.vozagent.app.domain.nlu

import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWordDetectorTest {

    private val detector = WakeWordDetector()

    @Test
    fun `detects exact wake word without trailing command`() {
        val result = detector.detect("Oye agente", "oye agente")
        assertEquals(WakeWordMatch.TriggeredOnly, result)
    }

    @Test
    fun `extracts inline command following wake word`() {
        val result = detector.detect("eh oye agente abre whatsapp", "oye agente")
        assertEquals(WakeWordMatch.TriggeredWithCommand("abre whatsapp"), result)
    }

    @Test
    fun `tolerates minor ASR phonetic typo in wake word`() {
        val result = detector.detect("oye ajente sube el volumen", "oye agente")
        assertEquals(WakeWordMatch.TriggeredWithCommand("sube el volumen"), result)
    }

    @Test
    fun `ignores unrelated speech`() {
        val result = detector.detect("buenos dias como estas", "oye agente")
        assertEquals(WakeWordMatch.NotMatched, result)
    }

    @Test
    fun `tolerates common Spanish ASR variations like oye gente and oye la gente while preserving commas`() {
        assertEquals(WakeWordMatch.TriggeredOnly, detector.detect("oye gente", "oye agente"))
        assertEquals(WakeWordMatch.TriggeredOnly, detector.detect("oye la gente", "oye agente"))
        assertEquals(
            WakeWordMatch.TriggeredWithCommand("abre WhatsApp, busca el chat amor"),
            detector.detect("Oye agente, abre WhatsApp, busca el chat amor", "oye agente")
        )
    }
}
