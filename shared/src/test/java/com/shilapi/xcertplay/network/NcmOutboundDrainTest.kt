package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.transport.NcmSendResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NcmOutboundDrainTest {
    @Test fun aQuietIntervalCannotHideABlockedUsbWrite() {
        val drain = NcmOutboundDrain()
        val sample = drain.missedWrites()
        val inFlight = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val writer = Thread {
            drain.write {
                inFlight.countDown()
                complete.await()
                NcmSendResult.Sent
            }
        }.apply { start() }
        try {
            assertTrue(inFlight.await(2, TimeUnit.SECONDS))
            assertFalse(drain.awaitQuiet(sample, timeoutMillis = 25, quietMillis = 0))
        } finally {
            complete.countDown()
            writer.join(2_000)
        }
        assertTrue(drain.awaitQuiet(sample, timeoutMillis = 25, quietMillis = 0))
    }

    @Test fun aTimedOutUsbWriteIsNotReportedAsDelivered() {
        val drain = NcmOutboundDrain()
        val sample = drain.missedWrites()
        drain.write { NcmSendResult.NotReady }
        assertFalse(drain.awaitQuiet(sample, timeoutMillis = 25, quietMillis = 0))
    }
}
