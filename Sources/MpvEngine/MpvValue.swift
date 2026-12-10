import Foundation
import Libmpv

/// A C string from libmpv as Swift text. mpv does not promise UTF-8 (log lines, error strings, track titles from
/// legacy files), so bytes that are not valid UTF-8 are read as Latin-1 instead of being dropped or trapping.
func mpvString(_ cString: UnsafePointer<CChar>) -> String {
    if let string = String(validatingCString: cString) { return string }
    let bytes = UnsafeBufferPointer(start: UnsafeRawPointer(cString).assumingMemoryBound(to: UInt8.self), count: strlen(cString))
    return String(String.UnicodeScalarView(bytes.map { Unicode.Scalar($0) }))
}

/// The formats the engine reads properties in (`MpvEngine.getProperty`, `MpvObservation`). A node property read as a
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
/// valid until the next `mpv_wait_event`). At most one field is set, by the format the property was read in; none
/// when the property is unavailable. A double that is not finite reads as none.
public struct MpvValue: Equatable, Sendable {
    public private(set) var double: Double?
    public private(set) var int: Int64?
    public private(set) var flag: Bool?
    public private(set) var string: String?

    public init(double: Double? = nil, int: Int64? = nil, flag: Bool? = nil, string: String? = nil) {
        self.double = double.flatMap { $0.isFinite ? $0 : nil }
        self.int = int
        self.flag = flag
        self.string = string
    }

    init(_ property: mpv_event_property) {
        guard let data = property.data else { return }
        switch property.format {
        case MPV_FORMAT_DOUBLE:
            let value = data.assumingMemoryBound(to: Double.self).pointee
            double = value.isFinite ? value : nil
        case MPV_FORMAT_INT64:
            int = data.assumingMemoryBound(to: Int64.self).pointee
        case MPV_FORMAT_FLAG:
            flag = data.assumingMemoryBound(to: Int32.self).pointee != 0
        case MPV_FORMAT_STRING:
            string = data.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee.map(mpvString)
        default:
            break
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
