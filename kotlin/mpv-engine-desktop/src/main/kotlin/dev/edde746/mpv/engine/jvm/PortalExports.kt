package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.os.Posix
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.QueueWait
import dev.edde746.mpv.engine.jvm.os.Wl
import java.awt.EventQueue
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.lang.foreign.MemorySegment
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Windows' xdg-foreign exports for portal dialogs ([WaylandSession.portalParent]), tied to each window's native
 * lifetime. AWT makes and destroys a window's `wl_surface` on its event thread (show, hide, dispose), so a window's
 * surface is looked up and exported there, while the window still has it. Its export ends ([end]) as the window hides
 * or goes: a [WaylandWindow] ends it before its surface goes, any other window once AWT reports it hidden, when only
 * the export object is touched, never the surface.
 *
 * One deadline, [handleTimeoutMs] after the call, bounds all of it: the compositor's first answer, the event thread
 * taking the request (a request it reaches past the deadline exports nothing) and the handle. Nothing waits on a lock
 * or the event thread longer than that.
 *
 * Generic over the window ([W]) so its threading runs without a display ([Native]).
 */
internal class PortalExports<W : Any>(private val native: Native<W>, private val handleTimeoutMs: Long) {
    /** What the compositor connection does for [PortalExports]. Deadlines are [System.nanoTime] values. */
    interface Native<W> {
        /** Whether the compositor exports toplevels; the first call may wait for it, until [deadline]. Any thread. */
        fun available(deadline: Long): Boolean

        /** On the event thread: [window]'s `wl_surface` while it has one (displayable and showing), else null. */
        fun surface(window: W): MemorySegment?

        /** On the event thread: exports [surface]; [onHandle] gets the handle once [dispatch] reads it. */
        fun export(surface: MemorySegment, onHandle: (String) -> Unit): MemorySegment

        /** Ends [export], waking a [dispatch] in progress. Any thread. */
        fun destroy(export: MemorySegment)

        /** Reads and dispatches the exports' events, until [deadline] at most. Any thread. */
        fun dispatch(deadline: Long)

        /** On the event thread: calls [gone] once [window] hides or loses its peer. */
        fun watch(window: W, gone: () -> Unit)
    }

    /** One export: its handle once the compositor sent it, and whether it ended, read and changed together. */
    private class Entry {
        lateinit var proxy: MemorySegment
        private var handle: String? = null
        private var ended = false

        @Synchronized fun handled(handle: String) {
            if (!ended) this.handle = handle
        }

        @Synchronized fun end() {
            ended = true
        }

        /** `wayland:<handle>` while the export lasts and has its handle. */
        @Synchronized fun parent(): String? = if (ended) null else handle?.let { "wayland:$it" }

        @Synchronized fun ended(): Boolean = ended
    }

    /** Each window's export; guarded by itself, held across no wait. */
    private val entries = WeakHashMap<W, Entry>()

    /** `wayland:<handle>` for [window], or null (no surface, no exporter, or none within [handleTimeoutMs]). Any thread. */
    fun parent(window: W): String? {
        val deadline = System.nanoTime() + handleTimeoutMs * 1_000_000
        if (!native.available(deadline)) return null
        val entry = onEventThread(deadline) { begin(window) } ?: return null
        while (true) {
            entry.parent()?.let { return it }
            if (entry.ended() || millisLeft(deadline) <= 0) return null
            native.dispatch(deadline)
        }
    }

    /** Ends [window]'s export, if it has one. Any thread. */
    fun end(window: W) {
        val entry = synchronized(entries) { entries.remove(window) } ?: return
        entry.end()
        native.destroy(entry.proxy)
    }

    /**
     * On the event thread, where the window's surface lives and dies. An export lasts while its window shows (it ends
     * as the window hides or goes, [end]), so an entry is its current surface's: never matched by surface address, which
     * a new surface may reuse.
     */
    private fun begin(window: W): Entry? {
        val surface = native.surface(window) ?: return null
        synchronized(entries) { entries[window] }?.let { return it }
        val entry = Entry()
        entry.proxy = native.export(surface, entry::handled)
        synchronized(entries) { entries[window] = entry }
        native.watch(window) { end(window) }
        return entry
    }

    /**
     * [block] on the event thread, its answer awaited until [deadline]; null past it. The event thread skips a request
     * it reaches once its caller gave up or its deadline passed.
     */
    private fun <T : Any> onEventThread(deadline: Long, block: () -> T?): T? {
        if (EventQueue.isDispatchThread()) return if (millisLeft(deadline) > 0) block() else null
        val state = AtomicInteger(PENDING)
        val done = CountDownLatch(1)
        var result: Result<T?>? = null
        EventQueue.invokeLater {
            if (millisLeft(deadline) <= 0 || !state.compareAndSet(PENDING, RUNNING)) return@invokeLater
            result = runCatching(block)
            done.countDown()
        }
        val left = millisLeft(deadline)
        if (left > 0 && done.await(left, TimeUnit.MILLISECONDS)) return result!!.getOrThrow()
        // Given up: a request the event thread hasn't begun never runs; one it began finishes there, and its export
        // stays the window's for the next call.
        state.compareAndSet(PENDING, ABANDONED)
        return null
    }

    private companion object {
        const val PENDING = 0
        const val RUNNING = 1
        const val ABANDONED = 2
    }
}

/** Milliseconds until [deadline], a [System.nanoTime] value; 0 or less once it passed. */
internal fun millisLeft(deadline: Long): Long = (deadline - System.nanoTime()) / 1_000_000

/**
 * [PortalExports]' compositor side: one connection-wide `zxdg_exporter_v2` on its own queue, found once (within a
 * bound), and every export's events on that queue. A [WaylandWindow] ends its export as it hides or loses its peer,
 * before its surface goes ([WaylandSession.endPortalExport]); WLToolkit gives any other window no hook before that, so
 * its export ends once AWT reports the window hidden or gone, which touches only the export object, never the surface.
 */
internal object WaylandPortalExports : PortalExports.Native<Window> {
    private val log = EngineLog()
    private val display by lazy { WaylandSession.display() }
    private val queue by lazy { Wl.createQueue(display) }
    private val wakeFd by lazy { Posix.eventFd() }
    private val wait by lazy { QueueWait(Wl.eventQueue(display, queue), wakeFd, "portal exports", log) }

    /** The exporter once found; null before, NULL where the compositor has none. */
    @Volatile private var exporter: MemorySegment? = null

    /** Held by the one thread reading the queue; taken with the taker's own deadline, never waited on past it. */
    private val reading = ReentrantLock()

    override fun available(deadline: Long): Boolean {
        exporter?.let { return it.address() != 0L }
        if (!reading.tryLock(maxOf(0, millisLeft(deadline)), TimeUnit.MILLISECONDS)) return false
        try {
            exporter?.let { return it.address() != 0L }
            return discover(deadline)
        } finally {
            reading.unlock()
        }
    }

    /** Lists the compositor's globals, waiting for its answer until [deadline]. Under [reading]. */
    private fun discover(deadline: Long): Boolean {
        val wrapper = Wl.wrapper(display, queue)
        var found = MemorySegment.NULL
        var answered = false
        try {
            val registry = Wl.globals(wrapper, log) { global ->
                if (global.iface == "zxdg_exporter_v2" && found.address() == 0L) found = global.bind(Protocols["zxdg_exporter_v2"], 1)
            }
            val sync = Wl.request(wrapper, 0, null, newInterface = Wl.coreInterface("wl_callback"), newVersion = 1)
            Wl.listen(sync, log) { _, _ -> answered = true }
            Wl.flush(display)
            while (!answered && !wait.lost) {
                val left = millisLeft(deadline)
                if (left <= 0) break
                wait.await(left.toInt())
            }
            Wl.forget(sync)
            Wl.forget(registry)
        } finally {
            Wl.destroyWrapper(wrapper)
        }
        if (!answered) {
            // Asked again next time: the compositor may just have been slow.
            if (found.address() != 0L) Wl.destroy(found, 0)
            log.w(TAG) { "the compositor didn't list its globals in time: this portal dialog opens unattached" }
            return false
        }
        if (found.address() == 0L) log.i(TAG) { "the compositor has no xdg-foreign exporter: portal dialogs open unattached" }
        exporter = found
        return found.address() != 0L
    }

    override fun surface(window: Window): MemorySegment? =
        if (window.isDisplayable && window.isShowing) WaylandSession.surface(window) else null

    override fun export(surface: MemorySegment, onHandle: (String) -> Unit): MemorySegment {
        val exported = Wl.request(checkNotNull(exporter), 1, null, surface, newInterface = Protocols["zxdg_exported_v2"])
        Wl.listen(exported, log) { event, args -> if (event == 0) args.string(0)?.let(onHandle) }
        Wl.flush(display)
        return exported
    }

    override fun destroy(export: MemorySegment) {
        Wl.destroy(export, 0)
        Wl.flush(display)
        Posix.signal(wakeFd)
    }

    override fun dispatch(deadline: Long) {
        val left = millisLeft(deadline)
        if (left <= 0 || !reading.tryLock(left, TimeUnit.MILLISECONDS)) return
        try {
            millisLeft(deadline).takeIf { it > 0 }?.let { wait.await(it.toInt()) }
        } finally {
            reading.unlock()
        }
    }

    override fun watch(window: Window, gone: () -> Unit) {
        // A WaylandWindow calls end itself, before its surface goes (hide, removeNotify).
        if (window is WaylandWindow) return
        val listener = object : HierarchyListener {
            override fun hierarchyChanged(e: HierarchyEvent) {
                if (e.changeFlags and (HierarchyEvent.SHOWING_CHANGED or HierarchyEvent.DISPLAYABILITY_CHANGED).toLong() == 0L) return
                if (window.isShowing) return
                window.removeHierarchyListener(this)
                gone()
            }
        }
        window.addHierarchyListener(listener)
    }

    private const val TAG = "WaylandSession"
}
