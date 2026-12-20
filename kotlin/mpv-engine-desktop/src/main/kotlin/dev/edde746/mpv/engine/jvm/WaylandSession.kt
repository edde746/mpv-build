package dev.edde746.mpv.engine.jvm

import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.Wl
import java.lang.foreign.MemorySegment
import java.util.WeakHashMap

/**
 * What the Wayland compositor offers the app besides a playback: whether it can show HDR video
 * ([compositorDescribesHdr]) and a window's parent for portal dialogs ([portalParent]). Linux only; elsewhere every
 * answer is false or null.
 */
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
        val queue = Wl.createQueue(display)
        val wrapper = Wl.wrapper(display, queue)
        try {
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
            Wl.destroyWrapper(wrapper)
            Wl.destroyQueue(queue)
            Wl.disconnect(display)
        }
    }

    /**
     * [window]'s parent for an XDG desktop portal dialog (the `parent_window` of `FileChooser.OpenFile` and the like):
     * `wayland:<handle>`, the window's surface exported through xdg-foreign-unstable-v2, so the compositor shows the
     * portal's dialog attached to the window, modal to it. The window is exported at the first call and stays so while
     * it lasts. Null off Linux, once the window has closed, where the compositor has no `zxdg_exporter_v2`, and when it
     * hasn't answered within a second (a later call waits on). Any thread, while the window runs. Fits kmp-kit's
     * `FileDialogs(portalParent = …)`.
     */
    @OptIn(UnsafeNativeHandleApi::class)
    public fun portalParent(window: DirectCompositionWindowScope): String? {
        if (!isLinux) return null
        val export = synchronized(exports) {
            exports[window] ?: run {
                val display = window.nativeDisplayHandle
                val surface = window.nativeSurfaceHandle
                if (display == 0L || surface == 0L) return null
                PortalExport(MemorySegment.ofAddress(display), MemorySegment.ofAddress(surface)).also { exports[window] = it }
            }
        }
        if (window.nativeSurfaceHandle == 0L) return null
        return export.parent(System.nanoTime() + PORTAL_HANDLE_TIMEOUT_MS * 1_000_000)
    }

    /** Each window's export ([portalParent]); guarded by itself. */
    private val exports = WeakHashMap<DirectCompositionWindowScope, PortalExport>()

    /** How long [portalParent] waits for the compositor. */
    private const val PORTAL_HANDLE_TIMEOUT_MS = 1000L
}
