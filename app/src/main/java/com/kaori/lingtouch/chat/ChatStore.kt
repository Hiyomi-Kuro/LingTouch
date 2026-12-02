package com.kaori.lingtouch.chat

import android.content.ContentValues
import android.database.Cursor
import com.kaori.lingtouch.memory.LingTouchDb
import java.util.UUID

/** Persistence for chat sessions, messages, resumable work runs and file undo snapshots. */
class ChatStore(private val db: LingTouchDb) {

    fun createSession(mode: ChatMode, title: String, model: String, workUri: String, workName: String, taskId: Long = -1): ChatSession {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("mode", mode.name); put("title", title.take(120).ifBlank { "新对话" })
            put("model", model.trim()); put("work_uri", workUri); put("work_name", workName)
            put("task_id", taskId); put("created_at", now); put("updated_at", now)
        }
        val id = db.writableDatabase.insert("chat_sessions", null, values)
        return ChatSession(id, mode, title, model, workUri, workName, taskId, now, now)
    }

    fun updateSession(session: ChatSession) {
        val values = ContentValues().apply {
            put("mode", session.mode.name); put("title", session.title.take(120).ifBlank { "新对话" })
            put("model", session.model.trim()); put("work_uri", session.workUri); put("work_name", session.workName)
            put("task_id", session.taskId); put("updated_at", session.updatedAt)
        }
        db.writableDatabase.update("chat_sessions", values, "id=?", arrayOf(session.id.toString()))
    }

    fun touch(id: Long, title: String? = null) {
        val values = ContentValues().apply {
            put("updated_at", System.currentTimeMillis())
            if (title != null) put("title", title.take(120))
        }
        db.writableDatabase.update("chat_sessions", values, "id=?", arrayOf(id.toString()))
    }

    fun setTaskId(sessionId: Long, taskId: Long) {
        val values = ContentValues().apply { put("task_id", taskId); put("updated_at", System.currentTimeMillis()) }
        db.writableDatabase.update("chat_sessions", values, "id=?", arrayOf(sessionId.toString()))
    }

    fun session(id: Long): ChatSession? = if (id <= 0) null else db.readableDatabase.rawQuery(
        "SELECT * FROM chat_sessions WHERE id=? LIMIT 1", arrayOf(id.toString())
    ).use { cursor -> if (cursor.moveToFirst()) readSession(cursor) else null }

    fun latest(mode: ChatMode): ChatSession? = db.readableDatabase.rawQuery(
        "SELECT * FROM chat_sessions WHERE mode=? ORDER BY updated_at DESC LIMIT 1", arrayOf(mode.name)
    ).use { cursor -> if (cursor.moveToFirst()) readSession(cursor) else null }

    fun sessions(mode: ChatMode, limit: Int = 100): List<ChatSession> = db.readableDatabase.rawQuery(
        "SELECT * FROM chat_sessions WHERE mode=? ORDER BY updated_at DESC LIMIT ?", arrayOf(mode.name, limit.toString())
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(readSession(cursor)) } }

    fun deleteSession(id: Long) { if (id > 0) db.writableDatabase.delete("chat_sessions", "id=?", arrayOf(id.toString())) }

    fun addMessage(sessionId: Long, role: String, content: String, reasoning: String = "", meta: String? = null): ChatMessage {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("session_id", sessionId); put("role", role); put("content", content)
            put("reasoning", reasoning); put("meta", meta); put("created_at", now)
        }
        val id = db.writableDatabase.insert("chat_messages", null, values)
        touch(sessionId)
        return ChatMessage(id, sessionId, role, content, reasoning, meta, now)
    }

    fun updateMessage(id: Long, content: String, reasoning: String, meta: String? = null) {
        if (id <= 0) return
        val values = ContentValues().apply { put("content", content); put("reasoning", reasoning); put("meta", meta) }
        db.writableDatabase.update("chat_messages", values, "id=?", arrayOf(id.toString()))
    }

    fun messages(sessionId: Long): List<ChatMessage> = db.readableDatabase.rawQuery(
        "SELECT * FROM chat_messages WHERE session_id=? ORDER BY id ASC", arrayOf(sessionId.toString())
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(readMessage(cursor)) } }

    fun clearMessages(sessionId: Long) {
        db.writableDatabase.delete("chat_messages", "session_id=?", arrayOf(sessionId.toString()))
        touch(sessionId)
    }

    fun modeMemory(mode: ChatMode): String = db.readableDatabase.rawQuery(
        "SELECT content FROM mode_memory WHERE mode=? LIMIT 1", arrayOf(mode.name)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }

    fun setModeMemory(mode: ChatMode, content: String) {
        val values = ContentValues().apply { put("mode", mode.name); put("content", content); put("updated_at", System.currentTimeMillis()) }
        db.writableDatabase.insertWithOnConflict("mode_memory", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun createWorkRun(session: ChatSession, userMessageId: Long, goal: String, model: String, refsContext: String, maxCalls: Int): WorkRun {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("session_id", session.id); put("user_message_id", userMessageId); put("goal", goal)
            put("model", model); put("work_uri", session.workUri); put("work_name", session.workName)
            put("refs_context", refsContext); put("max_tool_calls", maxCalls.coerceIn(1, 500))
            put("status", WorkRunStatus.RUNNING.name); put("created_at", now); put("updated_at", now)
        }
        val id = db.writableDatabase.insert("work_runs", null, values)
        return workRun(id) ?: throw IllegalStateException("无法创建工作任务记录")
    }

    fun workRun(id: Long): WorkRun? = db.readableDatabase.rawQuery(
        "SELECT * FROM work_runs WHERE id=? LIMIT 1", arrayOf(id.toString())
    ).use { cursor -> if (cursor.moveToFirst()) readWorkRun(cursor) else null }

    fun latestWorkRun(sessionId: Long): WorkRun? = db.readableDatabase.rawQuery(
        "SELECT * FROM work_runs WHERE session_id=? ORDER BY updated_at DESC, id DESC LIMIT 1", arrayOf(sessionId.toString())
    ).use { cursor -> if (cursor.moveToFirst()) readWorkRun(cursor) else null }

    fun resumableWorkRun(sessionId: Long): WorkRun? = db.readableDatabase.rawQuery(
        "SELECT * FROM work_runs WHERE session_id=? AND status IN ('PAUSED','WAITING_USER','INTERRUPTED','RUNNING','FAILED') ORDER BY updated_at DESC, id DESC LIMIT 1",
        arrayOf(sessionId.toString())
    ).use { cursor -> if (cursor.moveToFirst()) readWorkRun(cursor) else null }

    fun updateWorkRun(runId: Long, status: WorkRunStatus, calls: Int? = null, plan: String? = null, action: String? = null, maxCalls: Int? = null) {
        val values = ContentValues().apply {
            put("status", status.name); put("updated_at", System.currentTimeMillis())
            if (calls != null) put("tool_calls", calls)
            if (plan != null) put("plan", plan.take(12_000))
            if (action != null) put("current_action", action.take(300))
            if (maxCalls != null) put("max_tool_calls", maxCalls.coerceIn(5, 500))
        }
        db.writableDatabase.update("work_runs", values, "id=?", arrayOf(runId.toString()))
    }

    fun markInterruptedWorkRuns() {
        val values = ContentValues().apply { put("status", WorkRunStatus.INTERRUPTED.name); put("updated_at", System.currentTimeMillis()) }
        db.writableDatabase.update("work_runs", values, "status IN (?,?)", arrayOf(WorkRunStatus.RUNNING.name, WorkRunStatus.WAITING_USER.name))
    }

    fun recordFileUndo(sessionId: Long, workspaceUri: String, path: String, before: ByteArray?, existed: Boolean, afterSha256: String, groupId: String = UUID.randomUUID().toString()): String {
        val values = ContentValues().apply {
            put("group_id", groupId); put("session_id", sessionId); put("workspace_uri", workspaceUri)
            put("path", path); put("existed_before", if (existed) 1 else 0); put("before_bytes", before)
            put("after_sha256", afterSha256); put("created_at", System.currentTimeMillis())
        }
        db.writableDatabase.insert("work_file_undo", null, values)
        return groupId
    }

    fun latestUndoGroup(sessionId: Long, workspaceUri: String): List<FileUndoEntry> {
        val group = db.readableDatabase.rawQuery(
            "SELECT group_id FROM work_file_undo WHERE session_id=? AND workspace_uri=? ORDER BY id DESC LIMIT 1",
            arrayOf(sessionId.toString(), workspaceUri)
        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return emptyList()
        return db.readableDatabase.rawQuery(
            "SELECT * FROM work_file_undo WHERE group_id=? ORDER BY id", arrayOf(group)
        ).use { cursor -> buildList {
            while (cursor.moveToNext()) add(
                FileUndoEntry(cursor.getLong(cursor.getColumnIndexOrThrow("id")), group,
                    cursor.getString(cursor.getColumnIndexOrThrow("path")),
                    cursor.getInt(cursor.getColumnIndexOrThrow("existed_before")) != 0,
                    cursor.getBlob(cursor.getColumnIndexOrThrow("before_bytes")),
                    cursor.getString(cursor.getColumnIndexOrThrow("after_sha256")))
            )
        } }
    }

    fun deleteUndoGroup(groupId: String) { db.writableDatabase.delete("work_file_undo", "group_id=?", arrayOf(groupId)) }

    private fun readSession(cursor: Cursor): ChatSession = ChatSession(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        mode = ChatMode.from(cursor.getString(cursor.getColumnIndexOrThrow("mode"))),
        title = cursor.getString(cursor.getColumnIndexOrThrow("title")).orEmpty(),
        model = cursor.getString(cursor.getColumnIndexOrThrow("model")).orEmpty(),
        workUri = cursor.getString(cursor.getColumnIndexOrThrow("work_uri")).orEmpty(),
        workName = cursor.getString(cursor.getColumnIndexOrThrow("work_name")).orEmpty(),
        taskId = cursor.getLong(cursor.getColumnIndexOrThrow("task_id")),
        createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
        updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"))
    )

    private fun readMessage(cursor: Cursor): ChatMessage = ChatMessage(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")), sessionId = cursor.getLong(cursor.getColumnIndexOrThrow("session_id")),
        role = cursor.getString(cursor.getColumnIndexOrThrow("role")).orEmpty(),
        content = cursor.getString(cursor.getColumnIndexOrThrow("content")).orEmpty(),
        reasoning = cursor.getString(cursor.getColumnIndexOrThrow("reasoning")).orEmpty(),
        meta = cursor.getString(cursor.getColumnIndexOrThrow("meta")), createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at"))
    )

    private fun readWorkRun(cursor: Cursor): WorkRun = WorkRun(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")), sessionId = cursor.getLong(cursor.getColumnIndexOrThrow("session_id")),
        userMessageId = cursor.getLong(cursor.getColumnIndexOrThrow("user_message_id")),
        goal = cursor.getString(cursor.getColumnIndexOrThrow("goal")).orEmpty(), model = cursor.getString(cursor.getColumnIndexOrThrow("model")).orEmpty(),
        workUri = cursor.getString(cursor.getColumnIndexOrThrow("work_uri")).orEmpty(), workName = cursor.getString(cursor.getColumnIndexOrThrow("work_name")).orEmpty(),
        refsContext = cursor.getString(cursor.getColumnIndexOrThrow("refs_context")).orEmpty(),
        maxToolCalls = cursor.getInt(cursor.getColumnIndexOrThrow("max_tool_calls")), toolCalls = cursor.getInt(cursor.getColumnIndexOrThrow("tool_calls")),
        plan = cursor.getString(cursor.getColumnIndexOrThrow("plan")).orEmpty(), currentAction = cursor.getString(cursor.getColumnIndexOrThrow("current_action")).orEmpty(),
        status = runCatching { WorkRunStatus.valueOf(cursor.getString(cursor.getColumnIndexOrThrow("status"))) }.getOrDefault(WorkRunStatus.INTERRUPTED),
        createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")), updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"))
    )
}
