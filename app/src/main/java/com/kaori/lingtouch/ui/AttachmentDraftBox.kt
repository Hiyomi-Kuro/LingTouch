package com.kaori.lingtouch.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kaori.lingtouch.R
import com.kaori.lingtouch.chat.AttachmentLoader
import com.kaori.lingtouch.chat.ChatAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns the transient attachment draft of one composer: the chip list above the input, the picker
 * dialog, loading the picked SAF URIs, and removing individual attachments.
 */
class AttachmentDraftBox(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val chips: ChipGroup,
    private val scroll: View,
    private val launchImages: () -> Unit,
    private val launchFiles: () -> Unit
) {
    private val items = mutableListOf<ChatAttachment>()

    fun snapshot(): List<ChatAttachment> = items.toList()

    fun isEmpty(): Boolean = items.isEmpty()

    fun clear() {
        items.clear()
        render()
    }

    fun render() {
        chips.removeAllViews()
        scroll.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        items.toList().forEach { attachment ->
            val chip = Chip(activity).apply {
                text = attachment.label
                isCheckable = false
                isCloseIconVisible = true
                closeIcon = ContextCompat.getDrawable(activity, R.drawable.ic_close)
                closeIconTint = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.lt_text_secondary)
                )
                setCloseIconContentDescription(activity.getString(R.string.chat_attach_remove))
                setTextColor(ContextCompat.getColor(activity, R.color.lt_text_primary))
                chipBackgroundColor = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.lt_surface_weak)
                )
                setOnCloseIconClickListener {
                    items.remove(attachment)
                    render()
                }
            }
            chips.addView(chip)
        }
    }

    fun showPicker() {
        if (items.size >= AttachmentLoader.MAX_ATTACHMENTS) {
            toast(activity.getString(R.string.chat_attach_limit, AttachmentLoader.MAX_ATTACHMENTS))
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.chat_attach_title)
            .setItems(
                arrayOf(
                    activity.getString(R.string.chat_attach_pick_images),
                    activity.getString(R.string.chat_attach_pick_files)
                )
            ) { _, which ->
                if (which == 0) launchImages() else launchFiles()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun onPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val room = (AttachmentLoader.MAX_ATTACHMENTS - items.size).coerceAtLeast(0)
        if (room == 0) {
            toast(activity.getString(R.string.chat_attach_limit, AttachmentLoader.MAX_ATTACHMENTS))
            return
        }
        val selected = uris.take(room)
        val dropped = uris.size - selected.size
        if (dropped > 0) {
            toast(activity.getString(R.string.chat_attach_limit, AttachmentLoader.MAX_ATTACHMENTS))
        }
        scope.launch {
            val result = AttachmentLoader.load(activity, selected)
            items.addAll(result.attachments)
            render()
            if (result.failed > 0) {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.chat_attach_failed, result.failed),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
