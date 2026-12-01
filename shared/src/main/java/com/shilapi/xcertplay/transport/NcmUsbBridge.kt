package com.shilapi.xcertplay.transport

import android.util.Log
import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/** Platform bulk operations on a configured CDC-NCM function. */
internal interface NcmBulkIo : Closeable {
    val packetSize: Int
    val statusPacketSize: Int?
    val statusReadTimeoutMillis: Int get() = 20
    fun write(block: ByteArray, timeoutMillis: Int): Int
    fun read(buffer: ByteArray, timeoutMillis: Long): Int?
    fun readStatus(buffer: ByteArray, timeoutMillis: Int): Int
    fun stopReads()
}

/**
 * A blocking NCM data pipe that moves Ethernet frames as NTB16 blocks over bulk endpoints.
 *
 * The platform adapter owns the claimed NCM interfaces. All calls may block and must
 * run away from the application main thread.
 */
class NcmUsbBridge internal constructor(
    private val io: NcmBulkIo,
    descriptorHostMac: ByteArray?,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {
    private val descriptorMac = descriptorHostMac?.copyOf()
    val hostMac: ByteArray? get() = descriptorMac?.copyOf()
    private val stateLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var closed = false
    private var failure: IphoneUsbException? = null
    private var sequence = 0
    private var loggedWriteTimeout = false
    private var bulkOutAccepted = false
    @Volatile private var startupProbes: List<ByteArray> = emptyList()
    private var startupProbeIndex = 0
    private var startupCancelled: () -> Boolean = { false }
    @Volatile private var notReadyFrames = 0L
    @Volatile private var sentFrames = 0L
    @Volatile private var shortWriteCount = 0L
    @Volatile private var queueHighWaterFrames = 0L
    @Volatile private var queueHighWaterBytes = 0L

    /** [System.nanoTime] when the iPhone first took a frame on bulk OUT, or null while it still NAKs the pipe. */
    @Volatile var linkOpenedAtNanos: Long? = null
        private set
    private val frames = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var receiveMaxFrames = MAX_QUEUED_FRAMES
    private var receiveMaxBytes = MAX_QUEUED_BYTES
    private var boundedPrototypeReceive = false
    @Volatile var rejectedReceiveFrames = 0L
        private set
    private val rejectReceiveFrame: () -> Unit = { rejectedReceiveFrames++ }
    private var buffered = ByteArray(0)
    private var bufferedSize = 0
    private var optionalShortPacketPad = false
    // A full-speed link uses 64-byte packets; the short-packet pad follows the real packet size.
    private val usbPacketSize = io.packetSize.takeIf { it > 0 } ?: USB_PACKET_SIZE
    private val resyncTimes = ArrayDeque<Long>()
    @Volatile private var resyncCount = 0L
    private var resyncReason: String? = null
    private var resyncSkipped = 0
    private val readBuffer = ByteArray(READ_CHUNK_BYTES)
    private val traffic = NcmTrafficCounter()
    private val transferDiagnostics = NcmTransferDiagnostics()
    @Volatile private var sessionActive = false
    private val statusRunning = AtomicBoolean(io.statusPacketSize != null)
    private val statusThread = io.statusPacketSize?.let { packetSize ->
        Thread({ drainStatus(packetSize) }, "ncm-status-in").apply {
            isDaemon = true
            start()
        }
    }

    /** Wraps one Ethernet frame in one NTB16 block and writes it to bulk OUT. */
    fun send(frame: ByteArray, timeoutMillis: Int) {
        when (val result = sendFrame(frame, timeoutMillis)) {
            is NcmSendResult.Failed -> throw result.cause
            NcmSendResult.Sent, NcmSendResult.NotReady -> Unit
        }
    }

    /** Blocking USB operation for an I/O worker; never call on the lwIP core thread. */
    fun sendFrame(frame: ByteArray, timeoutMillis: Int): NcmSendResult {
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        return synchronized(writeLock) {
            try {
                sendLocked(frame, timeoutMillis)
            } catch (error: IphoneUsbException) {
                NcmSendResult.Failed(error)
            }
        }
    }

    private fun sendLocked(frame: ByteArray, timeoutMillis: Int): NcmSendResult {
        checkOpen()
        val sequence = synchronized(stateLock) {
            checkOpenLocked()
            this.sequence.also { this.sequence = (this.sequence + 1) and 0xffff }
        }
        val block = Ntb16Codec.build(frame, sequence)
        // bulkTransfer() pins `block` in a JNI critical section until it returns (see the read
        // path above). While the phone still NAKs this pipe, every frame waited out the full
        // timeout, and each USBMUX write of the iAP2 handshake finished only when one expired:
        // ~2 s per step on Android 8.1–14 (#634, #335, #301). Until the phone takes its first
        // frame, a frame that cannot go out at once is dropped, as it was after the full timeout.
        val writeTimeout = if (bulkOutAccepted) timeoutMillis else minOf(timeoutMillis, NOT_READY_WRITE_TIMEOUT_MILLIS)
        val writeStarted = System.nanoTime()
        val transferred = try {
            io.write(block, writeTimeout)
        } catch (error: RuntimeException) {
            emitDiagnostic("NCM transfer tx exception=${error.javaClass.simpleName} timeoutMs=$writeTimeout durationMs=${(System.nanoTime() - writeStarted) / 1_000_000L}")
            throw failSession("NCM write failed", error)
        }
        val writeDuration = System.nanoTime() - writeStarted
        // A detach/close may have completed while bulkTransfer was in flight.
        var readyDiagnostic: String? = null
        var linkOpenedDiagnostic: String? = null
        val result = synchronized(stateLock) {
            checkOpenLocked()
            val firstAccepted = !bulkOutAccepted && transferred == block.size
            completeSendLocked(transferred, block.size).also {
                if (firstAccepted) {
                    readyDiagnostic = "NCM bulk-out ready after $notReadyFrames dropped frames"
                    linkOpenedDiagnostic =
                        "NCM link open: complete bulk-out accepted after $notReadyFrames short-timeout probes"
                }
            }
        }
        readyDiagnostic?.let { message -> runCatching { onDiagnostic(message) } }
        linkOpenedDiagnostic?.let { message -> runCatching { onDiagnostic(message) } }
        transferDiagnostics.write(block.size, transferred, writeTimeout, writeDuration, frame)?.let(::emitDiagnostic)
        return result
    }

    private fun emitDiagnostic(message: String) { runCatching { onDiagnostic(message) } }

    private fun completeSendLocked(transferred: Int, expected: Int): NcmSendResult {
        // Before StartCarPlaySession the phone keeps the NCM data path NAKed. Android reports the
        // resulting timeout as -1; it is not a detach and later packets must be allowed to retry.
        if (transferred <= 0) {
            if (!bulkOutAccepted) notReadyFrames++
            if (!loggedWriteTimeout) {
                loggedWriteTimeout = true
                Log.i(TAG, "ncm bulk-out not ready; retaining bridge for retry")
            }
            return NcmSendResult.NotReady
        }
        if (transferred != expected) {
            shortWriteCount++
            return NcmSendResult.Failed(failSession("NCM write transferred $transferred of $expected bytes"))
        }
        if (!bulkOutAccepted) {
            bulkOutAccepted = true
            linkOpenedAtNanos = System.nanoTime()
        }
        sentFrames++
        traffic.sent()
        if (loggedWriteTimeout) {
            loggedWriteTimeout = false
            Log.i(TAG, "ncm bulk-out became ready")
        }
        return NcmSendResult.Sent
    }

    /** Frames to and from the iPhone so far, for a report line; see [NcmTrafficCounter]. */
    fun trafficSummary(airPlayPort: Int?): String = traffic.summary(airPlayPort)

    internal data class RuntimeCounters(
        val txSent: Long,
        val txNotReady: Long,
        val txShortWrite: Long,
        val rxResync: Long,
        val rxRejected: Long,
        val rxQueueHighWaterFrames: Long,
        val rxQueueHighWaterBytes: Long,
    )

    internal fun runtimeCounters() = RuntimeCounters(
        txSent = sentFrames,
        txNotReady = notReadyFrames,
        txShortWrite = shortWriteCount,
        rxResync = resyncCount,
        rxRejected = rejectedReceiveFrames,
        rxQueueHighWaterFrames = queueHighWaterFrames,
        rxQueueHighWaterBytes = queueHighWaterBytes,
    )

    /** Whether the iPhone tried to connect to [port] at or after [sinceNanos]; see [NcmTrafficCounter]. */
    fun connectionAttemptSince(port: Int, sinceNanos: Long): Boolean = traffic.connectionAttemptSince(port, sinceNanos)

    /** Installed before the selected backend starts its only NCM receive worker. */
    internal fun enableStartupProbes(hostMac: ByteArray, hostIp: ByteArray, isCancelled: () -> Boolean) =
        synchronized(writeLock) {
            startupProbes = EthernetIpv6Codec.ncmStartupProbes(hostMac, hostIp)
            startupCancelled = isCancelled
        }

    private fun sendStartupProbe(): Boolean = synchronized(writeLock) {
        if (startupProbes.isEmpty()) return false
        if (startupCancelled()) {
            startupProbes = emptyList()
            startupCancelled = { false }
            return false
        }
        val probe = startupProbes[startupProbeIndex]
        startupProbeIndex = (startupProbeIndex + 1) % startupProbes.size
        val result = sendLocked(probe, NOT_READY_WRITE_TIMEOUT_MILLIS)
        if (result is NcmSendResult.Failed) throw result.cause
        true
    }

    /**
     * Returns the next complete Ethernet frame, or null when [timeoutMillis] elapses without one.
     * USB reads may split or coalesce NTB blocks; this method reassembles whole blocks internally.
     */
    fun recv(timeoutMillis: Long): ByteArray? {
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        // Use the same serialized OUT path as backend traffic. A short IN slice keeps
        // solicitations going during Lockdown even when the phone has not sent anything.
        val waitMillis = if (startupProbes.isNotEmpty() && sendStartupProbe())
            minOf(timeoutMillis, NOT_READY_WRITE_TIMEOUT_MILLIS.toLong()) else timeoutMillis
        synchronized(readLock) {
            checkOpen()
            if (frames.isNotEmpty()) return pollFrame()

            val deadline = System.nanoTime() + waitMillis * NANOS_PER_MILLISECOND
            while (true) {
                drainFrames()
                if (frames.isNotEmpty()) return pollFrame()
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return null
                val chunkLength =
                    readChunk((remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
                        ?: continue
                appendBuffered(readBuffer, chunkLength)
            }
        }
    }

    /** Configure once under exclusive ownership, before starting the prototype I/O workers. */
    internal fun limitReceiveQueue(maxFrames: Int, maxBytes: Int) = synchronized(readLock) {
        require(maxFrames in 1..MAX_QUEUED_FRAMES && maxBytes in 1514..MAX_QUEUED_BYTES)
        checkOpen()
        if (frames.size > maxFrames || queuedBytes > maxBytes) throw IphoneUsbException.ResourceLimit("NCM receive queue exceeds new budget")
        receiveMaxFrames = maxFrames; receiveMaxBytes = maxBytes; boundedPrototypeReceive = true
    }

    override fun close() {
        statusRunning.set(false)
        synchronized(stateLock) {
            if (closed) return
            closed = true
        }
        io.stopReads()
        statusThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(io.statusReadTimeoutMillis + 250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        io.close()
        emitDiagnostic("NCM transfer close completedTransfersOnly=true ${transferDiagnostics.summary()} ${traffic.summary(null)}")
    }

    internal fun markSessionActive() {
        sessionActive = true
    }

    private fun drainStatus(packetSize: Int) {
        val buffer = ByteArray(packetSize.coerceAtLeast(64))
        var lastTimeout: Int? = null
        while (statusRunning.get()) {
            val timeout = if (sessionActive) NcmStatusReadTimeout.ACTIVE_MILLIS else io.statusReadTimeoutMillis
            if (timeout != lastTimeout) {
                lastTimeout = timeout
                emitDiagnostic("NCM status poll timeoutMs=$timeout")
            }
            val transferred = try {
                io.readStatus(buffer, timeout)
            } catch (_: Exception) {
                return
            }
            if (transferred <= 0) {
                try {
                    Thread.sleep(STATUS_POLL_INTERVAL_MILLIS)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            transferDiagnostics.status(buffer, transferred)?.let(::emitDiagnostic)
        }
    }

    private fun drainFrames() {
        while (true) {
            // wBlockLength describes the complete NTB. A packet-aligned USB transfer may end
            // with a ZLP (no byte in the buffer), or carry one zero byte to force a short packet.
            // Do not wait for that optional byte or consume the next NTB's header as padding.
            // Keep this state when the pad/header arrives in a later USB completion.
            if (optionalShortPacketPad && bufferedSize > 0) {
                optionalShortPacketPad = false
                when (buffered[0].toInt() and 0xff) {
                    0 -> discard(1)
                    Ntb16Codec.NTH16_SIG and 0xff -> Unit // The next header is validated below.
                    else -> if (!resynchronize("Invalid NTB16 short-packet pad")) return
                }
            }
            if (bufferedSize < NTH16_LENGTH) return
            val blockLength = readU16(buffered, 8)
            if (readU32(buffered, 0) != Ntb16Codec.NTH16_SIG) {
                if (!resynchronize("NCM read buffer does not begin with an NTB16 header")) return
                continue
            }
            if (blockLength < 28) {
                if (!resynchronize("Invalid NTB16 block length $blockLength")) return
                continue
            }
            if (bufferedSize < blockLength) return
            val parsed = try {
                Ntb16Codec.parseBounded(buffered, 0, blockLength, receiveMaxFrames - frames.size,
                    receiveMaxBytes - queuedBytes, if (boundedPrototypeReceive) 14 else 1,
                    if (boundedPrototypeReceive) 1514 else 65_507, rejectReceiveFrame)
            } catch (_: Ntb16Codec.ReceiveLimitExceeded) { throw receiveLimitFailure() }
            for (frame in parsed) enqueueFrame(frame)
            discard(blockLength)
            optionalShortPacketPad = blockLength % usbPacketSize == 0
            finishResync()
            // Let the consumer drain this NTB before admitting the next buffered block.
            if (boundedPrototypeReceive && frames.isNotEmpty()) return
        }
    }

    /**
     * Android reaps a bulk transfer that failed part way (babble, CRC, a dropped packet) as a
     * normal completion with whatever bytes arrived, so a damaged NTB can leave the stream
     * misaligned. Like Linux cdc_ncm, drop the damaged bytes and continue at the next valid NTB16
     * header; TCP resends what was lost. Returns false while no header is buffered yet. Damage
     * that keeps recurring still fails the session, as before.
     */
    private fun resynchronize(reason: String): Boolean {
        if (resyncReason == null) {
            val now = System.nanoTime()
            while (resyncTimes.isNotEmpty() && now - resyncTimes.first() > RESYNC_WINDOW_NANOS) resyncTimes.removeFirst()
            if (resyncTimes.size >= MAX_RESYNCS_PER_WINDOW) throw failSession("$reason (repeated)")
            resyncTimes.addLast(now)
            resyncCount++
            resyncReason = reason
            resyncSkipped = 0
        }
        val next = (1..bufferedSize - NTH16_LENGTH).firstOrNull(::plausibleHeaderAt)
        // Without a header, keep the bytes that could still be the start of one.
        val skipped = next ?: (bufferedSize - (NTH16_LENGTH - 1)).coerceAtLeast(0)
        discard(skipped)
        resyncSkipped += skipped
        return next != null
    }

    private fun finishResync() {
        val reason = resyncReason ?: return
        resyncReason = null
        if (resyncCount <= LOGGED_RESYNCS.toLong() || resyncCount % 50 == 0L) {
            runCatching { onDiagnostic("NCM resynchronized after $reason; skipped=$resyncSkipped resyncs=$resyncCount") }
        }
    }

    /** Stricter than the normal path, so payload bytes are unlikely to pass as a header. */
    private fun plausibleHeaderAt(offset: Int): Boolean {
        if (readU32(buffered, offset) != Ntb16Codec.NTH16_SIG) return false
        val headerLength = readU16(buffered, offset + 4)
        val blockLength = readU16(buffered, offset + 8)
        val ndpIndex = readU16(buffered, offset + 10)
        return headerLength == NTH16_LENGTH && blockLength >= 28 &&
            ndpIndex >= NTH16_LENGTH && ndpIndex % 4 == 0 && ndpIndex + 8 <= blockLength
    }

    private fun discard(count: Int) {
        if (count <= 0) return
        buffered.copyInto(buffered, 0, count, bufferedSize)
        bufferedSize -= count
    }

    private fun appendBuffered(source: ByteArray, length: Int) {
        val required = bufferedSize + length
        if (required > buffered.size) {
            val capacity = maxOf(required, maxOf(READ_CHUNK_BYTES, buffered.size * 2))
            val grown = ByteArray(capacity)
            buffered.copyInto(grown, 0, 0, bufferedSize)
            buffered = grown
        }
        source.copyInto(buffered, bufferedSize, 0, length)
        bufferedSize += length
    }

    private fun enqueueFrame(frame: ByteArray) {
        if (frames.size >= receiveMaxFrames || queuedBytes + frame.size > receiveMaxBytes) {
            throw receiveLimitFailure()
        }
        frames.addLast(frame)
        queuedBytes += frame.size
        queueHighWaterFrames = maxOf(queueHighWaterFrames, frames.size.toLong())
        queueHighWaterBytes = maxOf(queueHighWaterBytes, queuedBytes.toLong())
    }

    private fun receiveLimitFailure(): IphoneUsbException {
        val error = if (boundedPrototypeReceive) IphoneUsbException.ResourceLimit("NCM receive budget exceeded")
            else IphoneUsbException.DeviceUnavailable("NCM frame queue exceeded its bounds")
        synchronized(stateLock) { if (failure == null) failure = error }
        return error
    }

    private fun pollFrame(): ByteArray {
        val frame = frames.removeFirst()
        queuedBytes -= frame.size
        val header = traffic.received(frame)
        transferDiagnostics.received(frame, header)?.let(::emitDiagnostic)
        return frame
    }

    private fun readChunk(timeoutMillis: Long): Int? {
        checkOpen()
        return try {
            io.read(readBuffer, timeoutMillis)
        } catch (error: IphoneUsbException) {
            if (error is IphoneUsbException.DeviceUnavailable) failSession(error.message.orEmpty(), error.cause)
            throw error
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
    }

    private fun failSession(message: String, cause: Throwable? = null): IphoneUsbException.DeviceUnavailable {
        val error = IphoneUsbException.DeviceUnavailable(message, cause)
        synchronized(stateLock) {
            if (failure == null) failure = error
        }
        return error
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw IphoneUsbException.DeviceUnavailable("NCM bridge is closed")
    }

    private fun readU16(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or ((source[offset + 1].toInt() and 0xff) shl 8)

    private fun readU32(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or
            ((source[offset + 1].toInt() and 0xff) shl 8) or
            ((source[offset + 2].toInt() and 0xff) shl 16) or
            ((source[offset + 3].toInt() and 0xff) shl 24)

    companion object {
        private const val TAG = "xcertplay-usb"
        private const val READ_CHUNK_BYTES = 32 * 1024
        private const val USB_PACKET_SIZE = 512
        private const val NTH16_LENGTH = 12
        private const val MAX_RESYNCS_PER_WINDOW = 16
        private const val RESYNC_WINDOW_NANOS = 10_000_000_000L
        private const val LOGGED_RESYNCS = 5
        internal const val USB_SETUP_ATTEMPTS = 5
        private const val USB_SETUP_RETRY_MILLIS = 100L
        private const val STATUS_POLL_INTERVAL_MILLIS = 500L
        internal const val NOT_READY_WRITE_TIMEOUT_MILLIS = 20
        private const val MAX_QUEUED_FRAMES = 256
        private const val MAX_QUEUED_BYTES = 1 shl 20
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /**
         * Retries a USB setup call that a vendor kernel can lose to its own cdc_ncm driver, which may
         * rebind between Android's forced detach and the claim (#518). Returns the successful attempt.
         */
        internal fun retryUsbSetup(
            attempts: Int = USB_SETUP_ATTEMPTS,
            pause: (Long) -> Unit = Thread::sleep,
            action: () -> Boolean,
        ): Int? {
            for (attempt in 1..attempts) {
                if (action()) return attempt
                if (attempt < attempts) pause(USB_SETUP_RETRY_MILLIS)
            }
            return null
        }

    }
}
