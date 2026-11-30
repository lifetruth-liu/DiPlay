package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.transport.EthernetIpv6Codec
import com.shilapi.xcertplay.transport.NcmSendResult
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Moves IPv6 packets between an Android VpnService tun and the iPhone NCM Ethernet link.
 *
 * NCM carries Ethernet frames while the tun is a layer-3 device, so this bridge strips and
 * restores the Ethernet II header. Link-local neighbor discovery stays in the Android kernel,
 * mirroring LIVI's reliance on the host kernel for NDP on its TAP interface.
 */
class Ipv6NcmBridge(
    private val ncm: NcmUsbBridge,
    private val tun: ParcelFileDescriptor,
    private val hostMac: ByteArray,
    private val onError: (Throwable) -> Unit,
) : Closeable {
    init {
        require(hostMac.size == EthernetIpv6Codec.MAC_BYTES) { "hostMac must be 6 bytes" }
    }

    @Volatile
    private var peerMac: ByteArray? = null
    private var loggedInbound = false
    private var loggedOutbound = false
    private var loggedWaitingForPeer = false
    private val logGate = Ipv6NcmBridgeLogGate()
    private var inboundLogBudget = 16
    private var outboundLogBudget = 24
    private val running = AtomicBoolean(false)
    private val outbound = NcmOutboundDrain()
    @Volatile private var resourcesClosed = false
    @Volatile internal var releaseFailed = false
        private set
    @Volatile private var closingOutbound = false
    private lateinit var ncmToTunThread: Thread
    private lateinit var tunToNcmThread: Thread

    fun start() {
        check(running.compareAndSet(false, true)) { "bridge is already started" }
        ncmToTunThread = Thread(::runNcmToTun, "ncm-ipv6-in").apply {
            isDaemon = true
        }
        tunToNcmThread = Thread(::runTunToNcm, "ncm-ipv6-out").apply {
            isDaemon = true
        }
        ncmToTunThread.start()
        tunToNcmThread.start()
    }

    /** Sample before closing sockets so FIN output is included in the local drain. */
    internal fun beginOutboundDrain(): Long {
        closingOutbound = true
        return outbound.missedWrites()
    }

    internal fun awaitOutboundDrain(missedBeforeClose: Long): Boolean =
        outbound.awaitQuiet(missedBeforeClose, TX_DRAIN_TIMEOUT_MILLIS, TX_DRAIN_QUIET_MILLIS)

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        try {
            try { ncm.close() } finally { tun.close() }
            resourcesClosed = true
        } catch (error: Throwable) {
            releaseFailed = true
            throw error
        } finally {
            if (::ncmToTunThread.isInitialized) join(ncmToTunThread)
            if (::tunToNcmThread.isInitialized) join(tunToNcmThread)
        }
    }

    internal fun awaitReleased(timeoutMillis: Long): Boolean {
        if (!resourcesClosed) return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val workers = listOfNotNull(
            if (::ncmToTunThread.isInitialized) ncmToTunThread else null,
            if (::tunToNcmThread.isInitialized) tunToNcmThread else null,
        )
        for (worker in workers) {
            if (worker === Thread.currentThread()) return false
            while (worker.isAlive) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                TimeUnit.NANOSECONDS.timedJoin(worker, remaining)
            }
        }
        return true
    }

    private fun runNcmToTun() {
        val output = FileOutputStream(tun.fileDescriptor)
        try {
            while (running.get()) {
                val frame = ncm.recv(READ_TIMEOUT_MILLIS) ?: continue
                val ipv6 = EthernetIpv6Codec.parseIpv6View(frame) ?: continue
                peerMac = ipv6.sourceMac
                if (!loggedInbound) {
                    loggedInbound = true
                    Log.i(
                        TAG,
                        "ncm first inbound ipv6 bytes=${ipv6.payloadLength} " +
                            "peer=${ipv6.sourceMac.macString()}",
                    )
                }
                if (inboundLogBudget > 0) {
                    inboundLogBudget--
                    Log.i(TAG, "ncm inbound ${frame.summary(ipv6.payloadOffset)}")
                }
                output.write(frame, ipv6.payloadOffset, ipv6.payloadLength)
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun runTunToNcm() {
        val input = FileInputStream(tun.fileDescriptor)
        val buffer = ByteArray(TUN_READ_BYTES)
        try {
            while (running.get()) {
                val length = input.read(buffer)
                if (length == -1) {
                    if (running.get()) onError(IOException("NCM IPv6 tunnel closed"))
                    return
                }
                // Android's TUN fd may transiently report a zero-byte read while its network is
                // being registered. It is neither EOF (-1) nor an IPv6 packet.
                if (length == 0) {
                    LockSupport.parkNanos(ZERO_READ_BACKOFF_NANOS)
                    continue
                }
                val result = outbound.write {
                    val tunPacket = buffer.copyOf(length)
                    val ipv6 = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(tunPacket, hostMac)
                    if (ipv6.size != tunPacket.size && logGate.shouldLogNeighborAdvertisementRewrite()) {
                        Log.i(TAG, "ncm added target-link-layer option to neighbor advertisement")
                    }
                    if (outboundLogBudget > 0) {
                        outboundLogBudget--
                        Log.i(TAG, "ncm outbound ${ipv6.summary(0)}")
                    }
                    val multicastMac = EthernetIpv6Codec.multicastDestinationMac(ipv6)
                    val mac = multicastMac ?: peerMac
                    if (mac == null) {
                        if (!loggedWaitingForPeer) {
                            loggedWaitingForPeer = true
                            Log.i(TAG, "ncm deferred outbound unicast bytes=$length until peer MAC is learned")
                        }
                        return@write NcmSendResult.NotReady
                    }
                    if (!loggedOutbound) {
                        loggedOutbound = true
                        Log.i(
                            TAG,
                            "ncm first outbound ipv6 bytes=$length destination=${mac.macString()} multicast=${multicastMac != null}",
                        )
                    }
                    val frame = EthernetIpv6Codec.build(hostMac, mac, ipv6)
                    val timeout = if (closingOutbound) NcmUsbBridge.NOT_READY_WRITE_TIMEOUT_MILLIS else WRITE_TIMEOUT_MILLIS
                    ncm.sendFrame(frame, timeout)
                }
                if (result is NcmSendResult.Failed) throw result.cause
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun join(thread: Thread) {
        if (thread === Thread.currentThread()) return
        try {
            thread.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) thread.interrupt()
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun ByteArray.summary(offset: Int): String {
        val payloadBytes = size - offset
        if (payloadBytes < 40) return "truncated bytes=$payloadBytes"
        val source = InetAddress.getByAddress(copyOfRange(offset + 8, offset + 24)).hostAddress
        val destination = InetAddress.getByAddress(copyOfRange(offset + 24, offset + 40)).hostAddress
        val nextHeader = this[offset + 6].toInt() and 0xff
        val detail = when {
            nextHeader == 6 && payloadBytes >= 44 -> " tcp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 17 && payloadBytes >= 44 -> " udp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 58 && payloadBytes >= 41 -> " icmp6=${this[offset + 40].toInt() and 0xff}"
            else -> ""
        }
        return "bytes=$payloadBytes src=$source dst=$destination next=$nextHeader$detail"
    }

    private fun ByteArray.u16(offset: Int): Int =
        ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

    private companion object {
        const val TAG = "xcertplay-usb"
        const val READ_TIMEOUT_MILLIS = 1_000L
        const val WRITE_TIMEOUT_MILLIS = 2_000
        private const val TX_DRAIN_TIMEOUT_MILLIS = 500L
        private const val TX_DRAIN_QUIET_MILLIS = 50L
        const val TUN_READ_BYTES = 4_096
        const val ZERO_READ_BACKOFF_NANOS = 1_000_000L
        const val JOIN_TIMEOUT_MILLIS = 2_000L
    }
}

/** Tracks local TUN-to-USB writes through close. It cannot observe peer TCP ACKs. */
internal class NcmOutboundDrain {
    private val lock = Object()
    private var inFlight = false
    private var missed = 0L
    private var lastWriteNanos = 0L

    fun missedWrites(): Long = synchronized(lock) { missed }

    fun write(send: () -> NcmSendResult): NcmSendResult {
        synchronized(lock) { inFlight = true }
        var delivered = false
        try {
            return send().also { delivered = it == NcmSendResult.Sent }
        } finally {
            synchronized(lock) {
                if (!delivered) missed++
                inFlight = false
                lastWriteNanos = System.nanoTime()
                lock.notifyAll()
            }
        }
    }

    fun awaitQuiet(missedBeforeClose: Long, timeoutMillis: Long, quietMillis: Long): Boolean {
        val started = System.nanoTime()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val quietNanos = TimeUnit.MILLISECONDS.toNanos(quietMillis)
        synchronized(lock) {
            while (true) {
                val now = System.nanoTime()
                val quietRemaining = quietNanos - (now - maxOf(started, lastWriteNanos))
                if (!inFlight && quietRemaining <= 0) return missed == missedBeforeClose
                val remaining = deadline - now
                if (remaining <= 0) return false
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, if (inFlight) remaining else minOf(remaining, quietRemaining))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
    }
}
