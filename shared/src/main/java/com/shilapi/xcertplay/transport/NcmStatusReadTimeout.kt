package com.shilapi.xcertplay.transport

object NcmStatusReadTimeout {
    const val MIN_MILLIS = 20
    const val MAX_MILLIS = 300
    const val STEP_MILLIS = 10
    const val DEFAULT_MILLIS = 50
    internal const val ACTIVE_MILLIS = 20

    fun isValid(millis: Int): Boolean = millis in MIN_MILLIS..MAX_MILLIS

    fun sanitize(millis: Int): Int = if (isValid(millis)) millis else DEFAULT_MILLIS
}
