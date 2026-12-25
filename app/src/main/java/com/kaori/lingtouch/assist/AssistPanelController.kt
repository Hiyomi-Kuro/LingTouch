package com.kaori.lingtouch.assist

import android.content.Intent
import android.net.Uri
import android.text.method.ScrollingMovementMethod
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kaori.lingtouch.LingTouchApp
import com.kaori.lingtouch.R
import com.kaori.lingtouch.accessibility.AccessibilityBridge
import com.kaori.lingtouch.agent.AgentUiState
import com.kaori.lingtouch.agent.ScreenDataPolicy
import com.kaori.lingtouch.agent.TaskRunOptions
import com.kaori.lingtouch.chat.AttachmentCodec
import com.kaori.lingtouch.chat.ChatAttachment
import com.kaori.lingtouch.chat.ChatExporter
import com.kaori.lingtouch.chat.AttachmentLoader
import com.kaori.lingtouch.chat.ChatMode
import com.kaori.lingtouch.chat.ChatSession
import com.kaori.lingtouch.chat.ChatStore
import com.kaori.lingtouch.chat.WorkFileTools
import com.kaori.lingtouch.chat.WorkRun
import com.kaori.lingtouch.chat.WorkRunStatus
import com.kaori.lingtouch.chat.WorkspaceFormats
import com.kaori.lingtouch.databinding.ActivityAssistBinding
import com.kaori.lingtouch.ui.MainActivity
import com.kaori.lingtouch.ui.AttachmentDraftBox
import com.kaori.lingtouch.ui.TaskActivity
import com.kaori.lingtouch.ui.TaskSetupDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drives the bottom assistant panel: one mode button, a draft input with long-text editing, a
 * compact result area and an expandable row mirroring the main screen's buttons.
 *
 * CHAT/WORK reuse [ChatEngine]; CONTROL reuses the verified AgentEngine. CONTROL closes the panel
 * before starting so the agent observes and drives the target app instead of this overlay.
 */
class AssistPanelController(
    private val activity: AssistActivity,
    private val b: ActivityAssistBinding,
    private val launchPackage: String
) {
    private val app get() = LingTouchApp.get(activity)
    private val store = ChatStore(app.db)
    private val engine get() = app.chatEngine

    private var mode = ChatMode.from(app.settings.state.value.lastMode)
    private var session: ChatSession? = null
    private var modelOverride = ""
    private var running = false
    private var sendJob: Job? = null
    private var expanded = false
    private var pendingWorkText: String? = null
    private var pendingWorkAttachments: List<ChatAttachment> = emptyList()
    private var exportText = ""
    private var liveStatus = ""
    private var screenPackage = ""
    private var screenNodeCount = 0
    private var workTools: WorkFileTools? = null
    private var workToolsUri = ""

    private val directoryPicker = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> onDirectoryPicked(uri) }

    private val createDocument = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri -> if (uri != null) writeExport(uri) }

    private val pickImages = activity.registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AttachmentLoader.MAX_ATTACHMENTS)
    ) { uris -> attachmentBox.onPicked(uris) }

    private val pickFiles = activity.registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> attachmentBox.onPicked(uris) }

    private val attachmentBox: AttachmentDraftBox by lazy {
        AttachmentDraftBox(
            activity = activity,
            scope = activity.lifecycleScope,
            chips = b.assistAttachChips,
            scroll = b.assistAttachScroll,
            launchImages = {
                runCatching {
                    pickImages.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            },
            launchFiles = { runCatching { pickFiles.launch(arrayOf("*/*")) } }
        )
    }

    init {
        b.assistResultText.movementMethod = ScrollingMovementMethod()
        b.assistModeButton.setOnClickListener { cycleMode() }
        b.assistModeButton.setOnLongClickListener { showModeMenu(); true }
        b.assistSendButton.setOnClickListener { send() }
        b.assistAttachButton.setOnClickListener {
            if (!running) attachmentBox.showPicker()
        }
        b.assistStopButton.setOnClickListener { stop() }
        b.assistStatus.setOnClickListener { onStatusClick() }
        b.assistInput.setOnLongClickListener { editDraft(); true }
        b.assistModelButton.setOnClickListener { pickModel() }
        b.assistWorkButton.setOnClickListener { pickWorkDirectory() }
        b.assistMemoryButton.setOnClickListener { editMemory() }
        b.assistHistoryButton.setOnClickListener { showHistory() }
        b.assistExportButton.setOnClickListener { exportConversation() }
        b.assistNewButton.setOnClickListener { newSession() }
        b.assistMainButton.setOnClickListener { openMain(null) }

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { app.agent.state.collect { onAgentState(it) } }
                launch { AccessibilityBridge.connected.collect { onAccessibilityChanged() } }
                launch { app.settings.state.collect { renderChips(); renderStatus() } }
                launch { app.catalog.models.collect { renderChips() } }
            }
        }
        renderMode()
        renderChips()
        renderRunning()
        renderStatus()
        loadSession()
    }

    fun onShown() {
        renderStatus()
        if (mode == ChatMode.CONTROL) refreshScreenRead()
    }

    fun onAssistInvoked() {
        renderMode()
        renderChips()
        renderRunning()
        renderStatus()
        if (mode == ChatMode.CONTROL) refreshScreenRead()
    }

    fun destroy() {
        sendJob?.cancel()
        sendJob = null
    }

    fun toggleExpanded() {
        expanded = !expanded
        b.assistActionScroll.isVisible = expanded
        b.assistExpand.animate().rotation(if (expanded) -90f else 0f).setDuration(150).start()
        b.assistExpand.contentDescription = activity.getString(
            if (expanded) R.string.assist_collapse else R.string.assist_expand
        )
    }

    // ------------------------------------------------------------------- mode

    private fun modeLabel(value: ChatMode = mode): String = activity.getString(
        when (value) {
            ChatMode.CONTROL -> R.string.chat_mode_control
            ChatMode.CHAT -> R.string.chat_mode_chat
            ChatMode.WORK -> R.string.chat_mode_work
        }
    )

    private fun cycleMode() {
        if (!AssistModePolicy.canSwitch(running)) {
            toast(R.string.chat_mode_locked)
            return
        }
        switchMode(AssistModePolicy.next(mode))
    }

    private fun showModeMenu() {
        if (!AssistModePolicy.canSwitch(running)) {
            toast(R.string.chat_mode_locked)
            return
        }
        val modes = AssistModePolicy.ORDER
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.assist_mode_title)
            .setSingleChoiceItems(
                modes.map { modeLabel(it) }.toTypedArray(),
                modes.indexOf(mode)
            ) { dialog, which ->
                dialog.dismiss()
                switchMode(modes[which])
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun switchMode(target: ChatMode) {
        if (target == mode) return
        mode = target
        session = null
        attachmentBox.clear()
        modelOverride = ""
        screenPackage = ""
        screenNodeCount = 0
        liveStatus = ""
        setResultText("")
        app.settings.update { it.copy(lastMode = target.name) }
        renderMode()
        renderChips()
        renderRunning()
        renderStatus()
        loadSession()
        if (target == ChatMode.CONTROL) refreshScreenRead()
    }

    // --------------------------------------------------------------- sending

    private fun send() {
        if (running) return
        val text = b.assistInput.text?.toString()?.trim().orEmpty()
        val selectedAttachments = attachmentBox.snapshot()
        if (text.isEmpty() && selectedAttachments.isEmpty()) return
        if (!app.settings.hasApiKey.value) {
            openSettingsTab()
            return
        }
        val model = modelOverride.ifBlank { app.settings.state.value.model }
        if (model.isBlank()) {
            openSettingsTab()
            return
        }
        if (AssistModePolicy.requiresAccessibility(mode) && !AccessibilityBridge.isConnected()) {
            toast(R.string.error_no_accessibility)
            activity.openPermissionGuide()
            return
        }
        if (app.agent.state.value.isActive) {
            toast(R.string.chat_mode_locked)
            return
        }
        when (mode) {
            ChatMode.CONTROL -> activity.lifecycleScope.launch { startControl(text, model, selectedAttachments) }
            ChatMode.WORK -> {
                if (currentWorkUri().isBlank()) {
                    pendingWorkText = text
                    pendingWorkAttachments = selectedAttachments
                    toast(R.string.chat_cwd_required)
                    pickWorkDirectory()
                    return
                }
                b.assistInput.setText("")
                attachmentBox.clear()
                startTurn(text, selectedAttachments)
            }
            ChatMode.CHAT -> {
                b.assistInput.setText("")
                attachmentBox.clear()
                startTurn(text, selectedAttachments)
            }
        }
    }

    private suspend fun startControl(
        text: String,
        model: String,
        selectedAttachments: List<ChatAttachment>
    ) {
        val runConfig = app.settings.state.value
        val options = TaskSetupDialog.show(
            activity,
            TaskRunOptions(screenData = ScreenDataPolicy(true, runConfig.ocrEnabled, runConfig.sendScreenshots))
        ) ?: return
        val images = selectedAttachments.mapNotNull { it.imageJpeg }
        val vision = images.isNotEmpty() && app.catalog.supportsVision(model)
        val context = AttachmentCodec.contextBlock(selectedAttachments) +
            if (images.isNotEmpty() && !vision) {
                "\n\n[提示] 当前模型未启用图像输入，图片未随请求发送，仅提供了文件名。"
            } else {
                ""
            }
        val goal = listOf(
            text.ifBlank { activity.getString(R.string.chat_attach_only_goal) },
            context
        ).filter { it.isNotBlank() }.joinToString("\n\n")
        val startImages = if (vision) images else emptyList()
        running = true
        liveStatus = activity.getString(R.string.assist_status_running)
        renderRunning()
        renderStatus()
        setResultText(activity.getString(R.string.assist_control_starting, goal.take(80)))
        // Start while this overlay is still visible so the foreground-service start is allowed.
        // The engine waits for the panel to leave the screen before its first observation.
        val started = runCatching {
            app.agent.start(goal, model, CONTROL_HANDOFF_DELAY_MS, startImages, options)
        }.getOrDefault(false)
        if (!started) {
            running = false
            liveStatus = ""
            renderRunning()
            renderStatus()
            toastText(
                app.agent.state.value.error ?: activity.getString(R.string.task_failed)
            )
            return
        }
        activity.dismissPanel()
    }

    private fun startTurn(
        text: String,
        selectedAttachments: List<ChatAttachment> = emptyList()
    ) {
        val target = mode
        val model = modelOverride.ifBlank { app.settings.state.value.model }
        val images = selectedAttachments.mapNotNull { it.imageJpeg }
        val vision = images.isNotEmpty() && app.catalog.supportsVision(model)
        val context = AttachmentCodec.contextBlock(selectedAttachments) +
            if (images.isNotEmpty() && !vision) {
                "\n\n[提示] 当前模型未启用图像输入，图片未随请求发送，仅提供了文件名。"
            } else {
                ""
            }
        val startImages = if (vision) images else emptyList()
        running = true
        liveStatus = activity.getString(R.string.chat_streaming)
        renderRunning()
        renderStatus()
        setResultText(activity.getString(R.string.chat_streaming))
        sendJob = activity.lifecycleScope.launch {
            try {
                val current = ensureSession(
                    target,
                    text.ifBlank { selectedAttachments.firstOrNull()?.name.orEmpty() }
                )
                val userMessage = withContext(Dispatchers.IO) {
                    store.addMessage(
                        current.id,
                        "user",
                        text,
                        meta = AttachmentCodec.mergeIntoMeta(null, selectedAttachments)
                    )
                }
                val listener = assistantListener()
                if (target == ChatMode.WORK) {
                    engine.sendWork(
                        current,
                        modelOverride,
                        userMessage.id,
                        context,
                        workTools(current),
                        listener,
                        images = startImages
                    )
                } else {
                    engine.sendChat(
                        current,
                        modelOverride,
                        userMessage.id,
                        context,
                        listener,
                        images = startImages
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                running = false
                liveStatus = ""
                sendJob = null
                renderRunning()
                renderStatus()
                setResultText(
                    activity.getString(
                        R.string.assist_error_prefix,
                        t.message ?: activity.getString(R.string.task_failed)
                    )
                )
            }
        }
    }

    private fun assistantListener() = AssistTurnListener(
        activity = activity,
        onStarted = {
            liveStatus = activity.getString(R.string.chat_streaming)
            renderStatus()
        },
        onDelta = { text ->
            setResultText(text.ifBlank { activity.getString(R.string.chat_streaming) })
        },
        onTool = { content ->
            liveStatus = content.lineSequence().firstOrNull().orEmpty().take(60)
            renderStatus()
        },
        onCompleted = { message ->
            running = false
            liveStatus = ""
            sendJob = null
            setResultText(message.content.ifBlank { activity.getString(R.string.task_done) })
            renderRunning()
            renderStatus()
        },
        onFailed = { message ->
            running = false
            liveStatus = ""
            sendJob = null
            setResultText(activity.getString(R.string.assist_error_prefix, message))
            renderRunning()
            renderStatus()
        },
        onWorkRunChanged = { run ->
            val label = when (run.status) {
                WorkRunStatus.RUNNING -> activity.getString(R.string.chat_task_running)
                WorkRunStatus.PAUSED -> activity.getString(R.string.work_run_paused)
                WorkRunStatus.WAITING_USER -> activity.getString(R.string.work_run_waiting)
                WorkRunStatus.INTERRUPTED -> activity.getString(R.string.work_run_interrupted)
                WorkRunStatus.FAILED -> activity.getString(R.string.chat_task_failed)
                WorkRunStatus.SUCCEEDED -> activity.getString(R.string.chat_task_done)
                WorkRunStatus.STOPPED -> activity.getString(R.string.work_run_stopped)
            }
            liveStatus = "$label · ${run.toolCalls}/${run.maxToolCalls}"
            renderStatus()
        }
    )

    private fun stop() {
        if (app.agent.state.value.isActive) {
            app.agent.stop()
            return
        }
        if (mode == ChatMode.WORK && sendJob?.isActive == true) {
            activity.lifecycleScope.launch { engine.stopWork() }
            return
        }
        sendJob?.cancel()
        sendJob = null
        running = false
        liveStatus = ""
        if (b.assistResultText.text.isNullOrBlank()) {
            setResultText(activity.getString(R.string.chat_stop_done))
        }
        renderRunning()
        renderStatus()
    }

    private suspend fun ensureSession(target: ChatMode, title: String): ChatSession {
        session?.let { return it }
        val settings = app.settings.state.value
        val created = withContext(Dispatchers.IO) {
            store.createSession(
                mode = target,
                title = title.take(48).ifBlank { modeLabel(target) },
                model = modelOverride,
                workUri = settings.workUri,
                workName = settings.workName
            )
        }
        session = created
        return created
    }

    // --------------------------------------------------------------- sessions

    private fun loadSession() {
        val target = mode
        activity.lifecycleScope.launch {
            val latest = withContext(Dispatchers.IO) { store.latest(target) }
            if (mode != target || session != null) return@launch
            session = latest
            modelOverride = latest?.model.orEmpty()
            renderChips()
            renderStatus()
        }
    }

    private fun newSession() {
        if (running) {
            toast(R.string.chat_mode_locked)
            return
        }
        session = null
        modelOverride = ""
        setResultText("")
        attachmentBox.clear()
        renderChips()
        renderStatus()
        b.assistInput.requestFocus()
    }

    private fun openSession(target: ChatSession) {
        if (running) {
            toast(R.string.chat_mode_locked)
            return
        }
        session = target
        modelOverride = target.model
        activity.lifecycleScope.launch {
            val messages = withContext(Dispatchers.IO) { store.messages(target.id) }
            val last = messages.lastOrNull { it.isAssistant && it.content.isNotBlank() }
            setResultText(last?.content?.take(6_000).orEmpty())
            renderChips()
            renderStatus()
        }
    }

    private fun showHistory() {
        AssistDialogs.showHistory(
            activity = activity,
            store = store,
            mode = mode,
            modeLabel = modeLabel(),
            onOpen = { openSession(it) },
            onDelete = { confirmDeleteSession(it) },
            onNew = { newSession() }
        )
    }

    private fun confirmDeleteSession(target: ChatSession) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.session_delete_confirm)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                activity.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.deleteSession(target.id) }
                    if (session?.id == target.id) {
                        session = null
                        setResultText("")
                    }
                    renderChips()
                    toast(R.string.session_deleted)
                    showHistory()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ model

    private fun pickModel() {
        if (running) {
            toast(R.string.chat_mode_locked)
            return
        }
        if (!app.settings.hasApiKey.value) {
            openSettingsTab()
            return
        }
        AssistDialogs.pickModel(activity, app, modelOverride) { setModel(it) }
    }

    private fun setModel(value: String) {
        modelOverride = value
        val current = session
        if (current != null) {
            val updated = current.copy(model = value, updatedAt = System.currentTimeMillis())
            session = updated
            activity.lifecycleScope.launch {
                withContext(Dispatchers.IO) { store.updateSession(updated) }
            }
        }
        renderChips()
        renderStatus()
    }

    // ----------------------------------------------------------------- memory

    private fun editMemory() = AssistDialogs.editModeMemory(activity, app, mode, modeLabel())

    // ------------------------------------------------------------- workspace

    private fun pickWorkDirectory() {
        if (running) {
            toast(R.string.chat_mode_locked)
            return
        }
        val initial = currentWorkUri().takeIf { it.isNotBlank() }?.let {
            runCatching { Uri.parse(it) }.getOrNull()
        }
        runCatching { directoryPicker.launch(initial) }
            .onFailure { runCatching { directoryPicker.launch(null) } }
    }

    private fun onDirectoryPicked(uri: Uri?) {
        if (uri == null) { pendingWorkText = null; pendingWorkAttachments = emptyList(); return }
        runCatching {
            activity.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.onFailure {
            runCatching {
                activity.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        val name = WorkFileTools.displayName(activity, uri)
        app.settings.update { it.copy(workUri = uri.toString(), workName = name) }
        session?.let { current ->
            val updated = current.copy(
                workUri = uri.toString(),
                workName = name,
                updatedAt = System.currentTimeMillis()
            )
            session = updated
            activity.lifecycleScope.launch {
                withContext(Dispatchers.IO) { store.updateSession(updated) }
            }
        }
        workTools = null
        workToolsUri = ""
        renderChips()
        renderStatus()
        toastText(name)
        val pending = pendingWorkText
        val pendingAttachments = pendingWorkAttachments
        pendingWorkText = null
        pendingWorkAttachments = emptyList()
        if (pending != null) {
            b.assistInput.setText("")
            attachmentBox.clear()
            startTurn(pending, pendingAttachments)
        }
    }

    // ----------------------------------------------------------------- export

    private fun exportConversation() {
        val current = session
        if (current == null) {
            toast(R.string.chat_export_empty)
            return
        }
        val target = mode
        activity.lifecycleScope.launch {
            val messages = withContext(Dispatchers.IO) { store.messages(current.id) }
            if (messages.isEmpty()) {
                toast(R.string.chat_export_empty)
                return@launch
            }
            val memory = withContext(Dispatchers.IO) { store.modeMemory(target) }
            exportText = ChatExporter.build(
                mode = target,
                session = current,
                model = modelOverride.ifBlank { app.settings.state.value.model },
                messages = messages,
                memory = memory
            )
            createDocument.launch(ChatExporter.fileName(target))
        }
    }

    private fun writeExport(uri: Uri) {
        val text = exportText
        activity.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = activity.contentResolver.openOutputStream(uri, "wt")
                        ?: activity.contentResolver.openOutputStream(uri, "w")
                    stream?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    stream != null
                }.getOrDefault(false)
            }
            toast(if (ok) R.string.export_done else R.string.export_failed)
        }
    }

    // ------------------------------------------------------------ navigation

    private fun openMain(tabId: Int?) {
        val intent = Intent(activity, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (tabId != null) intent.putExtra(MainActivity.EXTRA_TAB_ID, tabId)
        runCatching { activity.startActivity(intent) }
            .onFailure { toast(R.string.task_failed) }
        activity.dismissPanel()
    }

    private fun openSettingsTab() = openMain(R.id.tab_settings)

    private fun openTask(taskId: Long) {
        if (taskId <= 0) return
        runCatching {
            activity.startActivity(
                Intent(activity, TaskActivity::class.java)
                    .putExtra(TaskActivity.EXTRA_TASK_ID, taskId)
            )
        }
        activity.dismissPanel()
    }

    private fun onStatusClick() {
        val state = app.agent.state.value
        when {
            state.isActive -> openTask(state.taskId)
            mode == ChatMode.CONTROL && !AccessibilityBridge.isConnected() -> activity.openPermissionGuide()
            mode == ChatMode.CONTROL -> refreshScreenRead()
            mode == ChatMode.WORK && currentWorkUri().isBlank() -> {
                // Never open the system folder picker from the status row: a stray tap while the
                // assistant panel appears would otherwise look like the assistant opened Files.
                if (!expanded) toggleExpanded()
                toast(R.string.chat_cwd_required)
            }
            else -> Unit
        }
    }

    private fun editDraft() {
        AssistDialogs.editDraft(activity, b.assistInput.text?.toString().orEmpty()) { value ->
            b.assistInput.setText(value)
            b.assistInput.setSelection(b.assistInput.text?.length ?: 0)
        }
    }

    // ------------------------------------------------------------------ agent

    private fun onAgentState(state: AgentUiState) {
        if (mode != ChatMode.CONTROL) return
        if (state.isActive) {
            liveStatus = activity.getString(
                R.string.assist_running_step,
                maxOf(1, state.steps.size + 1),
                state.message.ifBlank { state.plan }.take(48)
            )
        } else if (liveStatus.isNotBlank() && !running) {
            liveStatus = ""
        }
        renderStatus()
    }

    private fun onAccessibilityChanged() {
        if (!AccessibilityBridge.isConnected()) {
            screenPackage = ""
            screenNodeCount = 0
        }
        if (mode == ChatMode.CONTROL) {
            refreshScreenRead()
        }
        renderStatus()
    }

    private fun refreshScreenRead() {
        if (mode != ChatMode.CONTROL) return
        if (!AccessibilityBridge.isConnected()) {
            renderStatus()
            return
        }
        val ownPackage = activity.packageName
        activity.lifecycleScope.launch {
            val (target, count) = withContext(Dispatchers.Default) {
                val visible = runCatching { AccessibilityBridge.backgroundPackage() }.getOrDefault("")
                val packageName = visible.takeIf { it.isNotBlank() }
                    ?: launchPackage.takeIf { it.isNotBlank() && it != ownPackage }.orEmpty()
                val tree = if (packageName.isBlank()) {
                    null
                } else {
                    runCatching { AccessibilityBridge.backgroundSnapshot(packageName) }.getOrNull()
                }
                packageName to AssistScreenDigest.controlCount(tree)
            }
            if (mode != ChatMode.CONTROL) return@launch
            screenPackage = target
            screenNodeCount = count
            renderStatus()
        }
    }

    // ------------------------------------------------------------------- ui

    private fun renderMode() {
        b.assistModeButton.text = modeLabel()
        b.assistInput.hint = activity.getString(
            when (mode) {
                ChatMode.CONTROL -> R.string.assist_input_hint_control
                ChatMode.CHAT -> R.string.assist_input_hint_chat
                ChatMode.WORK -> R.string.assist_input_hint_work
            }
        )
    }

    private fun renderChips() {
        val settings = app.settings.state.value
        val model = modelOverride.ifBlank { settings.model }
        b.assistModelButton.text = if (modelOverride.isBlank()) {
            activity.getString(R.string.chat_model_default) + " · " +
                settings.model.ifBlank { activity.getString(R.string.chat_default_model_name) }
        } else {
            activity.getString(R.string.chat_model_value, model)
        }
        b.assistWorkButton.text = if (currentWorkUri().isBlank()) {
            activity.getString(R.string.chat_cwd_none)
        } else {
            activity.getString(R.string.chat_cwd_value, currentWorkName())
        }
    }

    private fun renderStatus() {
        val agentActive = app.agent.state.value.isActive
        b.assistStatus.text = when {
            (running || agentActive) && liveStatus.isNotBlank() -> liveStatus
            running -> activity.getString(R.string.assist_status_running)
            mode == ChatMode.CONTROL -> when {
                !AccessibilityBridge.isConnected() ->
                    activity.getString(R.string.assist_status_a11y_missing)
                screenPackage.isBlank() ->
                    activity.getString(R.string.assist_status_control_unknown)
                screenNodeCount > 0 -> activity.getString(
                    R.string.assist_status_control_ready,
                    appLabel(screenPackage),
                    screenNodeCount
                )
                else -> activity.getString(
                    R.string.assist_status_control_detected,
                    appLabel(screenPackage)
                )
            }
            mode == ChatMode.WORK -> if (currentWorkUri().isBlank()) {
                activity.getString(R.string.assist_status_work_none)
            } else {
                activity.getString(R.string.assist_status_work, currentWorkName())
            }
            else -> activity.getString(
                R.string.assist_status_chat,
                modelOverride.ifBlank { app.settings.state.value.model }
                    .ifBlank { activity.getString(R.string.chat_default_model_name) }
            )
        }
    }
    private fun renderRunning() {
        b.assistSendButton.isVisible = !running
        b.assistStopButton.isVisible = running
        b.assistInput.isEnabled = !running
        b.assistModeButton.isEnabled = !running
        b.assistNewButton.isEnabled = !running
        b.assistModelButton.isEnabled = !running
        b.assistWorkButton.isEnabled = !running
        b.assistAttachButton.isEnabled = !running
    }

    private fun setResultText(value: String) {
        b.assistResultText.text = value.take(20_000)
        b.assistResultText.isVisible = value.isNotBlank()
        if (value.isNotBlank()) b.assistResultText.scrollTo(0, 0)
    }

    // --------------------------------------------------------------- helpers

    private fun currentWorkUri(): String {
        val fromSession = session?.workUri.orEmpty()
        return fromSession.ifBlank { app.settings.state.value.workUri }
    }

    private fun currentWorkName(): String {
        val fromSession = session?.workName.orEmpty()
        return fromSession.ifBlank { app.settings.state.value.workName }
    }

    private fun workTools(current: ChatSession? = session): WorkFileTools {
        val uri = currentWorkUri().ifBlank { current?.workUri.orEmpty() }
        require(uri.isNotBlank()) { activity.getString(R.string.chat_cwd_required) }
        val cached = workTools
        if (cached != null && workToolsUri == uri) return cached
        val created = WorkFileTools(activity, Uri.parse(uri), WorkspaceFormats(activity, app.ocr))
        workTools = created
        workToolsUri = uri
        return created
    }

    private fun appLabel(pkg: String): String = runCatching {
        val info = activity.packageManager.getApplicationInfo(pkg, 0)
        activity.packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg)

    private fun toast(resId: Int) {
        Toast.makeText(activity, resId, Toast.LENGTH_SHORT).show()
    }

    private fun toastText(value: String) {
        Toast.makeText(activity, value, Toast.LENGTH_SHORT).show()
    }


    private companion object {
        /** Start the engine while the panel is visible, then wait for it to leave the screen. */
        const val CONTROL_HANDOFF_DELAY_MS = 700L
    }
}
