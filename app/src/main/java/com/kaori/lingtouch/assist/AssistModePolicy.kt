package com.kaori.lingtouch.assist

import com.kaori.lingtouch.chat.ChatMode

/**
 * Pure rules for the assistant panel's single mode button. The assistant surface exposes one
 * button that cycles CONTROL -> CHAT -> WORK -> CONTROL, so the ordering and the per-mode
 * preconditions live here and are unit tested without Android dependencies.
 */
object AssistModePolicy {

    val ORDER: List<ChatMode> = listOf(ChatMode.CONTROL, ChatMode.CHAT, ChatMode.WORK)

    fun next(current: ChatMode): ChatMode {
        val index = ORDER.indexOf(current)
        return ORDER[(if (index < 0) 0 else index + 1) % ORDER.size]
    }

    fun requiresAccessibility(mode: ChatMode): Boolean = mode == ChatMode.CONTROL

    fun requiresWorkspace(mode: ChatMode): Boolean = mode == ChatMode.WORK

    /** The panel refuses to change mode while a turn is running, matching the main screen. */
    fun canSwitch(running: Boolean): Boolean = !running
}
