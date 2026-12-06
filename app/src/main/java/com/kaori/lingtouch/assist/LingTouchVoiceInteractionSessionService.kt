package com.kaori.lingtouch.assist

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** Owns assistant sessions; each invocation creates a short-lived hand-off session. */
class LingTouchVoiceInteractionSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        LingTouchAssistSession(this)
}
