package com.kaori.lingtouch.assist

import android.content.Context
import android.content.Intent

/** Single entry point used by the ACTION_ASSIST activity, the voice interaction session and Settings. */
object AssistLauncher {

    fun intent(context: Context): Intent = Intent(context, AssistActivity::class.java).addFlags(
        Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
    )

    fun launch(context: Context): Boolean = runCatching {
        context.startActivity(intent(context))
        true
    }.getOrDefault(false)
}
