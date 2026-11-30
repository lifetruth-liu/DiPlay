package com.shilapi.xcertplay.network.backend

import com.shilapi.xcertplay.transport.NcmSendResult
import java.io.Closeable

/** Blocking Ethernet I/O with separate workers for reading and writing. Close cancels reads. */
interface EthernetFramePort : Closeable {
    val hostMac: ByteArray?
    /** Success means the complete USB block was transferred. */
    fun send(frame: ByteArray, timeoutMillis: Int): NcmSendResult
    fun recv(timeoutMillis: Long): ByteArray?
}
