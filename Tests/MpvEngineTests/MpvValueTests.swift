import Libmpv
@testable import MpvEngine
import XCTest

final class MpvValueTests: XCTestCase {
    func testUtf8TextReadsAsIs() {
        XCTAssertEqual("Größe 字幕".withCString(mpvString), "Größe 字幕")
    }

    func testInvalidUtf8ReadsAsLatin1() {
        // "caf\xe9": Latin-1 é, not valid UTF-8.
        let bytes: [CChar] = [0x63, 0x61, 0x66, CChar(bitPattern: 0xE9), 0]
        XCTAssertEqual(bytes.withUnsafeBufferPointer { mpvString($0.baseAddress!) }, "café")
    }

    func testDoubleProperty() {
        XCTAssertEqual(value(of: 23.976, MPV_FORMAT_DOUBLE), .double(23.976))
    }

    func testNonFiniteDoubleReadsAsUnavailable() {
        XCTAssertEqual(value(of: Double.nan, MPV_FORMAT_DOUBLE), .unavailable)
        XCTAssertEqual(value(of: Double.infinity, MPV_FORMAT_DOUBLE), .unavailable)
    }

    func testInt64Property() {
        XCTAssertEqual(value(of: Int64(-7), MPV_FORMAT_INT64), .int64(-7))
    }

    func testFlagProperty() {
        XCTAssertEqual(value(of: Int32(1), MPV_FORMAT_FLAG), .flag(true))
        XCTAssertEqual(value(of: Int32(0), MPV_FORMAT_FLAG), .flag(false))
    }

    func testStringProperty() {
        "hevc".withCString { text in
            XCTAssertEqual(value(of: Optional(text), MPV_FORMAT_STRING), .string("hevc"))
        }
    }

    func testAValueHasOnlyItsFormat() {
        let value = MpvValue.double(2)
        XCTAssertEqual(value.double, 2)
        XCTAssertNil(value.int64)
        XCTAssertNil(value.flag)
        XCTAssertNil(value.string)
    }

    func testUnavailablePropertyHasNoValue() {
        "volume".withCString { name in
            let property = mpv_event_property(name: name, format: MPV_FORMAT_NONE, data: nil)
            XCTAssertEqual(MpvValue(property), .unavailable)
        }
    }

    func testNodePropertyIsNotRead() {
        XCTAssertEqual(value(of: Int64(0), MPV_FORMAT_NODE), .unavailable)
    }

    func testErrorMessageIsMpvs() {
        XCTAssertEqual(MpvError.message(MPV_ERROR_PROPERTY_NOT_FOUND.rawValue), "property not found")
    }

    func testEndFileReasonsAreMpvs() {
        XCTAssertEqual(MpvEndFile.Reason.eof.rawValue, 0)
        XCTAssertEqual(MpvEndFile.Reason.error.rawValue, 4)
    }

    func testLogLevelsOrderBySeverity() {
        XCTAssertTrue(MpvLogLevel.fatal.isFailure)
        XCTAssertTrue(MpvLogLevel.error.isFailure)
        XCTAssertFalse(MpvLogLevel.warn.isFailure)
        XCTAssertEqual(MpvLogLevel(rawValue: Int32(MPV_LOG_LEVEL_V.rawValue)), .verbose)
    }

    private func value<T>(of data: T, _ format: mpv_format) -> MpvValue {
        var data = data
        return "property".withCString { name in
            withUnsafeMutableBytes(of: &data) { bytes in
                MpvValue(mpv_event_property(name: name, format: format, data: bytes.baseAddress))
            }
        }
    }
}
