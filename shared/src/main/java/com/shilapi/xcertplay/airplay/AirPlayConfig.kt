package com.shilapi.xcertplay.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
    /** Display feature bits; null keeps the main-screen default (high-fidelity touch and knobs). */
    val features: Int? = null,
    /**
     * The view areas CarPlay may use on this display, or null for the whole display as one area. With
     * several, the car moves CarPlay between them with updateViewArea, without reconnecting.
     */
    val viewAreas: List<AirPlayViewArea>? = null,
    /** The area CarPlay starts in, an index into [viewAreas]. */
    val initialViewArea: Int = 0,
    /**
     * When true, CarPlay video stream fills the entire display with right-angled corners.
     * With corner masks advertised, iOS sends an unclipped rectangular video stream alongside
     * corner mask PNG assets for blending. On rectangular vehicle screens, advertising true allows
     * the video stream to fill the entire display as right angles without requiring additional clipping.
     */
    val mainDisplayCornerMasks: Boolean? = null,
    /** Separately opt into iOS's genuine corner-mask PNG stream (not the old square-corner mode). */
    val useIphoneCornerMask: Boolean = false,
    /** When true, do not declare safeArea in viewAreas dictionary to avoid conflict with cornerMasks. */
    val mainDisplayDisableSafeArea: Boolean = (mainDisplayCornerMasks == true),
)

/**
 * A rectangle of the display's stream that CarPlay can draw in, and optionally the edge for its dock
 * ([AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE] or [AirPlayInfoPlist.DOCK_EDGE_BOTTOM]; null leaves it to
 * the iPhone).
 */
data class AirPlayViewArea(
    val width: Int,
    val height: Int,
    val originX: Int = 0,
    val originY: Int = 0,
    val dockEdge: Int? = null,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,
    val port: Int = 7000,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val microphone: Boolean = false,
    /**
     * Whether to offer Opus alongside PCM for the microphone. Both platform and bundled software
     * encoding count toward [com.shilapi.xcertplay.media.OpusEncoderSupport]; an older Android
     * version or absent MediaCodec encoder alone must not remove the wireless Opus formats.
     */
    val microphoneOpus: Boolean = true,
    val manufacturer: String = "xcertplay",
    val model: String = "xcertplay",
    val oemLabel: String = "xcertplay",
    val icons: List<AirPlayIcon> = emptyList(),
    /** iOS 27 video in car (see [VideoInCar]); video plays only while [VideoInCar.allowed]. */
    val videoInCar: Boolean = false,
    /**
     * CarPlay's main buffered audio (see [BufferedAudioStream]): apps that support it send music
     * ahead of time over TCP, so short Wi-Fi gaps do not interrupt it.
     */
    val mainBufferedAudio: Boolean = false,
    /** Output offer for the default and alert streams that carry navigation prompts. */
    val navigationVoiceSampleRate: NavigationVoiceSampleRate = NavigationVoiceSampleRate.AUTO,
    /**
     * Calls arrive as a narrowband vocoder stream (8 kHz on the test car, `vocoderInfo`), which DiPlay otherwise
     * plays through a 48 kHz Opus stream. When set, the call's output offer is PCM at 8, 16, 24 and 32 kHz only,
     * so the iPhone picks the call's own rate, as the stock CarPlay receiver does. The call's microphone offer is
     * restricted the same way, because the iPhone picks one format for both directions.
     */
    val callAtCallRate: Boolean = false,
    internal val wirelessAudio: Boolean = false,
) {
    internal fun forWireless(deviceId: String, btMac: String): AirPlayConfig = copy(
        deviceId = deviceId,
        btMac = btMac,
        wirelessAudio = true,
    )
}

private const val OPUS_16K_MONO = 0x10000000
private const val OPUS_24K_MONO = 0x20000000

enum class NavigationVoiceSampleRate(val hz: Int, private val outputFormats: Int) {
    AUTO(0, 0),
    KHZ_8(8_000, OPUS_16K_MONO or 0x0c),
    KHZ_16(16_000, OPUS_16K_MONO or 0x30),
    KHZ_24(24_000, OPUS_24K_MONO or 0xc0),
    KHZ_32(32_000, OPUS_24K_MONO or 0x300),
    KHZ_48(48_000, 0x4000c000);

    internal fun outputFormats(wireless: Boolean): Int =
        if (wireless && this == KHZ_32) KHZ_24.outputFormats else outputFormats

    companion object {
        fun fromHz(hz: Int): NavigationVoiceSampleRate = entries.firstOrNull { it.hz == hz } ?: AUTO
    }
}

/** The offer, SETUP and controls must all honor the user's audio-output setting. */
internal val AirPlayConfig.bufferedAudioOutputEnabled: Boolean
    get() = mainBufferedAudio && !disableAudioOutput
