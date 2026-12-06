package com.kaori.lingtouch.assist

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.voice.VoiceInteractionService

/**
 * Reads the system "default digital assistant" selection and opens the matching settings page.
 * The secure keys are documented by AOSP but not exposed as public constants, so they are read
 * defensively and only compared against our own package.
 */
object DefaultAssistant {

    private val SETTING_KEYS = listOf("assistant", "voice_interaction_service")

    fun isLingTouchDefault(context: Context): Boolean {
        val ourComponent = ComponentName(context, LingTouchVoiceInteractionService::class.java)
        if (runCatching { VoiceInteractionService.isActiveService(context, ourComponent) }.getOrDefault(false)) {
            return true
        }
        return SETTING_KEYS.any { key ->
            val stored = runCatching {
                Settings.Secure.getString(context.contentResolver, key)
            }.getOrNull().orEmpty()
            ComponentName.unflattenFromString(stored)?.packageName == context.packageName
        }
    }

    fun openSettings(context: Context) {
        // Android 12+ moved the assistant picker to "Default apps"; older builds keep it under
        // "Assist & voice input", so try the matching page first with safe fallbacks.
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
        } else {
            listOf(
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
        }
        candidates.forEach { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
    }
}
