@testable import MpvEngine
import XCTest

final class MpvConfigurationTests: XCTestCase {
    func testStartupOptionsAreTlsThenTheCallersThenConfig() {
        let configuration = MpvConfiguration(
            tls: .verify(caFile: "/roots.pem"),
            options: [MpvOption("keep-open", "yes"), MpvOption("load-scripts", "no", ifAvailable: true)],
            configDirectory: "/config"
        )
        XCTAssertEqual(configuration.startupOptions, [
            MpvOption("tls-verify", "yes"),
            MpvOption("tls-ca-file", "/roots.pem"),
            MpvOption("keep-open", "yes"),
            MpvOption("load-scripts", "no", ifAvailable: true),
            MpvOption("config", "yes"),
            MpvOption("config-dir", "/config"),
        ])
    }

    func testInsecureTlsTurnsVerificationOff() {
        let options = [MpvOption("vo", "null")]
        XCTAssertEqual(MpvConfiguration(tls: .insecure, options: options).startupOptions, [MpvOption("tls-verify", "no")] + options)
    }

    #if os(macOS)
    func testMacOutputs() {
        let options = Dictionary(MpvAppleOutput.options.map { ($0.name, $0.value) }, uniquingKeysWith: { $1 })
        XCTAssertEqual(options["vo"], "avfoundation")
        XCTAssertEqual(options["avfoundation-presentation"], "host")
        XCTAssertEqual(options["ao"], "coreaudio,avfoundation")
        // Exclusive CoreAudio output would hog every device on the Mac.
        XCTAssertNil(options["audio-exclusive"])
        // The battery options are iOS's alone.
        XCTAssertNil(options["avfoundation-queue-slack-ms"])
        XCTAssertNil(options["coalesce-updates"])
        XCTAssertEqual(MpvAppleOutput.passthroughCodecs, ["ac3", "eac3"])
    }
    #endif

    #if os(iOS)
    func testIOSOutputs() {
        let options = Dictionary(MpvAppleOutput.options.map { ($0.name, $0.value) }, uniquingKeysWith: { $1 })
        XCTAssertEqual(options["avfoundation-queue-slack-ms"], "1")
        XCTAssertEqual(options["coalesce-updates"], "yes")
        // Media time, which picture in picture reads.
        XCTAssertNil(options["avfoundation-presentation"])
    }
    #endif

    func testFallbackFontDirectoryLinksTheFont() throws {
        let root = try temporaryDirectory()
        let font = root.appendingPathComponent("font.ttf")
        try Data([1, 2, 3]).write(to: font)
        let directory = root.appendingPathComponent("mpv", isDirectory: true)

        let path = try MpvConfiguration.fallbackFontDirectory(font: font, in: directory)

        XCTAssertEqual(path, directory.path)
        let link = directory.appendingPathComponent("subfont.ttf").path
        XCTAssertEqual(try FileManager.default.destinationOfSymbolicLink(atPath: link), font.path)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), ["subfont.ttf"])
    }

    func testFallbackFontDirectoryReplacesALinkToAMovedFont() throws {
        let root = try temporaryDirectory()
        let old = root.appendingPathComponent("old.ttf")
        let new = root.appendingPathComponent("new.ttf")
        try Data([1]).write(to: old)
        try Data([2]).write(to: new)
        let directory = root.appendingPathComponent("mpv", isDirectory: true)
        _ = try MpvConfiguration.fallbackFontDirectory(font: old, in: directory)
        try FileManager.default.removeItem(at: old)

        _ = try MpvConfiguration.fallbackFontDirectory(font: new, in: directory)
        _ = try MpvConfiguration.fallbackFontDirectory(font: new, in: directory)

        let link = directory.appendingPathComponent("subfont.ttf").path
        XCTAssertEqual(try FileManager.default.destinationOfSymbolicLink(atPath: link), new.path)
    }

    private func temporaryDirectory() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }
}
