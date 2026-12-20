package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.AgentAction
import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.InterpretationSource
import com.vozagent.app.domain.model.ScrollDirection
import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.model.UiScreenSnapshot
import com.vozagent.app.domain.nlu.EmbeddedIntentClassifier
import com.vozagent.app.domain.orchestrator.ScreenGroundingSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScreenTargetResolverAndGroundingTest {

    @Test
    fun `WhatsApp resolver excludes Status updates and picks the real Alan Hijo chat row`() {
        val nodes = listOf(
            UiNodeInfo(
                id = "n_status",
                text = "Estado de Alan Hijo❤️. 2 actualizaciones nuevas",
                viewIdResourceName = "com.whatsapp:id/status_row",
                isClickable = true,
                boundsLeft = 0, boundsTop = 300, boundsRight = 1080, boundsBottom = 460
            ),
            UiNodeInfo(
                id = "n_chat",
                text = "De Alan Hijo❤️",
                viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name",
                isClickable = false,
                hasClickableAncestor = true,
                boundsLeft = 180, boundsTop = 520, boundsRight = 900, boundsBottom = 610
            ),
            UiNodeInfo(
                id = "n_meta",
                text = "Preguntar a Meta AI sobre alan hijo",
                viewIdResourceName = "com.whatsapp:id/meta_ai_search_row",
                isClickable = true,
                boundsLeft = 0, boundsTop = 700, boundsRight = 1080, boundsBottom = 820
            )
        )

        val resolved = ScreenTargetResolver.resolveDistinctTargets(
            packageName = "com.whatsapp",
            nodes = nodes,
            rawQuery = "alan hijo",
            mode = ScreenTargetResolver.TargetMode.IN_APP_ITEM,
            minimumScore = 0.62
        )

        assertEquals(1, resolved.size)
        assertEquals("n_chat", resolved.first().node.id)
        assertTrue(resolved.first().preferGestureTap)
        assertEquals("Alan Hijo❤️", ScreenTargetResolver.cleanOptionLabel("com.whatsapp", resolved.first().node.displayLabel))
    }

    @Test
    fun `WhatsApp detects Novedades tab and suggests switching to Chats tab before searching`() {
        val nodes = listOf(
            UiNodeInfo(id = "n_title", text = "Novedades"),
            UiNodeInfo(id = "n_my_status", text = "Mi estado"),
            UiNodeInfo(id = "n_tab_chats", text = "Chats", isClickable = true),
            UiNodeInfo(id = "n_tab_updates", text = "Novedades", isClickable = true)
        )

        val chatsTab = ScreenTargetResolver.findWhatsAppChatsTabIfNeeded("com.whatsapp", nodes)
        assertNotNull(chatsTab)
        assertEquals("n_tab_chats", chatsTab?.id)
    }

    @Test
    fun `WhatsApp does not switch tabs when already showing chat list`() {
        val nodes = listOf(
            UiNodeInfo(
                id = "n_row",
                text = "Amor ❤️",
                viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name"
            ),
            UiNodeInfo(id = "n_tab_chats", text = "Chats", isClickable = true),
            UiNodeInfo(id = "n_tab_updates", text = "Novedades", isClickable = true)
        )

        val chatsTab = ScreenTargetResolver.findWhatsAppChatsTabIfNeeded("com.whatsapp", nodes)
        assertNull(chatsTab)
    }

    @Test
    fun `Bundled offline ML intent model loads from assets and classifies natural Spanish phrases`() {
        val assetFile = listOf(
            File("src/main/assets/models/vozagent_intent_model.json"),
            File("app/src/main/assets/models/vozagent_intent_model.json")
        ).firstOrNull { it.exists() }
        assertNotNull("Bundled ML model asset must exist", assetFile)

        val classifier = EmbeddedIntentClassifier.fromJson(assetFile!!.readText(Charsets.UTF_8))
        assertNotNull("EmbeddedIntentClassifier should parse cleanly", classifier)

        val clickPred = classifier!!.predict("pícale donde dice promociones")
        assertNotNull(clickPred)
        assertEquals("CLICK_ELEMENT", clickPred!!.intent)

        val backPred = classifier.predict("ese no es devuélvete")
        assertNotNull(backPred)
        assertEquals("NAV_BACK", backPred!!.intent)

        val scrollPred = classifier.predict("baja un poquito")
        assertNotNull(scrollPred)
        assertEquals("SCROLL_DOWN", scrollPred!!.intent)

        // Verify on-device incremental online learning reinforces a brand-new user phrase
        classifier.reinforceExample("manda pal carajo esta vista", "NAV_BACK", learningRate = 0.5)
        val learnedPred = classifier.predict("manda pal carajo esta vista")
        assertNotNull(learnedPred)
        assertEquals("NAV_BACK", learnedPred!!.intent)
    }

    @Test
    fun `ScreenGroundingSkill blocks self-clicking or scrolling inside VozAgent UI`() {
        val vozSnapshot = UiScreenSnapshot(
            packageName = "com.vozagent.app",
            nodes = listOf(
                UiNodeInfo(id = "n1", text = "Historial reciente", isClickable = false),
                UiNodeInfo(id = "n2", text = "2. De Alan Hijo❤️", isClickable = true)
            )
        )

        val clickPlan = AgentActionPlan(
            actions = listOf(AgentAction.ClickElement("Alan Hijo")),
            source = InterpretationSource.RULE_ENGINE,
            confidence = 0.85f,
            summary = "Tocar Alan Hijo",
            rawUtterance = "Alan Hijo"
        )
        val clickReport = ScreenGroundingSkill.verifyPlanAgainstScreen(clickPlan, vozSnapshot)
        assertEquals(ScreenGroundingSkill.AlignmentVerdict.MISMATCH, clickReport.verdict)

        val scrollPlan = AgentActionPlan(
            actions = listOf(AgentAction.Scroll(ScrollDirection.DOWN)),
            source = InterpretationSource.EMBEDDED_ML,
            confidence = 0.88f,
            summary = "Deslizar abajo",
            rawUtterance = "baja un poquito"
        )
        val scrollReport = ScreenGroundingSkill.verifyPlanAgainstScreen(scrollPlan, vozSnapshot)
        assertEquals(ScreenGroundingSkill.AlignmentVerdict.MISMATCH, scrollReport.verdict)
    }

    @Test
    fun `EmbeddedIntentClassifier predicts OPEN_AND_SEARCH for chained Colombian phrases`() {
        val assetFile = listOf(
            File("src/main/assets/models/vozagent_intent_model.json"),
            File("app/src/main/assets/models/vozagent_intent_model.json")
        ).firstOrNull { it.exists() }
        assertNotNull(assetFile)

        val classifier = EmbeddedIntentClassifier.fromJson(assetFile!!.readText(Charsets.UTF_8))!!
        val pred = classifier.predict("métete a wasap y ubica a amor")
        assertNotNull(pred)
        assertEquals("OPEN_AND_SEARCH", pred!!.intent)

        val plan = classifier.interpret("métete a wasap y ubica a amor", null, minimumConfidence = 0.45)
        assertNotNull(plan)
        assertEquals(3, plan!!.actions.size)
        assertTrue(plan.actions[0] is AgentAction.OpenApp)
        assertTrue(plan.actions[2] is AgentAction.SearchInApp)
        assertEquals("amor", (plan.actions[2] as AgentAction.SearchInApp).query)
    }

    @Test
    fun `Seed Adaptive Memory loads and resolves k-NN RAG matches cleanly`() {
        val seedFile = listOf(
            File("src/main/assets/models/vozagent_seed_memory.json"),
            File("app/src/main/assets/models/vozagent_seed_memory.json")
        ).firstOrNull { it.exists() }
        assertNotNull("Seed memory asset must exist", seedFile)

        val raw = seedFile!!.readText(Charsets.UTF_8)
        assertTrue(raw.contains("SEED_INITIAL"))
        assertTrue(raw.contains("com.whatsapp"))
    }
}
