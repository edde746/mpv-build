import Foundation
import Libmpv

/// A libmpv handle: its start with a configuration, its requests (commands, property writes and reads, all async),
/// its event loop and its end.
///
/// Threading: the engine is confined to `queue`, a serial queue. Every method is called on it, and every event and
/// completion runs on it. libmpv's wakeup callback, on libmpv's own threads, only schedules a drain of the event queue
/// there. Requests use libmpv's async API, never a call that waits for the player: vo_avfoundation `dispatch_sync`s
/// layer work to the main thread, so a thread blocked inside libmpv that the main thread waits for deadlocks the
/// player; nothing here blocks, and the main thread should never wait for `queue`.
///
/// `destroy()` is the only teardown: it runs `mpv_terminate_destroy` on `queue`, while the caller still holds the
/// layer it gave as `wid`. Letting go of a started engine without it leaks the handle.
public final class MpvEngine: @unchecked Sendable {
    public let queue: DispatchQueue

    /// Receives the events, on `queue`. Set it before `start`.
    public var onEvent: ((MpvEvent) -> Void)?

    private var handle: OpaquePointer?
    private var wakeupTarget: Unmanaged<WakeupTarget>?
    private var nextRequestId: UInt64 = 1
    private var pending: [UInt64: Request] = [:]

    private enum Request {
        /// A command or a property write: its failure's description, and who hears of its reply.
        case reply(String, ((MpvError?) -> Void)?)
        /// A property read.
        case read(String, (Result<MpvValue, MpvError>) -> Void)
    }

    /// `queue`: the serial queue the engine is confined to.
    public init(queue: DispatchQueue = DispatchQueue(label: "mpv-engine", qos: .userInitiated)) {
        self.queue = queue
    }

    /// The handle is up: `start` succeeded and `destroy` hasn't run.
    public var isRunning: Bool { handle != nil }

    // MARK: Lifecycle

    /// Creates the handle, sets `configuration`'s options, initializes it and observes its properties. Every step is
    /// required: the first libmpv call that fails ends the handle, as a failed `mpv_initialize` does, and is thrown.
    public func start(_ configuration: MpvConfiguration) throws {
        assertOnQueue()
        precondition(handle == nil, "MpvEngine.start: the handle is already up")
        // libmpv requires the C numeric locale (client.h). Apple processes start in "C", but nothing guarantees
        // that nobody called setlocale(LC_ALL, "") since.
        setlocale(LC_NUMERIC, "C")
        guard let handle = mpv_create() else {
            throw MpvError(code: MPV_ERROR_NOMEM.rawValue, description: "mpv_create failed")
        }
        do {
            try Self.check(mpv_request_log_messages(handle, configuration.logLevel), "request_log_messages")
            if var wid = configuration.wid {
                try Self.check(mpv_set_option(handle, "wid", MPV_FORMAT_INT64, &wid), "wid")
            }
            for option in configuration.startupOptions {
                let status = mpv_set_option_string(handle, option.name, option.value)
                if option.ifAvailable, status == MPV_ERROR_OPTION_NOT_FOUND.rawValue { continue }
                try Self.check(status, option.name)
            }
            try Self.check(mpv_initialize(handle), "mpv_initialize")
            for property in configuration.observedProperties {
                try Self.check(mpv_observe_property(handle, 0, property.name, property.format.raw), "observe \(property.name)")
            }
        } catch {
            mpv_terminate_destroy(handle)
            throw error
        }
        // libmpv keeps this pointer without retaining it; the target is released after mpv_terminate_destroy.
        let target = Unmanaged.passRetained(WakeupTarget(engine: self))
        mpv_set_wakeup_callback(handle, { context in
            guard let context else { return }
            Unmanaged<WakeupTarget>.fromOpaque(context).takeUnretainedValue().engine?.scheduleDrain()
        }, target.toOpaque())
        self.handle = handle
        wakeupTarget = target
    }

    /// Ends the handle. The requests in flight are dropped: their completions never run.
    public func destroy() {
        assertOnQueue()
        guard let handle else { return }
        self.handle = nil
        // After this returns no wakeup callback is running or can start (libmpv takes the same lock).
        mpv_set_wakeup_callback(handle, nil, nil)
        mpv_terminate_destroy(handle)
        wakeupTarget?.release()
        wakeupTarget = nil
        pending.removeAll()
    }

    // MARK: Requests

    // Every request goes to libmpv's async API, which copies its arguments before returning. Its completion runs on
    // `queue` with mpv's answer: at once when libmpv refuses the request, else when its reply comes. A request without
    // a completion reports a failure as `MpvEvent.requestFailed`. Without a handle (before `start`, after `destroy`) a
    // request is dropped, and its completion never runs.

    /// Runs mpv's command `args` (`mpv_command_async`).
    public func command(_ args: [String], completion: ((MpvError?) -> Void)? = nil) {
        assertOnQueue()
        guard let handle else { return }
        let id = register(.reply(args.first ?? "command", completion))
        let cStrings = args.map { strdup($0) }
        defer { cStrings.forEach { free($0) } }
        var argv: [UnsafePointer<CChar>?] = cStrings.map { UnsafePointer($0) }
        argv.append(nil)
        completeIfRejected(id, mpv_command_async(handle, id, &argv))
    }

    /// Sets the property `name` to `value` (`mpv_set_property_async`, as a string). `secret`: a failure names the
    /// property without its value (HTTP headers can carry credentials).
    public func setProperty(_ name: String, _ value: String, secret: Bool = false, completion: ((MpvError?) -> Void)? = nil) {
        assertOnQueue()
        guard let handle else { return }
        let id = register(.reply(secret ? "set \(name)" : "set \(name)=\(value)", completion))
        let status = value.withCString { valuePointer in
            var data: UnsafePointer<CChar>? = valuePointer
            return mpv_set_property_async(handle, id, name, MPV_FORMAT_STRING, &data)
        }
        completeIfRejected(id, status)
    }

    /// Sets the property `name` to `value` (`mpv_set_property_async`, as a double).
    public func setProperty(_ name: String, _ value: Double, completion: ((MpvError?) -> Void)? = nil) {
        assertOnQueue()
        guard let handle else { return }
        let id = register(.reply("set \(name)=\(value)", completion))
        var data = value
        completeIfRejected(id, mpv_set_property_async(handle, id, name, MPV_FORMAT_DOUBLE, &data))
    }

    /// Reads the property `name` in `format` (`mpv_get_property_async`): its value, or why mpv has none (the property
    /// is unavailable).
    public func getProperty(_ name: String, format: MpvFormat, completion: @escaping (Result<MpvValue, MpvError>) -> Void) {
        assertOnQueue()
        guard let handle else { return }
        let id = register(.read("get \(name)", completion))
        completeIfRejected(id, mpv_get_property_async(handle, id, name, format.raw))
    }

    private func register(_ request: Request) -> UInt64 {
        let id = nextRequestId
        nextRequestId += 1
        pending[id] = request
        return id
    }

    private func completeIfRejected(_ id: UInt64, _ status: CInt) {
        guard status < 0 else { return }
        complete(id, status, value: nil)
    }

    private func complete(_ id: UInt64, _ status: CInt, value: MpvValue?) {
        guard let request = pending.removeValue(forKey: id) else { return }
        switch request {
        case let .reply(description, completion):
            let error = status < 0 ? Self.requestError(description, status) : nil
            if let completion {
                completion(error)
            } else if let error {
                onEvent?(.requestFailed(error))
            }
        case let .read(description, completion):
            if status < 0 {
                completion(.failure(Self.requestError(description, status)))
            } else {
                completion(.success(value ?? MpvValue()))
            }
        }
    }

    // MARK: Events

    fileprivate func scheduleDrain() {
        queue.async { [weak self] in self?.drainEvents() }
    }

    /// Hands over every event libmpv has queued, then `drained`.
    private func drainEvents() {
        while let handle, let event = mpv_wait_event(handle, 0), event.pointee.event_id != MPV_EVENT_NONE {
            dispatch(event.pointee)
        }
        onEvent?(.drained)
    }

    private func dispatch(_ event: mpv_event) {
        switch event.event_id {
        case MPV_EVENT_PROPERTY_CHANGE:
            guard let data = event.data else { return }
            let property = data.assumingMemoryBound(to: mpv_event_property.self).pointee
            onEvent?(.propertyChanged(name: String(cString: property.name), value: MpvValue(property)))
        case MPV_EVENT_COMMAND_REPLY, MPV_EVENT_SET_PROPERTY_REPLY:
            complete(event.reply_userdata, event.error, value: nil)
        case MPV_EVENT_GET_PROPERTY_REPLY:
            let value = event.data.map { MpvValue($0.assumingMemoryBound(to: mpv_event_property.self).pointee) }
            complete(event.reply_userdata, event.error, value: value)
        case MPV_EVENT_START_FILE:
            onEvent?(.startFile)
        case MPV_EVENT_FILE_LOADED:
            onEvent?(.fileLoaded)
        case MPV_EVENT_PLAYBACK_RESTART:
            onEvent?(.playbackRestart)
        case MPV_EVENT_END_FILE:
            guard let data = event.data else { return }
            onEvent?(.endFile(MpvEndFile(data.assumingMemoryBound(to: mpv_event_end_file.self).pointee)))
        case MPV_EVENT_LOG_MESSAGE:
            guard let data = event.data else { return }
            onEvent?(.logMessage(MpvLogMessage(data.assumingMemoryBound(to: mpv_event_log_message.self).pointee)))
        default:
            break
        }
    }

    // MARK: Errors

    private static func check(_ status: CInt, _ what: String) throws {
        guard status < 0 else { return }
        throw MpvError(code: status, description: "\(what): \(MpvError.message(status))")
    }

    private static func requestError(_ description: String, _ status: CInt) -> MpvError {
        MpvError(code: status, description: "\(description) failed: \(MpvError.message(status))")
    }

    private func assertOnQueue() {
        #if DEBUG
        dispatchPrecondition(condition: .onQueue(queue))
        #endif
    }
}

/// The wakeup callback's context: libmpv calls it on its own threads, and it only schedules a drain on the engine's
/// queue. Weak, so a late callback never keeps a released engine alive.
private final class WakeupTarget: @unchecked Sendable {
    weak var engine: MpvEngine?
    init(engine: MpvEngine) { self.engine = engine }
}
