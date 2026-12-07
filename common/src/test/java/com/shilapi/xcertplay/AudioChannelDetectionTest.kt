package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioChannelDetectionTest {
    @Test
    fun addsRepeatedPlaybackAndHandlesOverlappingStreams() {
        val durations = AudioPlaybackDurations(setOf(3), 100)
        durations.observe(setOf(3, 6), 200)
        durations.observe(setOf(6), 300)
        durations.observe(setOf(3, 6), 500)
        durations.observe(emptySet(), 600)

        assertEquals(listOf(6 to 400L, 3 to 300L), durations.ranked().map { it.toPair() })
    }

    @Test
    fun usesStreamNumberToBreakTies() {
        val durations = AudioPlaybackDurations(setOf(6, 3), 0)
        durations.observe(emptySet(), 100)

        assertEquals(listOf(3 to 100L, 6 to 100L), durations.ranked().map { it.toPair() })
    }
}
