package com.kaori.lingtouch.agent

/** Per-run limits and screen data choices. Zero means unlimited for numeric limits. */
data class ScreenDataPolicy(
    val includeUiText: Boolean = true,
    val includeOcr: Boolean = false,
    val includeScreenshot: Boolean = false
)

data class TaskRunOptions(
    val maxDurationMinutes: Int = 0,
    val maxApiRequests: Int = 0,
    val screenData: ScreenDataPolicy = ScreenDataPolicy()
) {
    fun deadlineFrom(startedAt: Long): Long =
        if (maxDurationMinutes <= 0) 0L else startedAt + maxDurationMinutes * 60_000L
}
