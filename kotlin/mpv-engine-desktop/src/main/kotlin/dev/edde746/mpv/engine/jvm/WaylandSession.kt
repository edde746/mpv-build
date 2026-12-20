package dev.edde746.mpv.engine.jvm

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.Wl
import java.lang.foreign.MemorySegment

/** Whether the Wayland compositor can show HDR video ([compositorDescribesHdr]). */
public object WaylandSession {
    private val log = EngineLog()
    private val isLinux = System.getProperty("os.name").startsWith("Linux")

    /**
     * The compositor can show an HDR video plane: its colour manager (color-management-v1) takes parametric
     * descriptions, the perceptual intent, BT.2020 primaries and the PQ curve. Whether the output is in HDR mode is a
     * playback's own question (the plane asks the compositor for its output's description). Asked once, on a connection
     * of its own, so it needs no window; false off Linux and without a Wayland compositor.
     */
    public val compositorDescribesHdr: Boolean by lazy {
        if (!isLinux) return@lazy false
        val display = Wl.connect()
        if (display.address() == 0L) return@lazy false
        var queue = MemorySegment.NULL
        var wrapper = MemorySegment.NULL
        try {
            queue = Wl.createQueue(display)
            wrapper = Wl.wrapper(display, queue)
            var manager = MemorySegment.NULL
            val seen = mutableSetOf<String>()
            val registry = Wl.globals(wrapper, log) { global ->
                if (global.iface == "wp_color_manager_v1" && manager.address() == 0L) {
                    manager = global.bind(Protocols["wp_color_manager_v1"], 1)
                    // supported_intent 0 perceptual, supported_feature 1 parametric, tf_named 11 PQ, primaries_named 6 BT.2020.
                    Wl.listen(manager, log) { event, values -> seen += "$event:${values.uint(0)}" }
                }
            }
            Wl.roundtrip(display, queue)
            Wl.roundtrip(display, queue)
            Wl.forget(registry)
            if (manager.address() != 0L) Wl.destroy(manager, 0)
            seen.containsAll(listOf("0:0", "1:1", "2:11", "3:6"))
        } finally {
            if (wrapper.address() != 0L) Wl.destroyWrapper(wrapper)
            if (queue.address() != 0L) Wl.destroyQueue(queue)
            Wl.disconnect(display)
        }
    }
}
