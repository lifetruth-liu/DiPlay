package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WheelTrackKeyDetectionTest {
    @Test fun threeMatchingPressesAreRequired() {
        val detection = WheelTrackKeyDetection()
        val key = WheelKey(9, 42, "wheel")
        assertEquals(1, detection.press(key))
        assertEquals(2, detection.press(key))
        assertNull(detection.result)
        assertEquals(3, detection.press(key))
        assertEquals(key, detection.result)
    }

    @Test fun aDifferentScanCodeRestartsDetection() {
        val detection = WheelTrackKeyDetection()
        val first = WheelKey(9, 42, "wheel")
        val second = first.copy(scan = 43)
        detection.press(first)
        detection.press(first)
        assertEquals(1, detection.press(second))
        assertNull(detection.result)
    }
}
