package com.kaori.lingtouch.assist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import com.kaori.lingtouch.util.Logx

/**
 * Hand-off session. The framework-managed session window is disabled because the assistant panel
 * is an activity: that keeps the previous app visible, uses a normal IME target, and allows
 * Material dialogs / SAF pickers from the same surface.
 */
class LingTouchAssistSession(context: Context) : VoiceInteractionSession(context) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        runCatching { setUiEnabled(false) }
        val started = runCatching {
            startAssistantActivity(Intent(context, AssistActivity::class.java))
            true
        }.getOrElse {
            Logx.w("Assist", "startAssistantActivity 失败：${it.message}")
            false
        }
        if (!started && !AssistLauncher.launch(context)) {
            Logx.e("Assist", "无法打开数字助理面板")
        }
        runCatching { hide() }
    }
}
