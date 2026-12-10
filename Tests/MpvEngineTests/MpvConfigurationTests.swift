@testable import MpvEngine
import QuartzCore
import XCTest

final class MpvConfigurationTests: XCTestCase {
    func testStartupOptionsKeepTheCallersOrderThenTlsThenConfig() {
        let configuration = MpvConfiguration(
            options: [MpvOption("keep-open", "yes"), MpvOption("load-scripts", "no", ifAvailable: true)],
            tlsCAFile: "/roots.pem",
            configDirectory: "/config"
        )
        XCTAssertEqual(configuration.startupOptions, [
            MpvOption("keep-open", "yes"),
            MpvOption("load-scripts", "no", ifAvailable: true),
            MpvOption("tls-ca-file", "/roots.pem"),
            MpvOption("config", "yes"),
            MpvOption("config-dir", "/config"),
        ])
    }

    func testStartupOptionsWithoutTlsOrConfigAreTheCallers() {
        let options = [MpvOption("vo", "null")]
        XCTAssertEqual(MpvConfiguration(options: options).startupOptions, options)
    }

    func testWidIsTheLayersAddress() {
        let layer = CALayer()
        let wid = MpvConfiguration.wid(of: layer)
        XCTAssertEqual(UnsafeRawPointer(bitPattern: Int(wid)), UnsafeRawPointer(Unmanaged.passUnretained(layer).toOpaque()))
    }

    #if os(macOS)
    func testMacOutputs() {
        let options = Dictionary(MpvAppleOutput.options.map { ($0.name, $0.value) }, uniquingKeysWith: { $1 })
        XCTAssertEqual(options["vo"], "avfoundation")
        XCTAssertEqual(options["avfoundation-composite-osd"], "no")
        XCTAssertEqual(options["avfoundation-presentation"], "host")
        XCTAssertEqual(options["ao"], "coreaudio,avfoundation")
        // Exclusive CoreAudio output would hog every device on the Mac.
        XCTAssertNil(options["audio-exclusive"])
        XCTAssertEqual(MpvAppleOutput.passthroughCodecs, ["ac3", "eac3"])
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
