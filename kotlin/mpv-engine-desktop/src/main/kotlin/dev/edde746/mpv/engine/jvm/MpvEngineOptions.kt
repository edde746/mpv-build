package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.LOUDNESS_NORMALIZATION_FILTER
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MPV_DESKTOP_SCREENSHOT_DIRECTORY
import dev.edde746.mpv.engine.MPV_VOLUME_MAX
import dev.edde746.mpv.engine.MpvUserConfig
import java.nio.file.Path

/** Every format mpv wraps for a receiver, by its `audio-spdif` names. */
public val MPV_PASSTHROUGH_CODECS: List<String> = listOf("ac3", "eac3", "dts", "dts-hd", "truehd")

/**
 * How an [MpvPlayerEngine] (and a [desktopAudioPlayer]) is set up, fixed for its life. Every option has a default a
 * consumer that knows nothing of it can keep. Built with [MpvEngineOptions] `{ … }`; options added later come with
 * defaults, so a build keeps compiling.
 */
public class MpvEngineOptions private constructor(builder: Builder) {
    /**
     * More mpv options applied last, before `mpv_initialize` (`mute=yes` for unattended runs); they also win over a
     * [LoadRequest]'s options of the same name and over the engine's own later writes made before mpv started.
     */
    public val extraOptions: Map<String, String> = builder.extraOptions.toMap()

    /** Where the engine's lines go, mpv's own among them, redacted ([EngineLog]). */
    public val log: EngineLog = builder.log

    /**
     * The level mpv's log messages are asked at for [log] (`mpv_request_log_messages`): `warn`, the default, or a more
     * verbose one (`info`, `status`, `v`, `debug`, `trace`). The engine reads warnings and errors for its failure
     * reports, so none quieter is taken.
     */
    public val logLevel: String = builder.logLevel

    /** mpv's debug log, redacted like [log], for diagnostics; each engine starts it anew. Null for none. */
    public val logFile: Path? = builder.logFile

    /**
     * Where mpv keeps the GPU shaders it compiled (`gpu-shader-cache-dir`), created when missing; null for none (every
     * playback compiles them again).
     */
    public val shaderCache: Path? = builder.shaderCache

    /**
     * The PEM file of the roots mpv's TLS trusts (`tls-ca-file`; the engine verifies, `tls-verify=yes`), such as the
     * roots the app's own HTTP client trusts. Null, the default: the JDK's and the system's roots (Windows' certificate
     * store, a Linux distribution's CA bundle), written once per process to a temporary file only the user reads.
     * mpv-build's FFmpeg reads no system trust store on Windows, so without a file every HTTPS stream there fails. A
     * `tls-ca-file` line of [userConfig] wins over either.
     */
    public val tlsCaFile: Path? = builder.tlsCaFile

    /**
     * The user's mpv.conf ([MpvUserConfig.of], with the names the app keeps for itself reserved): mpv reads it after
     * the engine's own options, and its lines win over the engine's later writes. The video host keeps a few names for
     * itself, whose lines the engine skips too ([MpvUserConfig.reserving]), each with a warning to [log]:
     * - Windows: `wid`, the host's child window mpv renders into (a config's `vo`, `gpu-api` or `gpu-context` still
     *   renders there, and goes to mpv).
     * - Wayland: `vo`, `gpu-api` and `gpu-context`, as the video plane renders through `vo=libmpv` (a windowed output
     *   would open a window of its own), and `target-trc`, `target-prim`, `target-peak` and `tone-mapping`, which the
     *   plane sets from the HDR output it describes to the compositor.
     *
     * Every host keeps at least one name, so the engine also skips the config's `include` lines, with the same warning:
     * an included file could set a kept name unseen. A user puts such a file's lines in the mpv.conf itself. So too a
     * `profile` line naming a built-in profile of mpv's that sets a kept name (`profile=encoding` sets `vo`).
     *
     * An app that must set one of the output's names anyway passes it in [extraOptions], applied after the host's
     * options; the Wayland plane rewrites its colour names as the output changes, so those can't be overridden. None by
     * default.
     */
    public val userConfig: MpvUserConfig = builder.userConfig

    /** The most [MpvPlayerEngine.setVolume] asks for (mpv's `volume-max`), 100 to 1000; a [userConfig] line's where it sets one. */
    public val volumeMax: Double = builder.volumeMax

    /**
     * The audio output to play to (an `audio-device` name of [dev.edde746.mpv.engine.EngineState.audioDevices]) as the
     * engine starts, when mpv lists it then; otherwise, and for null, the system's default. A later
     * [MpvPlayerEngine.setAudioDevice] wins.
     */
    public val preferredAudioDevice: String? = builder.preferredAudioDevice

    /**
     * Whether a lost audio output is reloaded and, after its budget, fails the file as an
     * [dev.edde746.mpv.engine.EngineErrorKind.AUDIO_OUTPUT] error; off for a session that plays with no audio output
     * at all (`ao=null`).
     */
    public val audioRecovery: Boolean = builder.audioRecovery

    /**
     * The formats an audio output takes undecoded, by `audio-spdif`'s names, for the output's `audio-device` name
     * ("auto": the system's default): what passthrough offers while it plays there. Asked on the engine's thread as
     * passthrough comes on and when the output changes. By default every format mpv wraps for a receiver
     * ([MPV_PASSTHROUGH_CODECS]), for outputs that refuse a format as they open, where mpv then decodes it (WASAPI,
     * PulseAudio, ALSA).
     */
    public val passthroughCodecs: (audioDevice: String) -> List<String> = builder.passthroughCodecs

    /** The `af` value of loudness normalization ([MpvPlayerEngine.setAudioNormalization]). */
    public val normalizationFilter: String = builder.normalizationFilter

    /**
     * The directory of the subtitle fonts mpv draws with beside the system's (`sub-fonts-dir`): the app's own and the
     * ones the viewer imported. libass reads fonts from one directory, so an app with both puts both there
     * ([SubtitleFontFiles]). Null for the system's fonts only.
     */
    public val subtitleFontsDirectory: Path? = builder.subtitleFontsDirectory

    /** The family libass falls back to for a character the subtitle's font lacks (`sub-fallback-font`); null for mpv's. */
    public val subtitleFallbackFont: String? = builder.subtitleFallbackFont

    /** Where [MpvPlayerEngine.screenshot] saves (`screenshot-directory`, `~` for the user's home): the user's pictures by default. */
    public val screenshotDirectory: String = builder.screenshotDirectory

    /**
     * Windows: the window class of the child window mpv renders into, registered once per process and name. An app
     * names its own where something keys on window classes (accessibility tools, window rules).
     */
    public val windowClassName: String = builder.windowClassName

    init {
        require(logLevel in LOG_LEVELS) { "logLevel must be one of $LOG_LEVELS (warnings are the engine's failure reports), not $logLevel" }
        require(volumeMax in 100.0..1000.0) { "volumeMax must be in [100, 1000] (mpv's range), not $volumeMax" }
        require(windowClassName.isNotBlank() && windowClassName.length <= 256) { "windowClassName must be 1 to 256 characters, not \"$windowClassName\"" }
    }

    /** [MpvEngineOptions]' values; each property's default is the option's. */
    public class Builder {
        public var extraOptions: Map<String, String> = emptyMap()
        public var log: EngineLog = EngineLog()
        public var logLevel: String = "warn"
        public var logFile: Path? = null
        public var shaderCache: Path? = null
        public var tlsCaFile: Path? = null
        public var userConfig: MpvUserConfig = MpvUserConfig.EMPTY
        public var volumeMax: Double = MPV_VOLUME_MAX
        public var preferredAudioDevice: String? = null
        public var audioRecovery: Boolean = true
        public var passthroughCodecs: (audioDevice: String) -> List<String> = { MPV_PASSTHROUGH_CODECS }
        public var normalizationFilter: String = LOUDNESS_NORMALIZATION_FILTER
        public var subtitleFontsDirectory: Path? = null
        public var subtitleFallbackFont: String? = null
        public var screenshotDirectory: String = MPV_DESKTOP_SCREENSHOT_DIRECTORY
        public var windowClassName: String = "MpvVideoHost"

        public fun build(): MpvEngineOptions = MpvEngineOptions(this)
    }

    /** A builder holding these values, for a copy with some changed. */
    public fun toBuilder(): Builder = Builder().also {
        it.extraOptions = extraOptions
        it.log = log
        it.logLevel = logLevel
        it.logFile = logFile
        it.shaderCache = shaderCache
        it.tlsCaFile = tlsCaFile
        it.userConfig = userConfig
        it.volumeMax = volumeMax
        it.preferredAudioDevice = preferredAudioDevice
        it.audioRecovery = audioRecovery
        it.passthroughCodecs = passthroughCodecs
        it.normalizationFilter = normalizationFilter
        it.subtitleFontsDirectory = subtitleFontsDirectory
        it.subtitleFallbackFont = subtitleFallbackFont
        it.screenshotDirectory = screenshotDirectory
        it.windowClassName = windowClassName
    }

    public companion object {
        /** The levels [logLevel] takes: mpv's, from warnings to everything. Before [DEFAULT], which checks against it. */
        private val LOG_LEVELS = listOf("warn", "info", "status", "v", "debug", "trace")

        /** Every option at its default. */
        public val DEFAULT: MpvEngineOptions = Builder().build()
    }
}

/** [MpvEngineOptions] with [configure]'s values, the rest at their defaults. */
public fun MpvEngineOptions(configure: MpvEngineOptions.Builder.() -> Unit): MpvEngineOptions =
    MpvEngineOptions.Builder().apply(configure).build()
