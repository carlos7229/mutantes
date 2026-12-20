package com.vozagent.app.domain.nlu

/**
 * Corrects frequent offline Spanish/LATAM ASR phonetic misrecognitions
 * (especially English app names and common voice-control verbs heard by compact models like Vosk).
 */
object SpanishPhoneticCorrector {

    private val phraseReplacements: List<Pair<Regex, String>> = listOf(
        // Popular apps frequently misheard by Spanish acoustic models
        Regex("\\b(?:guasa|guasap|wasap|wasa|wat sap|what s up|whats up|guatsap|watsap|guats app)\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\b(?:yutub|yutu|yu tub|you tu|yutube)\\b", RegexOption.IGNORE_CASE) to "youtube",
        Regex("\\b(?:espotifai|spotifai|espotify|spoty fai)\\b", RegexOption.IGNORE_CASE) to "spotify",
        Regex("\\b(?:instagran|ista gran|insta gram)\\b", RegexOption.IGNORE_CASE) to "instagram",
        Regex("\\b(?:feisbuk|feisbuc|face buk)\\b", RegexOption.IGNORE_CASE) to "facebook",
        Regex("\\b(?:telegra|tele gran)\\b", RegexOption.IGNORE_CASE) to "telegram",
        Regex("\\b(?:tictoc|tic toc|tik tok)\\b", RegexOption.IGNORE_CASE) to "tiktok",
        Regex("\\b(?:yimeil|gimeil|yi mail)\\b", RegexOption.IGNORE_CASE) to "gmail",
        Regex("\\b(?:crome|gugul crom|gugol crom)\\b", RegexOption.IGNORE_CASE) to "chrome",
        Regex("\\b(?:gugul maps|gugol maps|google mas)\\b", RegexOption.IGNORE_CASE) to "maps",
        // Common wake-word & action phonetic slips
        Regex("\\b(?:ajente|la gente)\\b", RegexOption.IGNORE_CASE) to "agente",
        Regex("\\b(?:enviar lo|envia lo)\\b", RegexOption.IGNORE_CASE) to "enviarlo",
        Regex("\\b(?:mandar lo|manda lo)\\b", RegexOption.IGNORE_CASE) to "mandarlo",
        Regex("\\b(?:dictar le|dicta le)\\b", RegexOption.IGNORE_CASE) to "dictarle"
    )

    fun correct(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.trim()
        for ((pattern, replacement) in phraseReplacements) {
            text = pattern.replace(text, replacement)
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }
}
