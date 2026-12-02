package com.kaori.lingtouch.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Xml
import com.kaori.lingtouch.ocr.OcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Local readers and generators for common workspace document formats. */
class WorkspaceFormats(
    private val context: Context,
    private val ocr: OcrEngine
) {
    fun supports(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in setOf("docx", "xlsx", "pdf", "csv", "tsv", "png", "jpg", "jpeg", "webp", "bmp", "gif", "heic")
    suspend fun read(uri: Uri, name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "docx" -> readDocx(uri)
        "xlsx" -> readXlsx(uri)
        "pdf" -> readPdf(uri)
        "png", "jpg", "jpeg", "webp", "bmp", "gif", "heic" -> readImage(uri)
        "csv", "tsv" -> readCsv(uri, name.endsWith(".tsv", true))
        else -> throw IllegalArgumentException("暂不支持 ${name.substringAfterLast('.', "未知")} 的结构化预览")
    }

    fun createDocx(text: String): ByteArray = zipDocument(
        mapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
            "word/document.xml" to buildString {
                append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>")
                text.replace("\r\n", "\n").split('\n').forEach { line ->
                    append("<w:p><w:r><w:t xml:space=\"preserve\">").append(xmlEscape(line)).append("</w:t></w:r></w:p>")
                }
                append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr></w:body></w:document>")
            }
        )
    )

    fun createXlsx(sheetName: String, rows: JSONArray): ByteArray {
        val safeSheet = sheetName.ifBlank { "Sheet1" }.take(31)
        val sheetXml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>")
            for (rowIndex in 0 until rows.length()) {
                val row = rows.optJSONArray(rowIndex) ?: JSONArray()
                val r = rowIndex + 1
                append("<row r=\"").append(r).append("\">")
                for (column in 0 until row.length()) {
                    val ref = columnName(column) + r
                    val value = row.opt(column)?.toString().orEmpty()
                    append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        .append(xmlEscape(value)).append("</t></is></c>")
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }
        return zipDocument(
            mapOf(
                "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""",
                "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
                "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="${xmlEscape(safeSheet)}" sheetId="1" r:id="rId1"/></sheets></workbook>""",
                "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
                "xl/worksheets/sheet1.xml" to sheetXml
            )
        )
    }

    fun createPdf(text: String): ByteArray {
        val document = PdfDocument()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f }
        val pageWidth = 595
        val pageHeight = 842
        val left = 44f
        val top = 48f
        val lineHeight = 17f
        val lines = ArrayList<String>()
        text.replace("\r\n", "\n").lineSequence().forEach { source ->
            if (source.isEmpty()) { lines.add(""); return@forEach }
            var current = StringBuilder()
            source.forEach { char ->
                val candidate = current.toString() + char
                if (current.isNotEmpty() && paint.measureText(candidate) > pageWidth - 88f) {
                    lines.add(current.toString())
                    current = StringBuilder()
                }
                current.append(char)
            }
            lines.add(current.toString())
        }
        var pageNumber = 1
        var page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas = page.canvas
        var y = top
        lines.forEach { line ->
            if (y > pageHeight - top) {
                document.finishPage(page)
                pageNumber++
                page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = top
            }
            canvas.drawText(line, left, y, paint)
            y += lineHeight
        }
        document.finishPage(page)
        val output = ByteArrayOutputStream()
        document.writeTo(output)
        document.close()
        return output.toByteArray()
    }

    fun createCsv(rows: JSONArray, delimiter: Char = ','): ByteArray = buildString {
        for (r in 0 until rows.length()) {
            val row = rows.optJSONArray(r) ?: JSONArray()
            append((0 until row.length()).joinToString(delimiter.toString()) { csvEscape(row.opt(it)?.toString().orEmpty(), delimiter) })
            append("\r\n")
        }
    }.toByteArray(Charsets.UTF_8)

    private suspend fun readDocx(uri: Uri): String = withContext(Dispatchers.IO) {
        val entries = unzip(uri, setOf("word/document.xml"))
        val xml = entries["word/document.xml"] ?: throw IllegalArgumentException("DOCX 缺少 word/document.xml")
        val parser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(xml), "UTF-8") }
        val out = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "t" -> out.append(parser.nextText())
                    "tab" -> out.append('\t')
                    "br", "cr" -> out.append('\n')
                }
                XmlPullParser.END_TAG -> if (parser.name == "p") out.append('\n')
            }
            event = parser.eventType
        }
        out.toString().trimEnd()
    }

    private suspend fun readXlsx(uri: Uri): String = withContext(Dispatchers.IO) {
        val entries = unzip(uri, null)
        val shared = parseSharedStrings(entries["xl/sharedStrings.xml"])
        val sheetTargets = parseSheetTargets(entries["xl/workbook.xml"], entries["xl/_rels/workbook.xml.rels"])
        require(sheetTargets.isNotEmpty()) { "XLSX 中没有工作表" }
        buildString {
            sheetTargets.take(20).forEach { (name, target) ->
                append("## ").append(name).append('\n')
                val data = entries[target] ?: throw IllegalArgumentException("缺少工作表 $target")
                append(parseSheet(data, shared)).append("\n\n")
            }
        }.trim()
    }

    private suspend fun readPdf(uri: Uri): String = withContext(Dispatchers.IO) {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("无法打开 PDF")
        descriptor.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val pageCount = minOf(renderer.pageCount, MAX_PDF_PAGES)
                buildString {
                    for (i in 0 until pageCount) {
                        renderer.openPage(i).use { page ->
                            val scale = minOf(1f, 1700f / maxOf(page.width, page.height).toFloat())
                            val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            try {
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val text = ocr.recognize(bitmap).fullText
                                append("## 第 ${i + 1} 页\n").append(text.ifBlank { "（未识别到文字）" }).append("\n\n")
                            } finally { bitmap.recycle() }
                        }
                    }
                    if (renderer.pageCount > pageCount) append("\n[仅识别前 $pageCount 页，共 ${renderer.pageCount} 页]")
                }
            }
        }
    }

    private suspend fun readImage(uri: Uri): String = withContext(Dispatchers.IO) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalStateException("无法读取图片")
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > 1800) sample *= 2
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalArgumentException("图片格式无法解码")
        try {
            val text = ocr.recognize(bitmap).fullText
            "图片尺寸：${options.outWidth} × ${options.outHeight}\nOCR：\n${text.ifBlank { "（未识别到文字）" }}"
        } finally { bitmap.recycle() }
    }

    private suspend fun readCsv(uri: Uri, tsv: Boolean): String = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input -> readUpTo(input, MAX_TEXT_BYTES) }
            ?: throw IllegalStateException("无法读取表格")
        val text = bytes.toString(Charsets.UTF_8)
        val delimiter = if (tsv) '\t' else ','
        val rows = parseDelimited(text, delimiter)
        buildString {
            append("行数：").append(rows.size).append("，列数：").append(rows.maxOfOrNull { it.size } ?: 0).append('\n')
            rows.take(MAX_TABLE_ROWS).forEach { row -> append(row.joinToString("\t")).append('\n') }
            if (rows.size > MAX_TABLE_ROWS) append("[仅显示前 $MAX_TABLE_ROWS 行]")
            if (bytes.size == MAX_TEXT_BYTES) append("\n[输入已限制为 $MAX_TEXT_BYTES 字节]")
        }.take(MAX_FORMATTED_TEXT)
    }

    private fun unzip(uri: Uri, only: Set<String>?): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        val stream = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取文档")
        stream.use { raw -> ZipInputStream(raw).use { zip ->
            var total = 0
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && (only == null || entry.name in only)) {
                    val remaining = (MAX_ZIP_TOTAL - total).coerceAtLeast(0)
                    val bytes = readZipEntry(zip, minOf(MAX_ZIP_ENTRY, remaining))
                    total += bytes.size
                    out[entry.name] = bytes
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        } }
        return out
    }

    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
            if (count <= 0) break
            output.write(buffer, 0, count)
            total += count
        }
        return output.toByteArray()
    }

    private fun readZipEntry(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size().toLong() + count > maxBytes) throw IllegalArgumentException("Office 文档展开后超过读取上限")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun parseSharedStrings(bytes: ByteArray?): List<String> {
        if (bytes == null) return emptyList()
        val parser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }
        val result = ArrayList<String>()
        var current = StringBuilder()
        var inside = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == "si") { current = StringBuilder(); inside = true }
                    else if (parser.name == "t" && inside) current.append(parser.nextText())
                XmlPullParser.END_TAG -> if (parser.name == "si") { result.add(current.toString()); inside = false }
            }
            event = parser.eventType
        }
        return result
    }

    private fun parseSheetTargets(workbook: ByteArray?, rels: ByteArray?): List<Pair<String, String>> {
        if (workbook == null || rels == null) return emptyList()
        val targets = LinkedHashMap<String, String>()
        val relParser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(rels), "UTF-8") }
        var event = relParser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && relParser.name == "Relationship") {
                targets[relParser.getAttributeValue(null, "Id").orEmpty()] = relParser.getAttributeValue(null, "Target").orEmpty()
            }
            event = relParser.next()
        }
        val result = ArrayList<Pair<String, String>>()
        val parser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(workbook), "UTF-8") }
        event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = parser.getAttributeValue(null, "name") ?: "Sheet${result.size + 1}"
                val relId = (0 until parser.attributeCount).mapNotNull { index ->
                    if (parser.getAttributeName(index).endsWith(":id") || parser.getAttributeName(index) == "id") parser.getAttributeValue(index) else null
                }.firstOrNull().orEmpty()
                val target = targets[relId].orEmpty().removePrefix("/").let { if (it.startsWith("xl/")) it else "xl/$it" }
                if (target.isNotBlank()) result.add(name to target)
            }
            event = parser.next()
        }
        return result
    }

    private fun parseSheet(bytes: ByteArray, shared: List<String>): String {
        val parser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }
        val rows = ArrayList<MutableMap<Int, String>>()
        var row: MutableMap<Int, String>? = null
        var cellRef = ""
        var cellType = ""
        var value = ""
        var formula = ""
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> row = sortedMapOf()
                    "c" -> { cellRef = parser.getAttributeValue(null, "r").orEmpty(); cellType = parser.getAttributeValue(null, "t").orEmpty(); value = ""; formula = "" }
                    "v" -> value = parser.nextText()
                    "t" -> if (cellType == "inlineStr") value = parser.nextText()
                    "f" -> formula = parser.nextText()
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "c" -> {
                        val col = cellColumn(cellRef)
                        val decoded = if (cellType == "s") shared.getOrNull(value.toIntOrNull() ?: -1).orEmpty() else value
                        row?.set(col, decoded.ifBlank { if (formula.isNotBlank()) "=$formula" else "" })
                    }
                    "row" -> { rows.add(row ?: sortedMapOf()); row = null }
                }
            }
            event = parser.eventType
        }
        val width = rows.maxOfOrNull { it.keys.maxOrNull() ?: -1 }?.plus(1) ?: 0
        return rows.take(MAX_TABLE_ROWS).joinToString("\n") { cells ->
            (0 until width).joinToString("\t") { cells[it].orEmpty() }
        } + if (rows.size > MAX_TABLE_ROWS) "\n[仅显示前 $MAX_TABLE_ROWS 行]" else ""
    }

    private fun parseDelimited(text: String, delimiter: Char): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '"' && quoted && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == delimiter && !quoted -> { row.add(cell.toString()); cell.setLength(0) }
                (c == '\n' || c == '\r') && !quoted -> {
                    row.add(cell.toString()); cell.setLength(0); rows.add(row); row = ArrayList()
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }

    private fun zipDocument(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> entries.forEach { (name, text) ->
            zip.putNextEntry(java.util.zip.ZipEntry(name))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        } }
        return out.toByteArray()
    }

    private fun xmlEscape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    private fun csvEscape(value: String, delimiter: Char): String = if (value.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) "\"${value.replace("\"", "\"\"")}\"" else value
    private fun cellColumn(ref: String): Int { var value = 0; ref.takeWhile { it.isLetter() }.uppercase().forEach { value = value * 26 + (it - 'A' + 1) }; return value - 1 }
    private fun columnName(index: Int): String { var n = index + 1; val out = StringBuilder(); while (n > 0) { val r = (n - 1) % 26; out.append(('A'.code + r).toChar()); n = (n - 1) / 26 }; return out.reverse().toString() }

    companion object {
        private const val MAX_PDF_PAGES = 12
        private const val MAX_TEXT_BYTES = 1_000_000
        private const val MAX_TABLE_ROWS = 200
        private const val MAX_FORMATTED_TEXT = 80_000
        private const val MAX_ZIP_ENTRY = 4 * 1024 * 1024
        private const val MAX_ZIP_TOTAL = 16 * 1024 * 1024
    }
}
