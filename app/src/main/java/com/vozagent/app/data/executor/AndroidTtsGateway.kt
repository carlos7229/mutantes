package com.vozagent.app.data.executor

import android.content.Context
import android.speech.tts.TextToSpeech
import com.vozagent.app.domain.executor.TtsGateway
import java.util.Locale

/**
 * Local Spanish Text-to-Speech feedback engine using Android's on-device TTS.
 */
class AndroidTtsGateway(context: Context) : TtsGateway, TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var isReady: Boolean = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val esLocale = Locale("es", "ES")
            val result = tts?.setLanguage(esLocale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.getDefault())
            }
            tts?.setSpeechRate(1.08f)
            isReady = true
        }
    }

    override fun speak(message: String) {
        if (!isReady || message.isBlank()) return
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "voz_agent_feedback")
    }

    override fun stop() {
        tts?.stop()
    }

    override fun shutdown() {
        isReady = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
