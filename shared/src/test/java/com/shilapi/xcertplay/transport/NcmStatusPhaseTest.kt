package com.shilapi.xcertplay.transport

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class NcmStatusPhaseTest {
    @Test fun nextReadUsesActiveTimeoutWithoutInterruptingPendingRead() {
        for (startupTimeout in listOf(50, 150)) {
            val observed = LinkedBlockingQueue<Int>()
            val resume = LinkedBlockingQueue<Unit>()
            NcmUsbBridge(object : NcmBulkIo {
                override val packetSize = 512
                override val statusPacketSize = 64
                override val statusReadTimeoutMillis = startupTimeout
                override fun write(block: ByteArray, timeoutMillis: Int) = block.size
                override fun read(buffer: ByteArray, timeoutMillis: Long): Int? = null
                override fun readStatus(buffer: ByteArray, timeoutMillis: Int): Int {
                    observed.add(timeoutMillis)
                    resume.poll(2, TimeUnit.SECONDS)
                    return 8
                }
                override fun stopReads() { resume.offer(Unit) }
                override fun close() = Unit
            }, null).use { bridge ->
                assertEquals(startupTimeout, observed.poll(2, TimeUnit.SECONDS))
                bridge.markSessionActive()
                resume.add(Unit)
                assertEquals(20, observed.poll(2, TimeUnit.SECONDS))
            }
        }
    }
}
