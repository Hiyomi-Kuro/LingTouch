package com.kaori.lingtouch.assist

import com.kaori.lingtouch.accessibility.UiNode
import com.kaori.lingtouch.accessibility.UiTree
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistScreenDigestTest {

    private fun node(
        index: Int,
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false
    ) = UiNode(
        index = index,
        className = "android.widget.TextView",
        text = "node$index",
        desc = "",
        resourceId = "",
        packageName = "com.example.app",
        left = 0,
        top = 0,
        right = 100,
        bottom = 100,
        clickable = clickable,
        longClickable = false,
        editable = editable,
        scrollable = scrollable,
        checkable = false,
        checked = false,
        selected = false,
        enabled = true,
        focused = false,
        depth = 1
    )

    private fun tree(nodes: List<UiNode>) = UiTree(
        packageName = "com.example.app",
        activityName = "com.example.app.Main",
        windowTitle = "示例",
        width = 1080,
        height = 2400,
        rotation = 0,
        nodes = nodes,
        timestamp = 0L,
        windowCount = 1
    )

    @Test
    fun `control count only includes actionable nodes`() {
        val sample = tree(
            listOf(
                node(0),
                node(1, clickable = true),
                node(2, editable = true),
                node(3, scrollable = true)
            )
        )
        assertEquals(3, AssistScreenDigest.controlCount(sample))
    }

    @Test
    fun `missing tree yields zero controls`() {
        assertEquals(0, AssistScreenDigest.controlCount(null))
    }
}
