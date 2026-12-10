package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.AudioPlayer
import dev.edde746.mpv.engine.EngineLogger
import dev.edde746.mpv.engine.MpvAudioCore
import dev.edde746.mpv.engine.MpvAudioCoreListener
import dev.edde746.mpv.engine.MpvAudioPlayer
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.internal.ffi.MpvFfi
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_end_file
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_log_message
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_property
import dev.edde746.mpv.engine.jvm.os.utf8
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue

/**
 * A music player on Windows and Linux ([AudioPlayer]): a dedicated audio-only mpv (its own handle, no window, never a
 * video engine's) on mpv's default audio output. Of [options] it takes [MpvEngineOptions.extraOptions] (last: a test
 * run's `mute=yes`), [MpvEngineOptions.tlsCaFile] (the system's roots by default, as the video engine),
 * [MpvEngineOptions.logLevel] and [MpvEngineOptions.log]. Fails unless the JVM lets the library call native code
 * (`--enable-native-access`).
 */
public fun desktopAudioPlayer(options: MpvEngineOptions = MpvEngineOptions.DEFAULT): AudioPlayer {
    MpvNatives.requireNativeAccess()
    return MpvAudioPlayer(DesktopMpvAudioCore(options), platformOptions = options.extraOptions, log = options.log)
}

/**
 * [MpvAudioCore] over the FFM bindings ([MpvCore]). One `mpv-audio` thread owns the handle: it runs the queued
 * requests in order, then waits for mpv's events (woken by `mpv_wakeup`), and answers and reports from there. A request
 * after [destroy] is answered that the core is gone. [destroy] ends the thread and terminates the handle on a throwaway
 * thread, since that can block on network teardown.
 */
internal class DesktopMpvAudioCore(private val options: MpvEngineOptions) : MpvAudioCore {
    private val requests = LinkedBlockingQueue<Request>()
    private val coreLock = Any()
    private val log = options.log

    // Thread-confined, but [core] is also read under [coreLock] to wake the thread.
    private var core: MpvCore? = null
    private var listener: MpvAudioCoreListener? = null
    private var observed: List<String> = emptyList()
    @Volatile private var stopped = false

    private val thread = Thread(::run, "mpv-audio").apply { isDaemon = true; start() }

    override fun start(options: Map<String, String>, observed: List<String>, listener: MpvAudioCoreListener): String? {
        val result = CompletableFuture<String?>()
        post({ result.complete(GONE) }) {
            result.complete(
                try {
                    // The roots mpv's TLS trusts (COMMON_MPV_OPTIONS' tls-verify); the options may override them.
                    val roots = (this.options.tlsCaFile ?: SystemRoots.pemFile).toString()
                    val c = MpvCore.create(mapOf("tls-ca-file" to roots) + options) { c ->
                        for ((i, name) in observed.withIndex()) c.observe(i.toLong(), name, MpvFfi.MPV_FORMAT_STRING())
                        c.requestLogMessages(this.options.logLevel)
                    }
                    this.observed = observed
                    this.listener = listener
                    synchronized(coreLock) { core = c }
                    null
                } catch (t: Throwable) {
                    log.e(TAG, t) { "mpv audio core failed to start" }
                    log.redact(t.message ?: t.toString())
                },
            )
        }
        return result.get()
    }

    override fun command(args: List<String>, done: (String?) -> Unit): Unit =
        request(done) { reason(it.command(*args.toTypedArray())) }

    override fun setProperty(name: String, value: String, done: (String?) -> Unit): Unit =
        request(done) { reason(it.setString(name, value)) }

    override fun getProperty(name: String, done: (String?, String?) -> Unit) {
        post({ done(null, GONE) }) {
            val c = core ?: return@post done(null, GONE)
            done(c.getString(name), null)
        }
    }

    override fun setLogLevel(level: String) {
        post({}) { core?.requestLogMessages(level) }
    }

    override fun destroy() {
        post({}) {
            stopped = true
            listener = null
            val c = core ?: return@post
            synchronized(coreLock) { core = null }
            Thread({ c.terminateDestroy() }, "mpv-audio-terminate").apply { isDaemon = true; start() }
        }
    }

    private fun request(done: (String?) -> Unit, block: (MpvCore) -> String?) {
        post({ done(GONE) }) {
            val c = core ?: return@post done(GONE)
            done(block(c))
        }
    }

    private fun reason(rc: Int): String? = if (rc < 0) MpvCore.errorString(rc) else null

    /** A queued [block], and what answers its caller instead when the thread ends before running it. */
    private class Request(val rejected: () -> Unit, val block: () -> Unit)

    private fun post(rejected: () -> Unit, block: () -> Unit) {
        if (stopped) return rejected()
        val request = Request(rejected, block)
        requests.add(request)
        // The thread may have ended between the check and the add: then it is this call's to reject, unless the
        // thread's last drain took it.
        if (stopped && requests.remove(request)) return rejected()
        synchronized(coreLock) { core?.wakeup() }
    }

    private fun run() {
        while (!stopped) {
            val c = core
            if (c == null) {
                guarded(requests.take().block)
                continue
            }
            while (!stopped) guarded((requests.poll() ?: break).block)
            if (stopped || core == null) continue
            guarded { handle(c.waitEvent(-1.0)) }
        }
        // What came after the destroy finds the core gone.
        while (true) guarded((requests.poll() ?: break).rejected)
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            log.e(TAG, t) { "mpv audio core: a request or report failed" }
        }
    }

    private fun handle(event: MemorySegment) {
        when (mpv_event.event_id(event)) {
            MpvFfi.MPV_EVENT_PROPERTY_CHANGE() -> {
                val listener = listener ?: return
                val name = observed.getOrNull(mpv_event.reply_userdata(event).toInt()) ?: return
                val property = mpv_event.data(event)
                val data = mpv_event_property.data(property)
                val value = if (mpv_event_property.format(property) == MpvFfi.MPV_FORMAT_STRING() && data.address() != 0L) {
                    data.get(ValueLayout.ADDRESS, 0).utf8()
                } else {
                    null
                }
                listener.onProperty(name, value)
            }
            MpvFfi.MPV_EVENT_FILE_LOADED() -> listener?.onFileLoaded()
            MpvFfi.MPV_EVENT_END_FILE() -> {
                val end = mpv_event.data(event)
                val failed = mpv_event_end_file.reason(end) == MpvFfi.MPV_END_FILE_REASON_ERROR()
                listener?.onEndFile(if (failed) MpvCore.errorString(mpv_event_end_file.error(end)) else null)
            }
            MpvFfi.MPV_EVENT_LOG_MESSAGE() -> {
                val m = mpv_event.data(event)
                val level = when (mpv_event_log_message.log_level(m)) {
                    in 0..20 -> EngineLogger.Level.ERROR
                    in 21..30 -> EngineLogger.Level.WARN
                    in 31..40 -> EngineLogger.Level.INFO
                    else -> EngineLogger.Level.DEBUG
                }
                val prefix = mpv_event_log_message.prefix(m).utf8().orEmpty()
                log.log(level, "mpv", null) { "[$prefix] ${mpv_event_log_message.text(m).utf8().orEmpty().trimEnd()}" }
            }
        }
    }

    private companion object {
        const val TAG = "MpvAudioCore"
        const val GONE = "the audio core is gone"
    }
}
