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
import java.lang.reflect.InvocationTargetException
import java.util.WeakHashMap

/**
 * Windows' xdg-foreign exports for portal dialogs ([WaylandSession.portalParent]), tied to each window's native
 * lifetime. AWT makes and destroys a window's `wl_surface` on its event thread (show, hide, dispose), so a window's
 * surface is looked up and exported there, while the window still has it. Its export ends ([end]) as the window hides
 * or goes: a [WaylandWindow] ends it before its surface goes, any other window once AWT reports it hidden, when only
 * the export object is touched, never the surface. The handle is awaited apart from the event thread's work, at most
 * [handleTimeoutMs], so a caller off the event thread never holds it waiting for the compositor, and one on it waits
 * no longer than that.
 *
 * Generic over the window ([W]) so its threading runs without a display ([Native]).
 */
internal class PortalExports<W : Any>(private val native: Native<W>, private val handleTimeoutMs: Long) {
    /** What the compositor connection does for [PortalExports]. */
    interface Native<W> {
        /** Whether the compositor exports toplevels; the first call may wait for it, at most [timeoutMs]. Any thread. */
        fun available(timeoutMs: Long): Boolean

        /** On the event thread: [window]'s `wl_surface` while it has one (displayable and showing), else null. */
        fun surface(window: W): MemorySegment?

        /** On the event thread: exports [surface]; [onHandle] gets the handle once [dispatch] reads it. */
        fun export(surface: MemorySegment, onHandle: (String) -> Unit): MemorySegment

        /** Ends [export], waking a [dispatch] in progress. Any thread. */
        fun destroy(export: MemorySegment)

        /** Reads and dispatches the exports' events, at most [timeoutMs]. Any thread. */
        fun dispatch(timeoutMs: Long)

        /** On the event thread: calls [gone] once [window] hides or loses its peer. */
        fun watch(window: W, gone: () -> Unit)
    }

    private class Entry {
        lateinit var proxy: MemorySegment
        @Volatile var handle: String? = null
        @Volatile var ended = false
    }

    /** Each window's export; guarded by itself, held across no wait. */
    private val entries = WeakHashMap<W, Entry>()

    /** `wayland:<handle>` for [window], or null (no surface, no exporter, or no handle within [handleTimeoutMs]). Any thread. */
    fun parent(window: W): String? {
        val deadline = System.nanoTime() + handleTimeoutMs * 1_000_000
        if (!native.available(handleTimeoutMs)) return null
        val entry = onEventThread { begin(window) } ?: return null
        while (true) {
            entry.handle?.let { return "wayland:$it" }
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (entry.ended || left <= 0) return null
            native.dispatch(left)
        }
    }

    /** Ends [window]'s export, if it has one. Any thread. */
    fun end(window: W) {
        val entry = synchronized(entries) { entries.remove(window) } ?: return
        entry.ended = true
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
        entry.proxy = native.export(surface) { entry.handle = it }
        synchronized(entries) { entries[window] = entry }
        native.watch(window) { end(window) }
        return entry
    }

    private fun <T> onEventThread(block: () -> T): T {
        if (EventQueue.isDispatchThread()) return block()
        var result: Result<T>? = null
        try {
            EventQueue.invokeAndWait { result = runCatching(block) }
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
        return result!!.getOrThrow()
    }
}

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

    @Synchronized
    override fun available(timeoutMs: Long): Boolean {
        exporter?.let { return it.address() != 0L }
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
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (!answered && !wait.lost) {
                val left = (deadline - System.nanoTime()) / 1_000_000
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
            log.w(TAG) { "the compositor didn't list its globals within $timeoutMs ms: this portal dialog opens unattached" }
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

    @Synchronized
    override fun dispatch(timeoutMs: Long) {
        wait.await(timeoutMs.toInt())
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
