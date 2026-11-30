package com.shilapi.xcertplay.orchestration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WiredStartWatchdogTest {
    private var now = 0L
    private var deadline: Long? = null
    private var timer: (() -> Unit)? = null
    private var cancelled = 0
    private var timeouts = 0

    private fun watchdog() = WiredStartWatchdog(
        schedule = { delay, action ->
            deadline = now + delay
            timer = action
            val cancel: () -> Unit = { cancelled++ }
            cancel
        },
        onTimeout = { timeouts++ },
    )

    @Test fun nothingIsTimedBeforeTheStartRequest() {
        watchdog()
        assertNull(timer)
    }

    @Test fun anIphoneThatNeverOpensTheSessionEndsTheAttemptOnce() {
        val watch = watchdog()
        watch.startSessionSent()
        assertEquals(30_000L, deadline)
        timer!!()
        timer!!()
        assertEquals(1, timeouts)
    }

    @Test fun aRepeatedStartRequestKeepsTheFirstDeadline() {
        val watch = watchdog()
        watch.startSessionSent()
        now += 20_000L
        watch.startSessionSent()
        assertEquals(30_000L, deadline)
        assertEquals(0, cancelled)
    }

    @Test fun readinessOrTeardownCancelsEvenAnAlreadyQueuedCallback() {
        val watch = watchdog()
        watch.startSessionSent()
        watch.terminate()
        timer!!()
        assertEquals(1, cancelled)
        assertEquals(0, timeouts)
    }

    @Test fun readinessBeforeStartPreventsScheduling() {
        val watch = watchdog()
        watch.terminate()
        watch.startSessionSent()
        assertNull(timer)
    }
}
