import Foundation
import Libmpv

/// A C string from libmpv as Swift text. mpv does not promise UTF-8 (log lines, error strings, track titles from
/// legacy files), so bytes that are not valid UTF-8 are read as Latin-1 instead of being dropped or trapping.
func mpvString(_ cString: UnsafePointer<CChar>) -> String {
    if let string = String(validatingCString: cString) { return string }
    let bytes = UnsafeBufferPointer(start: UnsafeRawPointer(cString).assumingMemoryBound(to: UInt8.self), count: strlen(cString))
    return String(String.UnicodeScalarView(bytes.map { Unicode.Scalar($0) }))
}

/// The formats the core reads properties in (`MpvCore.getProperty`, `MpvObservation`). A node property read as a
/// string is mpv's JSON of the node.
public enum MpvFormat: Sendable {
    case string
    case double
    case int64
    case flag

    var raw: mpv_format {
        switch self {
        case .string: MPV_FORMAT_STRING
        case .double: MPV_FORMAT_DOUBLE
        case .int64: MPV_FORMAT_INT64
        case .flag: MPV_FORMAT_FLAG
        }
    }
}

/// One property value mpv reported (an observed change, a read), copied out of libmpv's event memory (which is only
/// valid until the next `mpv_wait_event`): one value of the format the property was read in, or `unavailable`.
public enum MpvValue: Equatable, Sendable {
    /// mpv has no value for the property, or reported a double that is not finite.
    case unavailable
    case flag(Bool)
    case int64(Int64)
    case double(Double)
    case string(String)

    public var flag: Bool? { if case let .flag(value) = self { value } else { nil } }
    public var int64: Int64? { if case let .int64(value) = self { value } else { nil } }
    public var double: Double? { if case let .double(value) = self { value } else { nil } }
    public var string: String? { if case let .string(value) = self { value } else { nil } }

    init(_ property: mpv_event_property) {
        guard let data = property.data else {
            self = .unavailable
            return
        }
        switch property.format {
        case MPV_FORMAT_DOUBLE:
            let value = data.assumingMemoryBound(to: Double.self).pointee
            self = value.isFinite ? .double(value) : .unavailable
        case MPV_FORMAT_INT64:
            self = .int64(data.assumingMemoryBound(to: Int64.self).pointee)
        case MPV_FORMAT_FLAG:
            self = .flag(data.assumingMemoryBound(to: Int32.self).pointee != 0)
        case MPV_FORMAT_STRING:
            self = data.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee.map { .string(mpvString($0)) } ?? .unavailable
        default:
            self = .unavailable
        }
    }
}

/// A libmpv call that failed: mpv's error code and a line naming the call and mpv's reason
/// (`set pause=yes failed: property not found`).
public struct MpvError: Error, Equatable, Sendable, CustomStringConvertible {
    /// mpv's `mpv_error` code (negative).
    public let code: Int32
    public let description: String

    public init(code: Int32, description: String) {
        self.code = code
        self.description = description
    }

    /// mpv's own text for `code` (`mpv_error_string`).
    public static func message(_ code: Int32) -> String {
        mpv_error_string(code).map(mpvString) ?? "mpv error \(code)"
    }
}
