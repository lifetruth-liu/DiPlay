package com.shilapi.xcertplay.transport

object NcmStatusReadTimeout {
    const val MIN_MILLIS = 50
    const val MAX_MILLIS = 500
    const val STEP_MILLIS = 25
    const val DEFAULT_MILLIS = 150
    internal const val ACTIVE_MILLIS = 20

    fun isValid(millis: Int): Boolean =
        millis in MIN_MILLIS..MAX_MILLIS && (millis - MIN_MILLIS) % STEP_MILLIS == 0

    fun sanitize(millis: Int): Int = if (isValid(millis)) millis else DEFAULT_MILLIS
}
