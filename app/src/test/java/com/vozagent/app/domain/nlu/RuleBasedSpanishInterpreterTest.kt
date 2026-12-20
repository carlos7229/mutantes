package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.GlobalNavAction
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.VolumeDirection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RuleBasedSpanishInterpreterTest {

    private val interpreter = RuleBasedSpanishInterpreter()

    @Test
    fun `interprets global navigation commands`() = runTest {
        val back = interpreter.interpret("volver")
        assertEquals(listOf(AgentAction.GlobalNavigation(GlobalNavAction.BACK)), back?.actions)
        assertEquals(InterpretationSource.RULE_ENGINE, back?.source)

        val shot = interpreter.interpret("toma una captura")
        assertEquals(listOf(AgentAction.GlobalNavigation(GlobalNavAction.SCREENSHOT)), shot?.actions)
    }

    @Test
    fun `interprets UI tap stripping Spanish articles and long press`() = runTest {
        val click = interpreter.interpret("Toca el botón Enviar")
        assertEquals(listOf(AgentAction.ClickElement("enviar", longClick = false)), click?.actions)

        val longClick = interpreter.interpret("mantén presionado mensaje")
        assertEquals(listOf(AgentAction.ClickElement("mensaje", longClick = true)), longClick?.actions)
    }

    @Test
    fun `interprets text dictation preserving original capitalization`() = runTest {
        val type = interpreter.interpret("escribe Hola Carlos desde VozAgent")
        assertEquals(
            listOf(AgentAction.TypeText("Hola Carlos desde VozAgent", submit = false)),
            type?.actions
        )

        val typeAndSend = interpreter.interpret("escribe y envía Ya voy en camino")
        assertEquals(
            listOf(AgentAction.TypeText("Ya voy en camino", submit = true)),
            typeAndSend?.actions
        )
    }

    @Test
    fun `interprets Spanish alarms and timers with spoken numbers`() = runTest {
        val alarm = interpreter.interpret("pon una alarma a las siete y media de la tarde")
        assertNotNull(alarm)
        assertEquals(listOf(AgentAction.SetAlarm(hour = 19, minute = 30, label = null)), alarm?.actions)

        val timer = interpreter.interpret("temporizador de cinco minutos")
        assertEquals(listOf(AgentAction.SetTimer(seconds = 300, label = null)), timer?.actions)
    }

    @Test
    fun `interprets app launch, scroll, volume, and flashlight`() = runTest {
        assertEquals(
            listOf(AgentAction.OpenApp("whatsapp")),
            interpreter.interpret("abre la app WhatsApp")?.actions
        )
        assertEquals(
            listOf(AgentAction.Scroll(ScrollDirection.DOWN)),
            interpreter.interpret("desliza hacia abajo")?.actions
        )
        assertEquals(
            listOf(AgentAction.AdjustVolume(VolumeDirection.UP)),
            interpreter.interpret("sube el volumen")?.actions
        )
        assertEquals(
            listOf(AgentAction.ToggleFlashlight(true)),
            interpreter.interpret("enciende la linterna")?.actions
        )
    }

    @Test
    fun `returns null for complex natural language intended for LLM fallback`() = runTest {
        val result = interpreter.interpret("resuélveme el mensaje que me mandó mamá y dile que llego luego")
        assertNull(result)
    }

    @Test
    fun `chains multi-step WhatsApp chat workflow in a single Spanish utterance`() = runTest {
        val plan = interpreter.interpret(
            "abre WhatsApp, cuando esto pase busca el chat amor, después dicta hola cómo estás y dale enviar"
        )
        assertNotNull(plan)
        val actions = plan!!.actions
        assertEquals(AgentAction.OpenApp("whatsapp"), actions[0])
        assertEquals(true, actions[1] is AgentAction.WaitForUi)
        assertEquals(AgentAction.SearchInApp("amor", openMatch = true), actions[2])
        assertEquals(true, actions[3] is AgentAction.WaitForUi)
        assertEquals(AgentAction.TypeText("hola cómo estás", submit = false), actions[4])
        assertEquals(AgentAction.ClickElement("enviar", longClick = false), actions[5])
    }

    @Test
    fun `corrects Vosk phonetic slips for app names and supports end-session commands`() = runTest {
        val plan = interpreter.interpret("abre guasa y busca el chat amor")
        assertNotNull(plan)
        assertEquals(AgentAction.OpenApp("whatsapp"), plan!!.actions[0])
        assertEquals(AgentAction.SearchInApp("amor", openMatch = true), plan.actions[2])

        assertEquals(
            listOf(AgentAction.EndConversationSession),
            interpreter.interpret("listo")?.actions
        )
        assertEquals(
            listOf(AgentAction.ClickElement("enviar", longClick = false)),
            interpreter.interpret("dale enviar")?.actions
        )
    }

    @Test
    fun `parses all real-device WhatsApp phrasing variations including commas and 'que inicia con'`() = runTest {
        val realUtterances = listOf(
            "abre WhatsApp luego abre el chat que inicia con amor después escribe hola y cuando esto pase envía el mensaje",
            "abre WhatsApp después busca un chat que inicia con Amor luego escribe hola y después envía el mensaje",
            "abre WhatsApp después busca el chat amor luego escribe hola y cuando esto pase envíalo",
            "abre WhatsApp, busca el chat amor, escribe hola y envialo"
        )

        for (utterance in realUtterances) {
            val plan = interpreter.interpret(utterance)
            assertNotNull("Expected plan for: $utterance", plan)
            val actions = plan!!.actions
            assertEquals("Wrong OpenApp for: $utterance", AgentAction.OpenApp("whatsapp"), actions[0])
            assertEquals("Wrong SearchInApp for: $utterance", AgentAction.SearchInApp("amor", openMatch = true), actions[2])
            assertEquals("Wrong TypeText for: $utterance", AgentAction.TypeText("hola", submit = false), actions[4])
            assertEquals("Wrong Send click for: $utterance", AgentAction.ClickElement("enviar", longClick = false), actions[5])
        }
    }

    @Test
    fun `decomposes busca el chat X en APP and strips leading conversational fillers`() = runTest {
        val searchInAppPlan = interpreter.interpret("busca el chat amor en whatsapp")
        assertNotNull(searchInAppPlan)
        val actions = searchInAppPlan!!.actions
        assertEquals(3, actions.size)
        assertEquals(AgentAction.OpenApp("whatsapp"), actions[0])
        assertEquals(true, actions[1] is AgentAction.WaitForUi)
        assertEquals(AgentAction.SearchInApp("amor", openMatch = true), actions[2])

        val withFiller = interpreter.interpret("hola abre el chat amor")
        assertNotNull(withFiller)
        assertEquals(listOf(AgentAction.SearchInApp("amor", openMatch = true)), withFiller!!.actions)

        val shortChat = interpreter.interpret("al chat amor")
        assertNotNull(shortChat)
        assertEquals(listOf(AgentAction.SearchInApp("amor", openMatch = true)), shortChat!!.actions)
    }

    @Test
    fun `interprets natural Google search, YouTube search, and direct Spanish messaging`() = runTest {
        val google = interpreter.interpret("entonces google y busca noticias de mañana")
        assertNotNull(google)
        assertEquals(listOf(AgentAction.WebSearch("noticias de mañana")), google!!.actions)

        val youtube = interpreter.interpret("youtube y busca salsa romantica")
        assertNotNull(youtube)
        assertEquals(AgentAction.OpenApp("youtube"), youtube!!.actions[0])
        assertEquals(AgentAction.SearchInApp("salsa romantica", openMatch = true), youtube.actions[2])

        val msg = interpreter.interpret("envíale un mensaje a amor diciendo ya voy llegando")
        assertNotNull(msg)
        assertEquals(AgentAction.OpenApp("whatsapp"), msg!!.actions[0])
        assertEquals(AgentAction.SearchInApp("amor", openMatch = true), msg.actions[2])
        assertEquals(AgentAction.TypeText("ya voy llegando", submit = true), msg.actions[4])
    }
}
