package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.DolbyVisionConversion
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MpvUserConfig
import dev.edde746.mpv.engine.MPV_VOLUME_MAX

/**
 * How an [MpvPlayerEngine] is set up, fixed for its life. Every option has a default a consumer that knows nothing of
 * it can keep. Built with [AndroidEngineOptions] `{ … }`; options added later come with defaults, so a build keeps
 * compiling.
 */
public class AndroidEngineOptions private constructor(builder: Builder) {
    /**
     * More mpv options applied last, before `mpv_initialize` (test runs pass `ao=null`); they also win over a
     * [LoadRequest]'s options of the same name and over the engine's own later writes.
     */
    public val extraOptions: Map<String, String> = builder.extraOptions.toMap()

    /** The device is a TV box: the subtitle plane's timing depends on it ([osdPlaneOptions]). */
    public val tv: Boolean = builder.tv

    /**
     * The PEM file of the roots mpv's TLS trusts (`tls-ca-file`; the engine verifies, `tls-verify=yes`). Null, the
     * default: the issuers the app's trust manager accepts, exported from Android's trust store (into the app's cache,
     * written again when the cache was cleared). mpv-build's FFmpeg reads no Android trust store, so without a file
     * every HTTPS stream fails. One file serves every host: mpv trusts the union of those issuers for every host, and
     * certificate pinning and the network security config's per-domain rules don't apply to playback. A file given
     * here only chooses another set of roots, which mpv trusts for every host just the same: no file expresses pinning
     * or per-domain rules.
     */
    public val tlsCaFile: String? = builder.tlsCaFile

    /**
     * The subtitle fonts ([AndroidSubtitleFonts]): an app that lets the viewer import fonts passes its own, with their
     * directory. Null, the default: the bundled fonts and the system's.
     */
    public val subtitleFonts: AndroidSubtitleFonts? = builder.subtitleFonts

    /**
     * The subtitle/OSD plane's buffer as a share of its view's size, in (0, 1]: below 1 libass draws fewer pixels and
     * the compositor scales the plane up, for a weak device. 1, the default: the view's own size.
     */
    public val osdRenderScale: Double = builder.osdRenderScale

    /**
     * Whether HDR video may go out as HDR as playback starts ([MpvPlayerEngine.setHdrOutput] changes it later). With
     * it, the first file of a session whose server says it is PQ or HLG gets an HDR GL surface on a display that takes
     * HDR ([LoadRequest.server]).
     */
    public val hdrOutput: Boolean = builder.hdrOutput

    /**
     * Whether Dolby Vision goes out as Dolby Vision to a display that takes it; false plays its HDR10 or HLG base
     * layer.
     */
    public val dolbyVisionOutput: Boolean = builder.dolbyVisionOutput

    /**
     * Whether compressed audio goes out undecoded as playback starts: the engine reads the route's formats
     * ([supportedPassthroughCodecs]) before the first file opens, as [MpvPlayerEngine.setAudioPassthrough] with them
     * would set them, and the app's later calls follow the route. Without it the first call's formats came once mpv had
     * opened the file's audio, which mpv then reopened: the picture stood still for most of a second after its first
     * frames.
     */
    public val audioPassthrough: Boolean = builder.audioPassthrough

    /** What Dolby Vision Profile 7 becomes as playback starts ([MpvPlayerEngine.setDolbyVisionConversion]). */
    public val dolbyVisionConversion: DolbyVisionConversion = builder.dolbyVisionConversion

    /** Who converts HDR for a display that doesn't take its format ([HdrToSdr]). */
    public val hdrToSdr: HdrToSdr = builder.hdrToSdr

    /** The most [MpvPlayerEngine.setVolume] asks for (mpv's `volume-max`); a [userConfig] line's where it sets one. */
    public val volumeMax: Double = builder.volumeMax

    /**
     * The level mpv's log messages are asked at (`mpv_request_log_messages`: `v`, `info`, `warn`…); null leaves
     * mpv-android's. The engine reads warnings and errors for its failure reports.
     */
    public val logLevel: String? = builder.logLevel

    /** The user's mpv.conf ([MpvUserConfig]): applied after the engine's options; its lines win over the engine's writes. */
    public val userConfig: MpvUserConfig = builder.userConfig

    /** Where the engine's lines go, redacted ([EngineLog]). */
    public val log: EngineLog = builder.log

    /** Moments of the engine's life an app may mark ([MpvEngineEvents]); null for none. */
    public val events: MpvEngineEvents? = builder.events

    init {
        require(osdRenderScale > 0.0 && osdRenderScale <= 1.0) { "osdRenderScale must be in (0, 1], not $osdRenderScale" }
        require(volumeMax >= 100.0 && volumeMax <= 1000.0) { "volumeMax must be in [100, 1000] (mpv's range), not $volumeMax" }
    }

    /** [AndroidEngineOptions]' values; each property's default is the option's. */
    public class Builder {
        public var extraOptions: Map<String, String> = emptyMap()
        public var tv: Boolean = false
        public var tlsCaFile: String? = null
        public var subtitleFonts: AndroidSubtitleFonts? = null
        public var osdRenderScale: Double = 1.0
        public var hdrOutput: Boolean = true
        public var audioPassthrough: Boolean = false
        public var dolbyVisionOutput: Boolean = true
        public var dolbyVisionConversion: DolbyVisionConversion = DolbyVisionConversion.AUTO
        public var hdrToSdr: HdrToSdr = HdrToSdr.PLAYER
        public var volumeMax: Double = MPV_VOLUME_MAX
        public var logLevel: String? = null
        public var userConfig: MpvUserConfig = MpvUserConfig.EMPTY
        public var log: EngineLog = EngineLog()
        public var events: MpvEngineEvents? = null

        public fun build(): AndroidEngineOptions = AndroidEngineOptions(this)
    }

    public companion object {
        /** Every option at its default. */
        public val DEFAULT: AndroidEngineOptions = Builder().build()
    }
}

/** [AndroidEngineOptions] with [configure]'s values, the rest at their defaults. */
public fun AndroidEngineOptions(configure: AndroidEngineOptions.Builder.() -> Unit): AndroidEngineOptions =
    AndroidEngineOptions.Builder().apply(configure).build()

/**
 * Who converts HDR video for a display that doesn't take its format; [mpv] is mpv-build's mode name
 * (`GpuVoPolicy.HDR_SDR_CONVERSION_MODES`).
 */
public enum class HdrToSdr(public val mpv: String) {
    /** mpv tone-maps it on its GL output, on every API: the default. The platform's conversion on the video plane hung a Google TV Streamer on a 4K SDR display. */
    PLAYER("player"),

    /** The platform's conversion on the video plane, where it has one. */
    DEVICE("device"),

    /** The engine picks per device. */
    AUTO("auto"),
}
