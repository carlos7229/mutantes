package com.vozagent.app.domain.executor

import com.vozagent.app.domain.model.UiNodeInfo
import com.vozagent.app.domain.nlu.SpanishTextNormalizer
import kotlin.math.abs

/**
 * Pure-Kotlin universal screen target resolver for any Android app.
 *
 * Solves two chronic Android Accessibility issues:
 * 1. App-specific false positives — e.g. in WhatsApp, searching for a chat used to match
 *    "Estado de Alan Hijo. 2 actualizaciones nuevas", "Novedades", "Canales", or "Meta AI".
 * 2. Universal row deduplication & touch targeting — groups child/parent nodes into visual
 *    rows using screen bounds, prioritizes clickable content rows over tab/status chrome,
 *    and computes clean touch-ready candidates for gesture fallback.
 */
object ScreenTargetResolver {

    enum class TargetMode {
        /** Searching for a chat, contact, or content item inside an app (excludes statuses/tabs). */
        IN_APP_ITEM,
        /** Direct element tap ("toca enviar", "pulsa chats", "abre configuración"). */
        GENERAL_ELEMENT
    }

    data class ResolvedTarget(
        val node: UiNodeInfo,
        val score: Double,
        val centerY: Int,
        val preferGestureTap: Boolean,
        val reason: String
    )

    private data class AppTargetProfile(
        val packagePrefixes: List<String>,
        val preferredRowIdHints: List<String>,
        val excludedIdHints: List<String>,
        val excludedLabelPatterns: List<String>,
        val preferGestureForRows: Boolean
    )

    private val WHATSAPP_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("com.whatsapp"),
        preferredRowIdHints = listOf(
            "conversations_row_contact_name",
            "contact_row_container",
            "conversations_row",
            "contactpicker_row_name",
            "search_result",
            "chat_row"
        ),
        excludedIdHints = listOf(
            "status_",
            "updates_",
            "newsletter_",
            "channel_",
            "meta_ai",
            "ai_search",
            "tab_",
            "navigation_bar"
        ),
        excludedLabelPatterns = listOf(
            "estado de ",
            "actualizaciones nuevas",
            "actualizacion nueva",
            "actualizaciones de estado",
            "novedades",
            "preguntar a meta ai",
            "meta ai",
            "canales",
            "ver estado",
            "silenciar estado",
            "mi estado"
        ),
        preferGestureForRows = true
    )

    private val TELEGRAM_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("org.telegram.messenger", "org.thunderdog.challegram"),
        preferredRowIdHints = listOf("chat", "dialog", "user", "row", "title"),
        excludedIdHints = listOf("story", "stories", "tab_"),
        excludedLabelPatterns = listOf("historia de ", "historias", "story "),
        preferGestureForRows = true
    )

    private val INSTAGRAM_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("com.instagram.android"),
        preferredRowIdHints = listOf("row_inbox", "row_search_user", "row_thread", "direct_inbox"),
        excludedIdHints = listOf("reel", "story", "stories_tray", "tab_bar"),
        excludedLabelPatterns = listOf("historia de ", "tu historia", "reels"),
        preferGestureForRows = true
    )

    private val MESSENGER_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("com.facebook.orca"),
        preferredRowIdHints = listOf("thread", "inbox", "contact", "row"),
        excludedIdHints = listOf("story", "stories", "montage", "tab_"),
        excludedLabelPatterns = listOf("historia de ", "tu historia", "meta ai"),
        preferGestureForRows = true
    )

    private val YOUTUBE_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("com.google.android.youtube"),
        preferredRowIdHints = listOf("title", "video_info", "channel_name", "results"),
        excludedIdHints = listOf("pivot_bar", "tab_", "bottom_bar"),
        excludedLabelPatterns = listOf("anuncio", "patrocinado"),
        preferGestureForRows = true
    )

    private val CONTACTS_PROFILE = AppTargetProfile(
        packagePrefixes = listOf("com.google.android.contacts", "com.android.contacts", "com.oplus.contacts"),
        preferredRowIdHints = listOf("cliv_name_textview", "contact_list_item", "display_name", "name"),
        excludedIdHints = listOf("bottom_navigation", "tab_"),
        excludedLabelPatterns = emptyList(),
        preferGestureForRows = false
    )

    private val PROFILES = listOf(
        WHATSAPP_PROFILE,
        TELEGRAM_PROFILE,
        INSTAGRAM_PROFILE,
        MESSENGER_PROFILE,
        YOUTUBE_PROFILE,
        CONTACTS_PROFILE
    )

    private val GENERIC_EXCLUDED_ID_HINTS = listOf(
        "bottom_navigation",
        "navigation_bar_item",
        "tab_layout",
        "status_bar"
    )

    private val GENERIC_SECTION_HEADERS = setOf(
        "chats", "mensajes", "estados", "novedades", "canales", "contactos",
        "otros contactos", "mensajes encontrados", "resultados", "recientes",
        "sugerencias", "preguntar a meta ai"
    )

    /**
     * Resolves distinct visual row targets matching [rawQuery] on the given screen.
     * Results are ordered top-to-bottom on screen when bounds are available, or by score otherwise.
     */
    fun resolveDistinctTargets(
        packageName: String?,
        nodes: List<UiNodeInfo>,
        rawQuery: String,
        mode: TargetMode = TargetMode.IN_APP_ITEM,
        minimumScore: Double = 0.62,
        rowBandPx: Int = 72,
        maxResults: Int = 4
    ): List<ResolvedTarget> {
        val normQuery = SpanishTextNormalizer.normalize(rawQuery)
        if (normQuery.isBlank() || nodes.isEmpty()) return emptyList()

        val profile = findProfile(packageName)
        val queryMentionsStatus = normQuery.contains("estado") ||
            normQuery.contains("novedad") ||
            normQuery.contains("historia")

        // Detect Y coordinate of any "Estados" / "Novedades" / "Mensajes" section header
        // so in WhatsApp/messaging search results we prefer rows under "Chats" over lower sections.
        val excludedSectionTopY = if (mode == TargetMode.IN_APP_ITEM && !queryMentionsStatus) {
            detectExcludedSectionBoundaryY(nodes)
        } else {
            null
        }

        val scored = mutableListOf<ResolvedTarget>()

        for (node in nodes) {
            if (node.isEditable) continue

            val rawLabel = node.displayLabel.trim()
            if (rawLabel.isBlank()) continue
            if (mode == TargetMode.IN_APP_ITEM && rawLabel.length > 64) continue

            val normLabel = SpanishTextNormalizer.normalize(rawLabel)
            if (normLabel.isBlank()) continue

            // Skip generic section titles when searching for a specific item
            if (mode == TargetMode.IN_APP_ITEM &&
                normLabel in GENERIC_SECTION_HEADERS &&
                normLabel != normQuery
            ) {
                continue
            }

            val viewId = node.viewIdResourceName?.lowercase().orEmpty()

            // Filter excluded statuses/updates/Meta AI/stories unless explicitly requested
            if (mode == TargetMode.IN_APP_ITEM && !queryMentionsStatus) {
                if (isExcludedByProfile(normLabel, viewId, profile)) continue
            }

            // Base textual/emoji match score from UiNodeMatcher
            val baseMatches = UiNodeMatcher.findMatches(
                nodes = listOf(node),
                rawQuery = rawQuery,
                minimumScore = (minimumScore - 0.12).coerceAtLeast(0.45),
                excludeEditable = true,
                maxResults = 1
            )
            val baseScore = baseMatches.firstOrNull()?.score ?: continue

            var adjustedScore = baseScore
            val reasons = mutableListOf<String>()

            // Boost preferred row IDs (e.g. WhatsApp conversations_row_contact_name)
            if (profile != null && profile.preferredRowIdHints.any { viewId.contains(it) }) {
                adjustedScore += 0.14
                reasons.add("preferred_row_id")
            }

            // Boost directly clickable or inside a clickable row ancestor
            if (node.isClickable || node.hasClickableAncestor) {
                adjustedScore += 0.05
                reasons.add("clickable_row")
            }

            // Penalize bottom navigation / tab chrome in IN_APP_ITEM mode
            if (mode == TargetMode.IN_APP_ITEM &&
                GENERIC_EXCLUDED_ID_HINTS.any { viewId.contains(it) }
            ) {
                adjustedScore -= 0.25
                reasons.add("chrome_penalty")
            }

            // Penalize items visually below an "Estados" or "Mensajes" section header
            if (excludedSectionTopY != null && node.hasValidBounds && node.centerY > excludedSectionTopY) {
                adjustedScore -= 0.22
                reasons.add("below_excluded_section")
            }

            // Penalize long description-like labels that look like message previews or status summaries
            if (mode == TargetMode.IN_APP_ITEM && rawLabel.length > 38) {
                adjustedScore -= 0.10
                reasons.add("long_label_penalty")
            }

            // Clean "De Alan Hijo" prefix artifacts that WhatsApp puts in some accessibility descriptions
            val finalScore = adjustedScore.coerceIn(0.0, 1.15)
            if (finalScore < minimumScore) continue

            val preferGesture = (profile?.preferGestureForRows == true && mode == TargetMode.IN_APP_ITEM) ||
                (!node.isClickable && node.hasValidBounds)

            scored.add(
                ResolvedTarget(
                    node = node,
                    score = finalScore,
                    centerY = if (node.hasValidBounds) node.centerY else Int.MAX_VALUE,
                    preferGestureTap = preferGesture,
                    reason = reasons.joinToString("+").ifBlank { "text_match" }
                )
            )
        }

        if (scored.isEmpty()) return emptyList()

        // Deduplicate nodes belonging to the same visual row (same vertical Y band),
        // keeping the highest-scored representative for each row.
        val deduped = mutableListOf<ResolvedTarget>()
        for (candidate in scored.sortedByDescending { it.score }) {
            val sameRow = deduped.any { existing ->
                if (candidate.node.hasValidBounds && existing.node.hasValidBounds) {
                    abs(existing.centerY - candidate.centerY) < rowBandPx
                } else {
                    SpanishTextNormalizer.normalize(existing.node.displayLabel) ==
                        SpanishTextNormalizer.normalize(candidate.node.displayLabel)
                }
            }
            if (!sameRow) {
                deduped.add(candidate)
            }
            if (deduped.size >= maxResults) break
        }

        // If the top candidate is strongly better than the rest (e.g. a real chat row vs a weak message preview),
        // don't confuse the user with weak noise rows.
        val topScore = deduped.maxOf { it.score }
        val filtered = deduped.filter { it.score >= topScore - 0.18 }

        // Sort top-to-bottom on screen so "el primero" = top row, "el segundo" = second row
        return filtered.sortedWith(
            compareBy<ResolvedTarget> { it.centerY }.thenByDescending { it.score }
        )
    }

    /**
     * Checks if WhatsApp is currently on a non-Chats tab (e.g. Novedades/Updates or Llamadas)
     * and returns the "Chats" tab node if it should be tapped before searching.
     */
    fun findWhatsAppChatsTabIfNeeded(packageName: String?, nodes: List<UiNodeInfo>): UiNodeInfo? {
        if (packageName == null || !packageName.startsWith("com.whatsapp")) return null

        // If a search field or message composer is already visible, don't switch tabs
        if (nodes.any { it.isEditable }) return null

        val normLabels = nodes.map { SpanishTextNormalizer.normalize(it.displayLabel) }
        val looksLikeUpdatesOrCalls = normLabels.any { lbl ->
            lbl == "novedades" ||
                lbl == "estados" ||
                lbl.startsWith("estado de ") ||
                lbl.contains("actualizaciones de estado") ||
                lbl == "mi estado" ||
                lbl == "canales" ||
                lbl == "recientes" && normLabels.contains("llamadas")
        }
        val alreadyShowsChatList = nodes.any { node ->
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            id.contains("conversations_row_contact_name") || id.contains("contact_row_container")
        }
        if (!looksLikeUpdatesOrCalls || alreadyShowsChatList) return null

        return nodes.firstOrNull { node ->
            val norm = SpanishTextNormalizer.normalize(node.displayLabel)
            norm == "chats" || norm.startsWith("chats ")
        }
    }

    /**
     * Produces a clean human-readable label for disambiguation options (strips WhatsApp "De " prefix noise).
     */
    fun cleanOptionLabel(packageName: String?, rawLabel: String): String {
        val trimmed = rawLabel.trim()
        if (packageName != null && packageName.startsWith("com.whatsapp")) {
            val withoutPrefix = trimmed.replace(Regex("^De\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (withoutPrefix.length >= 2) return withoutPrefix
        }
        return trimmed
    }

    private fun findProfile(packageName: String?): AppTargetProfile? {
        val pkg = packageName?.lowercase().orEmpty()
        if (pkg.isBlank()) return null
        return PROFILES.firstOrNull { profile ->
            profile.packagePrefixes.any { pkg.startsWith(it) }
        }
    }

    private fun isExcludedByProfile(
        normLabel: String,
        viewId: String,
        profile: AppTargetProfile?
    ): Boolean {
        if (profile != null) {
            if (profile.excludedIdHints.any { viewId.contains(it) }) return true
            if (profile.excludedLabelPatterns.any { normLabel.contains(it) }) return true
        }
        // Universal status / story / ad / VozAgent own notification exclusion
        if (normLabel.startsWith("estado de ") ||
            normLabel.contains("actualizaciones nuevas") ||
            normLabel.contains("actualizacion nueva") ||
            normLabel.startsWith("historia de ") ||
            normLabel.startsWith("ejecutando:") ||
            normLabel.startsWith("vozagent activo") ||
            normLabel.startsWith("esperando \"oye") ||
            normLabel.startsWith("escuchando comando") ||
            normLabel.startsWith("esperando respuesta:")
        ) {
            return true
        }
        return false
    }

    private fun detectExcludedSectionBoundaryY(nodes: List<UiNodeInfo>): Int? {
        val boundaryHeaders = setOf("estados", "novedades", "canales", "mensajes", "otros contactos")
        return nodes
            .filter { it.hasValidBounds && !it.isEditable }
            .filter { SpanishTextNormalizer.normalize(it.displayLabel) in boundaryHeaders }
            .filter { it.boundsTop > 120 } // Ignore top app bar title
            .minOfOrNull { it.centerY }
    }
}
