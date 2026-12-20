package com.vozagent.app.data.executor

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.vozagent.app.domain.executor.TtsGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Local Spanish Text-to-Speech feedback engine using Android's on-device TTS.
 * Supports awaiting utterance completion ([speakAndAwait]) so the microphone doesn't capture
 * VozAgent's own spoken questions during guided conversations.
 */
class AndroidTtsGateway(context: Context) : TtsGateway, TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var isReady: Boolean = false
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val esLocale = Locale("es", "CO")
            val result = tts?.setLanguage(esLocale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                val esFallback = tts?.setLanguage(Locale("es", "ES"))
                if (esFallback == TextToSpeech.LANG_MISSING_DATA || esFallback == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
            }
            tts?.setSpeechRate(1.08f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                }
            })
            isReady = true
        }
    }

    override fun speak(message: String) {
        if (!isReady || message.isBlank()) return
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "voz_${UUID.randomUUID()}")
    }

    override suspend fun speakAndAwait(message: String) {
        if (!isReady || message.isBlank()) return
        val utteranceId = "voz_${UUID.randomUUID()}"
        val deferred = CompletableDeferred<Unit>()
        pendingUtterances[utteranceId] = deferred

        val queued = tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            pendingUtterances.remove(utteranceId)
            return
        }

        // Safety timeout proportional to sentence length so dialog can never stall
        val maxWaitMs = (message.length * 85L).coerceIn(2500L, 12000L)
        withTimeoutOrNull(maxWaitMs) {
            deferred.await()
        }
        pendingUtterances.remove(utteranceId)
    }

    override fun stop() {
        tts?.stop()
        pendingUtterances.values.forEach { it.complete(Unit) }
        pendingUtterances.clear()
    }

    override fun shutdown() {
        isReady = false
        stop()
        tts?.shutdown()
        tts = null
    }
}
