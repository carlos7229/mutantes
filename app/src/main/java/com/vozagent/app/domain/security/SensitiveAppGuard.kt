package com.vozagent.app.domain.security

import com.vozagent.app.domain.model.AgentSettings
import com.vozagent.app.domain.model.GlobalNavAction

sealed interface GuardDecision {
    data object Allowed : GuardDecision
    data class Blocked(val packageName: String, val spokenReason: String) : GuardDecision
}

/**
 * Pure-Kotlin privacy & financial security guard evaluated before VozAgent inspects screen content,
 * taps elements, types text, scrolls, or captures screenshots.
 */
class SensitiveAppGuard {

    /**
     * Evaluates whether VozAgent may inspect or interact with the active foreground package.
     */
    fun checkUiInteraction(
        packageName: String?,
        settings: AgentSettings
    ): GuardDecision {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isBlank()) return GuardDecision.Allowed

        // Always allow interacting with VozAgent itself for diagnostics/testing
        if (pkg == SELF_PACKAGE || pkg == "$SELF_PACKAGE.debug") {
            return GuardDecision.Allowed
        }

        // Strict Allowlist Mode: block everything except user-authorized packages
        if (settings.strictAllowlistMode) {
            val normalizedAllowed = settings.customAllowedPackages.map { it.trim().lowercase() }.toSet()
            return if (pkg in normalizedAllowed) {
                GuardDecision.Allowed
            } else {
                GuardDecision.Blocked(
                    packageName = pkg,
                    spokenReason = "Modo estricto activo: esta aplicación no está en tu lista de apps autorizadas."
                )
            }
        }

        // User-defined custom blocked apps always take precedence
        val normalizedBlocked = settings.customBlockedPackages.map { it.trim().lowercase() }.toSet()
        if (pkg in normalizedBlocked) {
            return GuardDecision.Blocked(
                packageName = pkg,
                spokenReason = "Protección activa: bloqueaste el acceso de VozAgent en esta aplicación."
            )
        }

        if (!settings.financialShieldEnabled) {
            return GuardDecision.Allowed
        }

        if (isSensitiveFinancialOrSecurityPackage(pkg)) {
            return GuardDecision.Blocked(
                packageName = pkg,
                spokenReason = "Escudo financiero activo: VozAgent no interactúa con aplicaciones bancarias, de pagos o contraseñas."
            )
        }

        return GuardDecision.Allowed
    }

    /**
     * Evaluates global Android navigation commands when a protected app is on screen.
     * Safe escape actions (BACK, HOME, RECENTS) remain allowed so the user can leave the app by voice,
     * while SCREENSHOT is blocked to protect sensitive financial screens.
     */
    fun checkGlobalNavigation(
        action: GlobalNavAction,
        packageName: String?,
        settings: AgentSettings
    ): GuardDecision {
        if (action == GlobalNavAction.BACK ||
            action == GlobalNavAction.HOME ||
            action == GlobalNavAction.RECENTS
        ) {
            return GuardDecision.Allowed
        }
        return checkUiInteraction(packageName, settings)
    }

    fun isSensitiveFinancialOrSecurityPackage(rawPackageName: String): Boolean {
        val pkg = rawPackageName.trim().lowercase()
        if (pkg.isBlank()) return false

        if (pkg in KNOWN_SENSITIVE_PACKAGES) return true
        if (KNOWN_SENSITIVE_PREFIXES.any { pkg.startsWith(it) }) return true

        // Segment-level token matching avoids false positives like "display" or "autoplay"
        val segments = pkg.split('.', '_', '-').filter { it.isNotBlank() }
        return segments.any { segment -> segment in SENSITIVE_PACKAGE_TOKENS }
    }

    companion object {
        const val SELF_PACKAGE = "com.vozagent.app"

        /**
         * Curated package prefixes for Colombian, LATAM, and global banks, wallets,
         * payment processors, 2FA authenticators, and password managers.
         */
        private val KNOWN_SENSITIVE_PREFIXES = listOf(
            // Colombia & LATAM banks & wallets
            "com.todo1.",              // Bancolombia App Personas / Empresas
            "com.bancolombia.",
            "com.nequi.",
            "com.davivienda.",
            "com.daviplata.",
            "com.nu.production",       // Nubank / Nu Colombia
            "com.nubank.",
            "com.lulobank.",
            "com.bbva.",
            "com.bancodebogota.",
            "com.bancodeoccidente.",
            "com.bancopopular.",
            "com.avvillas.",
            "com.scotiabank.",
            "com.colpatria.",
            "com.itau.",
            "com.bancofalabella.",
            "com.bancocajasocial.",
            "com.bancoagrario.",
            "com.movii.",
            "com.dale.",
            "co.bold.",
            "com.mercadopago.",
            "com.uala.",
            "ar.com.bancar.uala",
            "com.rappipay.",
            "com.rappibank.",
            "co.com.tuya.",
            // Global wallets, payments & crypto
            "com.google.android.apps.walletnfcrel",
            "com.google.android.apps.nbu.paisa",
            "com.samsung.android.spay",
            "com.paypal.",
            "com.transferwise.",
            "com.revolut.",
            "com.binance.",
            "com.coinbase.",
            "com.wallet.crypto.trustapp",
            "io.metamask",
            // 2FA Authenticators & Password Managers
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.authy.",
            "com.onepassword.",
            "com.agilebits.onepassword",
            "com.x8bit.bitwarden",
            "com.kunzisoft.keepass",
            "keepass2android.",
            "com.dashlane",
            "com.lastpass.",
            "proton.android.pass"
        )

        private val KNOWN_SENSITIVE_PACKAGES = setOf(
            "com.todo1.mobile",
            "com.nequi.MobileApps",
            "com.nequi.mobileapps",
            "com.davivienda.daviviendaapp",
            "com.davivienda.daviplataapp",
            "com.nu.production",
            "com.google.android.apps.walletnfcrel",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.authy.authy",
            "com.x8bit.bitwarden"
        )

        private val SENSITIVE_PACKAGE_TOKENS = setOf(
            "bank", "banco", "banca", "banking", "bancaria", "bancario",
            "wallet", "billetera", "fintech", "finanzas", "finance",
            "pagos", "pago", "payments", "payment", "pay", "pse",
            "nequi", "daviplata", "davivienda", "bancolombia", "lulobank",
            "colpatria", "scotiabank", "bbva", "mercadopago", "paypal", "movii",
            "authenticator", "totp", "2fa", "bitwarden", "keepass", "1password", "lastpass", "dashlane",
            "binance", "coinbase", "metamask", "crypto"
        )
    }
}
