import Foundation
import Libmpv

/// What the core reports from libmpv's event queue (`MpvCore.start`'s `onEvent`), on the core's queue. More cases come
/// as the core reports more of libmpv's events: a switch over it keeps a `default`.
public enum MpvEvent: Sendable {
    /// An observed property changed (`MpvConfiguration.observedProperties`).
    case propertyChanged(name: String, value: MpvValue)
    /// A file starts loading (MPV_EVENT_START_FILE): a `loadfile`, or the next entry of mpv's playlist.
    /// `playlistEntryId`: its playlist entry, the id `MpvCore.loadfile` answered for it, or one above that for a later
    /// entry of the playlist that load opened.
    case startFile(playlistEntryId: Int64)
    /// The file is open and its tracks are known (MPV_EVENT_FILE_LOADED). It belongs to the file of the last
    /// `.startFile`: mpv reports no entry with it.
    case fileLoaded
    /// A frame is up after a load or a seek (MPV_EVENT_PLAYBACK_RESTART). It belongs to the file of the last
    /// `.startFile`: mpv reports no entry with it.
    case playbackRestart
    /// A file ended (MPV_EVENT_END_FILE); `MpvEndFile.playlistEntryId` says which.
    case endFile(MpvEndFile)
    /// A line of mpv's log, at or above `MpvConfiguration.logLevel`.
    case logMessage(MpvLogMessage)
    /// mpv refused a request without a completion (`MpvCore.command`, `setProperty`).
    case requestFailed(MpvError)
    /// The core has handed over every event libmpv had queued: what changed in this batch is all in, and the
    /// caller can act on it once (publish its state, apply what the batch decided).
    case drained
    /// mpv shut down by itself (MPV_EVENT_SHUTDOWN, after a `quit` command): the core ended its handle, as `destroy`
    /// does. The last event of the start. The start's requests in flight complete after it, each once and with
    /// `MPV_ERROR_UNINITIALIZED`, also when the handler of this event starts the core again: those completions then run
    /// while the new start is up.
    case shutdown
}

/// A file ended (MPV_EVENT_END_FILE).
public struct MpvEndFile: Equatable, Sendable {
    /// mpv's `mpv_end_file_reason`.
    public struct Reason: RawRepresentable, Equatable, Sendable {
        public let rawValue: Int32
        public init(rawValue: Int32) { self.rawValue = rawValue }

        public static let eof = Reason(rawValue: Int32(MPV_END_FILE_REASON_EOF.rawValue))
        public static let stop = Reason(rawValue: Int32(MPV_END_FILE_REASON_STOP.rawValue))
        public static let quit = Reason(rawValue: Int32(MPV_END_FILE_REASON_QUIT.rawValue))
        public static let error = Reason(rawValue: Int32(MPV_END_FILE_REASON_ERROR.rawValue))
        public static let redirect = Reason(rawValue: Int32(MPV_END_FILE_REASON_REDIRECT.rawValue))
    }

    public let reason: Reason
    /// mpv's error code when `reason` is `error`, else 0.
    public let error: Int32
    /// mpv's text for `error` (`MpvError.message`).
    public let errorMessage: String
    /// The playlist entry that ended, as `MpvEvent.startFile` named it.
    public let playlistEntryId: Int64

    public init(reason: Reason, error: Int32, errorMessage: String, playlistEntryId: Int64) {
        self.reason = reason
        self.error = error
        self.errorMessage = errorMessage
        self.playlistEntryId = playlistEntryId
    }

    init(_ event: mpv_event_end_file) {
        self.init(
            reason: Reason(rawValue: Int32(event.reason.rawValue)),
            error: event.error,
            errorMessage: MpvError.message(event.error),
            playlistEntryId: event.playlist_entry_id
        )
    }
}

/// mpv's log levels (`mpv_log_level`), most severe first.
public enum MpvLogLevel: Int32, Comparable, Sendable {
    case fatal = 10
    case error = 20
    case warn = 30
    case info = 40
    case verbose = 50
    case debug = 60
    case trace = 70

    /// An error or a fatal error.
    public var isFailure: Bool { self <= .error }

    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.rawValue < rhs.rawValue }
}

/// One line of mpv's log (MPV_EVENT_LOG_MESSAGE). The core hands its text over redacted (`MpvCore`'s `redact`): mpv
/// prints the URLs it opens and the headers it sends as they are.
public struct MpvLogMessage: Equatable, Sendable {
    /// The module that wrote it (`cplayer`, `ffmpeg`, `vo/avfoundation`, ...).
    public let prefix: String
    /// The level as mpv names it (`error`, `warn`, `v`, ...).
    public let levelName: String
    public let level: MpvLogLevel
    /// The line without its trailing newline, redacted.
    public let text: String

    public init(prefix: String, levelName: String, level: MpvLogLevel, text: String) {
        self.prefix = prefix
        self.levelName = levelName
        self.level = level
        self.text = text
    }

    init(_ message: mpv_event_log_message, redact: (String) -> String) {
        self.init(
            prefix: message.prefix.map(mpvString) ?? "",
            levelName: message.level.map(mpvString) ?? "",
            level: MpvLogLevel(rawValue: Int32(message.log_level.rawValue)) ?? .trace,
            text: redact((message.text.map(mpvString) ?? "").trimmingCharacters(in: .newlines))
        )
    }
}
