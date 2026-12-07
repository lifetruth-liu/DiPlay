package com.shilapi.xcertplay

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi

internal class AudioPlaybackDurations(
    initialStreams: Set<Int>,
    private var updatedAt: Long,
) {
    private var active = initialStreams
    private val durations = mutableMapOf<Int, Long>()

    fun observe(streams: Set<Int>, now: Long) {
        val elapsed = now - updatedAt
        if (elapsed > 0) {
            active.forEach { durations[it] = durations.getOrDefault(it, 0L) + elapsed }
        }
        active = streams
        updatedAt = now
    }

    fun ranked(): List<Map.Entry<Int, Long>> =
        durations.entries.sortedWith(compareByDescending<Map.Entry<Int, Long>> { it.value }.thenBy { it.key })
}

internal data class AudioPlaybackResult(
    val stream: Int,
    val millis: Long,
    val volume: Int?,
)

@RequiresApi(26)
internal class AudioPlaybackDetection(
    private val audio: AudioManager,
    private val navigation: Boolean,
) : AutoCloseable {
    private val routes = (1..AudioManager.STREAM_ACCESSIBILITY).mapNotNull { stream ->
        val attributes = runCatching {
            AudioAttributes.Builder().setLegacyStreamType(stream).build()
        }.getOrNull() ?: return@mapNotNull null
        attributes.usage to stream
    }.groupBy({ it.first }, { it.second }).toMutableMap().apply {
        if (navigation) put(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, listOf(0))
    }
    var sawPlayback = false
        private set

    private val durations = AudioPlaybackDurations(
        streams(audio.activePlaybackConfigurations),
        SystemClock.elapsedRealtime(),
    )
    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            durations.observe(streams(configs), SystemClock.elapsedRealtime())
        }
    }

    init {
        audio.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun results(): List<AudioPlaybackResult> {
        durations.observe(
            streams(audio.activePlaybackConfigurations),
            SystemClock.elapsedRealtime(),
        )
        return durations.ranked().map { (stream, millis) ->
            val volumeStream = if (stream == 0 && navigation) {
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .build().volumeControlStream
            } else stream
            AudioPlaybackResult(stream, millis, runCatching { audio.getStreamVolume(volumeStream) }.getOrNull())
        }
    }

    override fun close() {
        audio.unregisterAudioPlaybackCallback(callback)
    }

    private fun streams(configs: List<AudioPlaybackConfiguration>): Set<Int> {
        sawPlayback = sawPlayback || configs.isNotEmpty()
        return configs.flatMap { routes[it.audioAttributes.usage].orEmpty() }.toSet()
    }
}
