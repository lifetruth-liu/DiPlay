package com.shilapi.xcertplay.transport

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbCompletionReaperTest {
    private val completions = LinkedBlockingQueue<String>()
    private val reaps = AtomicInteger()
    private val reaper = UsbCompletionReaper("test-reaper") {
        reaps.incrementAndGet()
        completions.take().takeUnless { it == FAILED }
    }

    @Test fun timesOutWhileTheQueuedRequestIsPendingAndKeepsItForTheNextWait() {
        reaper.queued()
        assertThrows(TimeoutException::class.java) { reaper.await(30) }
        completions.put("read")
        assertEquals("read", reaper.await(1_000))
        reaper.close()
    }

    @Test fun completionsAreReturnedInOrder() {
        reaper.queued()
        reaper.queued()
        completions.put("first")
        completions.put("second")
        assertEquals("first", reaper.await(1_000))
        assertEquals("second", reaper.await(1_000))
        reaper.close()
    }

    @Test fun doesNotBlockInTheReapCallWithNothingInFlight() {
        reaper.queued()
        completions.put("read")
        assertEquals("read", reaper.await(1_000))
        TimeUnit.MILLISECONDS.sleep(50)
        assertEquals(1, reaps.get())
        reaper.close()
    }

    @Test fun aFailedConnectionEndsEveryLaterWait() {
        reaper.queued()
        completions.put(FAILED)
        assertNull(reaper.await(1_000))
        assertNull(reaper.await(1_000))
        reaper.close()
    }

    @Test fun lateStatusCompletionDoesNotSatisfyBulkRead() {
        reaper.queued()
        assertThrows(TimeoutException::class.java) { reaper.await(30, "status") }
        reaper.queued()
        completions.put("status")
        completions.put("bulk")
        assertEquals("bulk", reaper.await(1_000, "bulk"))
        assertEquals("status", reaper.await(1_000, "status"))
        reaper.close()
    }

    @Test fun closingWakesBothReadersAndDrainsPendingRequests() {
        reaper.queued()
        reaper.queued()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val status = executor.submit<String?> { reaper.await(5_000, "status") }
            val bulk = executor.submit<String?> { reaper.await(5_000, "bulk") }
            reaper.close()
            assertNull(status.get(1, TimeUnit.SECONDS))
            assertNull(bulk.get(1, TimeUnit.SECONDS))
            completions.put("status")
            completions.put("bulk")
            assertTrue(reaper.awaitStopped(1_000))
        } finally {
            reaper.close()
            completions.offer(FAILED)
            executor.shutdownNow()
        }
    }

    private companion object { const val FAILED = "failed" }
}
