package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Iap2LinkEngineFileTransferTest {
    @Test fun writtenCsmSendWaitsForTheUnderlyingTransport() {
        val frame = Iap2Frame(0x4301, ByteArray(0))
        val encoded = frame.encodedFrame().toList()
        val writing = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val sync = Iap2LinkEngine.SynchronizationPayload(8, 4096, 2_000, 500, 4, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2)))
        val wire = object : BlockingDuplexByteStream {
            private var firstRead = true
            override fun send(data: ByteArray) {
                if (data.toList().windowed(encoded.size).contains(encoded)) {
                    writing.countDown()
                    check(allowWrite.await(3, TimeUnit.SECONDS))
                }
            }
            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                if (firstRead) {
                    firstRead = false
                    return packet(0xc0, 1, 99, 0, sync.encode())
                }
                Thread.sleep(timeoutMillis.coerceAtMost(10))
                return null
            }
            override fun close() { allowWrite.countDown() }
        }
        Iap2CsmChannel.open(wire).use { csm ->
            assertTrue(csm.awaitReady(1_000))
            val sender = Executors.newSingleThreadExecutor()
            try {
                val result = sender.submit { csm.sendAndAwaitWrite(frame, 2_000) }
                assertTrue(writing.await(1, TimeUnit.SECONDS))
                assertFalse(result.isDone)
                allowWrite.countDown()
                result.get(1, TimeUnit.SECONDS)
            } finally {
                allowWrite.countDown()
                sender.shutdownNow()
            }
        }
    }

    @Test
    fun routesAndRepliesOnTheNegotiatedFileTransferSession() {
        val engine = Iap2LinkEngine()
        engine.start(wiredInitiator = true, nowMillis = 0)
        engine.takeOutput()
        val synchronization = Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 8,
            maxLength = 4096,
            retransmissionTimeoutMillis = 2_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = 3,
            sessions = listOf(
                Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2),
                Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, 1, 2),
            ),
        )
        engine.feed(packet(0xc0, 1, 99, 0, synchronization.encode()), 1)
        assertTrue(engine.writable())
        while (engine.pollEvent() != null) Unit
        engine.takeOutput()

        val datagram = byteArrayOf(0x81.toByte(), 4, 0, 0, 0, 0, 0, 0, 0, 5, 0, 2)
        engine.feed(packet(0x40, 2, 99, Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, datagram), 2)
        val event = engine.pollEvent() as Iap2LinkEngine.Event.Session
        assertEquals(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, event.sessionId)
        assertArrayEquals(datagram, event.bytes)
        engine.takeOutput()

        val start = byteArrayOf(0x81.toByte(), 1)
        engine.sendSession(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, start, 3)
        val reply = engine.takeOutput()
        assertEquals(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, reply[7].toInt() and 0xff)
        assertArrayEquals(start, reply.copyOfRange(9, 11))
    }

    private fun packet(
        control: Int,
        sequence: Int,
        acknowledgement: Int,
        sessionId: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = 10 + payload.size
        val header = byteArrayOf(
            0xff.toByte(), 0x5a, (length ushr 8).toByte(), length.toByte(),
            control.toByte(), sequence.toByte(), acknowledgement.toByte(), sessionId.toByte(), 0,
        )
        header[8] = checksum(header.copyOf(8)).toByte()
        return header + payload + checksum(payload).toByte()
    }

    private fun checksum(bytes: ByteArray): Int =
        (-bytes.sumOf { it.toInt() and 0xff }) and 0xff
}
