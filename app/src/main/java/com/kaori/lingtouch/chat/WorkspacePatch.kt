package com.kaori.lingtouch.chat

/** A text patch is accepted only when its context matches the current file exactly. */
data class WorkspacePatch(val path: String, val expectedSha256: String, val unifiedDiff: String)

object WorkspacePatchEngine {
    private data class Hunk(val oldStart: Int, val oldLines: List<String>, val newLines: List<String>)

    fun apply(original: String, patch: String): String {
        val source = original.split('\n')
        val patchLines = patch.replace("\r\n", "\n").split('\n')
        val hunks = parse(patchLines)
        require(hunks.isNotEmpty()) { "补丁中没有有效的 @@ 区块" }
        val out = ArrayList<String>(source.size)
        var cursor = 0
        for (hunk in hunks) {
            val expected = (hunk.oldStart - 1).coerceIn(cursor, source.size)
            val match = findMatch(source, hunk.oldLines, expected, cursor)
                ?: throw IllegalStateException("补丁上下文与当前文件不匹配（原行 ${hunk.oldStart}）")
            while (cursor < match) out.add(source[cursor++])
            out.addAll(hunk.newLines)
            cursor += hunk.oldLines.size
        }
        while (cursor < source.size) out.add(source[cursor++])
        val result = out.joinToString("\n")
        return if (original.endsWith('\n') && !result.endsWith('\n')) "$result\n" else result
    }

    private fun findMatch(source: List<String>, old: List<String>, expected: Int, minimum: Int): Int? {
        if (old.isEmpty()) return expected
        fun matches(at: Int): Boolean = at >= minimum && at + old.size <= source.size &&
            old.indices.all { source[at + it] == old[it] }
        if (matches(expected)) return expected
        val matches = (minimum..(source.size - old.size).coerceAtLeast(minimum))
            .filter(::matches)
        return matches.singleOrNull()
    }

    private fun parse(lines: List<String>): List<Hunk> {
        val result = ArrayList<Hunk>()
        var index = 0
        while (index < lines.size) {
            val header = lines[index]
            if (!header.startsWith("@@")) {
                index++
                continue
            }
            val start = Regex("@@\\s+-(\\d+)(?:,\\d+)?\\s+\\+(\\d+)(?:,\\d+)?\\s+@@").find(header)
                ?: throw IllegalArgumentException("补丁区块头无效：$header")
            val oldStart = start.groupValues[1].toInt()
            index++
            val old = ArrayList<String>()
            val new = ArrayList<String>()
            while (index < lines.size && !lines[index].startsWith("@@")) {
                val line = lines[index++]
                if (line.startsWith("\\ No newline")) continue
                if (line.isEmpty() && index == lines.size) break
                when (line.firstOrNull()) {
                    ' ' -> { old.add(line.drop(1)); new.add(line.drop(1)) }
                    '-' -> old.add(line.drop(1))
                    '+' -> new.add(line.drop(1))
                    else -> throw IllegalArgumentException("补丁行必须以空格、+ 或 - 开头")
                }
            }
            result.add(Hunk(oldStart, old, new))
        }
        return result
    }

    fun preview(path: String, before: String?, after: String, maxChars: Int = 6000): String = buildString {
        append("--- ").append(path).append("（原内容）\n")
        if (before == null) append("（新建文件）\n") else {
            before.lineSequence().take(40).forEach { append("- ").append(it).append('\n') }
        }
        append("+++ ").append(path).append("（修改后）\n")
        after.lineSequence().take(40).forEach { append("+ ").append(it).append('\n') }
        if (length > maxChars) setLength(maxChars)
    }
}
