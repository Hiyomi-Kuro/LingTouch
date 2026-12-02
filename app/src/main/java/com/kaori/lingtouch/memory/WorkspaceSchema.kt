package com.kaori.lingtouch.memory

import android.database.sqlite.SQLiteDatabase

object WorkspaceSchema {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS work_runs(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                user_message_id INTEGER NOT NULL,
                goal TEXT NOT NULL,
                model TEXT NOT NULL,
                work_uri TEXT NOT NULL,
                work_name TEXT NOT NULL,
                refs_context TEXT NOT NULL DEFAULT '',
                max_tool_calls INTEGER NOT NULL DEFAULT 60,
                tool_calls INTEGER NOT NULL DEFAULT 0,
                plan TEXT NOT NULL DEFAULT '',
                current_action TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                FOREIGN KEY(session_id) REFERENCES chat_sessions(id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS work_file_undo(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                group_id TEXT NOT NULL,
                session_id INTEGER NOT NULL,
                workspace_uri TEXT NOT NULL,
                path TEXT NOT NULL,
                existed_before INTEGER NOT NULL,
                before_bytes BLOB,
                after_sha256 TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(session_id) REFERENCES chat_sessions(id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_work_runs_session ON work_runs(session_id, updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_work_undo_group ON work_file_undo(group_id, id)")
    }
}
