package com.edde746.mpv.engine

/**
 * Each platform's hardware decoder: the mpv `hwdec` value hardware decoding turns on ([PlaybackOptions.of]). Each
 * platform's engine names its own; on the desktop its video host does (the JVM engine's `hardwareDecoder`), since
 * what decodes without a copy depends on the GL context mpv renders into.
 */
public enum class HardwareDecoder(public val hwdec: String) {
    /**
     * MediaCodec. The video plane (the fork's `vo=mediacodec`) takes MediaCodec buffers only, so `-copy` is reached only
     * under the GL vo; it stays because it is the one hardware path below API 26.
     */
    ANDROID("mediacodec,mediacodec-copy"),

    /** mpv's own probe on the d3d11 context, which settles on d3d11va. */
    WINDOWS("auto"),

    /**
     * Copy-back decoding, for a GLX context (the GL video host's, through Skiko): mpv's VAAPI GL interop needs EGL
     * (mpv's manual: `vaapi` works with an `x11egl`, `wayland` or `drm` context, not GLX), so `vaapi-copy` is the most
     * AMD and Intel get there; NVIDIA's `nvdec` copies back too.
     */
    LINUX("auto-copy"),

    /**
     * mpv's own probe, for a host that renders through an EGL context on Wayland (a video plane): VAAPI's zero-copy GL
     * interop works there.
     */
    LINUX_EGL("auto"),

    /** VideoToolbox, on iPhones, iPads, Apple TVs and Macs. */
    APPLE("videotoolbox"),

    /** The iOS and tvOS simulators have no VideoToolbox hardware decoder: they decode in software either way. */
    APPLE_SIMULATOR("no"),
}

/** How interlaced video is shown, as mpv's `deinterlace` ([mpv]). */
public enum class DeinterlaceMode(public val mpv: String) {
    /** As it is: mpv's default. */
    OFF("no"),

    /** Deinterlaced where mpv sees the frames are interlaced, one frame per field. */
    VIDEO("auto"),

    /**
     * Interlaced 29.97 and 30 fps video rebuilt into its film frames (inverse telecine, mpv-build's `ivtc`); field-rate
     * video stutters under it, so an app offers it, never defaults to it. A live file plays it as [VIDEO]
     * ([MpvLoad.decodingOptions]).
     */
    FILM("ivtc"),
}

/**
 * The mpv options of one file that follow the device's settings, decided here for every platform. The app reads its
 * settings as each file loads and hands these to the engine with it ([LoadRequest.options]); the engine applies them to
 * that file only. A setting changed while a file plays applies from the next file, never to the file playing.
 *
 * @param hwdec mpv's `hwdec`: the platform's [HardwareDecoder] with hardware decoding on, [SOFTWARE] with it off.
 * @param demuxerMaxBytes mpv's `demuxer-max-bytes`, how far ahead of the position the stream is read: the read-ahead
 *   cache the app chose, or mpv's own [DEFAULT_CACHE_MEGABYTES] while it leaves the size to the engine.
 * @param demuxerMaxBackBytes mpv's `demuxer-max-back-bytes`, how much already played stays for seeking back: a third of
 *   [demuxerMaxBytes], mpv's own proportion (150 MiB ahead, 50 MiB back).
 * @param cacheAutomatic the app leaves the read-ahead cache's size to the engine: an engine may hold less where the
 *   device's memory calls for it (Android's, by the device's memory and Android's memory pressure).
 * @param deinterlace mpv's `deinterlace` ([MpvLoad.decodingOptions]).
 */
public data class PlaybackOptions(
    val hwdec: String,
    val demuxerMaxBytes: Long,
    val demuxerMaxBackBytes: Long,
    val cacheAutomatic: Boolean,
    val deinterlace: DeinterlaceMode = DeinterlaceMode.OFF,
) {
    public companion object {
        /** mpv's `hwdec` for software decoding. */
        public const val SOFTWARE: String = "no"

        /** The read-ahead cache while the app leaves its size to the engine: mpv's default `demuxer-max-bytes`. */
        public const val DEFAULT_CACHE_MEGABYTES: Int = 150

        private const val MEBIBYTE = 1024L * 1024

        /**
         * The options a file plays with on a platform whose hardware decoder is [decoder]: with [hardwareDecoding] on or
         * off, [cacheMegabytes] of read-ahead (null leaves the size to the engine) and [deinterlace].
         */
        public fun of(
            hardwareDecoding: Boolean,
            cacheMegabytes: Int?,
            decoder: HardwareDecoder,
            deinterlace: DeinterlaceMode = DeinterlaceMode.OFF,
        ): PlaybackOptions {
            val ahead = (cacheMegabytes ?: DEFAULT_CACHE_MEGABYTES) * MEBIBYTE
            return PlaybackOptions(
                hwdec = if (hardwareDecoding) decoder.hwdec else SOFTWARE,
                demuxerMaxBytes = ahead,
                demuxerMaxBackBytes = ahead / 3,
                cacheAutomatic = cacheMegabytes == null,
                deinterlace = deinterlace,
            )
        }
    }
}
