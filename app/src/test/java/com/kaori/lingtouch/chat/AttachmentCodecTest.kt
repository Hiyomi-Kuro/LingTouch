package com.kaori.lingtouch.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentCodecTest {

    private fun file(name: String, text: String, note: String = "") = ChatAttachment(
        name = name,
        mime = "text/plain",
        size = text.length.toLong() * 2,
        isImage = false,
        text = text,
        note = note
    )

    private fun image(name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)) = ChatAttachment(
        name = name,
        mime = "image/jpeg",
        size = bytes.size.toLong(),
        isImage = true,
        imageJpeg = bytes
    )

    @Test
    fun `empty attachment list produces no prompt context`() {
        assertEquals("", AttachmentCodec.contextBlock(emptyList()))
    }

    @Test
    fun `context block lists files and embeds extracted text`() {
        val context = AttachmentCodec.contextBlock(
            listOf(file("notes.txt", "hello world"), image("photo.jpg"))
        )
        assertTrue(context.contains("notes.txt"))
        assertTrue(context.contains("hello world"))
        assertTrue(context.contains("photo.jpg"))
        assertTrue(context.contains("已作为图像随本条消息发送"))
        assertTrue(context.contains("--- 文件内容：notes.txt ---"))
    }

    @Test
    fun `binary note is surfaced instead of content`() {
        val context = AttachmentCodec.contextBlock(
            listOf(
                ChatAttachment(
                    name = "report.pdf",
                    mime = "application/pdf",
                    size = 2048,
                    isImage = false,
                    note = "二进制文件，未提取文本内容。"
                )
            )
        )
        assertTrue(context.contains("report.pdf"))
        assertTrue(context.contains("二进制文件"))
        assertFalse(context.contains("--- 文件内容"))
    }

    @Test
    fun `meta preserves existing refs and exposes attachment labels`() {
        val base = """{"refs":[{"kind":"memory","id":"3","label":"偏好"}]}"""
        val meta = AttachmentCodec.mergeIntoMeta(
            base,
            listOf(file("a.md", "x"), image("b.png"))
        )
        val root = JSONObject(meta)
        assertEquals(1, root.optJSONArray("refs")?.length())
        assertEquals(2, root.optJSONArray("attachments")?.length())
        val labels = AttachmentCodec.labelsFromMeta(meta)
        assertEquals(2, labels.size)
        assertTrue(labels[0].contains("a.md"))
        assertTrue(labels[1].contains("b.png"))
        assertEquals(emptyList<String>(), AttachmentCodec.labelsFromMeta(null))
        assertEquals(emptyList<String>(), AttachmentCodec.labelsFromMeta("not json"))
    }

    @Test
    fun `merge without attachments keeps the base meta untouched`() {
        val base = """{"refs":[]}"""
        assertEquals(base, AttachmentCodec.mergeIntoMeta(base, emptyList()))
    }

    @Test
    fun `context block stays within its budget`() {
        val huge = "x".repeat(40_000)
        val context = AttachmentCodec.contextBlock(
            listOf(file("big.txt", huge), file("big2.txt", huge))
        )
        assertTrue(context.length < 26_000)
        assertTrue(context.contains("已截断"))
    }

    @Test
    fun `size formatting is human readable`() {
        assertEquals("大小未知", AttachmentCodec.formatSize(0))
        assertEquals("512 B", AttachmentCodec.formatSize(512))
        assertEquals("1.5 KB", AttachmentCodec.formatSize(1536))
        assertEquals("2.0 MB", AttachmentCodec.formatSize(2L * 1024 * 1024))
    }
}
