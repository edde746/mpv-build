import Foundation
import Libmpv
import QuartzCore
import Security

#if !compiler(>=6.2)
#error("MpvEngine needs Swift 6.2 or later (Xcode 26): it builds against the iOS, tvOS and macOS 26 SDKs")
#endif

/// One libmpv core: its start with a configuration, its requests (commands, property writes and reads, all async),
/// its event loop and its end.
///
/// Threading: the core is confined to `queue`, a serial queue of its own. Every method is called there, which every
/// build checks (a call from anywhere else traps), and every event and completion runs there. libmpv's wakeup
/// callback, on libmpv's own threads, only schedules a drain of the event queue there. vo_avfoundation `dispatch_sync`s
/// layer work to the main thread, so the main thread must never wait for `queue`. `queue` waits for the player only in
/// `start` and `destroy` (`mpv_initialize`, `mpv_terminate_destroy`): requests use libmpv's async API.
///
/// Every request completes exactly once, to its own completion: with mpv's answer, or with `MPV_ERROR_UNINITIALIZED`
/// when the core isn't running (before `start`, after its end) or ends before mpv answers. A start's requests in flight
/// at its end complete after the end (after `.shutdown`, at mpv's shutdown), one by one, even when a callback before
/// them (the `.shutdown` handler, an earlier completion) has started the core again: an app that restarts from those
/// callbacks tells the old start's completions from the new one's by a generation of its own.
///
/// The end: `destroy()`, or mpv's own shutdown (a `quit` command), which ends the handle and reports `.shutdown`. A
/// running core that is let go of ends on `queue` once its last reference is gone. The core keeps the layer it presents
/// into until its handle is gone.
///
/// Redaction: every log line (`MpvEvent.logMessage`) and every error the core reports passes through `redact` first
/// (`MpvRedactor.standard` by default). mpv's lines name the URLs it opens, with their tokens, and echo the HTTP headers
/// it sends (`http-header-fields`), with their credentials. A failed property write names the property, never the value.
public final class MpvCore: @unchecked Sendable {
    /// The serial queue the core is confined to. A caller may confine its own state to it too.
    public let queue: DispatchQueue
    /// What every log line and error description the core reports passes through.
    private let redact: @Sendable (String) -> String

    // Confined to `queue`.
    private var session: Session?
    private var sessions: UInt64 = 0
    private var nextRequestId: UInt64 = 1
    private var pending: [UInt64: Request] = [:]

    /// A running handle, from `start` to its end.
    private struct Session {
        let handle: OpaquePointer
        /// Which start this is: a drain scheduled for an earlier one finds itself stale.
        let generation: UInt64
        /// The wakeup callback's context, released once the handle is gone.
        let wakeup: Unmanaged<WakeupTarget>
        /// mpv's `wid`, kept alive until the handle is gone.
        let layer: CALayer?
        let onEvent: (MpvEvent) -> Void
    }

    private enum Request {
        /// A command or a property write: its failure's description, and who hears of its reply.
        case reply(String, ((MpvError?) -> Void)?)
        /// A property read.
        case read(String, (Result<MpvValue, MpvError>) -> Void)
        /// A `loadfile`, whose answer is its playlist entry's id.
        case load((Result<Int64, MpvError>) -> Void)

        var description: String {
            switch self {
            case let .reply(description, _), let .read(description, _): description
            case .load: "loadfile"
            }
        }

        /// Hands the request its answer. A failure nobody hears of (a request without a completion) is returned.
        func answer(_ result: Result<MpvValue, MpvError>) -> MpvError? {
            switch self {
            case let .reply(_, completion):
                guard case let .failure(error) = result else {
                    completion?(nil)
                    return nil
                }
                guard let completion else { return error }
                completion(error)
            case let .read(_, completion):
                completion(result)
            case let .load(completion):
                completion(result.flatMap { value in
                    guard let entry = value.int64 else {
                        return .failure(MpvError(code: MPV_ERROR_GENERIC.rawValue, description: "loadfile failed: mpv returned no playlist entry"))
                    }
                    return .success(entry)
                })
            }
            return nil
        }
    }

    /// `label` and `qos`: the core's queue's. `redact`: what the core's log lines and error descriptions pass through,
    /// `MpvRedactor.standard`'s rules unless the app gives its own (`MpvRedactor(credentialHeaders:)` extends them).
    public init(
        label: String = "mpv-core",
        qos: DispatchQoS = .userInitiated,
        redact: @escaping @Sendable (String) -> String = { MpvRedactor.standard.redact($0) }
    ) {
        queue = DispatchQueue(label: label, qos: qos)
        self.redact = redact
    }

    /// A running core ends on `queue`, which the last reference may not have been let go of on: the main thread must
    /// not wait for the player.
    deinit {
        guard let session else { return }
        // The core is gone: nothing else holds these.
        nonisolated(unsafe) let ending = (session, pending)
        queue.async { [redact] in Self.end(ending.0, cancelling: ending.1, redact: redact) }
    }

    /// The handle is up: `start` succeeded, and neither `destroy` nor mpv's shutdown ended it.
    public var isRunning: Bool {
        onQueue()
        return session != nil
    }

    // MARK: Lifecycle

    /// Creates the handle, sets `layer` as mpv's `wid` (the layer vo_avfoundation presents into, kept until the handle
    /// is gone) and `configuration`'s options, initializes it and observes its properties. `onEvent` gets its events,
    /// on `queue`, until it ends.
    ///
    /// Every step is required: the first libmpv call that fails ends the handle, as a failed `mpv_initialize` does, and
    /// is thrown. So are a TLS roots file without a certificate and TLS options that differ from `configuration.tls`
    /// once mpv is initialized (an option or the config file changed them).
    ///
    /// libmpv runs only in the C numeric locale (`LC_NUMERIC`), which Apple processes start in. The core never changes
    /// it: in another, `mpv_create` fails, and the error names the locale.
    public func start(_ configuration: MpvConfiguration, layer: CALayer? = nil, onEvent: @escaping (MpvEvent) -> Void) throws {
        onQueue()
        precondition(session == nil, "MpvCore.start: the core is already running")
        do {
            try open(configuration, layer: layer, onEvent: onEvent)
        } catch let error as MpvError {
            throw redacted(error)
        }
    }

    private func open(_ configuration: MpvConfiguration, layer: CALayer?, onEvent: @escaping (MpvEvent) -> Void) throws {
        if case let .verify(caFile) = configuration.tls { try Self.checkRoots(caFile) }
        guard let handle = mpv_create() else { throw Self.createFailure() }
        do {
            try Self.check(mpv_request_log_messages(handle, configuration.logLevel), "request_log_messages")
            if let layer {
                var wid = Int64(Int(bitPattern: Unmanaged.passUnretained(layer).toOpaque()))
                try Self.check(mpv_set_option(handle, "wid", MPV_FORMAT_INT64, &wid), "wid")
            }
            for option in configuration.startupOptions {
                let status = mpv_set_option_string(handle, option.name, option.value)
                if option.ifAvailable, status == MPV_ERROR_OPTION_NOT_FOUND.rawValue { continue }
                try Self.check(status, option.name)
            }
            try Self.check(mpv_initialize(handle), "mpv_initialize")
            try Self.checkTLS(handle, configuration.tls)
            for property in configuration.observedProperties {
                try Self.check(mpv_observe_property(handle, 0, property.name, property.format.raw), "observe \(property.name)")
            }
        } catch {
            mpv_terminate_destroy(handle)
            throw error
        }
        sessions += 1
        // libmpv keeps the context without retaining it: it is released after mpv_terminate_destroy (`end`).
        let wakeup = Unmanaged.passRetained(WakeupTarget(core: self, generation: sessions))
        session = Session(handle: handle, generation: sessions, wakeup: wakeup, layer: layer, onEvent: onEvent)
        mpv_set_wakeup_callback(handle, { context in
            guard let context else { return }
            Unmanaged<WakeupTarget>.fromOpaque(context).takeUnretainedValue().wake()
        }, wakeup.toOpaque())
    }

    /// Ends the handle, then completes the requests in flight with `MPV_ERROR_UNINITIALIZED`, each to its own
    /// completion, in the order they were made. No event follows, and a completion may start the core again: the old
    /// requests after it still complete, with the cancellation. Nothing happens when it isn't running.
    public func destroy() {
        end(lastEvent: nil)
    }

    /// Ends the handle, hands the start `lastEvent`, then completes the requests in flight. Any of those callbacks may
    /// start the core again: the old requests still complete, each once and with the cancellation, and no event of
    /// the old start follows.
    private func end(lastEvent: MpvEvent?) {
        onQueue()
        guard let session else { return }
        self.session = nil
        let unanswered = pending
        pending = [:]
        Self.end(session, cancelling: unanswered, redact: redact) {
            if let lastEvent { session.onEvent(lastEvent) }
        }
    }

    private static func end(
        _ session: Session,
        cancelling requests: [UInt64: Request],
        redact: (String) -> String,
        ended: () -> Void = {}
    ) {
        // After this returns no wakeup callback is running or can start (libmpv takes the same lock).
        mpv_set_wakeup_callback(session.handle, nil, nil)
        mpv_terminate_destroy(session.handle)
        session.wakeup.release()
        ended()
        for id in requests.keys.sorted() {
            let request = requests[id]!
            // Nobody hears of a failure without a completion: the handle that would report it is gone.
            _ = request.answer(.failure(notRunning(request, "the core ended before mpv answered", redact: redact)))
        }
    }

    /// Changes the least severe log level the core reports, which `MpvConfiguration.logLevel` set at the start.
    public func setLogLevel(_ level: String) throws {
        onQueue()
        guard let session else {
            throw redacted(MpvError(code: MPV_ERROR_UNINITIALIZED.rawValue, description: "request_log_messages failed: the core is not running"))
        }
        do {
            try Self.check(mpv_request_log_messages(session.handle, level), "request_log_messages")
        } catch let error as MpvError {
            throw redacted(error)
        }
    }

    // MARK: Requests

    // Every request goes to libmpv's async API, which copies its arguments before returning. Its completion runs on
    // `queue` once, with mpv's answer: at once when libmpv refuses the request or the core isn't running, else when its
    // reply comes or the core ends. A request without a completion reports mpv's refusal as `MpvEvent.requestFailed`.

    /// Runs mpv's command `args` (`mpv_command_async`).
    public func command(_ args: [String], completion: ((MpvError?) -> Void)? = nil) {
        send(.reply(args.first ?? "command", completion)) { handle, id in Self.commandAsync(handle, id, args) }
    }

    /// Runs mpv's `loadfile` with `arguments` (its URL, then the flags, index and options it takes), and answers with
    /// the id of the playlist entry it made (`playlist_entry_id`): the id the file's `MpvEvent.startFile` and
    /// `MpvEndFile.playlistEntryId` carry, and those of later entries of a playlist it opens are above it. mpv answers
    /// before the file starts, so the completion runs before that file's `.startFile`. A failure names the command,
    /// never the URL.
    public func loadfile(_ arguments: [String], completion: @escaping (Result<Int64, MpvError>) -> Void) {
        send(.load(completion)) { handle, id in Self.commandAsync(handle, id, ["loadfile"] + arguments) }
    }

    private static func commandAsync(_ handle: OpaquePointer, _ id: UInt64, _ args: [String]) -> CInt {
        let cStrings = args.map { strdup($0) }
        defer { cStrings.forEach { free($0) } }
        var argv: [UnsafePointer<CChar>?] = cStrings.map { UnsafePointer($0) }
        argv.append(nil)
        return mpv_command_async(handle, id, &argv)
    }

    /// Sets the property `name` to `value` (`mpv_set_property_async`, as a string). A failure names the property
    /// without its value: HTTP headers and URLs carry credentials.
    public func setProperty(_ name: String, _ value: String, completion: ((MpvError?) -> Void)? = nil) {
        send(.reply("set \(name)", completion)) { handle, id in
            value.withCString { valuePointer in
                var data: UnsafePointer<CChar>? = valuePointer
                return mpv_set_property_async(handle, id, name, MPV_FORMAT_STRING, &data)
            }
        }
    }

    /// Sets the property `name` to `value` (`mpv_set_property_async`, as a double). A failure names the property
    /// without its value.
    public func setProperty(_ name: String, _ value: Double, completion: ((MpvError?) -> Void)? = nil) {
        send(.reply("set \(name)", completion)) { handle, id in
            var data = value
            return mpv_set_property_async(handle, id, name, MPV_FORMAT_DOUBLE, &data)
        }
    }

    /// Reads the property `name` in `format` (`mpv_get_property_async`): its value, or why mpv has none (the property
    /// is unavailable).
    public func getProperty(_ name: String, format: MpvFormat, completion: @escaping (Result<MpvValue, MpvError>) -> Void) {
        send(.read("get \(name)", completion)) { handle, id in
            mpv_get_property_async(handle, id, name, format.raw)
        }
    }

    /// Registers `request` and hands it to libmpv with `call` (the handle, the request's id).
    private func send(_ request: Request, _ call: (OpaquePointer, UInt64) -> CInt) {
        onQueue()
        guard let session else {
            _ = request.answer(.failure(Self.notRunning(request, "the core is not running", redact: redact)))
            return
        }
        let id = nextRequestId
        nextRequestId += 1
        pending[id] = request
        let status = call(session.handle, id)
        if status < 0 { complete(id, status, value: nil) }
    }

    private func complete(_ id: UInt64, _ status: CInt, value: MpvValue?) {
        guard let request = pending.removeValue(forKey: id) else { return }
        let result: Result<MpvValue, MpvError> = status < 0
            ? .failure(redacted(MpvError(code: status, description: "\(request.description) failed: \(MpvError.message(status))")))
            : .success(value ?? .unavailable)
        if let unheard = request.answer(result) { session?.onEvent(.requestFailed(unheard)) }
    }

    // MARK: Events

    /// Hands over every event libmpv has queued for the start `generation`, then `drained`. A callback that ends the
    /// core (or starts it again) ends the batch: nothing more of it is handed over.
    fileprivate func drain(_ generation: UInt64) {
        onQueue()
        while let session, session.generation == generation,
              let event = mpv_wait_event(session.handle, 0), event.pointee.event_id != MPV_EVENT_NONE {
            dispatch(event.pointee, to: session)
        }
        guard let session, session.generation == generation else { return }
        session.onEvent(.drained)
    }

    /// Copies what `event` carries out of libmpv's memory, which the next `mpv_wait_event` or the end reuses, before any
    /// callback runs.
    private func dispatch(_ event: mpv_event, to session: Session) {
        switch event.event_id {
        case MPV_EVENT_PROPERTY_CHANGE:
            guard let data = event.data else { return }
            let property = data.assumingMemoryBound(to: mpv_event_property.self).pointee
            session.onEvent(.propertyChanged(name: String(cString: property.name), value: MpvValue(property)))
        case MPV_EVENT_COMMAND_REPLY:
            let entry = event.data.flatMap { Self.playlistEntryId($0.assumingMemoryBound(to: mpv_event_command.self).pointee.result) }
            complete(event.reply_userdata, event.error, value: entry.map { .int64($0) })
        case MPV_EVENT_SET_PROPERTY_REPLY:
            complete(event.reply_userdata, event.error, value: nil)
        case MPV_EVENT_GET_PROPERTY_REPLY:
            let value = event.data.map { MpvValue($0.assumingMemoryBound(to: mpv_event_property.self).pointee) }
            complete(event.reply_userdata, event.error, value: value)
        case MPV_EVENT_START_FILE:
            guard let data = event.data else { return }
            session.onEvent(.startFile(playlistEntryId: data.assumingMemoryBound(to: mpv_event_start_file.self).pointee.playlist_entry_id))
        case MPV_EVENT_FILE_LOADED:
            session.onEvent(.fileLoaded)
        case MPV_EVENT_PLAYBACK_RESTART:
            session.onEvent(.playbackRestart)
        case MPV_EVENT_END_FILE:
            guard let data = event.data else { return }
            session.onEvent(.endFile(MpvEndFile(data.assumingMemoryBound(to: mpv_event_end_file.self).pointee)))
        case MPV_EVENT_LOG_MESSAGE:
            guard let data = event.data else { return }
            let message = data.assumingMemoryBound(to: mpv_event_log_message.self).pointee
            session.onEvent(.logMessage(MpvLogMessage(message, redact: redact)))
        case MPV_EVENT_SHUTDOWN:
            // mpv asks its clients to destroy their handle now.
            end(lastEvent: .shutdown)
        default:
            break
        }
    }

    /// `playlist_entry_id` of a command's result (`loadfile`'s map); nil for any other result.
    private static func playlistEntryId(_ result: mpv_node) -> Int64? {
        guard result.format == MPV_FORMAT_NODE_MAP, let list = result.u.list?.pointee else { return nil }
        for index in 0..<Int(list.num) {
            guard let key = list.keys?[index], String(cString: key) == "playlist_entry_id" else { continue }
            let value = list.values[index]
            return value.format == MPV_FORMAT_INT64 ? value.u.int64 : nil
        }
        return nil
    }

    // MARK: Checks

    private static func check(_ status: CInt, _ what: String) throws {
        guard status < 0 else { return }
        throw MpvError(code: status, description: "\(what): \(MpvError.message(status))")
    }

    private func redacted(_ error: MpvError) -> MpvError {
        MpvError(code: error.code, description: redact(error.description))
    }

    private static func notRunning(_ request: Request, _ reason: String, redact: (String) -> String) -> MpvError {
        MpvError(code: MPV_ERROR_UNINITIALIZED.rawValue, description: redact("\(request.description) failed: \(reason)"))
    }

    /// `mpv_create` fails in a numeric locale other than C (and prints so to stderr).
    private static func createFailure() -> MpvError {
        let numeric = setlocale(LC_NUMERIC, nil).map { String(cString: $0) } ?? "unknown"
        return MpvError(
            code: MPV_ERROR_GENERIC.rawValue,
            description: "mpv_create failed (LC_NUMERIC is \"\(numeric)\"; libmpv runs only in \"C\")"
        )
    }

    /// The roots file `start` refuses before libmpv reads it: unreadable, without a PEM certificate, or with one that
    /// doesn't parse (OpenSSL refuses the whole file then, and every HTTPS stream fails as it connects).
    private static func checkRoots(_ caFile: String) throws {
        func refuse(_ reason: String) -> MpvError {
            MpvError(code: MPV_ERROR_OPTION_ERROR.rawValue, description: "tls-ca-file \(caFile): \(reason)")
        }
        guard let data = FileManager.default.contents(atPath: caFile) else { throw refuse("can't be read") }
        let blocks = String(decoding: data, as: UTF8.self).components(separatedBy: "-----BEGIN CERTIFICATE-----").dropFirst()
        guard !blocks.isEmpty else { throw refuse("holds no PEM certificate") }
        for (index, block) in blocks.enumerated() {
            guard let end = block.range(of: "-----END CERTIFICATE-----"),
                  let der = Data(base64Encoded: String(block[..<end.lowerBound]), options: .ignoreUnknownCharacters),
                  SecCertificateCreateWithData(nil, der as CFData) != nil
            else { throw refuse("certificate \(index + 1) of \(blocks.count) doesn't parse") }
        }
    }

    /// The TLS options as mpv took them, against `tls`: an option in the configuration or its config file may have
    /// changed them since.
    private static func checkTLS(_ handle: OpaquePointer, _ tls: MpvTLS) throws {
        var verify: Int32 = 0
        try check(mpv_get_property(handle, "tls-verify", MPV_FORMAT_FLAG, &verify), "tls-verify")
        var caFilePointer: UnsafeMutablePointer<CChar>?
        try check(mpv_get_property(handle, "tls-ca-file", MPV_FORMAT_STRING, &caFilePointer), "tls-ca-file")
        let caFile = caFilePointer.map { String(cString: $0) } ?? ""
        mpv_free(caFilePointer)
        let expected: (verify: Bool, caFile: String) = switch tls {
        case let .verify(caFile): (true, caFile)
        case .insecure: (false, "")
        }
        guard (verify != 0) == expected.verify, caFile == expected.caFile else {
            throw MpvError(
                code: MPV_ERROR_OPTION_ERROR.rawValue,
                description: "tls-verify=\(verify != 0 ? "yes" : "no") tls-ca-file=\(caFile) once initialized, "
                    + "not as MpvConfiguration.tls sets them: an option or the config file changed them"
            )
        }
    }

    private func onQueue() {
        dispatchPrecondition(condition: .onQueue(queue))
    }
}

/// The wakeup callback's context: libmpv calls it on its own threads, and it only schedules a drain of its start's
/// events on the core's queue. Weak, so a late callback never keeps a dropped core alive.
private final class WakeupTarget: Sendable {
    weak let core: MpvCore?
    let generation: UInt64

    init(core: MpvCore, generation: UInt64) {
        self.core = core
        self.generation = generation
    }

    func wake() {
        guard let core else { return }
        core.queue.async { [weak core, generation] in core?.drain(generation) }
    }
}
