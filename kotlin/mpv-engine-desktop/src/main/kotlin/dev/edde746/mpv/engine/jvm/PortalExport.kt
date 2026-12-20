package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.os.Posix
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.QueueWait
import dev.edde746.mpv.engine.jvm.os.Wl
import java.lang.foreign.MemorySegment

/**
 * A window's xdg-foreign export for portal dialogs ([WaylandSession.portalParent]): its `wl_surface` exported through
 * `zxdg_exporter_v2` on the window's own connection, on a queue of its own, so only [parent] reads its events. The
 * export starts once the compositor has listed its globals and lasts as long as the window: it goes with the window's
 * surface and connection, and is never used again after them.
 */
internal class PortalExport(private val display: MemorySegment, private val surface: MemorySegment) {
    private val queue = Wl.createQueue(display)
    private val wait = QueueWait(Wl.eventQueue(display, queue), Posix.eventFd(), "portal export", log)
    private var exporter = MemorySegment.NULL
    /** The compositor listed its globals: [exporter] is found by then, or absent for good. */
    private var listed = false
    private var handle: String? = null

    init {
        val wrapper = Wl.wrapper(display, queue)
        try {
            val registry = Wl.globals(wrapper, log) { global ->
                if (global.iface == "zxdg_exporter_v2" && exporter.address() == 0L) exporter = global.bind(Protocols["zxdg_exporter_v2"], 1)
            }
            val sync = Wl.request(wrapper, 0, null, newInterface = Wl.coreInterface("wl_callback"), newVersion = 1)
            Wl.listen(sync, log) { _, _ ->
                Wl.forget(sync)
                Wl.forget(registry)
                listed = true
                export()
            }
            Wl.flush(display)
        } finally {
            Wl.destroyWrapper(wrapper)
        }
    }

    /** Once the globals are listed (while [parent] dispatches the queue): the surface's export, if the compositor has one. */
    private fun export() {
        if (exporter.address() == 0L) {
            log.i(TAG) { "the compositor has no xdg-foreign exporter: portal dialogs open unattached" }
            return
        }
        val exported = Wl.request(exporter, 1, null, surface, newInterface = Protocols["zxdg_exported_v2"])
        Wl.listen(exported, log) { event, args -> if (event == 0) handle = args.string(0) }
        Wl.flush(display)
    }

    /**
     * `wayland:<handle>`, waiting for the compositor until [deadline] (a [System.nanoTime] value); null without an
     * exporter, past the deadline (a later call waits on) or once the connection is gone.
     */
    @Synchronized
    fun parent(deadline: Long): String? {
        while (true) {
            handle?.let { return "wayland:$it" }
            if ((listed && exporter.address() == 0L) || wait.lost) return null
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            wait.await(left.toInt())
        }
    }

    private companion object {
        const val TAG = "WaylandSession"
        val log = EngineLog()
    }
}
