package com.kaori.lingtouch.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.kaori.lingtouch.vision.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * One attachment chosen in a composer. Images keep a downscaled JPEG so a vision-capable model
 * receives a real image part; files keep extracted UTF-8 text that is appended to the user turn.
 *
 * Instances are transient drafts, so they intentionally compare by identity.
 */
class ChatAttachment(
    val name: String,
    val mime: String,
    val size: Long,
    val isImage: Boolean,
    val text: String = "",
    val imageJpeg: ByteArray? = null,
    /** Extra explanation for the model, for example why a file could not be read. */
    val note: String = ""
) {
    val label: String get() = if (isImage) "🖼 $name" else "📄 $name"
}

/** Loads picked SAF URIs into [ChatAttachment]s off the main thread and with strict size caps. */
object AttachmentLoader {
    const val MAX_ATTACHMENTS = 8

    private const val MAX_IMAGE_SOURCE_BYTES = 20 * 1024 * 1024
    private const val MAX_TEXT_SOURCE_BYTES = 400 * 1024
    private const val MAX_TEXT_CHARS = 12_000
    private const val MAX_MARKDOWN_CHARS = 60_000
    private const val IMAGE_MAX_DIMENSION = 1280
    private const val READ_BUFFER = 64 * 1024

    class Result(
        val attachments: List<ChatAttachment>,
        val failed: Int = 0,
        val duplicates: Int = 0
    )

    suspend fun load(context: Context, uris: List<Uri>): Result = withContext(Dispatchers.IO) {
        val attachments = ArrayList<ChatAttachment>()
        val seen = HashSet<String>()
        var failed = 0
        var duplicates = 0
        uris.forEach { uri ->
            if (!seen.add(uri.toString())) {
                duplicates++
                return@forEach
            }
            val loaded = runCatching { loadOne(context, uri) }.getOrNull()
            if (loaded == null) failed++ else attachments.add(loaded)
        }
        Result(attachments, failed, duplicates)
    }

    private fun loadOne(context: Context, uri: Uri): ChatAttachment? {
        val resolver = context.contentResolver
        var name = ""
        var declaredSize = 0L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        name = cursor.getString(nameIndex).orEmpty()
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        declaredSize = cursor.getLong(sizeIndex)
                    }
                }
            }
        }
        var mime = runCatching { resolver.getType(uri) }.getOrNull().orEmpty()
        if (mime.isBlank()) mime = WorkFileTools.mimeFor(name)
        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        }
        if (name.isBlank()) name = "attachment"
        return if (mime.startsWith("image/", ignoreCase = true)) {
            loadImage(context, uri, name, mime, declaredSize)
        } else {
            loadFile(context, uri, name, mime, declaredSize)
        }
    }

    private fun loadImage(
        context: Context,
        uri: Uri,
        name: String,
        mime: String,
        declaredSize: Long
    ): ChatAttachment {
        val bytes = readLimited(context, uri, MAX_IMAGE_SOURCE_BYTES)
            ?: return failedImage(name, mime, declaredSize, "图片读取失败，请重新选择。")
        if (bytes.isEmpty()) return failedImage(name, mime, declaredSize, "图片内容为空。")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return failedImage(name, mime, declaredSize, "图片格式无法解析。")
        }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= IMAGE_MAX_DIMENSION) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: return failedImage(name, mime, declaredSize, "图片解码失败。")
        val jpeg = runCatching {
            val scaled = ImageUtils.downscale(bitmap, IMAGE_MAX_DIMENSION)
            val data = ImageUtils.toJpeg(scaled, IMAGE_QUALITY)
            if (scaled !== bitmap) scaled.recycle()
            data
        }.getOrNull()
        bitmap.recycle()
        if (jpeg == null || jpeg.isEmpty()) {
            return failedImage(name, mime, declaredSize, "图片压缩失败。")
        }
        return ChatAttachment(
            name = name,
            mime = mime,
            size = if (declaredSize > 0) declaredSize else bytes.size.toLong(),
            isImage = true,
            imageJpeg = jpeg
        )
    }

    private fun failedImage(name: String, mime: String, size: Long, note: String) = ChatAttachment(
        name = name,
        mime = mime,
        size = size,
        isImage = true,
        note = note
    )

    private fun loadFile(
        context: Context,
        uri: Uri,
        name: String,
        mime: String,
        declaredSize: Long
    ): ChatAttachment {
        val bytes = readLimited(context, uri, MAX_TEXT_SOURCE_BYTES)
            ?: return ChatAttachment(
                name = name,
                mime = mime,
                size = declaredSize,
                isImage = false,
                note = "文件读取失败，系统未授予读取权限。"
            )
        val size = if (declaredSize > 0) declaredSize else bytes.size.toLong()
        if (bytes.isEmpty()) {
            return ChatAttachment(name, mime, size, isImage = false, note = "文件为空。")
        }
        val binaryMime = mime.startsWith("video/") || mime.startsWith("audio/") ||
            mime.contains("zip") || mime.contains("octet-stream") || mime.contains("pdf") ||
            mime.contains("android.package-archive")
        if (binaryMime || WorkFileTools.looksBinary(bytes)) {
            return ChatAttachment(
                name = name,
                mime = mime,
                size = size,
                isImage = false,
                note = "二进制文件，未提取文本内容。"
            )
        }
        val truncated = declaredSize > bytes.size || bytes.size >= MAX_TEXT_SOURCE_BYTES
        val decoded = String(bytes, Charsets.UTF_8)
        val maxChars = if (mime.contains("markdown", ignoreCase = true) || name.endsWith(".md", true)) {
            MAX_MARKDOWN_CHARS
        } else {
            MAX_TEXT_CHARS
        }
        val text = if (decoded.length > maxChars) {
            decoded.take(maxChars) + "\n…（内容过长，已截断）"
        } else {
            decoded
        }
        return ChatAttachment(
            name = name,
            mime = mime,
            size = size,
            isImage = false,
            text = text,
            note = if (truncated) "文件较大，仅读取前 ${bytes.size / 1024} KB。" else ""
        )
    }

    private fun readLimited(context: Context, uri: Uri, limit: Int): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(READ_BUFFER)
            var remaining = limit
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
            out.toByteArray()
        }
    }.getOrNull()

    private const val IMAGE_QUALITY = 80
}

/**
 * Turns attachments into provider-independent text/meta. Pure JVM code so the prompt shape and
 * the message metadata can be unit tested without Android.
 */
object AttachmentCodec {
    const val META_KEY = "attachments"
    private const val MAX_CONTEXT_CHARS = 24_000
    private const val TRUNCATED_MARK = "\n…（内容过长，已截断）"

    fun contextBlock(attachments: List<ChatAttachment>): String {
        if (attachments.isEmpty()) return ""
        val header = buildString {
            append("[用户上传的附件]")
            attachments.forEach { attachment ->
                append("\n- ")
                append(if (attachment.isImage) "图片：" else "文件：")
                append(attachment.name)
                append("（").append(attachment.mime.ifBlank { "application/octet-stream" })
                append("，").append(formatSize(attachment.size)).append("）")
                append(" —— ")
                when {
                    attachment.isImage && attachment.imageJpeg != null -> append("已作为图像随本条消息发送。")
                    attachment.note.isNotBlank() -> append(attachment.note)
                    attachment.isImage -> append("图片无法读取。")
                    attachment.text.isNotBlank() -> append("已提取文本内容（见下）。")
                    else -> append("未提取到文本内容。")
                }
            }
        }
        var remaining = MAX_CONTEXT_CHARS - header.length
        if (remaining <= 0) return header
        val body = StringBuilder()
        attachments.filter { !it.isImage && it.text.isNotBlank() }.forEach { attachment ->
            if (remaining <= 0) return@forEach
            val prefix = "\n\n--- 文件内容：" + attachment.name + " ---\n"
            val suffix = "\n--- 内容结束 ---"
            val available = remaining - prefix.length - suffix.length
            if (available <= 200) return@forEach
            val text = if (attachment.text.length > available) {
                attachment.text.take(available) + TRUNCATED_MARK
            } else {
                attachment.text
            }
            body.append(prefix).append(text).append(suffix)
            remaining -= prefix.length + text.length + suffix.length
        }
        return header + body
    }

    fun mergeIntoMeta(base: String?, attachments: List<ChatAttachment>): String? {
        if (attachments.isEmpty()) return base
        val root = if (base.isNullOrBlank()) {
            JSONObject()
        } else {
            runCatching { JSONObject(base) }.getOrElse { JSONObject() }
        }
        val array = JSONArray()
        attachments.forEach { attachment ->
            array.put(
                JSONObject()
                    .put("name", attachment.name)
                    .put("mime", attachment.mime)
                    .put("size", attachment.size)
                    .put("image", attachment.isImage)
            )
        }
        root.put(META_KEY, array)
        return root.toString()
    }

    fun labelsFromMeta(meta: String?): List<String> {
        if (meta.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONObject(meta).optJSONArray(META_KEY) ?: return emptyList()
            val labels = ArrayList<String>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").ifBlank { "附件" }
                labels.add((if (item.optBoolean("image", false)) "🖼 " else "📄 ") + name)
            }
            labels
        }.getOrDefault(emptyList())
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "大小未知"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.1f MB", kb / 1024.0)
    }
}
