package com.kaori.lingtouch.chat

import android.provider.DocumentsContract
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID

/** SAF-scoped file tools, transactional text patches and per-session undo history. */
class WorkspaceFileActions(
    private val files: WorkFileTools,
    private val store: ChatStore,
    private val sessionId: Long
) {
    suspend fun execute(name: String, args: JSONObject): String = when (name) {
        "list_files" -> list(args.optString("path"), args.optString("pattern", "*"))
        "read_file" -> read(args)
        "read_lines" -> readLines(args)
        "batch_read" -> batchRead(args)
        "write_file" -> writeFile(args)
        "edit_file" -> editFile(args)
        "preview_patch" -> previewPatch(parsePatches(args))
        "apply_patch" -> applyPatch(parsePatches(args))
        "delete_file" -> deleteFile(args)
        "undo_last_change" -> undoLast()
        "search_files" -> files.search(args.optString("query"), args.optString("path"), args.optInt("max", 80).coerceIn(1, 200))
        "find_files" -> findFiles(args)
        "file_info" -> fileInfo(args.optString("path"))
        "mkdir" -> makeDirectory(args.optString("path"))
        "copy_file" -> copyFile(args.optString("path"), args.optString("destination"))
        "move_file" -> moveFile(args.optString("path"), args.optString("destination"))
        "rename_file" -> renameFile(args.optString("path"), args.optString("new_name"))
        "preview_file" -> previewFile(args.optString("path"))
        "project_context" -> WorkspaceContext.build(files, args.optString("path"))
        "create_document" -> createDocument(args)
        else -> "未知工具：$name"
    }

    /** Moves a selected batch into a destination while recording one grouped undo action. */
    suspend fun moveFiles(paths: List<String>, destinationRoot: String): String = withContext(Dispatchers.IO) {
        val normalized = paths.map(WorkFileTools::normalize)
        require(normalized.isNotEmpty() && normalized.size <= 400) { "一次最多移动 400 个文件" }
        require(normalized.distinct().size == normalized.size) { "移动清单中存在重复路径" }
        val destination = WorkFileTools.normalize(destinationRoot)
        require(destination.isNotBlank()) { "归档目录不能为空" }
        data class PreparedMove(
            val path: String,
            val destinationPath: String,
            val source: WorkFileTools.Entry,
            val sourceParent: WorkFileTools.Entry,
            val targetParent: WorkFileTools.Entry,
            val before: ByteArray,
            val sha256: String
        )
        data class CompletedMove(val item: PreparedMove, val movedUri: android.net.Uri)

        val prepared = ArrayList<PreparedMove>(normalized.size)
        var snapshotBytes = 0L
        for (path in normalized) {
            require(path != destination && !path.startsWith("${destination}/")) { "不能把归档目录中的文件再次归档：${path}" }
            val source = files.resolve(path)
            require(!source.isDir) { "暂不支持移动目录：${path}" }
            if (source.size > MAX_UNDO_BYTES) throw IllegalStateException("文件超过移动撤销快照上限 4MB：${path}")
            val destinationPath = "${destination}/${path}"
            if (exists(destinationPath)) throw IllegalStateException("归档目标已存在：${destinationPath}")
            val before = readBytes(path)
            snapshotBytes += before.size
            if (snapshotBytes > MAX_BATCH_UNDO_BYTES) throw IllegalStateException("本批移动的撤销快照超过 64 MB")
            val sourceParent = files.resolve(path.substringBeforeLast('/', ""))
            val targetParent = files.ensureDirectory(destinationPath.substringBeforeLast('/'))
            prepared.add(PreparedMove(path, destinationPath, source, sourceParent, targetParent, before, sha256(before)))
        }

        val group = UUID.randomUUID().toString()
        val moved = ArrayList<CompletedMove>()
        try {
            for (item in prepared) {
                store.recordFileUndo(sessionId, files.treeUri.toString(), item.path, item.before, true, "", group)
                store.recordFileUndo(sessionId, files.treeUri.toString(), item.destinationPath, null, false, item.sha256, group)
                val movedUri = DocumentsContract.moveDocument(
                    files.resolver, item.source.uri, item.sourceParent.uri, item.targetParent.uri
                ) ?: throw IllegalStateException("当前目录服务拒绝移动：${item.path}")
                moved.add(CompletedMove(item, movedUri))
                if (exists(item.path) || !exists(item.destinationPath) || hash(item.destinationPath) != item.sha256) {
                    throw IllegalStateException("移动后校验失败：${item.path}")
                }
            }
        } catch (failure: Throwable) {
            val rollbackErrors = ArrayList<String>()
            for (completed in moved.asReversed()) {
                val item = completed.item
                runCatching {
                    val current = runCatching { files.resolve(item.destinationPath) }.getOrNull()
                    if (current == null && exists(item.path) && hash(item.path) == item.sha256) return@runCatching
                    val uri = current?.uri ?: completed.movedUri
                    DocumentsContract.moveDocument(files.resolver, uri, item.targetParent.uri, item.sourceParent.uri)
                        ?: throw IllegalStateException("系统拒绝恢复文件")
                    if (!exists(item.path) || exists(item.destinationPath) || hash(item.path) != item.sha256) {
                        throw IllegalStateException("恢复后校验失败")
                    }
                }.onFailure { rollbackErrors.add("${item.path}：${it.message}") }
            }
            if (rollbackErrors.isEmpty()) {
                store.deleteUndoGroup(group)
                throw failure
            }
            throw IllegalStateException(
                "批量移动中断，部分文件未能自动恢复；撤销记录已保留，可在文件改动面板中撤销：${rollbackErrors.joinToString("；")}",
                failure
            )
        }
        "已按清单移动 ${prepared.size} 个文件到 ${destination}；可在文件改动面板中撤销"
    }

    suspend fun confirmationPreview(name: String, args: JSONObject): String? = when (name) {
        "apply_patch" -> previewPatch(parsePatches(args))
        "delete_file" -> {
            val path = args.optString("path")
            "将删除工作区文件：$path\n${fileInfo(path)}"
        }
        "mkdir" -> "将创建工作区目录：${WorkFileTools.normalize(args.optString("path"))}"
        "write_file", "edit_file", "create_document" -> {
            val path = WorkFileTools.normalize(args.optString("path"))
            val hasBefore = exists(path)
            val before = if (hasBefore) runCatching { files.read(path, "text", MAX_EDIT_BYTES) }.getOrNull() else null
            val after = when (name) {
                "write_file" -> if (args.optString("encoding").equals("base64", true)) "Base64 文件内容（${args.optString("content").length} 个字符）" else args.optString("content")
                "edit_file" -> {
                    val source = before ?: throw IllegalArgumentException("无法以文本方式预览和编辑 $path")
                    val find = args.optString("find")
                    require(find.isNotEmpty()) { "find 不能为空" }
                    require(source.contains(find)) { "文件中找不到指定文本" }
                    if (args.optBoolean("all")) source.replace(find, args.optString("replace"))
                    else source.replaceFirst(find, args.optString("replace"))
                }
                else -> "将生成 ${args.optString("format")} 文件；内容预览：\n${args.optString("content").ifBlank { args.optJSONArray("rows")?.toString().orEmpty() }.take(1800)}"
            }
            if (hasBefore && before == null) {
                "将覆盖 $path（现有文件不可读取为文本）。\n${runCatching { files.info(path) }.getOrDefault("")}\n写入内容：\n${after.take(1_800)}"
            } else {
                WorkspacePatchEngine.preview(path, before, after, 5_000)
            }
        }
        "move_file", "rename_file", "copy_file" -> "文件操作预览：\n${args.optString("path")} → ${args.optString("destination").ifBlank { args.optString("new_name") }}"
        else -> null
    }

    private suspend fun list(path: String, pattern: String): String {
        val entries = files.list(path.ifBlank { "." }, pattern.ifBlank { "*" })
        return entries.joinToString("\n") { if (it.isDir) "[dir] ${it.path}/" else "${it.path} (${it.size} B, ${it.mime})" }
            .ifBlank { "（空目录）" }
    }

    private suspend fun read(args: JSONObject): String {
        val path = args.optString("path")
        val start = args.optInt("start_line", 0)
        val content = if (start > 0) readLines(args) else files.read(
            path, args.optString("encoding").ifBlank { "auto" }, args.optInt("max_bytes", 240_000).coerceIn(1_000, 1_000_000)
        )
        val hash = hash(path)
        return "[path=$path sha256=$hash]\n$content"
    }

    private suspend fun readLines(args: JSONObject): String {
        val path = args.optString("path")
        val start = args.optInt("start_line", 1).coerceAtLeast(1)
        val end = args.optInt("end_line", start + 199).coerceIn(start, start + 999)
        val content = files.read(path, "text", MAX_EDIT_BYTES)
        val lines = content.split('\n')
        if (start > lines.size) throw IllegalArgumentException("起始行超出文件范围（共 ${lines.size} 行）")
        val last = minOf(end, lines.size)
        val body = (start..last).joinToString("\n") { "$it: ${lines[it - 1]}" }
        return "[path=$path sha256=${hash(path)} lines=$start-$last/${lines.size}]\n$body"
    }

    private suspend fun batchRead(args: JSONObject): String {
        val paths = args.optJSONArray("paths") ?: throw IllegalArgumentException("paths 必须是数组")
        require(paths.length() in 1..20) { "batch_read 一次需要 1–20 个路径" }
        return buildString {
            for (i in 0 until paths.length()) {
                val path = paths.optString(i)
                val result = runCatching { read(JSONObject().put("path", path).put("max_bytes", 40_000)) }
                    .getOrElse { "读取失败：${it.message}" }
                append("### ").append(path).append('\n').append(result).append("\n\n")
            }
        }.take(240_000)
    }

    private suspend fun writeFile(args: JSONObject): String {
        val path = args.optString("path")
        val encoding = args.optString("encoding", "text").lowercase()
        val bytes = if (encoding == "base64") Base64.decode(args.optString("content"), Base64.DEFAULT)
            else args.optString("content").toByteArray(Charsets.UTF_8)
        return writeTransactional(path, bytes, args.optString("expected_sha256"))
    }

    private suspend fun editFile(args: JSONObject): String {
        val path = args.optString("path")
        val before = files.read(path, "text", MAX_EDIT_BYTES)
        val find = args.optString("find")
        require(find.isNotEmpty()) { "find 不能为空" }
        val count = WorkFileTools.countOccurrences(before, find)
        if (count == 0) throw IllegalStateException("文件中找不到指定文本")
        val after = if (args.optBoolean("all")) before.replace(find, args.optString("replace"))
            else before.replaceFirst(find, args.optString("replace"))
        return writeTransactional(path, after.toByteArray(Charsets.UTF_8), args.optString("expected_sha256")) + "；替换 ${if (args.optBoolean("all")) count else 1} 处"
    }

    private data class PreparedPatch(val path: String, val before: ByteArray?, val after: ByteArray, val expectedHash: String)

    private suspend fun preparePatches(patches: List<WorkspacePatch>): List<PreparedPatch> {
        require(patches.isNotEmpty() && patches.size <= 20) { "一次补丁需要 1–20 个文件" }
        require(patches.map { WorkFileTools.normalize(it.path) }.distinct().size == patches.size) { "补丁中存在重复路径" }
        return patches.map { patch ->
            val path = WorkFileTools.normalize(patch.path)
            val exists = exists(path)
            val before = if (exists) readBytes(path) else null
            if (before != null && WorkFileTools.looksBinary(before)) throw IllegalArgumentException("文本补丁不能应用于二进制文件：$path")
            val currentHash = before?.let(::sha256).orEmpty()
            if (exists && patch.expectedSha256.isBlank()) throw IllegalArgumentException("$path 缺少 expected_sha256；请先读取文件")
            if (patch.expectedSha256.isNotBlank() && patch.expectedSha256 != currentHash) {
                throw IllegalStateException("$path 在读取后已发生变化，请重新读取并生成补丁")
            }
            val original = before?.toString(Charsets.UTF_8).orEmpty()
            val updated = WorkspacePatchEngine.apply(original, patch.unifiedDiff)
            PreparedPatch(path, before, updated.toByteArray(Charsets.UTF_8), currentHash)
        }
    }

    private suspend fun previewPatch(patches: List<WorkspacePatch>): String {
        val prepared = preparePatches(patches)
        return prepared.joinToString("\n\n") {
            WorkspacePatchEngine.preview(it.path, it.before?.toString(Charsets.UTF_8), it.after.toString(Charsets.UTF_8), 4000)
        }.take(12_000)
    }

    private suspend fun applyPatch(patches: List<WorkspacePatch>): String {
        val prepared = preparePatches(patches)
        return applyPrepared(prepared, "已应用 ${prepared.size} 个文件补丁")
    }

    private fun parsePatches(args: JSONObject): List<WorkspacePatch> {
        val array: JSONArray = args.optJSONArray("patches") ?: throw IllegalArgumentException("patches 必须是数组")
        return (0 until array.length()).map { i ->
            val item = array.optJSONObject(i) ?: throw IllegalArgumentException("patches[$i] 格式无效")
            WorkspacePatch(item.optString("path"), item.optString("expected_sha256"), item.optString("diff"))
        }
    }

    private suspend fun applyPrepared(prepared: List<PreparedPatch>, summary: String): String = withContext(Dispatchers.IO) {
        val group = UUID.randomUUID().toString()
        prepared.forEach { item ->
            store.recordFileUndo(sessionId, files.treeUri.toString(), item.path, item.before, item.before != null, sha256(item.after), group)
        }
        val changed = ArrayList<PreparedPatch>()
        try {
            prepared.forEach { item ->
                if (item.expectedHash.isNotBlank() && exists(item.path) && hash(item.path) != item.expectedHash) {
                    throw IllegalStateException("${item.path} 写入前发生变化，已取消补丁")
                }
                changed.add(item)
                writeBytes(item.path, item.after)
                if (hash(item.path) != sha256(item.after)) throw IllegalStateException("写入后校验失败：${item.path}")
            }
            "$summary；可用 undo_last_change 撤销"
        } catch (t: Throwable) {
            changed.asReversed().forEach { item -> runCatching { if (item.before != null) writeBytes(item.path, item.before) else if (exists(item.path)) DocumentsContract.deleteDocument(files.resolver, files.resolve(item.path).uri) } }
            store.deleteUndoGroup(group)
            throw t
        }
    }

    private suspend fun writeTransactional(path: String, after: ByteArray, expectedHash: String): String {
        require(after.size <= MAX_WRITE_BYTES) { "单次写入不能超过 16MB" }
        val normalized = WorkFileTools.normalize(path)
        require(normalized.isNotBlank()) { "文件路径不能为空" }
        val exists = exists(normalized)
        val before = if (exists) readBytes(normalized) else null
        val beforeHash = before?.let(::sha256).orEmpty()
        if (exists && expectedHash.isBlank()) throw IllegalArgumentException("覆盖文件必须携带 expected_sha256；请先 read_file 或 file_info")
        if (exists && expectedHash != beforeHash) throw IllegalStateException("文件已变化，请重新读取后再修改")
        val prepared = PreparedPatch(normalized, before, after, beforeHash)
        return applyPrepared(listOf(prepared), "已写入 $normalized（${after.size} 字节）")
    }

    private suspend fun deleteFile(args: JSONObject): String = withContext(Dispatchers.IO) {
        val path = WorkFileTools.normalize(args.optString("path"))
        val entry = files.resolve(path)
        if (entry.isDir) {
            if (files.children(entry.docId).isNotEmpty()) throw IllegalStateException("目录非空，拒绝递归删除：$path")
            throw IllegalStateException("暂不支持删除目录，请先移动或清空目录内容")
        }
        if (entry.size > MAX_UNDO_BYTES) throw IllegalStateException("文件超过撤销快照上限 4MB，未删除")
        val before = files.readLimited(entry, MAX_UNDO_BYTES)
        val expected = args.optString("expected_sha256")
        if (expected.isBlank() || expected != sha256(before)) throw IllegalStateException("删除前必须携带当前 expected_sha256；请先读取文件")
        val group = UUID.randomUUID().toString()
        store.recordFileUndo(sessionId, files.treeUri.toString(), path, before, true, "", group)
        if (!DocumentsContract.deleteDocument(files.resolver, entry.uri)) {
            store.deleteUndoGroup(group)
            throw IllegalStateException("系统拒绝删除 $path")
        }
        "已删除 $path；可用 undo_last_change 撤销"
    }

    private suspend fun undoLast(): String = withContext(Dispatchers.IO) {
        val entries = store.latestUndoGroup(sessionId, files.treeUri.toString())
        if (entries.isEmpty()) throw IllegalStateException("没有可撤销的文件修改")
        val states = entries.map { item ->
            val present = exists(item.path)
            val currentHash = if (present) hash(item.path) else ""
            val beforeHash = item.beforeBytes?.let(::sha256).orEmpty()
            val matchesAfter = if (item.afterSha256.isBlank()) !present else present && currentHash == item.afterSha256
            val matchesBefore = if (item.existedBefore) present && currentHash == beforeHash else !present
            if (!matchesAfter && !matchesBefore) {
                throw IllegalStateException("${item.path} 在记录修改后又发生变化，拒绝覆盖")
            }
            item to matchesAfter
        }
        val current = entries.associate { it.path to if (exists(it.path)) readBytes(it.path, MAX_WRITE_BYTES) else null }
        try {
            states.asReversed().filter { it.second }.forEach { (item, _) ->
                if (item.existedBefore) writeBytes(item.path, item.beforeBytes ?: ByteArray(0))
                else if (exists(item.path)) {
                    val entry = files.resolve(item.path)
                    DocumentsContract.deleteDocument(files.resolver, entry.uri)
                }
            }
            store.deleteUndoGroup(entries.first().groupId)
            "已撤销最近一次文件修改（${states.count { it.second }} 个文件）"
        } catch (t: Throwable) {
            current.forEach { (path, bytes) -> runCatching { if (bytes != null) writeBytes(path, bytes) else if (exists(path)) DocumentsContract.deleteDocument(files.resolver, files.resolve(path).uri) } }
            throw t
        }
    }

    private suspend fun findFiles(args: JSONObject): String = withContext(Dispatchers.IO) {
        val pattern = args.optString("pattern")
        require(pattern.isNotBlank()) { "pattern 不能为空" }
        val startPath = WorkFileTools.normalize(args.optString("path"))
        val start = files.resolve(startPath)
        if (!start.isDir) throw IllegalArgumentException("$startPath 不是目录")
        val queue = ArrayDeque<Pair<String, String>>().apply { add(startPath to start.docId) }
        val found = ArrayList<String>()
        var visited = 0
        val max = args.optInt("max", 200).coerceIn(1, 500)
        while (queue.isNotEmpty() && found.size < max && visited < 1600) {
            val (dirPath, docId) = queue.removeFirst()
            visited++
            for (entry in files.children(docId)) {
                val child = if (dirPath.isBlank()) entry.name else "$dirPath/${entry.name}"
                if (entry.isDir) {
                    if (entry.name.lowercase() !in SKIP_DIRS) queue.add(child to entry.docId)
                } else if (globMatches(child, pattern) || globMatches(entry.name, pattern)) {
                    found.add("$child (${entry.size} B, ${entry.mime})")
                    if (found.size >= max) break
                }
            }
        }
        found.joinToString("\n").ifBlank { "没有匹配文件：$pattern" }
    }

    private suspend fun fileInfo(path: String): String {
        val info = files.info(path)
        val entry = files.resolve(path)
        val hash = if (entry.isDir) "directory" else hash(path)
        return "$info\nsha256=$hash"
    }

    private suspend fun makeDirectory(path: String): String = withContext(Dispatchers.IO) {
        val normalized = WorkFileTools.normalize(path)
        if (normalized.isBlank()) throw IllegalArgumentException("目录路径不能为空")
        files.ensureDirectory(normalized)
        "目录已就绪：$normalized"
    }

    private suspend fun renameFile(path: String, newName: String): String = withContext(Dispatchers.IO) {
        val normalized = WorkFileTools.normalize(path)
        val source = files.resolve(normalized)
        require(!source.isDir && newName.isNotBlank() && '/' !in newName && '\\' !in newName) { "新文件名无效" }
        val parent = normalized.substringBeforeLast('/', "")
        val newPath = if (parent.isBlank()) newName else "$parent/$newName"
        if (exists(newPath)) throw IllegalStateException("目标已存在：$newPath")
        val before = readBytes(normalized)
        val beforeHash = sha256(before)
        val group = recordMoveUndo(normalized, newPath, before, beforeHash)
        val renamed = runCatching { DocumentsContract.renameDocument(files.resolver, source.uri, newName) }.getOrNull()
        if (renamed == null) {
            store.deleteUndoGroup(group)
            throw IllegalStateException("当前目录服务不支持重命名")
        }
        val verified = runCatching { files.displayNameOf(renamed) == newName && hash(newPath) == beforeHash && !exists(normalized) }.getOrDefault(false)
        if (!verified) {
            runCatching { DocumentsContract.renameDocument(files.resolver, renamed, source.name) }
            store.deleteUndoGroup(group)
            throw IllegalStateException("系统未保留新文件名或文件校验失败，已尝试恢复原名")
        }
        "已重命名为 $newPath；可用 undo_last_change 撤销"
    }

    private suspend fun moveFile(path: String, destination: String): String = withContext(Dispatchers.IO) {
        val normalized = WorkFileTools.normalize(path)
        val source = files.resolve(normalized)
        require(!source.isDir) { "暂不支持移动目录" }
        if (source.size > MAX_UNDO_BYTES) throw IllegalStateException("移动撤销快照上限为 4MB")
        val destDir = WorkFileTools.normalize(destination)
        val destPath = if (destDir.isBlank()) source.name else "$destDir/${source.name}"
        if (exists(destPath)) throw IllegalStateException("目标已存在：$destPath")
        val before = readBytes(normalized)
        val beforeHash = sha256(before)
        val sourceParent = files.resolve(normalized.substringBeforeLast('/', ""))
        val targetParent = files.ensureDirectory(destDir)
        val group = recordMoveUndo(normalized, destPath, before, beforeHash)
        val moved = runCatching { DocumentsContract.moveDocument(files.resolver, source.uri, sourceParent.uri, targetParent.uri) }.getOrNull()
        if (moved == null) {
            store.deleteUndoGroup(group)
            throw IllegalStateException("当前目录服务不支持移动")
        }
        val verified = runCatching { hash(destPath) == beforeHash && !exists(normalized) }.getOrDefault(false)
        if (!verified) {
            runCatching { DocumentsContract.moveDocument(files.resolver, moved, targetParent.uri, sourceParent.uri) }
            store.deleteUndoGroup(group)
            throw IllegalStateException("移动后文件校验失败，已尝试恢复原位置")
        }
        "已移动到 $destPath；可用 undo_last_change 撤销"
    }

    private suspend fun copyFile(path: String, destination: String): String = withContext(Dispatchers.IO) {
        val normalized = WorkFileTools.normalize(path)
        val source = files.resolve(normalized)
        require(!source.isDir) { "暂不支持复制目录" }
        if (source.size > MAX_WRITE_BYTES) throw IllegalStateException("复制文件超过 16MB 上限")
        val destDir = WorkFileTools.normalize(destination)
        val destPath = if (destDir.isBlank()) source.name else "$destDir/${source.name}"
        if (exists(destPath)) throw IllegalStateException("目标已存在：$destPath")
        val expectedHash = hash(normalized)
        val parent = files.ensureDirectory(destDir)
        val target = files.createFile(parent, source.name, destPath)
        val group = UUID.randomUUID().toString()
        try {
            store.recordFileUndo(sessionId, files.treeUri.toString(), destPath, null, false, expectedHash, group)
            files.resolver.openInputStream(source.uri)?.use { input ->
                files.resolver.openOutputStream(target, "wt")?.use { output ->
                    val buffer = ByteArray(16_384)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_WRITE_BYTES) throw IllegalStateException("复制文件超过 16MB 上限")
                        output.write(buffer, 0, count)
                    }
                } ?: throw IllegalStateException("无法写入 $destPath")
            } ?: throw IllegalStateException("无法读取 $path")
            if (hash(destPath) != expectedHash) throw IllegalStateException("复制后校验失败：$destPath")
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(files.resolver, target) }
            store.deleteUndoGroup(group)
            throw t
        }
        "已复制到 $destPath；可用 undo_last_change 撤销"
    }

    private suspend fun previewFile(path: String): String {
        val info = fileInfo(path)
        val content = files.read(path, "auto", 120_000)
        return "$info\n\n预览：\n${content.take(20_000)}"
    }

    private suspend fun createDocument(args: JSONObject): String {
        val path = args.optString("path")
        val format = args.optString("format").lowercase().ifBlank { path.substringAfterLast('.', "txt").lowercase() }
        val content = args.optString("content")
        val formats = files.formats ?: throw IllegalStateException("文档生成器不可用")
        val bytes = when (format) {
            "txt", "text", "md", "markdown", "json", "html", "xml" -> content.toByteArray(Charsets.UTF_8)
            "csv" -> formats.createCsv(args.optJSONArray("rows") ?: JSONArray())
            "tsv" -> formats.createCsv(args.optJSONArray("rows") ?: JSONArray(), '\t')
            "docx" -> formats.createDocx(content)
            "xlsx" -> formats.createXlsx(args.optString("sheet", "Sheet1"), args.optJSONArray("rows") ?: JSONArray())
            "pdf" -> formats.createPdf(content)
            else -> throw IllegalArgumentException("支持 txt、md、json、html、xml、csv、tsv、docx、xlsx、pdf；其他格式请用 write_file + base64")
        }
        return writeTransactional(path, bytes, args.optString("expected_sha256"))
    }

    private suspend fun exists(path: String): Boolean = runCatching { files.resolve(path) }.isSuccess

    private suspend fun readBytes(path: String, maxBytes: Int = MAX_UNDO_BYTES): ByteArray {
        val entry = files.resolve(path)
        if (entry.isDir) throw IllegalArgumentException("不能把目录当作文件")
        if (entry.size > maxBytes) throw IllegalStateException("文件超过 ${maxBytes / (1024 * 1024)}MB 读取上限")
        val encoded = files.read(path, "base64", maxBytes)
        return Base64.decode(encoded, Base64.DEFAULT)
    }

    private suspend fun writeBytes(path: String, bytes: ByteArray) {
        files.write(path, Base64.encodeToString(bytes, Base64.NO_WRAP), "base64")
    }

    private suspend fun hash(path: String): String = withContext(Dispatchers.IO) {
        val entry = files.resolve(path)
        if (entry.isDir) throw IllegalArgumentException("目录没有文件哈希")
        val digest = MessageDigest.getInstance("SHA-256")
        val input = files.resolver.openInputStream(entry.uri) ?: throw IllegalStateException("无法读取文件哈希")
        input.use { stream ->
            val buffer = ByteArray(16_384)
            var total = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > 64L * 1024 * 1024) throw IllegalStateException("文件超过 64MB 哈希上限")
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun recordMoveUndo(oldPath: String, newPath: String, before: ByteArray, afterHash: String): String {
        val group = UUID.randomUUID().toString()
        store.recordFileUndo(sessionId, files.treeUri.toString(), oldPath, before, true, "", group)
        store.recordFileUndo(sessionId, files.treeUri.toString(), newPath, null, false, afterHash, group)
        return group
    }

    private suspend fun globMatches(path: String, pattern: String): Boolean = glob(path, pattern)
    private fun glob(value: String, pattern: String): Boolean {
        val input = pattern.replace('\\', '/')
        val candidates = if (input.startsWith("**/")) listOf(input, input.removePrefix("**/")) else listOf(input)
        return candidates.any { candidate ->
            val regex = buildString {
                append('^'); var i = 0
                while (i < candidate.length) {
                    when (val ch = candidate[i]) {
                        '*' -> { if (i + 1 < candidate.length && candidate[i + 1] == '*') { append(".*"); i++ } else append("[^/]*") }
                        '?' -> append("[^/]")
                        else -> { if (ch in ".()[]{}+$^|\\") append('\\'); append(ch) }
                    }; i++
                }; append('$')
            }
            runCatching { Regex(regex, RegexOption.IGNORE_CASE).matches(value.replace('\\', '/')) }.getOrDefault(false)
        }
    }

    companion object {
        private const val MAX_UNDO_BYTES = 4 * 1024 * 1024
        private const val MAX_BATCH_UNDO_BYTES = 64 * 1024 * 1024
        private const val MAX_EDIT_BYTES = 2 * 1024 * 1024
        private const val MAX_WRITE_BYTES = 16 * 1024 * 1024
        private val SKIP_DIRS = setOf(".git", ".gradle", ".kotlin", ".idea", ".tmp", "build", "node_modules", ".cxx", "dist", "out")
    }
}
