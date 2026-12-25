package com.kaori.lingtouch.chat

import com.kaori.lingtouch.api.ApiErrorKind
import com.kaori.lingtouch.api.ApiMessage
import com.kaori.lingtouch.api.ApiOutcome
import com.kaori.lingtouch.api.OpenCodeClient
import com.kaori.lingtouch.settings.SettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Durable, pausable work-mode loop. Tool calls and results are checkpointed as chat messages. */
class WorkTaskRunner(
    private val settings: SettingsRepository,
    private val api: OpenCodeClient,
    private val store: ChatStore
) {
    @Volatile private var pauseRequested = false
    @Volatile private var stopRequested = false
    @Volatile private var activeRun: WorkRun? = null
    @Volatile private var activeListener: ChatEngine.Listener? = null

    fun currentRun(): WorkRun? = activeRun
    suspend fun pause() {
        pauseRequested = true
        activeRun?.let { update(it, WorkRunStatus.PAUSED, action = it.currentAction) }
    }

    suspend fun resume() {
        pauseRequested = false
        activeRun?.let { update(it, WorkRunStatus.RUNNING, action = it.currentAction) }
    }

    suspend fun stop() {
        stopRequested = true
        pauseRequested = false
        activeRun?.let { update(it, WorkRunStatus.STOPPED, action = "已请求停止") }
    }

    suspend fun run(
        session: ChatSession,
        modelOverride: String,
        userMessageId: Long,
        refsContext: String,
        tools: WorkFileTools,
        listener: ChatEngine.Listener,
        resumeRunId: Long = 0,
        images: List<ByteArray> = emptyList()
    ) {
        listener.onStart()
        val stored = if (resumeRunId > 0) withContext(Dispatchers.IO) { store.workRun(resumeRunId) }
            ?: run { listener.onError("找不到可恢复的工作任务"); return }
        else null
        if (stored != null && stored.sessionId != session.id) {
            listener.onError("工作任务与当前会话不匹配")
            return
        }
        if (stored != null && stored.workUri != tools.treeUri.toString()) {
            listener.onError("工作任务的授权目录与当前目录不同，请重新选择原工作目录")
            return
        }
        val model = stored?.model ?: modelOverride.ifBlank { settings.state.value.model }
        if (model.isBlank()) { listener.onError("未选择模型"); return }
        val effectiveUserId = stored?.userMessageId ?: userMessageId
        val effectiveRefs = stored?.refsContext ?: refsContext
        val goal = stored?.goal?.ifBlank { null } ?: withContext(Dispatchers.IO) { store.messages(session.id).firstOrNull { it.id == effectiveUserId }?.content.orEmpty() }
        val maxCalls = maxOf(stored?.maxToolCalls ?: 0, settings.state.value.workMaxToolCalls).coerceIn(5, 500)
        var run = stored ?: withContext(Dispatchers.IO) {
            store.createWorkRun(session, userMessageId, goal, model, refsContext, maxCalls)
        }
        pauseRequested = false
        stopRequested = false
        activeRun = run.copy(status = WorkRunStatus.RUNNING, maxToolCalls = maxCalls)
        activeListener = listener
        run = activeRun!!
        withContext(Dispatchers.IO) {
            store.updateWorkRun(run.id, WorkRunStatus.RUNNING, run.toolCalls, run.plan, run.currentAction, maxCalls)
        }
        listener.onWorkRun(run)

        try {
            val memory = withContext(Dispatchers.IO) { store.modeMemory(ChatMode.WORK) }
            val context = WorkspaceContext.build(tools, run.currentAction.substringAfter("path=", "").trim())
            var system = ChatPrompts.work(memory, session.workName, context)
            if (stored != null && stored.currentAction.isNotBlank()) {
                system += "\n\n## 恢复提示\n上次任务在工具「${stored.currentAction.take(180)}」执行期间中断，结果可能不确定。继续前先检查目标文件和哈希，再决定是否重试。"
            }
            val history = withContext(Dispatchers.IO) {
                store.messages(session.id).filter { message ->
                    message.id == effectiveUserId || runCatching {
                        JSONObject(message.meta.orEmpty()).optLong("work_run_id", -1L) == run.id
                    }.getOrDefault(false)
                }
            }
            val messages = ArrayList(buildMessages(system, history, effectiveUserId, effectiveRefs, images))
            val workspace = WorkspaceFileActions(tools, store, session.id)
            val reasoningAll = StringBuilder()
            var calls = run.toolCalls
            var formatErrors = 0
            var finalText: String? = null
            var finalReasoning = ""

            while (calls < maxCalls) {
                if (!awaitRunnable(run)) {
                    if (stopRequested) finishStopped(session, run, calls, listener)
                    return
                }
                val outcome = api.chatStream(
                    model = model,
                    messages = trimForRequest(messages),
                    jsonMode = true,
                    maxTokens = 4096,
                    onDelta = { _, reasoning ->
                        if (reasoning.isNotBlank()) listener.onDelta("", reasoningAll.toString() + reasoning)
                    }
                )
                if (!awaitRunnable(run)) {
                    if (stopRequested) finishStopped(session, run, calls, listener)
                    return
                }
                val value = when (outcome) {
                    is ApiOutcome.Err -> if (outcome.error.kind == ApiErrorKind.BAD_REQUEST) {
                        when (val retry = api.chatStream(
                            model, trimForRequest(messages), jsonMode = false, maxTokens = 4096,
                            onDelta = { _, reasoning -> if (reasoning.isNotBlank()) listener.onDelta("", reasoningAll.toString() + reasoning) }
                        )) {
                            is ApiOutcome.Ok -> retry.value
                            is ApiOutcome.Err -> throw WorkApiException(retry.error.message)
                        }
                    } else throw WorkApiException(outcome.error.message)
                    is ApiOutcome.Ok -> outcome.value
                }
                finalReasoning = value.reasoning
                if (value.reasoning.isNotBlank()) reasoningAll.append(value.reasoning).append("\n\n")
                val text = value.text.trim()
                val action = parseAction(text)
                if (action == null) {
                    if (text.isNotBlank() && !looksLikeJson(text)) { finalText = text; break }
                    formatErrors++
                    if (formatErrors >= 2) { finalText = text.ifBlank { "模型没有返回可解析的工具调用。" }; break }
                    messages.add(ApiMessage("user", "上一条输出不是合法 JSON。请仅输出一个 JSON 对象，且包含 action 与 args。"))
                    continue
                }
                val planArray = action.optJSONArray("plan")
                if (planArray != null) {
                    val plan = (0 until planArray.length()).map { "□ ${planArray.optString(it).take(180)}" }.joinToString("\n")
                    if (plan.isNotBlank()) run = update(run, calls = calls, plan = plan)
                }
                val name = action.optString("action").trim()
                val args = action.optJSONObject("args") ?: JSONObject()
                if (name in setOf("finish", "final", "answer")) {
                    finalText = args.optString("summary").ifBlank { action.optString("summary").ifBlank { text } }
                    break
                }
                if (name.isBlank()) { finalText = action.optString("summary").ifBlank { text }; break }
                if (calls >= maxCalls) break
                calls++
                val stepMeta = JSONObject().put("work_run_id", run.id).put("step", calls).put("action", name).toString()
                val savedAction = withContext(Dispatchers.IO) {
                    store.addMessage(session.id, "assistant_action", text.take(12_000), value.reasoning, stepMeta)
                }
                listener.onTool(savedAction)
                messages.add(ApiMessage("assistant", text.take(12_000)))
                run = update(run, calls = calls, action = "$name path=${args.optString("path")}")

                val preview = withContext(Dispatchers.IO) { workspace.confirmationPreview(name, args) }
                val result = if (preview != null) {
                    run = update(run, WorkRunStatus.WAITING_USER, calls, run.plan, "$name path=${args.optString("path")}")
                    val allowed = listener.confirmFileChange(name, preview)
                    if (!allowed) "用户拒绝此次修改，文件未更改。"
                    else {
                        run = update(run, WorkRunStatus.RUNNING, calls, run.plan, "$name path=${args.optString("path")}")
                        if (!awaitRunnable(run)) {
                            if (stopRequested) finishStopped(session, run, calls, listener)
                            return
                        }
                        withContext(Dispatchers.IO) { executeSafely(workspace, name, args) }
                    }
                } else withContext(Dispatchers.IO) { executeSafely(workspace, name, args) }

                val toolContent = "工具 $name ${args.toString().take(1200)}\n结果：${result.take(16_000)}"
                val toolMeta = JSONObject().put("work_run_id", run.id).put("step", calls).put("action", name).toString()
                val savedTool = withContext(Dispatchers.IO) { store.addMessage(session.id, "tool", toolContent, meta = toolMeta) }
                listener.onTool(savedTool)
                messages.add(ApiMessage("user", "工具结果（$name）：\n${result.take(12_000)}"))
                val planAfter = if (result.startsWith("工具执行失败")) run.plan else markNextPlanComplete(run.plan)
                run = update(run, WorkRunStatus.RUNNING, calls, planAfter, "")
            }

            if (finalText == null && calls >= maxCalls) {
                run = update(run, WorkRunStatus.PAUSED, calls, run.plan, "工具预算已用完")
                finalText = "已达到本任务的工具调用上限（$maxCalls 次）。已完成步骤已保存；可在设置中提高上限后继续。"
            }
            val content = finalText?.trim().orEmpty()
            if (content.isBlank()) throw IllegalStateException("模型没有给出最终回答")
            val status = if (run.status == WorkRunStatus.PAUSED) WorkRunStatus.PAUSED else WorkRunStatus.SUCCEEDED
            val finalMeta = JSONObject().put("work_run_id", run.id).toString()
            val saved = withContext(Dispatchers.IO) { store.addMessage(session.id, "assistant", content, reasoningAll.toString().ifBlank { finalReasoning }, finalMeta) }
            update(run, status, calls, run.plan, "")
            listener.onDone(saved)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                update(activeRun ?: run, WorkRunStatus.INTERRUPTED, activeRun?.toolCalls ?: run.toolCalls, activeRun?.plan ?: run.plan, activeRun?.currentAction ?: run.currentAction)
            }
            throw cancelled
        } catch (error: WorkApiException) {
            update(activeRun ?: run, WorkRunStatus.FAILED, activeRun?.toolCalls ?: run.toolCalls, activeRun?.plan ?: run.plan, "")
            listener.onError(error.message ?: "API 请求失败")
        } catch (error: Throwable) {
            update(activeRun ?: run, WorkRunStatus.FAILED, activeRun?.toolCalls ?: run.toolCalls, activeRun?.plan ?: run.plan, "")
            listener.onError(error.message ?: error.javaClass.simpleName)
        } finally {
            activeRun = null
            activeListener = null
            pauseRequested = false
            stopRequested = false
        }
    }

    private suspend fun finishStopped(session: ChatSession, run: WorkRun, calls: Int, listener: ChatEngine.Listener) {
        val current = activeRun ?: run
        val saved = withContext(Dispatchers.IO) {
            store.addMessage(session.id, "assistant", "工作任务已停止。已完成步骤与文件修改保留，可检查后重新发起任务。", meta = JSONObject().put("work_run_id", run.id).toString())
        }
        update(current, WorkRunStatus.STOPPED, calls, current.plan, "")
        listener.onDone(saved)
    }

    private suspend fun executeSafely(workspace: WorkspaceFileActions, name: String, args: JSONObject): String = try {
        workspace.execute(name, args)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        "工具执行失败：${error.message ?: error.javaClass.simpleName}"
    }

    private fun markNextPlanComplete(plan: String): String {
        var changed = false
        return plan.lineSequence().map { line ->
            if (!changed && line.startsWith("□ ")) { changed = true; "✓ ${line.drop(2)}" } else line
        }.joinToString("\n")
    }

    private suspend fun awaitRunnable(run: WorkRun): Boolean {
        while (pauseRequested && !stopRequested) {
            val current = activeRun ?: run
            if (current.status != WorkRunStatus.PAUSED) update(current, WorkRunStatus.PAUSED, current.toolCalls, current.plan, current.currentAction)
            delay(250)
        }
        return !stopRequested
    }

    private suspend fun update(
        run: WorkRun,
        status: WorkRunStatus = run.status,
        calls: Int = run.toolCalls,
        plan: String = run.plan,
        action: String = run.currentAction
    ): WorkRun {
        val updated = run.copy(status = status, toolCalls = calls, maxToolCalls = maxOf(run.maxToolCalls, settings.state.value.workMaxToolCalls), plan = plan, currentAction = action, updatedAt = System.currentTimeMillis())
        withContext(Dispatchers.IO) { store.updateWorkRun(updated.id, status, calls, plan, action, updated.maxToolCalls) }
        activeRun = updated
        activeListener?.onWorkRun(updated)
        return updated
    }

    private fun buildMessages(
        system: String,
        history: List<ChatMessage>,
        currentUserId: Long,
        refsContext: String,
        currentImages: List<ByteArray> = emptyList()
    ): List<ApiMessage> {
        val messages = ArrayList<ApiMessage>()
        messages.add(ApiMessage("system", system))
        history.takeLast(120).forEach { message ->
            val isCurrent = message.isUser && message.id == currentUserId
            val content = when {
                isCurrent -> listOf(message.content, refsContext).filter { it.isNotBlank() }.joinToString("\n\n")
                message.isUser -> message.content
                message.isAssistant -> message.content
                message.isTool -> "工具结果：\n${message.content}"
                else -> ""
            }
            if (content.isNotBlank()) {
                messages.add(
                    ApiMessage(
                        role = if (message.isAssistant) "assistant" else "user",
                        text = content.take(24_000),
                        images = if (isCurrent) currentImages else emptyList()
                    )
                )
            }
        }
        return messages
    }

    private fun parseAction(text: String): JSONObject? {
        if (text.isBlank()) return null
        val cleaned = text.trim().removePrefix("```json").removePrefix("```JSON").removePrefix("```").removeSuffix("```").trim()
        val start = cleaned.indexOf('{'); val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
    }

    private fun looksLikeJson(text: String): Boolean = text.trim().let { it.startsWith("{") && it.endsWith("}") }

    private fun trimForRequest(messages: List<ApiMessage>): List<ApiMessage> {
        if (messages.isEmpty()) return messages
        val system = messages.firstOrNull { it.role == "system" }
        val rest = if (system != null) messages.drop(1) else messages
        var total = system?.text?.length ?: 0
        val kept = ArrayDeque<ApiMessage>()
        for (message in rest.asReversed()) {
            val cost = message.text.length + 32
            if (kept.isNotEmpty() && total + cost > 90_000) break
            kept.addFirst(message); total += cost
        }
        return buildList { system?.let { add(it) }; addAll(kept) }
    }

    private class WorkApiException(message: String) : Exception(message)
}
