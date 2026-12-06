package com.kaori.lingtouch.assist

import android.service.voice.VoiceInteractionService
import com.kaori.lingtouch.util.Logx

/**
 * Makes LingTouch selectable as the system's default digital assistant. The session window is
 * intentionally not used as the assistant surface; [LingTouchAssistSession] hands the invocation
 * to [AssistActivity] so Material dialogs, SAF pickers and the IME behave normally.
 */
class LingTouchVoiceInteractionService : VoiceInteractionService() {

    override fun onReady() {
        super.onReady()
        Logx.i(TAG, "数字助理服务已就绪")
    }

    override fun onShutdown() {
        Logx.i(TAG, "数字助理服务已关闭")
        super.onShutdown()
    }

    private companion object {
        const val TAG = "Assist"
    }
}
