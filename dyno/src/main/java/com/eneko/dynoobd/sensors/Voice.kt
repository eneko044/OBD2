package com.eneko.dynoobd.sensors

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Indicaciones por voz: durante las pruebas no hay que mirar el móvil. */
class Voice(ctx: Context) {
    private var ready = false
    var enabled = true
    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        if (ready) {
            val es = Locale("es", "ES")
            if (tts.isLanguageAvailable(es) >= TextToSpeech.LANG_AVAILABLE) tts.language = es
            tts.setSpeechRate(1.08f)
        }
    }

    fun say(text: String, flush: Boolean = true) {
        if (!enabled || !ready) return
        tts.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}
