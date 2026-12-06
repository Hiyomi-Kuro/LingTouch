package com.kaori.lingtouch.assist

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * The voice-interaction metadata requires a recognition service, but LingTouch's assistant is
 * text-first. This stub fails fast so the system never waits on speech results.
 */
class LingTouchRecognitionService : RecognitionService() {

    protected override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    protected override fun onStopListening(listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    protected override fun onCancel(listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }
}
