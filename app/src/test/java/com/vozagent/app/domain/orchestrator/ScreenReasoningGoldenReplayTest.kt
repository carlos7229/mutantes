package com.vozagent.app.domain.orchestrator

import com.vozagent.app.domain.executor.ScreenTargetResolver
import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden Replay tests derived directly from real device screenshots (ColorOS / WhatsApp / SystemUI).
 */
class ScreenReasoningGoldenReplayTest {

    @Test
    fun `answers tengo chats nuevos with real unread WhatsApp chats ignoring Meta AI and toolbar chrome`() {
        val snapshot = UiScreenSnapshot(
            packageName = "com.whatsapp",
            nodes = listOf(
                UiNodeInfo(id = "n0", text = "WhatsApp", boundsLeft = 0, boundsTop = 80, boundsRight = 350, boundsBottom = 160),
                UiNodeInfo(id = "n1", text = "Envía mensajes a tu asistente.", boundsLeft = 40, boundsTop = 180, boundsRight = 980, boundsBottom = 260),
                UiNodeInfo(id = "n2", contentDescription = "Nuevo chat", isClickable = true, boundsLeft = 880, boundsTop = 1900, boundsBottom = 2050, boundsRight = 1040),
                // Row 1: Amor 👑👑 with 3 unread
                UiNodeInfo(
                    id = "n3",
                    text = "Amor 👑👑",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                    boundsLeft = 180, boundsTop = 340, boundsRight = 820, boundsBottom = 410
                ),
                UiNodeInfo(
                    id = "n4",
                    text = "3",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_message_count",
                    boundsLeft = 940, boundsTop = 350, boundsRight = 1020, boundsBottom = 410
                ),
                // Row 2: Alan Hijo with 1 unread
                UiNodeInfo(
                    id = "n5",
                    text = "Alan Hijo❤️",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                    boundsLeft = 180, boundsTop = 500, boundsRight = 820, boundsBottom = 570
                ),
                UiNodeInfo(
                    id = "n6",
                    text = "1",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_message_count",
                    boundsLeft = 940, boundsTop = 510, boundsRight = 1020, boundsBottom = 570
                )
            )
        )

        val plan = ScreenReasoningEngine.tryReasonAboutScreen("tengo chats nuevos en esta aplicación", snapshot)
        assertNotNull("Expected reasoned answer for unread chats question", plan)

        val ask = plan!!.actions.single() as AgentAction.AskUser
        assertTrue(ask.question.contains("Amor 👑👑"))
        assertTrue(ask.question.contains("3 nuevos"))
        assertTrue(ask.question.contains("Alan Hijo❤️"))
        assertFalse(ask.question.contains("Envía mensajes a tu asistente"))
        assertTrue(ask.quickReplies.any { it.contains("Amor 👑👑") })
    }

    @Test
    fun `answers tengo chats nuevos honestly when zero unread badges are visible`() {
        val snapshot = UiScreenSnapshot(
            packageName = "com.whatsapp",
            nodes = listOf(
                UiNodeInfo(id = "n0", text = "WhatsApp", boundsLeft = 0, boundsTop = 80, boundsRight = 350, boundsBottom = 160),
                UiNodeInfo(
                    id = "n1",
                    text = "Amor 👑👑",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                    boundsLeft = 180, boundsTop = 340, boundsRight = 820, boundsBottom = 410
                ),
                UiNodeInfo(
                    id = "n2",
                    text = "Mamá",
                    viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                    boundsLeft = 180, boundsTop = 500, boundsRight = 820, boundsBottom = 570
                )
            )
        )

        val plan = ScreenReasoningEngine.tryReasonAboutScreen("tengo chats nuevos en esta aplicación", snapshot)
        assertNotNull(plan)
        val ask = plan!!.actions.single() as AgentAction.AskUser
        assertTrue(ask.question.contains("no veo ningún mensaje nuevo sin leer"))
        assertTrue(ask.question.contains("Amor 👑👑"))
    }

    @Test
    fun `excludes VozAgent own notification text Ejecutando Buscar y abrir amor from target resolver`() {
        val nodes = listOf(
            UiNodeInfo(
                id = "n_real",
                text = "Amor 👑👑",
                viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                isClickable = true,
                boundsLeft = 100, boundsTop = 350, boundsRight = 900, boundsBottom = 440
            ),
            UiNodeInfo(
                id = "n_notif",
                text = "Ejecutando: Buscar y abrir \"amor\"",
                viewIdResourceName = "android:id/text",
                isClickable = true,
                boundsLeft = 100, boundsTop = 750, boundsRight = 900, boundsBottom = 840
            )
        )

        val resolved = ScreenTargetResolver.resolveDistinctTargets(
            packageName = "com.whatsapp",
            nodes = nodes,
            rawQuery = "amor",
            mode = ScreenTargetResolver.TargetMode.IN_APP_ITEM,
            minimumScore = 0.62
        )

        assertEquals(1, resolved.size)
        assertEquals("n_real", resolved.first().node.id)
    }

    @Test
    fun `reads latest messages when user asks inside an open chat`() {
        val snapshot = UiScreenSnapshot(
            packageName = "com.whatsapp",
            nodes = listOf(
                UiNodeInfo(id = "m1", text = "Hola amor, ya saliste?", boundsLeft = 60, boundsTop = 1200, boundsRight = 700, boundsBottom = 1290),
                UiNodeInfo(id = "m2", text = "Te espero en la casa", boundsLeft = 60, boundsTop = 1320, boundsRight = 700, boundsBottom = 1410),
                UiNodeInfo(id = "c1", text = "Mensaje", viewIdResourceName = "com.whatsapp:id/entry", isEditable = true, boundsLeft = 100, boundsTop = 1900, boundsRight = 850, boundsBottom = 2020)
            )
        )

        val plan = ScreenReasoningEngine.tryReasonAboutScreen("qué dice el último mensaje", snapshot)
        assertNotNull(plan)
        val ask = plan!!.actions.single() as AgentAction.AskUser
        assertTrue(ask.question.contains("Te espero en la casa"))
    }

    @Test
    fun `clarification never proposes searching a full conversational statement in WhatsApp`() {
        val snapshot = UiScreenSnapshot(
            packageName = "com.whatsapp",
            nodes = listOf(
                UiNodeInfo(id = "n1", text = "Amor 👑👑", viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name")
            )
        )
        val ctx = ScreenContextAnalyzer.analyze(snapshot)
        val clarification = ScreenContextAnalyzer.buildCriticalClarification(
            "se estabilizó y no tengo chats nuevos",
            ctx
        )
        assertFalse(clarification.prompt.contains("busque «se estabilizó"))
    }
}
