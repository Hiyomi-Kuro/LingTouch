package com.kaori.lingtouch.ui

import android.app.Activity
import android.text.InputType
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kaori.lingtouch.R
import com.kaori.lingtouch.agent.ScreenDataPolicy
import com.kaori.lingtouch.agent.TaskRunOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Collects the limits and screen channels that apply to one control run. */
object TaskSetupDialog {
    suspend fun show(activity: Activity, defaults: TaskRunOptions): TaskRunOptions? =
        suspendCancellableCoroutine { continuation ->
            val density = activity.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(8), dp(24), 0)
            }
            fun field(label: String, value: Int): EditText {
                val title = TextView(activity).apply {
                    text = label
                    setPadding(0, dp(10), 0, dp(2))
                }
                val input = EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setSingleLine(true)
                    setText(if (value == 0) "" else value.toString())
                }
                content.addView(title)
                content.addView(input, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                return input
            }
            val minutes = field(activity.getString(R.string.task_setup_minutes), defaults.maxDurationMinutes)
            val requests = field(activity.getString(R.string.task_setup_requests), defaults.maxApiRequests)
            val uiText = CheckBox(activity).apply {
                text = activity.getString(R.string.task_setup_ui_text)
                isChecked = defaults.screenData.includeUiText
            }
            val ocr = CheckBox(activity).apply {
                text = activity.getString(R.string.task_setup_ocr)
                isChecked = defaults.screenData.includeOcr
            }
            val screenshot = CheckBox(activity).apply {
                text = activity.getString(R.string.task_setup_screenshot)
                isChecked = defaults.screenData.includeScreenshot
            }
            content.addView(uiText)
            content.addView(ocr)
            content.addView(screenshot)
            var completed = false
            fun finish(value: TaskRunOptions?) {
                if (completed) return
                completed = true
                if (continuation.isActive) continuation.resume(value)
            }
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.task_setup_title)
                .setView(content)
                .setNegativeButton(R.string.action_cancel) { _, _ -> finish(null) }
                .setPositiveButton(R.string.action_continue, null)
                .setOnCancelListener { finish(null) }
                .create()
            dialog.setOnShowListener {
                dialog.getButton(-1).setOnClickListener {
                    finish(
                        TaskRunOptions(
                            maxDurationMinutes = minutes.text.toString().toIntOrNull()?.coerceIn(0, 1440) ?: 0,
                            maxApiRequests = requests.text.toString().toIntOrNull()?.coerceIn(0, 10000) ?: 0,
                            screenData = ScreenDataPolicy(uiText.isChecked, ocr.isChecked, screenshot.isChecked)
                        )
                    )
                    dialog.dismiss()
                }
            }
            continuation.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }
}
