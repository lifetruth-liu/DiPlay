package com.shilapi.xcertplay.transport

import java.io.Closeable
import java.io.IOException

/** Claimed USBMUX bulk endpoints. A null read represents a timeout. */
interface UsbMuxBulkPipe : Closeable {
    fun read(timeoutMillis: Long): ByteArray?
    fun write(data: ByteArray, timeoutMillis: Int)
}

sealed class IphoneUsbException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class PermissionDenied(message: String, cause: Throwable? = null) : IphoneUsbException(message, cause)
    class DeviceUnavailable(message: String, cause: Throwable? = null) : IphoneUsbException(message, cause)
    class ResourceLimit(message: String) : IphoneUsbException(message)
    class TimedOut(message: String, cause: Throwable? = null) : IphoneUsbException(message, cause)
    class UsbMuxVersionTimeout : IphoneUsbException("Timed out waiting for the USBMUX version reply")
    class Protocol(message: String) : IphoneUsbException(message)
}
