package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25, 26, 27], manifest = Config.NONE,
    shadows = [CompatibilityUsbConnectionShadow::class, CompatibilityUsbRequestShadow::class])
class AndroidNcmStatusReadTest {
    @Before fun reset() = UsbQueueReplay.reset()

    @Test fun statusInitializationFailureFallsBackWithThePhaseTimeout() {
        UsbQueueReplay.rejectStatusInitialization = true
        checkFallback("initialize_failed")
    }

    @Test fun explicitlyRejectedStatusRequestFallsBackWithThePhaseTimeout() {
        UsbQueueReplay.outcomes.add(false)
        checkFallback("queue_rejected")
    }

    private fun checkFallback(reason: String) {
        val diagnostics = LinkedBlockingQueue<String>()
        val connection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, null))
        NcmUsbBridge(connection, endpoint(0x06), endpoint(0x85),
            endpoint(0x87, UsbConstants.USB_ENDPOINT_XFER_INT), emptyList(), null, diagnostics::add).use { bridge ->
            assertEquals(150, UsbQueueReplay.statusBulkReads.poll(2, TimeUnit.SECONDS))
            bridge.markSessionActive()
            assertEquals(20, UsbQueueReplay.statusBulkReads.poll(2, TimeUnit.SECONDS))
            assertTrue(diagnostics.contains("NCM status transport=sync reason=$reason"))
        }
    }

    private fun endpoint(address: Int, type: Int = UsbConstants.USB_ENDPOINT_XFER_BULK): UsbEndpoint =
        ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, type),
            ClassParameter.from(Int::class.javaPrimitiveType, 64),
            ClassParameter.from(Int::class.javaPrimitiveType, 1))
}
