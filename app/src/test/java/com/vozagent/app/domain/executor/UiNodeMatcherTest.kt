package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.UiNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiNodeMatcherTest {

    @Test
    fun `prefers clickable matching button over non-clickable label with same text`() {
        val nodes = listOf(
            UiNodeInfo(id = "n_header", text = "Enviar", isClickable = false),
            UiNodeInfo(id = "n_button", text = "Enviar", isClickable = true)
        )

        val match = UiNodeMatcher.findBestMatch(nodes, "enviar")
        assertEquals("n_button", match?.node?.id)
    }

    @Test
    fun `matches contentDescription ignoring Spanish accents`() {
        val nodes = listOf(
            UiNodeInfo(id = "n_settings", contentDescription = "Configuración de cuenta", isClickable = true),
            UiNodeInfo(id = "n_close", contentDescription = "Cerrar", isClickable = true)
        )

        val match = UiNodeMatcher.findBestMatch(nodes, "configuracion")
        assertEquals("n_settings", match?.node?.id)
    }

    @Test
    fun `returns null when no node meets minimum similarity threshold`() {
        val nodes = listOf(
            UiNodeInfo(id = "n_1", text = "Aceptar", isClickable = true),
            UiNodeInfo(id = "n_2", text = "Cancelar", isClickable = true)
        )

        val match = UiNodeMatcher.findBestMatch(nodes, "reproducir musica")
        assertNull(match)
    }

    @Test
    fun `matches bilingual Send button when user says enviar and excludes editable search box`() {
        val sendNodes = listOf(
            UiNodeInfo(id = "n_send", contentDescription = "Send", isClickable = true)
        )
        assertEquals("n_send", UiNodeMatcher.findBestMatch(sendNodes, "enviar")?.node?.id)

        val chatNodes = listOf(
            UiNodeInfo(id = "n_search_input", text = "amor", isEditable = true, isClickable = true),
            UiNodeInfo(id = "n_chat_row", text = "Amor ❤️", isEditable = false, isClickable = true)
        )
        assertEquals(
            "n_chat_row",
            UiNodeMatcher.findBestMatch(chatNodes, "amor", excludeEditable = true)?.node?.id
        )
    }
}
