package com.kaori.lingtouch.assist

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kaori.lingtouch.R
import com.kaori.lingtouch.chat.ChatEngine
import com.kaori.lingtouch.chat.ChatMessage
import com.kaori.lingtouch.chat.WorkRun
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Bridges chat/work streaming callbacks to the assistant panel, including confirmations. */
class AssistTurnListener(
    private val activity: AssistActivity,
    private val onStarted: () -> Unit,
    private val onDelta: (String) -> Unit,
    private val onTool: (String) -> Unit,
    private val onCompleted: (ChatMessage) -> Unit,
    private val onFailed: (String) -> Unit,
    private val onWorkRunChanged: (WorkRun) -> Unit
) : ChatEngine.Listener {

    override fun onStart() = post { onStarted() }

    override fun onDelta(text: String, reasoning: String) = post { onDelta(text) }

    override fun onTool(message: ChatMessage) = post { onTool(message.content) }

    override fun onDone(message: ChatMessage) = post { onCompleted(message) }

    override fun onError(message: String) = post { onFailed(message) }

    override suspend fun confirmFileChange(action: String, preview: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.work_confirm_change)
                .setMessage(preview.take(8_000))
                .setPositiveButton(R.string.work_confirm_apply) { _, _ ->
                    if (continuation.isActive) continuation.resume(true)
                }
                .setNegativeButton(R.string.action_cancel) { _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                }
                .create()
            dialog.setOnCancelListener {
                if (continuation.isActive) continuation.resume(false)
            }
            continuation.invokeOnCancellation {
                activity.runOnUiThread { runCatching { dialog.dismiss() } }
            }
            activity.runOnUiThread {
                if (continuation.isActive) dialog.show()
            }
        }

    override fun onWorkRun(run: WorkRun) = post { onWorkRunChanged(run) }

    private fun post(block: () -> Unit) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }
}
