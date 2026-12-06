package com.kaori.lingtouch.assist

import com.kaori.lingtouch.accessibility.UiTree

/** Summarizes the visible non-LingTouch window for the assistant panel's control-mode status. */
object AssistScreenDigest {

    fun controlCount(tree: UiTree?): Int =
        tree?.nodes?.count { it.clickable || it.editable || it.scrollable } ?: 0
}
