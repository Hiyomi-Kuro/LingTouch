package com.kaori.lingtouch.chat

import android.content.Context
import com.kaori.lingtouch.api.ApiErrorKind
import com.kaori.lingtouch.api.ApiMessage
import com.kaori.lingtouch.api.ApiOutcome
import com.kaori.lingtouch.api.ChatOutput
import com.kaori.lingtouch.api.OpenCodeClient
import com.kaori.lingtouch.settings.SettingsRepository
import com.kaori.lingtouch.util.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Runs CHAT and WORK turns. CONTROL mode is still handled by the existing AgentEngine so
 * its verification/risk pipeline is preserved; this engine only owns pure chat and file work.
 */
class ChatEngine(
    private val context: Context,
    private val settings: SettingsRepository,
    private val api: OpenCodeClient,
    private val store: ChatStore
) {
    private val workRunner = WorkTaskRunner(settings, api, store)
    interface Listener {
        fun onStart()
        fun onDelta(text: String, reasoning: String)
        fun onTool(message: ChatMessage)
        fun onDone(message: ChatMessage)
        fun onError(message: String)
        suspend fun confirmFileChange(action: String, preview: String): Boolean = true
        fun onWorkRun(run: WorkRun) {}
    }

    val currentWorkRun: WorkRun? get() = workRunner.currentRun()
    fun resolveModel(override: String): String =
        override.ifBlank { settings.state.value.model }

    suspend fun sendChat(
        session: ChatSession,
        modelOverride: String,
        userMessageId: Long,
        refsContext: String,
        listener: Listener,
        images: List<ByteArray> = emptyList()
    ) {
        val model = resolveModel(modelOverride)
        if (model.isBlank()) {
            listener.onError("未选择模型")
            return
        }
        listener.onStart()
        val history = withContext(Dispatchers.IO) { store.messages(session.id) }
        val memory = withContext(Dispatchers.IO) { store.modeMemory(ChatMode.CHAT) }
        val messages = buildMessages(
            system = ChatPrompts.chat(memory),
            history = history,
            currentUserId = userMessageId,
            refsContext = refsContext,
            currentImages = images
        )
        val outcome = api.chatStream(
            model = model,
            messages = trimForRequest(messages),
            jsonMode = false,
            maxTokens = 4096,
            onDelta = { text, reasoning -> listener.onDelta(text, reasoning) }
        )
        when (outcome) {
            is ApiOutcome.Err -> listener.onError(outcome.error.message)
            is ApiOutcome.Ok -> {
                val value = outcome.value
                val content = value.text.ifBlank {
                    if (value.reasoning.isNotBlank()) "（模型只返回了思考过程，没有最终回答）" else ""
                }
                if (content.isBlank()) {
                    listener.onError("模型返回为空")
                    return
                }
                val saved = withContext(Dispatchers.IO) {
                    store.addMessage(session.id, "assistant", content, value.reasoning)
                }
                listener.onDone(saved)
            }
        }
    }

    suspend fun sendWork(
        session: ChatSession,
        modelOverride: String,
        userMessageId: Long,
        refsContext: String,
        tools: WorkFileTools,
        listener: Listener,
        resumeRunId: Long = 0,
        images: List<ByteArray> = emptyList()
    ) = workRunner.run(
        session, modelOverride, userMessageId, refsContext, tools, listener, resumeRunId, images
    )

    suspend fun pauseWork() = workRunner.pause()
    suspend fun resumeWork() = workRunner.resume()
    suspend fun stopWork() = workRunner.stop()


    // -------------------------------------------------------------- helpers

    private fun buildMessages(
        system: String,
        history: List<ChatMessage>,
        currentUserId: Long,
        refsContext: String,
        currentImages: List<ByteArray> = emptyList()
    ): List<ApiMessage> {
        val messages = ArrayList<ApiMessage>()
        messages.add(ApiMessage("system", system))
        history.takeLast(60).forEach { message ->
            if (message.id == 0L && message.content.isBlank()) return@forEach
            val isCurrent = message.isUser && message.id == currentUserId
            val content = when {
                isCurrent ->
                    listOf(message.content, refsContext)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                message.isUser -> message.content
                message.isAssistant -> message.content
                message.isTool -> "工具结果：\n" + message.content
                else -> ""
            }
            if (content.isBlank()) return@forEach
            messages.add(
                ApiMessage(
                    role = if (message.isAssistant) "assistant" else "user",
                    text = content.take(24_000),
                    images = if (isCurrent) currentImages else emptyList()
                )
            )
        }
        return messages
    }

    private fun parseAction(text: String): JSONObject? {
        if (text.isBlank()) return null
        val cleaned = text.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
    }

    private fun looksLikeJson(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith("{") && trimmed.endsWith("}")
    }

    private suspend fun executeTool(tools: WorkFileTools, name: String, args: JSONObject): String {
        val path = args.optString("path").ifBlank { "" }
        return when (name) {
            "list_files" -> {
                val files = tools.list(path)
                files.joinToString("\n") {
                    if (it.isDir) "[dir] ${it.path}" else "${it.path} (${it.size} B, ${it.mime})"
                }.ifBlank { "（空目录）" }
            }
            "read_file" -> tools.read(
                path = path,
                encoding = args.optString("encoding").ifBlank { "auto" },
                maxBytes = args.optInt("max_bytes", 240_000).coerceIn(1_000, 1_000_000)
            )
            "write_file" -> tools.write(
                path = path,
                content = args.optString("content"),
                encoding = args.optString("encoding").ifBlank { "text" }
            )
            "edit_file" -> tools.edit(
                path = path,
                find = args.optString("find"),
                replace = args.optString("replace"),
                all = args.optBoolean("all", false)
            )
            "delete_file" -> tools.delete(path)
            "search_files" -> tools.search(
                query = args.optString("query"),
                path = args.optString("path"),
                max = args.optInt("max", 80).coerceIn(1, 200)
            )
            "file_info" -> tools.info(path)
            else -> "未知工具 \"$name\"。可用工具：list_files, read_file, write_file, edit_file, delete_file, search_files, file_info"
        }
    }
    private fun trimForRequest(messages: List<ApiMessage>): List<ApiMessage> {
        if (messages.isEmpty()) return messages
        val system = messages.firstOrNull { it.role == "system" }
        val rest = if (system != null) messages.drop(1) else messages
        var total = system?.text?.length ?: 0
        val kept = ArrayDeque<ApiMessage>()
        for (message in rest.asReversed()) {
            val cost = message.text.length + 32
            if (kept.isNotEmpty() && total + cost > 90_000) break
            kept.addFirst(message)
            total += cost
        }
        return buildList {
            system?.let { add(it) }
            addAll(kept)
        }
    }

}
