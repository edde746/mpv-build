import Libmpv
import MpvEngine
import XCTest

/// A real libmpv handle with no video or audio output: start, requests, observed properties and the end.
final class MpvEngineTests: XCTestCase {
    private var engine: MpvEngine!
    private var events: [MpvEvent] = []
    private var onEvent: ((MpvEvent) -> Void)?

    override func setUp() {
        engine = MpvEngine()
        events = []
        engine.queue.sync {
            engine.onEvent = { [unowned self] event in
                events.append(event)
                onEvent?(event)
            }
        }
    }

    override func tearDown() {
        engine.queue.sync { engine.destroy() }
        engine = nil
    }

    func testStartsAndEnds() throws {
        try start()
        XCTAssertTrue(engine.queue.sync { engine.isRunning })
        engine.queue.sync { engine.destroy() }
        XCTAssertFalse(engine.queue.sync { engine.isRunning })
    }

    func testAFailingOptionEndsTheStartWithItsName() {
        XCTAssertThrowsError(try start(extra: [MpvOption("no-such-option", "1")])) { error in
            let error = error as? MpvError
            XCTAssertEqual(error?.code, MPV_ERROR_OPTION_NOT_FOUND.rawValue)
            XCTAssertEqual(error?.description, "no-such-option: option not found")
        }
        XCTAssertFalse(engine.queue.sync { engine.isRunning })
    }

    func testAnUnavailableOptionIsSkippedWhenAllowed() throws {
        try start(extra: [MpvOption("no-such-option", "1", ifAvailable: true)])
        XCTAssertTrue(engine.queue.sync { engine.isRunning })
    }

    func testObservedPropertyReportsAWrite() throws {
        try start()
        let changed = expectation(description: "volume 42")
        onEvent = { event in
            if case let .propertyChanged("volume", value) = event, value.double == 42 { changed.fulfill() }
        }
        let written = expectation(description: "write accepted")
        engine.queue.async { [engine] in
            engine!.setProperty("volume", 42) { error in
                XCTAssertNil(error)
                written.fulfill()
            }
        }
        wait(for: [written, changed], timeout: 10)
    }

    func testReadsAProperty() throws {
        try start()
        let read = expectation(description: "read")
        engine.queue.async { [engine] in
            engine!.getProperty("mpv-version", format: .string) { result in
                XCTAssertTrue((try? result.get().string)?.hasPrefix("mpv") == true)
                read.fulfill()
            }
        }
        wait(for: [read], timeout: 10)
    }

    func testReadingAnUnknownPropertyFails() throws {
        try start()
        let read = expectation(description: "read")
        engine.queue.async { [engine] in
            engine!.getProperty("no-such-property", format: .double) { result in
                guard case let .failure(error) = result else { return XCTFail("read \(result)") }
                XCTAssertEqual(error.description, "get no-such-property failed: property not found")
                read.fulfill()
            }
        }
        wait(for: [read], timeout: 10)
    }

    func testAFailedCommandReachesItsCompletion() throws {
        try start()
        let failed = expectation(description: "failed")
        engine.queue.async { [engine] in
            engine!.command(["no-such-command"]) { error in
                XCTAssertNotNil(error)
                XCTAssertTrue(error?.description.hasPrefix("no-such-command failed: ") == true)
                failed.fulfill()
            }
        }
        wait(for: [failed], timeout: 10)
    }

    func testAFailedWriteWithoutCompletionIsAnEvent() throws {
        try start()
        let failed = expectation(description: "failed")
        onEvent = { event in
            if case let .requestFailed(error) = event {
                // A secret write names the property without its value.
                XCTAssertEqual(error.description, "set no-such-property failed: property not found")
                failed.fulfill()
            }
        }
        engine.queue.async { [engine] in engine!.setProperty("no-such-property", "token", secret: true) }
        wait(for: [failed], timeout: 10)
    }

    func testABatchOfEventsEndsDrained() throws {
        try start()
        let drained = expectation(description: "drained")
        drained.assertForOverFulfill = false
        onEvent = { event in
            if case .drained = event { drained.fulfill() }
        }
        engine.queue.async { [engine] in engine!.setProperty("mute", "yes") }
        wait(for: [drained], timeout: 10)
    }

    func testRequestsAfterTheEndAreDropped() throws {
        try start()
        engine.queue.sync {
            engine.destroy()
            engine.command(["stop"]) { _ in XCTFail("completion after destroy") }
        }
    }

    private func start(extra: [MpvOption] = []) throws {
        let configuration = MpvConfiguration(
            options: [
                MpvOption("vo", "null"),
                MpvOption("ao", "null"),
                MpvOption("load-scripts", "no", ifAvailable: true),
                MpvOption("osc", "no", ifAvailable: true),
            ] + extra,
            observedProperties: [MpvObservation("volume", .double)]
        )
        try engine.queue.sync { try engine.start(configuration) }
    }
}
