import Libmpv
import MpvEngine
import QuartzCore
import XCTest

/// A real libmpv core with no video or audio output: start, requests, observed properties, TLS, and every way it ends.
final class MpvCoreTests: XCTestCase {
    private var core: MpvCore!
    /// What the core reported, on its queue; read after a `queue.sync`.
    private var events: [MpvEvent] = []
    private var onEvent: ((MpvEvent) -> Void)?

    override func setUp() {
        core = MpvCore()
        events = []
        onEvent = nil
    }

    override func tearDown() {
        core.queue.sync { core.destroy() }
        core = nil
    }

    func testStartsAndEnds() throws {
        try start()
        XCTAssertTrue(core.queue.sync { core.isRunning })
        core.queue.sync { core.destroy() }
        XCTAssertFalse(core.queue.sync { core.isRunning })
    }

    func testAFailingOptionEndsTheStartWithItsName() {
        XCTAssertThrowsError(try start(extra: [MpvOption("no-such-option", "1")])) { error in
            let error = error as? MpvError
            XCTAssertEqual(error?.code, MPV_ERROR_OPTION_NOT_FOUND.rawValue)
            XCTAssertEqual(error?.description, "no-such-option: option not found")
        }
        XCTAssertFalse(core.queue.sync { core.isRunning })
    }

    func testAnUnavailableOptionIsSkippedWhenAllowed() throws {
        try start(extra: [MpvOption("no-such-option", "1", ifAvailable: true)])
        XCTAssertTrue(core.queue.sync { core.isRunning })
    }

    func testTheLayerIsMpvsWid() throws {
        let layer = CALayer()
        try start(layer: layer)
        let address = Int64(Int(bitPattern: Unmanaged.passUnretained(layer).toOpaque()))
        XCTAssertEqual(try read("wid", .int64), .int64(address))
    }

    func testObservedPropertyReportsAWrite() throws {
        try start()
        let changed = expectation(description: "volume 42")
        onEvent = { event in
            if case let .propertyChanged("volume", value) = event, value == .double(42) { changed.fulfill() }
        }
        let written = expectation(description: "write accepted")
        core.queue.async { [core] in
            core!.setProperty("volume", 42) { error in
                XCTAssertNil(error)
                written.fulfill()
            }
        }
        wait(for: [written, changed], timeout: 10)
    }

    func testReadsAProperty() throws {
        try start()
        XCTAssertTrue(try read("mpv-version", .string).string?.hasPrefix("mpv") == true)
    }

    func testReadingAnUnknownPropertyFails() throws {
        try start()
        XCTAssertThrowsError(try read("no-such-property", .double)) { error in
            XCTAssertEqual((error as? MpvError)?.description, "get no-such-property failed: property not found")
        }
    }

    func testAFailedCommandReachesItsCompletion() throws {
        try start()
        let failed = expectation(description: "failed")
        core.queue.async { [core] in
            core!.command(["no-such-command"]) { error in
                XCTAssertTrue(error?.description.hasPrefix("no-such-command failed: ") == true)
                failed.fulfill()
            }
        }
        wait(for: [failed], timeout: 10)
    }

    func testAFailedWriteNamesThePropertyWithoutItsValue() throws {
        try start()
        let failed = expectation(description: "failed")
        onEvent = { event in
            if case let .requestFailed(error) = event {
                XCTAssertEqual(error.description, "set no-such-property failed: property not found")
                failed.fulfill()
            }
        }
        core.queue.async { [core] in core!.setProperty("no-such-property", "Bearer s3cr3t") }
        wait(for: [failed], timeout: 10)
    }

    /// mpv echoes the header list it is given (`Set property: http-header-fields=…`, at `v`) and names the URL it
    /// fails to open, credentials and all.
    func testMpvsLinesReachTheAppRedacted() throws {
        try start()
        let seen = expectation(description: "the header echo and the URL")
        var echo = false
        var url = false
        onEvent = { event in
            guard case let .logMessage(message) = event, !(echo && url) else { return }
            echo = echo || message.text.contains("http-header-fields")
            url = url || message.text.contains("http://127.0.0.1:9/")
            if echo && url { seen.fulfill() }
        }
        try core.queue.sync {
            try core.setLogLevel("v")
            core.setProperty("http-header-fields", "Authorization: Bearer s3cr3t-bearer,Cookie: sid=s3cr3t-cookie,X-Plex-Token: s3cr3t-plex")
            core.command(["loadfile", "http://user:s3cr3t-password@127.0.0.1:9/a.mkv?token=s3cr3t-query"])
        }
        wait(for: [seen], timeout: 10)
        flush()
        let lines = events.compactMap { event -> String? in
            if case let .logMessage(message) = event { return message.text }
            return nil
        }
        XCTAssertFalse(lines.contains { $0.contains("s3cr3t") }, lines.filter { $0.contains("s3cr3t") }.joined(separator: "\n"))
        XCTAssertTrue(lines.contains { $0.contains("http://127.0.0.1:9/…") }, lines.joined(separator: "\n"))
    }

    func testAnAppsRedactorTakesEveryLineAndError() throws {
        core = MpvCore(redact: { _ in "(withheld)" })
        try start()
        let failed = expectation(description: "failed")
        onEvent = { event in
            if case let .requestFailed(error) = event {
                XCTAssertEqual(error.description, "(withheld)")
                failed.fulfill()
            }
        }
        try core.queue.sync {
            try core.setLogLevel("v")
            core.setProperty("no-such-property", "x")
        }
        wait(for: [failed], timeout: 10)
        flush()
        let lines = events.compactMap { event -> String? in
            if case let .logMessage(message) = event { return message.text }
            return nil
        }
        XCTAssertFalse(lines.isEmpty)
        XCTAssertEqual(Set(lines), ["(withheld)"])
    }

    func testABatchOfEventsEndsDrained() throws {
        try start()
        let drained = expectation(description: "drained")
        drained.assertForOverFulfill = false
        onEvent = { event in
            if case .drained = event { drained.fulfill() }
        }
        core.queue.async { [core] in core!.setProperty("mute", "yes") }
        wait(for: [drained], timeout: 10)
    }

    // MARK: Playlist entries

    func testALoadsEntryIsItsFilesStartAndEnd() throws {
        try start()
        let ended = expectation(description: "end-file")
        var log: [String] = []
        onEvent = { event in
            switch event {
            case let .startFile(entry): log.append("start \(entry)")
            case let .endFile(end):
                log.append("end \(end.playlistEntryId)")
                ended.fulfill()
            default: break
            }
        }
        core.queue.async { [core] in
            core!.loadfile(["/no/such/file.mkv"]) { result in
                log.append((try? result.get()).map { "loaded \($0)" } ?? "\(result)")
            }
        }
        wait(for: [ended], timeout: 10)
        flush()
        guard log.count == 3, let entry = log.first?.split(separator: " ").last else { return XCTFail("\(log)") }
        // The answer comes before the file's own start.
        XCTAssertEqual(log, ["loaded \(entry)", "start \(entry)", "end \(entry)"])
    }

    func testTwoQuickLoadsHaveTheirOwnEntriesInOrder() throws {
        try start()
        let lastEnded = expectation(description: "the second load's end-file")
        var entries: [Int64] = []
        var starts: [Int64] = []
        var ends: [Int64] = []
        onEvent = { event in
            switch event {
            case let .startFile(entry): starts.append(entry)
            case let .endFile(end):
                ends.append(end.playlistEntryId)
                if entries.count == 2, end.playlistEntryId == entries[1] { lastEnded.fulfill() }
            default: break
            }
        }
        core.queue.async { [core] in
            for file in ["/no/such/first.mkv", "/no/such/second.mkv"] {
                core!.loadfile([file, "replace"]) { result in
                    guard case let .success(entry) = result else { return XCTFail("\(result)") }
                    entries.append(entry)
                }
            }
        }
        wait(for: [lastEnded], timeout: 10)
        flush()
        XCTAssertEqual(entries.count, 2)
        XCTAssertLessThan(entries[0], entries[1])
        XCTAssertEqual(starts.last, entries[1])
        // Each file event names one of the two loads, the replaced one's only before the second's.
        XCTAssertTrue(Set(starts + ends).isSubset(of: Set(entries)), "starts \(starts), ends \(ends), entries \(entries)")
        XCTAssertEqual(starts, starts.sorted())
    }

    func testARefusedLoadfileFailsWithoutItsUrl() throws {
        try start()
        let failed = expectation(description: "refused")
        core.queue.async { [core] in
            core!.loadfile(["https://media.example/a.mkv?token=s3cr3t", "no-such-flag"]) { result in
                guard case let .failure(error) = result else { return XCTFail("\(result)") }
                XCTAssertTrue(error.description.hasPrefix("loadfile failed: "), error.description)
                XCTAssertFalse(error.description.contains("s3cr3t"))
                failed.fulfill()
            }
        }
        wait(for: [failed], timeout: 10)
    }

    func testTheLogLevelChangesWhileRunning() throws {
        try start()
        let verbose = expectation(description: "a verbose line")
        verbose.assertForOverFulfill = false
        onEvent = { event in
            if case let .logMessage(message) = event, message.level > .warn { verbose.fulfill() }
        }
        try core.queue.sync {
            try core.setLogLevel("v")
            core.setProperty("mute", "yes")
        }
        wait(for: [verbose], timeout: 10)
        XCTAssertThrowsError(try core.queue.sync { try core.setLogLevel("no-such-level") })
    }

    // MARK: TLS

    func testTlsVerifiesAgainstTheRootsFile() throws {
        let roots = try systemRoots()
        try start(tls: .verify(caFile: roots))
        XCTAssertEqual(try read("tls-verify", .flag), .flag(true))
        XCTAssertEqual(try read("tls-ca-file", .string), .string(roots))
    }

    func testInsecureTlsIsAnExplicitChoice() throws {
        try start(tls: .insecure)
        XCTAssertEqual(try read("tls-verify", .flag), .flag(false))
    }

    func testARootsFileWithoutACertificateFailsTheStart() throws {
        let file = try temporaryFile("roots.pem", contents: "not a certificate\n")
        XCTAssertThrowsError(try start(tls: .verify(caFile: file))) { error in
            // The file's path as the redactor leaves it: the temporary directory's UUID goes.
            XCTAssertEqual((error as? MpvError)?.description, "tls-ca-file \(MpvRedactor.standard.redact(file)): holds no PEM certificate")
        }
        XCTAssertFalse(core.queue.sync { core.isRunning })
    }

    /// A malformed certificate after a good one: OpenSSL would refuse the whole file as playback connects.
    func testARootsFileWithACertificateThatDoesNotParseFailsTheStart() throws {
        let roots = try String(contentsOfFile: systemRoots(), encoding: .utf8)
        let good = try XCTUnwrap(roots.range(of: "-----BEGIN CERTIFICATE-----").flatMap { begin in
            roots.range(of: "-----END CERTIFICATE-----", range: begin.upperBound..<roots.endIndex).map { roots[begin.lowerBound..<$0.upperBound] }
        })
        let file = try temporaryFile(
            "roots.pem", contents: good + "\n-----BEGIN CERTIFICATE-----\nMIIBbm90IGEgY2VydGlmaWNhdGU=\n-----END CERTIFICATE-----\n"
        )
        XCTAssertThrowsError(try start(tls: .verify(caFile: file))) { error in
            XCTAssertEqual(
                (error as? MpvError)?.description, "tls-ca-file \(MpvRedactor.standard.redact(file)): certificate 2 of 2 doesn't parse"
            )
        }
        XCTAssertFalse(core.queue.sync { core.isRunning })
    }

    func testAMissingRootsFileFailsTheStart() {
        XCTAssertThrowsError(try start(tls: .verify(caFile: "/no/such/roots.pem"))) { error in
            XCTAssertEqual((error as? MpvError)?.description, "tls-ca-file /no/such/roots.pem: can't be read")
        }
    }

    func testAnOptionThatTurnsVerificationOffFailsTheStart() throws {
        XCTAssertThrowsError(try start(tls: .verify(caFile: try systemRoots()), extra: [MpvOption("tls-verify", "no")])) { error in
            XCTAssertEqual((error as? MpvError)?.code, MPV_ERROR_OPTION_ERROR.rawValue)
            XCTAssertTrue((error as? MpvError)?.description.hasPrefix("tls-verify=no ") == true)
        }
        XCTAssertFalse(core.queue.sync { core.isRunning })
    }

    // MARK: Locale

    func testANumericLocaleOtherThanCFailsTheStartByName() throws {
        guard setlocale(LC_NUMERIC, "de_DE.UTF-8") != nil else { throw XCTSkip("no de_DE.UTF-8 locale") }
        defer { setlocale(LC_NUMERIC, "C") }
        XCTAssertThrowsError(try start()) { error in
            XCTAssertEqual((error as? MpvError)?.description, "mpv_create failed (LC_NUMERIC is \"de_DE.UTF-8\"; libmpv runs only in \"C\")")
        }
        // The core leaves the process's locale as it was.
        XCTAssertEqual(String(cString: setlocale(LC_NUMERIC, nil)), "de_DE.UTF-8")
    }

    // MARK: The end

    func testRequestsWhileNotRunningCompleteAtOnce() throws {
        var errors: [Int32] = []
        core.queue.sync {
            core.command(["stop"]) { errors.append($0?.code ?? 0) }
        }
        try start()
        core.queue.sync {
            core.destroy()
            core.getProperty("volume", format: .double) { result in
                guard case let .failure(error) = result else { return XCTFail("read \(result)") }
                errors.append(error.code)
            }
        }
        XCTAssertEqual(errors, [MPV_ERROR_UNINITIALIZED.rawValue, MPV_ERROR_UNINITIALIZED.rawValue])
    }

    func testDestroyCompletesTheRequestsInFlightOnce() throws {
        var answers: [String] = []
        try core.queue.sync {
            try core.start(configuration(), onEvent: record)
            core.getProperty("mpv-version", format: .string) { result in
                guard case let .failure(error) = result else { return XCTFail("read \(result)") }
                answers.append(error.description)
            }
            core.setProperty("volume", 42) { answers.append($0?.description ?? "accepted") }
            core.destroy()
        }
        XCTAssertEqual(answers, [
            "get mpv-version failed: the core ended before mpv answered",
            "set volume failed: the core ended before mpv answered",
        ])
        flush()
        XCTAssertEqual(answers.count, 2)
    }

    func testADroppedCoreEndsItsHandleOnItsQueue() throws {
        var dropped: MpvCore? = MpvCore()
        let queue = dropped!.queue
        let configuration = try configuration()
        weak var shownLayer: CALayer?
        try autoreleasepool {
            let layer = CALayer()
            shownLayer = layer
            try queue.sync { try dropped!.start(configuration, layer: layer) { _ in } }
        }
        var answers: [String] = []
        let answered = expectation(description: "answered")
        let requested = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        // The queue stays busy until the core is let go of, so mpv's answer can't be handed over before.
        queue.async {
            dropped!.getProperty("mpv-version", format: .string) { result in
                guard case let .failure(error) = result else { return answers.append("read \(result)") }
                answers.append(error.description)
                answered.fulfill()
            }
            requested.signal()
            release.wait()
        }
        requested.wait()
        dropped = nil
        XCTAssertNotNil(shownLayer, "the layer outlives the handle that presents into it")
        release.signal()
        wait(for: [answered], timeout: 10)
        queue.sync {}
        XCTAssertNil(shownLayer, "the core let go of its layer once its handle was gone")
        XCTAssertEqual(answers, ["get mpv-version failed: the core ended before mpv answered"])
    }

    func testMpvsShutdownEndsTheHandle() throws {
        try start()
        let shutdown = expectation(description: "shutdown")
        onEvent = { event in
            if case .shutdown = event { shutdown.fulfill() }
        }
        core.queue.async { [core] in core!.command(["quit"]) }
        wait(for: [shutdown], timeout: 10)
        XCTAssertFalse(core.queue.sync { core.isRunning })
        flush()
        guard case .shutdown = events.last else { return XCTFail("after shutdown: \(events.suffix(3))") }
    }

    /// A request still in flight at mpv's shutdown is cancelled after the start's `.shutdown`: its completion may start
    /// the core again, and nothing of the old start reaches it.
    ///
    /// mpv answers requests until its clients go, and reports its shutdown only once it has answered every one: each
    /// completion here asks again, until a request is still in flight when the drain takes the shutdown.
    func testARestartFromAShutdownsCancellationGetsNoOldEvent() throws {
        let restartedOnce = expectation(description: "restarted")
        var restarted = false
        var oldAfterRestart: [String] = []
        var oldShutdowns = 0
        let configuration = try configuration()
        func ask() {
            core.getProperty("mpv-version", format: .string) { [self] result in
                guard case let .failure(error) = result else { return ask() }
                XCTAssertEqual(error.description, "get mpv-version failed: the core ended before mpv answered")
                XCTAssertEqual(oldShutdowns, 1, "the old start had its last event first")
                do {
                    try core.start(configuration, onEvent: record)
                } catch {
                    XCTFail("restart: \(error)")
                }
                restarted = true
                restartedOnce.fulfill()
            }
        }
        try core.queue.sync {
            try core.start(configuration) { event in
                if restarted { oldAfterRestart.append("\(event)") }
                if case .shutdown = event { oldShutdowns += 1 }
            }
            core.command(["quit"]) { _ in ask() }
        }
        wait(for: [restartedOnce], timeout: 10)
        flush()
        XCTAssertEqual(oldAfterRestart, [])
        XCTAssertTrue(core.queue.sync { core.isRunning })
        XCTAssertFalse(events.contains { if case .shutdown = $0 { true } else { false } })
    }

    /// The old start's requests complete after its `.shutdown`, each once and with the cancellation, even when the
    /// `.shutdown` handler has started the core again; the new start's requests get only their own answers.
    func testOldCompletionsFollowARestartFromTheShutdownHandler() throws {
        let newAnswered = expectation(description: "the new start's request answered")
        var shutdownSeen = false
        var oldAnswers: [Int: [String]] = [:]
        var newAnswers: [String] = []
        var asked = 0
        let configuration = try configuration()
        // Three requests at a time, asked again as each batch is answered, until a batch is in flight at the shutdown.
        func ask() {
            for last in [false, false, true] {
                asked += 1
                let request = asked
                core.getProperty("mpv-version", format: .string) { result in
                    switch result {
                    case .success:
                        oldAnswers[request, default: []].append("answered")
                        if last, !shutdownSeen { ask() }
                    case let .failure(error):
                        XCTAssertTrue(shutdownSeen, "a cancellation before the old start's .shutdown")
                        oldAnswers[request, default: []].append(error.code == MPV_ERROR_UNINITIALIZED.rawValue ? "cancelled" : "\(error)")
                    }
                }
            }
        }
        try core.queue.sync {
            try core.start(configuration) { [self] event in
                guard case .shutdown = event else { return }
                shutdownSeen = true
                do {
                    try core.start(configuration, onEvent: record)
                } catch {
                    XCTFail("restart: \(error)")
                }
                core.getProperty("mpv-version", format: .string) { result in
                    newAnswers.append((try? result.get().string).map { _ in "answered" } ?? "\(result)")
                    newAnswered.fulfill()
                }
            }
            core.command(["quit"]) { _ in ask() }
        }
        wait(for: [newAnswered], timeout: 10)
        flush()
        XCTAssertEqual(newAnswers, ["answered"])
        XCTAssertEqual(oldAnswers.count, asked, "every old request completed")
        XCTAssertTrue(oldAnswers.values.allSatisfy { $0.count == 1 }, "each once: \(oldAnswers)")
        XCTAssertTrue(oldAnswers.values.contains(["cancelled"]), "a batch was in flight at the shutdown: \(oldAnswers)")
        XCTAssertTrue(core.queue.sync { core.isRunning })
    }

    func testACallbackThatDestroysEndsTheBatch() throws {
        try start()
        let destroyed = expectation(description: "destroyed")
        var eventsAtDestroy = -1
        core.queue.async { [self] in
            core.setProperty("volume", 42) { [self] _ in
                core.destroy()
                eventsAtDestroy = events.count
                destroyed.fulfill()
            }
        }
        wait(for: [destroyed], timeout: 10)
        flush()
        XCTAssertEqual(events.count, eventsAtDestroy, "no event after destroy: \(events.suffix(3))")
    }

    func testACallbackCanStartTheCoreAgain() throws {
        try start()
        let changed = expectation(description: "volume 42 in the new start")
        var oldEventsAfterRestart = 0
        var restarted = false
        onEvent = { _ in if restarted { oldEventsAfterRestart += 1 } }
        core.queue.async { [self] in
            // Its reply comes in a drain of the first start.
            core.setProperty("mute", "yes") { [self] _ in
                core.destroy()
                do {
                    try core.start(configuration()) { event in
                        if case let .propertyChanged("volume", value) = event, value == .double(42) { changed.fulfill() }
                    }
                } catch {
                    XCTFail("restart: \(error)")
                }
                restarted = true
                core.setProperty("volume", 42)
            }
        }
        wait(for: [changed], timeout: 10)
        flush()
        XCTAssertEqual(oldEventsAfterRestart, 0, "the first start's events stop at its end")
    }

    // MARK: Helpers

    private func configuration(tls: MpvTLS? = nil, extra: [MpvOption] = []) throws -> MpvConfiguration {
        MpvConfiguration(
            tls: try tls ?? .verify(caFile: systemRoots()),
            options: [
                MpvOption("vo", "null"),
                MpvOption("ao", "null"),
                MpvOption("load-scripts", "no", ifAvailable: true),
                MpvOption("osc", "no", ifAvailable: true),
            ] + extra,
            observedProperties: [MpvObservation("volume", .double)]
        )
    }

    private func start(tls: MpvTLS? = nil, extra: [MpvOption] = [], layer: CALayer? = nil) throws {
        let configuration = try configuration(tls: tls, extra: extra)
        try core.queue.sync { try core.start(configuration, layer: layer, onEvent: record) }
    }

    private var record: (MpvEvent) -> Void {
        { [unowned self] event in
            events.append(event)
            onEvent?(event)
        }
    }

    /// Reads `name` on the core's queue and waits for mpv's answer.
    private func read(_ name: String, _ format: MpvFormat) throws -> MpvValue {
        let answered = expectation(description: "read \(name)")
        var answer: Result<MpvValue, MpvError>?
        core.queue.async { [core] in
            core!.getProperty(name, format: format) {
                answer = $0
                answered.fulfill()
            }
        }
        wait(for: [answered], timeout: 10)
        return try XCTUnwrap(answer).get()
    }

    /// Runs what the core's queue holds; nothing can join it once the handle is gone.
    private func flush() {
        core.queue.sync {}
    }

    /// macOS's own PEM of the roots it trusts.
    private func systemRoots() throws -> String {
        let path = "/etc/ssl/cert.pem"
        guard FileManager.default.isReadableFile(atPath: path) else { throw XCTSkip("no \(path)") }
        return path
    }

    private func temporaryFile(_ name: String, contents: String) throws -> String {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent(name)
        try Data(contents.utf8).write(to: file)
        return file.path
    }
}
