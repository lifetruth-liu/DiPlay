package com.shilapi.xcertplay

internal class WheelTrackKeyDetection {
    private var candidate: WheelKey? = null
    var count = 0
        private set
    var changedKey = false
        private set
    val result: WheelKey? get() = candidate.takeIf { count == 3 }

    fun press(key: WheelKey): Int {
        if (result != null) return count
        if (key != candidate) {
            changedKey = candidate != null
            candidate = key
            count = 0
        }
        return ++count
    }
}
