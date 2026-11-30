package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbRequest
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/** Wraps the Android bulk endpoints and owns their claimed interfaces. */
internal fun NcmUsbBridge(
    connection: UsbDeviceConnection,
    outEndpoint: UsbEndpoint,
    inEndpoint: UsbEndpoint,
    statusEndpoint: UsbEndpoint?,
    claimedInterfaces: List<UsbInterface>,
    descriptorHostMac: ByteArray?,
    onDiagnostic: (String) -> Unit = {},
): NcmUsbBridge = NcmUsbBridge(
    AndroidNcmIo(
        connection, outEndpoint, inEndpoint, statusEndpoint, claimedInterfaces,
        NcmStatusReadTimeout.DEFAULT_MILLIS, onDiagnostic,
    ),
    descriptorHostMac,
    onDiagnostic,
)

private class AndroidNcmIo(
    private val connection: UsbDeviceConnection,
    private val outEndpoint: UsbEndpoint,
    private val inEndpoint: UsbEndpoint,
    private val statusEndpoint: UsbEndpoint?,
    private val claimedInterfaces: List<UsbInterface>,
    override val statusReadTimeoutMillis: Int,
    private val onDiagnostic: (String) -> Unit,
) : NcmBulkIo {
    private val stateLock = Any()
    private var closed = false
    override val packetSize get() = inEndpoint.maxPacketSize
    override val statusPacketSize get() = statusEndpoint?.maxPacketSize

    // Bulk IN uses one persistent async request: bulkTransfer() pins its byte[] in a JNI critical
    // section for the whole wait, which blocks ART's GC thread flip and, with it, every other USB
    // transfer (seen as ~0.8 s stalls of video and audio). A timed-out request stays queued, so no
    // data is lost between calls. This is the only requestWait() user on this connection.
    private val directReadBuffer = ByteBuffer.allocateDirect(32 * 1024)
    private var readRequest: UsbRequest? = null
    private var readQueued = false
    private val readQueuePolicy = UsbReadQueuePolicy.forCurrentPlatform()
    private val readRequests = UsbRequestQueue(connection, "ncm-read-reaper")

    override fun write(block: ByteArray, timeoutMillis: Int): Int =
        connection.bulkTransfer(outEndpoint, block, block.size, timeoutMillis)

    override fun readStatus(buffer: ByteArray, timeoutMillis: Int): Int =
        statusEndpoint?.let { connection.bulkTransfer(it, buffer, buffer.size, timeoutMillis) } ?: 0

    override fun stopReads() {
        val request = synchronized(stateLock) {
            if (closed) return
            closed = true
            readRequest
        }
        runCatching { request?.cancel() }
    }

    override fun close() {
        stopReads()
        claimedInterfaces.asReversed().forEach { runCatching { connection.releaseInterface(it) } }
        readRequests.close()
        connection.close()
        runCatching { readRequest?.close() }
    }

    private fun checkOpenLocked() {
        if (closed) throw IphoneUsbException.DeviceUnavailable("NCM bridge is closed")
    }

    private fun failSession(message: String, cause: Throwable? = null) =
        IphoneUsbException.DeviceUnavailable(message, cause)

    override fun read(buffer: ByteArray, timeoutMillis: Long): Int? {
        var acceptedFallback: UsbReadQueueResult? = null
        val request = try {
            // Publish and queue atomically with close(), so detach cannot miss a new request.
            synchronized(stateLock) {
                checkOpenLocked()
                val current = readRequest ?: UsbRequest().also {
                    if (!it.initialize(connection, inEndpoint)) {
                        it.close()
                        throw failSession("Android could not initialize the NCM read request")
                    }
                    readRequest = it
                }
                if (!readQueued) {
                    directReadBuffer.clear()
                    val queued = readQueuePolicy.queue(directReadBuffer, ::checkOpenLocked) { readRequests.queue(current, it) }
                    if (!queued.queued) throw failSession(
                        "Android could not queue the NCM read request (api=${Build.VERSION.SDK_INT} " +
                            "endpoint=${describeUsbEndpoint(inEndpoint)} firstBytes=${queued.firstBytes} " +
                            "fallbackBytes=${queued.fallbackBytes ?: "not_attempted"})",
                    )
                    readQueued = true
                    if (queued.fallbackBytes != null) acceptedFallback = queued
                }
                current
            }
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
        // Emit outside stateLock; diagnostic callbacks must not affect queue or close behavior.
        acceptedFallback?.let { queued ->
            runCatching {
                onDiagnostic(
                    "NCM read queue compatibility fallback api=${Build.VERSION.SDK_INT} " +
                        "endpoint=${describeUsbEndpoint(inEndpoint)} firstBytes=${queued.firstBytes} " +
                        "fallbackBytes=${queued.fallbackBytes}",
                )
            }
        }
        try {
            val completed = try {
                readRequests.await(timeoutMillis.coerceAtLeast(1))
            } catch (_: TimeoutException) {
                // Nothing arrived yet; the request stays queued for the next call. USBMUX owns
                // authoritative detach/failure detection for the same phone.
                return null
            } ?: throw failSession("Android returned no NCM read request")
            if (completed !== request) throw failSession("Android completed an unexpected NCM request")
            readQueued = false
            val transferred = directReadBuffer.position()
            if (transferred <= 0) return null
            directReadBuffer.flip()
            directReadBuffer.get(buffer, 0, transferred)
            return transferred
        } catch (error: IphoneUsbException) {
            throw error
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
    }

}

/** Claims and activates the NCM control/data interfaces; owns the connection on success. */
internal fun openAndroidNcm(
    connection: UsbDeviceConnection,
    function: NcmFunctionDiscovery.NcmFunction,
    statusReadTimeoutMillis: Int,
    onDiagnostic: (String) -> Unit = {},
): NcmUsbBridge {
    val claimed = ArrayList<UsbInterface>(2)
    try {
        val descriptorHostMac = readNcmHostMac(connection, function.control.id)
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "ncm descriptor hostMac=${descriptorHostMac?.macString() ?: "unavailable"}",
        )
        // Apple's Ethernet function exposes control and data as alternate settings of the
        // same interface id, so it must be claimed once and switched with setInterface.
        val sameInterface = function.control.id == function.data.id
        val first = if (sameInterface) function.data else function.control
        val firstClaimed = NcmUsbBridge.retryUsbSetup { connection.claimInterface(first, true) }
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "claim iface=${first.id}/${first.alternateSetting} class=${first.interfaceClass}" +
                " subclass=${first.interfaceSubclass} proto=${first.interfaceProtocol} ok=${firstClaimed != null}" +
                " attempts=${firstClaimed ?: NcmUsbBridge.USB_SETUP_ATTEMPTS}",
        )
        if (firstClaimed == null) {
            throw IphoneUsbException.DeviceUnavailable(
                "Android could not claim the NCM interface ${first.id}",
            )
        }
        claimed.add(first)
        if (!sameInterface) {
            val dataClaimed = NcmUsbBridge.retryUsbSetup { connection.claimInterface(function.data, true) }
            Log.i(
                IphoneCarPlayConfiguration.TAG,
                "claim iface=${function.data.id}/${function.data.alternateSetting}" +
                    " class=${function.data.interfaceClass} ok=${dataClaimed != null}" +
                    " attempts=${dataClaimed ?: NcmUsbBridge.USB_SETUP_ATTEMPTS}",
            )
            if (dataClaimed == null) {
                throw IphoneUsbException.DeviceUnavailable(
                    "Android could not claim the NCM data interface ${function.data.id}",
                )
            }
            claimed.add(function.data)
        }
        val altSelected = NcmUsbBridge.retryUsbSetup { connection.setInterface(function.data) }
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "setInterface iface=${function.data.id}/${function.data.alternateSetting} ok=${altSelected != null}" +
                " attempts=${altSelected ?: NcmUsbBridge.USB_SETUP_ATTEMPTS}",
        )
        if (altSelected == null) {
            throw IphoneUsbException.DeviceUnavailable(
                "Android could not select the NCM data alternate setting",
            )
        }
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "ncm status endpoint=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}",
        )
        val io = AndroidNcmIo(
            connection,
            function.bulkOut,
            function.bulkIn,
            function.statusIn,
            claimed,
            statusReadTimeoutMillis,
            onDiagnostic,
        )
        runCatching { onDiagnostic("NCM USB transport=android statusReadTimeoutMs=${io.statusReadTimeoutMillis}") }
        return NcmUsbBridge(io, descriptorHostMac, onDiagnostic)
    } catch (error: Throwable) {
        for (usbInterface in claimed.asReversed()) {
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: RuntimeException) {
                // The connection close below is authoritative.
            }
        }
        connection.close()
        if (error is IphoneUsbException) throw error
        throw IphoneUsbException.DeviceUnavailable("Android NCM open failed", error)
    }
}

private fun readNcmHostMac(connection: UsbDeviceConnection, controlInterfaceId: Int): ByteArray? {
    val index = ethernetMacStringIndex(connection.rawDescriptors, controlInterfaceId) ?: return null
    val buffer = ByteArray(256)
    val length = connection.controlTransfer(
        UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_STANDARD,
        USB_REQUEST_GET_DESCRIPTOR,
        (USB_STRING_DESCRIPTOR_TYPE shl 8) or index,
        USB_ENGLISH_US,
        buffer,
        buffer.size,
        USB_CONTROL_TIMEOUT_MILLIS,
    )
    if (length < 4 || (buffer[1].toInt() and 0xff) != USB_STRING_DESCRIPTOR_TYPE) return null
    val descriptorLength = (buffer[0].toInt() and 0xff).coerceAtMost(length)
    if (descriptorLength < 4) return null
    val value = buffer.copyOfRange(2, descriptorLength).toString(Charsets.UTF_16LE)
    val hex = value.filter { it.digitToIntOrNull(16) != null }
    if (hex.length != 12) return null
    return ByteArray(6) { offset -> hex.substring(offset * 2, offset * 2 + 2).toInt(16).toByte() }
}

private fun ethernetMacStringIndex(raw: ByteArray, controlInterfaceId: Int): Int? {
    var offset = 0
    var currentInterface = -1
    while (offset + 2 <= raw.size) {
        val length = raw[offset].toInt() and 0xff
        val type = raw[offset + 1].toInt() and 0xff
        if (length < 2 || offset + length > raw.size) return null
        if (type == USB_INTERFACE_DESCRIPTOR_TYPE && length >= 9) {
            currentInterface = raw[offset + 2].toInt() and 0xff
        } else if (
            type == CDC_FUNCTIONAL_DESCRIPTOR_TYPE &&
            length >= 4 &&
            currentInterface == controlInterfaceId &&
            (raw[offset + 2].toInt() and 0xff) == CDC_ETHERNET_SUBTYPE
        ) {
            return (raw[offset + 3].toInt() and 0xff).takeIf { it != 0 }
        }
        offset += length
    }
    return null
}

private fun ByteArray.macString(): String =
    joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

private const val USB_INTERFACE_DESCRIPTOR_TYPE = 0x04
private const val USB_REQUEST_GET_DESCRIPTOR = 0x06
private const val USB_STRING_DESCRIPTOR_TYPE = 0x03
private const val CDC_FUNCTIONAL_DESCRIPTOR_TYPE = 0x24
private const val CDC_ETHERNET_SUBTYPE = 0x0f
private const val USB_ENGLISH_US = 0x0409
private const val USB_CONTROL_TIMEOUT_MILLIS = 1_000
