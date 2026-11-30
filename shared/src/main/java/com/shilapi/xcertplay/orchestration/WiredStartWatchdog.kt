package com.shilapi.xcertplay.orchestration

/** One startup deadline per wired attempt, regardless of how often Start is sent. */
internal class WiredStartWatchdog(
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val onTimeout: () -> Unit,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
) {
    private var armed = false
    private var finished = false
    private var cancelTimer: (() -> Unit)? = null

    @Synchronized fun startSessionSent() {
        if (armed || finished) return
        armed = true
        cancelTimer = schedule(timeoutMillis, ::expire)
    }

    @Synchronized fun terminate() {
        if (finished) return
        finished = true
        cancelTimer?.invoke()
        cancelTimer = null
    }

    private fun expire() {
        synchronized(this) {
            if (finished) return
            finished = true
            cancelTimer = null
        }
        onTimeout()
    }

    companion object {
        const val TIMEOUT_MILLIS = 30_000L
    }
}
