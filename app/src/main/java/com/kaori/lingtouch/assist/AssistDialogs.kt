package com.kaori.lingtouch.assist

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kaori.lingtouch.LingTouchApp
import com.kaori.lingtouch.R
import com.kaori.lingtouch.api.ApiOutcome
import com.kaori.lingtouch.api.ModelInfo
import com.kaori.lingtouch.chat.ChatMode
import com.kaori.lingtouch.chat.ChatSession
import com.kaori.lingtouch.chat.ChatStore
import com.kaori.lingtouch.databinding.DialogSessionsBinding
import com.kaori.lingtouch.ui.adapter.SessionAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dialogs used by the assistant panel; split out so the panel controller stays readable. */
object AssistDialogs {

    fun editDraft(activity: AppCompatActivity, initial: String, onSaved: (String) -> Unit) {
        val editor = EditText(activity).apply {
            setText(initial)
            gravity = Gravity.TOP or Gravity.START
            minLines = 8
            maxLines = 14
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isVerticalScrollBarEnabled = true
            setHorizontallyScrolling(false)
            setSelection(text?.length ?: 0)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.chat_input_edit_title)
            .setMessage(R.string.chat_input_edit_hint)
            .setView(padded(activity, editor))
            .setPositiveButton(R.string.action_save) { _, _ ->
                onSaved(editor.text?.toString().orEmpty())
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            editor.requestFocus()
            editor.setSelection(editor.text?.length ?: 0)
        }
        dialog.show()
    }

    fun pickModel(
        activity: AppCompatActivity,
        app: LingTouchApp,
        currentModel: String,
        onSelected: (String) -> Unit
    ) {
        val models = app.catalog.models.value
        if (models.isNotEmpty()) {
            showModelDialog(activity, app, models, currentModel, onSelected)
            return
        }
        val loading = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.chat_model_title)
            .setMessage(R.string.chat_model_loading)
            .setCancelable(false)
            .create()
        loading.show()
        activity.lifecycleScope.launch {
            when (val outcome = app.catalog.refresh()) {
                is ApiOutcome.Ok -> {
                    loading.dismiss()
                    showModelDialog(activity, app, outcome.value, currentModel, onSelected)
                }
                is ApiOutcome.Err -> {
                    loading.dismiss()
                    manualModel(activity, currentModel, onSelected)
                }
            }
        }
    }

    fun editModeMemory(
        activity: AppCompatActivity,
        app: LingTouchApp,
        mode: ChatMode,
        modeLabel: String
    ) {
        val store = ChatStore(app.db)
        activity.lifecycleScope.launch {
            val current = withContext(Dispatchers.IO) { store.modeMemory(mode) }
            val editor = EditText(activity).apply {
                setText(current)
                hint = activity.getString(R.string.chat_memory_hint)
                gravity = Gravity.TOP or Gravity.START
                minLines = 6
                maxLines = 12
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.chat_memory_title, modeLabel))
                .setMessage(R.string.chat_memory_hint)
                .setView(padded(activity, editor))
                .setPositiveButton(R.string.action_save) { _, _ ->
                    val value = editor.text?.toString().orEmpty()
                    activity.lifecycleScope.launch {
                        withContext(Dispatchers.IO) { store.setModeMemory(mode, value) }
                        toast(activity, R.string.chat_memory_saved)
                    }
                }
                .setNeutralButton(R.string.action_clear) { _, _ ->
                    activity.lifecycleScope.launch {
                        withContext(Dispatchers.IO) { store.setModeMemory(mode, "") }
                        toast(activity, R.string.chat_memory_saved)
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    fun showHistory(
        activity: AppCompatActivity,
        store: ChatStore,
        mode: ChatMode,
        modeLabel: String,
        onOpen: (ChatSession) -> Unit,
        onDelete: (ChatSession) -> Unit,
        onNew: () -> Unit
    ) {
        activity.lifecycleScope.launch {
            val sessions = withContext(Dispatchers.IO) { store.sessions(mode) }
            val dialogBinding = DialogSessionsBinding.inflate(activity.layoutInflater)
            var dialog: androidx.appcompat.app.AlertDialog? = null
            val adapter = SessionAdapter(
                onOpen = { selected ->
                    dialog?.dismiss()
                    onOpen(selected)
                },
                onDelete = { selected ->
                    dialog?.dismiss()
                    onDelete(selected)
                }
            )
            dialogBinding.sessionList.layoutManager = LinearLayoutManager(activity)
            dialogBinding.sessionList.adapter = adapter
            dialogBinding.sessionEmpty.visibility =
                if (sessions.isEmpty()) View.VISIBLE else View.GONE
            dialogBinding.sessionList.visibility =
                if (sessions.isEmpty()) View.GONE else View.VISIBLE
            adapter.submitList(sessions)
            dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.session_title) + " · " + modeLabel)
                .setView(dialogBinding.root)
                .setPositiveButton(R.string.session_new) { _, _ -> onNew() }
                .setNegativeButton(R.string.action_close, null)
                .show()
        }
    }

    private fun showModelDialog(
        activity: AppCompatActivity,
        app: LingTouchApp,
        models: List<ModelInfo>,
        currentModel: String,
        onSelected: (String) -> Unit
    ) {
        val defaultModel = app.settings.state.value.model
        val labels = ArrayList<String>()
        labels.add(activity.getString(R.string.chat_model_default_item, defaultModel.ifBlank { "default" }))
        models.forEach { labels.add(if (it.vision) "${it.id} · 视觉" else it.id) }
        labels.add(activity.getString(R.string.chat_model_manual))
        val selected = when {
            currentModel.isBlank() -> 0
            else -> models.indexOfFirst { it.id == currentModel }.let {
                if (it >= 0) it + 1 else labels.size - 1
            }
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.chat_model_title)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, which ->
                when {
                    which == 0 -> {
                        onSelected("")
                        dialog.dismiss()
                    }
                    which == labels.size - 1 -> {
                        dialog.dismiss()
                        manualModel(activity, currentModel, onSelected)
                    }
                    else -> {
                        onSelected(models[which - 1].id)
                        dialog.dismiss()
                    }
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun manualModel(
        activity: AppCompatActivity,
        currentModel: String,
        onSelected: (String) -> Unit
    ) {
        val input = EditText(activity).apply {
            setText(currentModel)
            hint = activity.getString(R.string.chat_model_manual_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.chat_model_manual)
            .setView(padded(activity, input))
            .setPositiveButton(R.string.action_save) { _, _ ->
                onSelected(input.text?.toString()?.trim().orEmpty())
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun padded(activity: AppCompatActivity, view: View): FrameLayout {
        val container = FrameLayout(activity)
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        container.setPadding(padding, padding / 2, padding, 0)
        container.addView(
            view,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return container
    }

    private fun toast(activity: AppCompatActivity, resId: Int) {
        android.widget.Toast.makeText(activity, resId, android.widget.Toast.LENGTH_SHORT).show()
    }
}
