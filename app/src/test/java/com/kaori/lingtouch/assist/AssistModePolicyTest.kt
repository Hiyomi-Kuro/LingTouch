package com.kaori.lingtouch.assist

import com.kaori.lingtouch.chat.ChatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistModePolicyTest {

    @Test
    fun `single button cycles through all three modes`() {
        assertEquals(ChatMode.CHAT, AssistModePolicy.next(ChatMode.CONTROL))
        assertEquals(ChatMode.WORK, AssistModePolicy.next(ChatMode.CHAT))
        assertEquals(ChatMode.CONTROL, AssistModePolicy.next(ChatMode.WORK))
    }

    @Test
    fun `three taps return to the starting mode`() {
        var mode = ChatMode.CONTROL
        repeat(3) { mode = AssistModePolicy.next(mode) }
        assertEquals(ChatMode.CONTROL, mode)
    }

    @Test
    fun `mode preconditions match the assistant surface`() {
        assertTrue(AssistModePolicy.requiresAccessibility(ChatMode.CONTROL))
        assertFalse(AssistModePolicy.requiresAccessibility(ChatMode.CHAT))
        assertFalse(AssistModePolicy.requiresAccessibility(ChatMode.WORK))
        assertTrue(AssistModePolicy.requiresWorkspace(ChatMode.WORK))
        assertFalse(AssistModePolicy.requiresWorkspace(ChatMode.CONTROL))
        assertFalse(AssistModePolicy.requiresWorkspace(ChatMode.CHAT))
    }

    @Test
    fun `mode switching is locked while a turn runs`() {
        assertTrue(AssistModePolicy.canSwitch(running = false))
        assertFalse(AssistModePolicy.canSwitch(running = true))
    }
}
