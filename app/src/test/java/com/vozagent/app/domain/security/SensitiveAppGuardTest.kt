package com.vozagent.app.domain.security

import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.GlobalNavAction
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveAppGuardTest {

    private val guard = SensitiveAppGuard()

    @Test
    fun `blocks Colombian and global banking, wallet, and 2FA apps by default`() {
        val defaults = AgentSettings()
        val sensitivePackages = listOf(
            "com.todo1.mobile",
            "com.nequi.MobileApps",
            "com.davivienda.daviplataapp",
            "com.nu.production",
            "com.lulobank.app",
            "com.bbva.bbvacolombia",
            "com.bancodebogota.bancamovil",
            "com.mercadopago.wallet",
            "com.google.android.apps.walletnfcrel",
            "com.google.android.apps.authenticator2",
            "com.x8bit.bitwarden",
            "co.com.mi.banco.movil"
        )

        for (pkg in sensitivePackages) {
            val decision = guard.checkUiInteraction(pkg, defaults)
            assertTrue("Expected $pkg to be blocked", decision is GuardDecision.Blocked)
        }
    }

    @Test
    fun `allows regular everyday apps and avoids substring false positives like display or autoplay`() {
        val defaults = AgentSettings()
        val regularPackages = listOf(
            "com.whatsapp",
            "com.spotify.music",
            "com.google.android.youtube",
            "com.android.settings",
            "com.example.display.manager",
            "com.example.autoplay.video",
            "com.vozagent.app"
        )

        for (pkg in regularPackages) {
            val decision = guard.checkUiInteraction(pkg, defaults)
            assertTrue("Expected $pkg to be allowed", decision is GuardDecision.Allowed)
        }
    }

    @Test
    fun `allows safe escape navigation BACK and HOME in banking apps while blocking SCREENSHOT`() {
        val defaults = AgentSettings()
        val bankPkg = "com.nequi.MobileApps"

        assertTrue(guard.checkGlobalNavigation(GlobalNavAction.BACK, bankPkg, defaults) is GuardDecision.Allowed)
        assertTrue(guard.checkGlobalNavigation(GlobalNavAction.HOME, bankPkg, defaults) is GuardDecision.Allowed)
        assertTrue(guard.checkGlobalNavigation(GlobalNavAction.SCREENSHOT, bankPkg, defaults) is GuardDecision.Blocked)
    }

    @Test
    fun `enforces custom blocked packages even when financial shield is disabled`() {
        val settings = AgentSettings(
            financialShieldEnabled = false,
            customBlockedPackages = setOf("com.private.notes")
        )

        assertTrue(guard.checkUiInteraction("com.private.notes", settings) is GuardDecision.Blocked)
        assertTrue(guard.checkUiInteraction("com.nequi.MobileApps", settings) is GuardDecision.Allowed)
    }

    @Test
    fun `strict allowlist mode blocks every third-party app except explicitly authorized ones`() {
        val settings = AgentSettings(
            strictAllowlistMode = true,
            customAllowedPackages = setOf("com.spotify.music")
        )

        assertTrue(guard.checkUiInteraction("com.spotify.music", settings) is GuardDecision.Allowed)
        assertTrue(guard.checkUiInteraction("com.vozagent.app", settings) is GuardDecision.Allowed)
        assertTrue(guard.checkUiInteraction("com.whatsapp", settings) is GuardDecision.Blocked)
        assertTrue(guard.checkUiInteraction("com.nequi.MobileApps", settings) is GuardDecision.Blocked)
    }
}
