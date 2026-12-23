import Foundation

/// One mpv option set before `mpv_initialize`.
public struct MpvOption: Equatable, Sendable {
    public var name: String
    public var value: String
    /// mpv may not have the option (`MPV_ERROR_OPTION_NOT_FOUND`): it is skipped then instead of failing the start.
    /// For instance the Lua scripts' options, on a libmpv built without Lua (iOS, tvOS).
    public var ifAvailable: Bool

    public init(_ name: String, _ value: String, ifAvailable: Bool = false) {
        self.name = name
        self.value = value
        self.ifAvailable = ifAvailable
    }
}

/// A property the core observes from its start: its changes arrive as `MpvEvent.propertyChanged`, read in `format`.
public struct MpvObservation: Equatable, Sendable {
    public var name: String
    public var format: MpvFormat

    public init(_ name: String, _ format: MpvFormat) {
        self.name = name
        self.format = format
    }
}

/// How FFmpeg's TLS checks the server of an HTTPS stream. mpv-build's FFmpeg uses OpenSSL, which reads neither the
/// system's trust store nor the app's: its roots come from a PEM file the app ships or writes, such as Mozilla's
/// (curl's `cacert.pem`) with any the app trusts besides.
public enum MpvTLS: Equatable, Sendable {
    /// Every server is checked against the roots in the PEM file at `caFile` (`tls-verify=yes`, `tls-ca-file`).
    /// `MpvCore.start` fails, naming why, when the file can't be read, holds no PEM certificate, or holds one that
    /// doesn't parse.
    case verify(caFile: String)
    /// No server is checked (`tls-verify=no`; mpv's own default is `yes`): an HTTPS stream's server may be anyone, and what the
    /// request carries (its headers, a token in its URL) goes to whoever answers.
    case insecure
}

/// How `MpvCore.start` sets the handle up.
public struct MpvConfiguration: Equatable, Sendable {
    /// How HTTPS streams check their server. It has no default: a configuration names its roots, or opts out.
    public var tls: MpvTLS
    /// The least severe log level the core reports (`mpv_request_log_messages`: `no`, `fatal`, `error`, `warn`,
    /// `info`, `v`, `debug`, `trace`).
    public var logLevel: String
    /// The caller's options, in order. The core sets no mpv defaults of its own. Without `ytdl=no`, mpv's ytdl hook
    /// (macOS, whose libmpv has Lua) can hand a URL to the first of `yt-dlp`, `yt-dlp_x86` and `youtube-dl` it finds
    /// on the PATH: a `ytdl://` URL, and an HTTP(S) URL on YouTube or Twitch, before mpv opens it; any other HTTP(S) URL
    /// once mpv has failed to open it. A client that doesn't want that passes `MpvOption("ytdl", "no", ifAvailable:
    /// true)` (iOS's and tvOS's libmpv has no Lua, and no such option), or the Kotlin core's `COMMON_MPV_OPTIONS`, as
    /// the Kotlin engines apply them.
    public var options: [MpvOption]
    /// mpv's config directory (`config=yes`, `config-dir`); nil reads no config. `fallbackFontDirectory` makes one that
    /// holds only libass's last-resort font.
    public var configDirectory: String?
    public var observedProperties: [MpvObservation]

    public init(
        tls: MpvTLS,
        logLevel: String = "warn",
        options: [MpvOption] = [],
        configDirectory: String? = nil,
        observedProperties: [MpvObservation] = []
    ) {
        self.tls = tls
        self.logLevel = logLevel
        self.options = options
        self.configDirectory = configDirectory
        self.observedProperties = observedProperties
    }

    /// The string options `start` sets after the layer, in order: `tls`'s, `options`, then the config directory's. One
    /// of `options` or the config file that changes `tls`'s fails the start.
    public var startupOptions: [MpvOption] {
        var startup = switch tls {
        case let .verify(caFile): [MpvOption("tls-verify", "yes"), MpvOption("tls-ca-file", caFile)]
        case .insecure: [MpvOption("tls-verify", "no")]
        }
        startup += options
        if let configDirectory {
            startup.append(MpvOption("config", "yes"))
            startup.append(MpvOption("config-dir", configDirectory))
        }
        return startup
    }

    /// Makes `directory` a config directory whose `subfont.ttf` links to `font`, and returns its path: libass's
    /// last-resort font, which libmpv looks for only with a config directory. libass's CoreText provider draws each
    /// script in the font CoreText falls back to, and for CJK ideographs that is PingFang, whose outlines (Apple's
    /// `hvgl` table, on iOS, tvOS and macOS 26) FreeType can't read: without a last resort libass draws boxes. The
    /// directory should hold nothing else, so mpv reads no mpv.conf, input.conf or script from it. A link to another
    /// file (an app update moves its bundle) is replaced.
    public static func fallbackFontDirectory(font: URL, in directory: URL) throws -> String {
        let files = FileManager.default
        let link = directory.appendingPathComponent("subfont.ttf")
        let target = try? files.destinationOfSymbolicLink(atPath: link.path)
        if target != font.path {
            if target != nil { try files.removeItem(at: link) }
            try files.createDirectory(at: directory, withIntermediateDirectories: true)
            try files.createSymbolicLink(at: link, withDestinationURL: font)
        }
        return directory.path
    }
}

/// The output options of mpv-build's Apple outputs (vo_avfoundation, its audio outputs), for each platform.
public enum MpvAppleOutput {
    /// The video and audio output options for this platform, for `MpvConfiguration.options`.
    public static let options: [MpvOption] = {
        var options = [MpvOption("vo", "avfoundation")]
        #if os(tvOS) || os(macOS)
        // Samples carry mpv's scheduled display time against a free-running timebase, so audio clock
        // drift never accumulates in the VO, and no seek or stop moves the display layer's clock. On media time it
        // jumps back with every backward seek and to 0 when a file stops; on macOS 27 frames already taken for display
        // then sit ahead of it, and the window server stops updating the screen until the clock reaches them, or its
        // watchdog panics the Mac first. iOS stays on media time, which AVPictureInPictureController reads; tvOS has no
        // picture in picture, and the Mac's borrows the layers and never reads the clock.
        options.append(MpvOption("avfoundation-presentation", "host"))
        #endif
        #if os(iOS)
        // Fewer wakeups while a battery pays for them. The VO hands the layer a frame as soon as it has it, timestamped,
        // rather than waking a second time to flip it, and ignores the target moves of microseconds the audio clock
        // makes: 1 ms is all that takes, and holds no more frames. The cache state and OSD refreshes then ride on the
        // wakeups of frames and audio instead of timers of their own.
        options.append(MpvOption("avfoundation-queue-slack-ms", "1"))
        options.append(MpvOption("coalesce-updates", "yes"))
        #endif
        if !audioOutput.isEmpty { options.append(MpvOption("ao", audioOutput)) }
        #if !os(macOS)
        // ao_audiounit sets the audio session's category with MixWithOthers unless the output is exclusive, and the
        // system gives a session that mixes with other apps' audio no Now Playing and no remote media controls. The
        // other iOS and tvOS outputs ignore the option.
        options.append(MpvOption("audio-exclusive", "yes"))
        // mpv expands its default title (`${?media-title:…}`) on every OSD update, to name a window and an audio stream
        // that iOS and tvOS don't have.
        options.append(MpvOption("title", "mpv"))
        #endif
        options += [
            MpvOption("hwdec-codecs", "all"),
            MpvOption("hwdec-software-fallback", "yes"),
        ]
        return options
    }()

    /// mpv's `ao`: the audio outputs mpv tries in turn, each refusing what it can't play. Empty for mpv's own.
    ///
    /// - Mac: CoreAudio first, so PCM plays through the one HAL-backed timing path, then AVFoundation. AVFoundation takes
    ///   Dolby passthrough: CoreAudio hands a bitstream to coreaudio_exclusive, which refuses an output without IEC 61937
    ///   streams (every built-in, AirPods and most USB outputs), so AC-3 and E-AC-3 reach the system's Dolby decoder
    ///   (Atmos on AirPods and the built-in speakers). It also plays everything when CoreAudio fails to open (macOS 27
    ///   betas reject ao_coreaudio's channel layout), where a single entry would mean no audio at all. mpv-build has no
    ///   `spatial` output for the Mac.
    /// - iPhone and iPad: AVFoundation before AudioUnit, mpv's default. ao_audiounit opens as many channels as the route
    ///   reports, and AirPods report 2 with Spatial Audio, so every 5.1 and 7.1 track was mixed down to stereo;
    ///   ao_avfoundation hands the system the track's own channels, which it spatializes, and its AC-3 and E-AC-3 go to
    ///   the system's Dolby decoder. AudioUnit only where AVFoundation's fails to open.
    /// - Apple TV: mpv's default (AudioUnit, then AVFoundation): AudioUnit plays PCM with the channels HDMI reports, and
    ///   refuses a bitstream, which AVFoundation then hands to the system's Dolby decoder.
    /// - From iOS and tvOS 26, mpv-build's `spatial` first. It takes TrueHD and DTS-HD passthrough alone, refusing every
    ///   other format before it touches the audio session, and plays TrueHD Atmos and DTS:X as Apple spatial audio; a
    ///   track its renderer can't play (TrueHD or DTS-HD MA without objects) reopens the output, and mpv decodes it. On
    ///   tvOS the trailing comma keeps mpv's default outputs after it.
    ///
    /// `audio-exclusive` is on for iOS and tvOS alone (`options`): on the Mac it would open every CoreAudio output, PCM
    /// included, in hog mode.
    public static let audioOutput: String = {
        #if os(macOS)
        return "coreaudio,avfoundation"
        #elseif os(iOS)
        if #available(iOS 26, *) { return "spatial,avfoundation,audiounit" }
        return "avfoundation,audiounit"
        #else
        if #available(tvOS 26, *) { return "spatial," }
        return ""
        #endif
    }()

    /// The formats passthrough names in `audio-spdif`: AC-3 and E-AC-3, which ao_avfoundation hands the
    /// system's Dolby decoder (on Apple TV the HDMI output then carries Dolby to a TV or receiver that takes it), and
    /// from iOS and tvOS 26 TrueHD and DTS-HD for `spatial` (`audioOutput`). The other formats would only cost an
    /// output's refusal before mpv decodes them: no Apple output carries DTS or TrueHD to HDMI.
    public static let passthroughCodecs: [String] = {
        #if !os(macOS)
        if #available(iOS 26, tvOS 26, *) { return ["ac3", "eac3", "truehd", "dts-hd"] }
        #endif
        return ["ac3", "eac3"]
    }()
}
