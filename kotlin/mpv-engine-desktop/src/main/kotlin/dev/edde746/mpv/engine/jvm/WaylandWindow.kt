// Skiko's Swing layer is experimental: the window's Compose drawing goes through it (WaylandRuntime checks it at start).
@file:OptIn(ExperimentalSkikoApi::class)

package dev.edde746.mpv.engine.jvm

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.awt.RenderSettings
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.WaylandRuntime
import dev.edde746.mpv.engine.jvm.os.Wl
import java.awt.AWTEvent
import java.awt.AlphaComposite
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Frame
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.AffineTransform
import java.lang.foreign.MemorySegment
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.RepaintManager
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.floor
import org.jetbrains.skiko.ExperimentalSkikoApi
import org.jetbrains.skiko.swing.SkiaSwingLayer

/**
 * The app's window in a Wayland session, which [MpvVideoSurface] shows video in there: a native Wayland toplevel
 * (JetBrains Runtime's WLToolkit, [WaylandSession.useNativeToolkit]) holding Compose in a [ComposePanel] ([compose],
 * [setContent]), since Skiko's own window surface needs X11. The window's buffer carries alpha, and its root paints the
 * background everywhere but where the video plane is, which it clears: the plane under the window shows there, under
 * Compose's transparent pixels. Swing's double buffer is off for the window, since its back buffer is opaque and would
 * cover the hole.
 *
 * Compose draws on the GPU where it can (Skia's OpenGL ES backend on a subsurface above the window's surface, its frames
 * paced by the compositor), and Swing's repaint manager hands Compose's repaints there, so Swing paints only the
 * background and the hole. Where it can't (no EGL, a compositor without viewporter, Mesa's software rasterizer, or
 * [composeOnGpu] false), Compose draws in software through Swing's graphics (Compose's `RenderSettings.SwingGraphics`);
 * Swing then paints as soon as anything is dirty, so while something animates Compose redraws as fast as the CPU
 * allows, which the compositor shows at most once per refresh.
 *
 * Make it after [WaylandSession.useNativeToolkit], in a Wayland session ([WaylandSession.active]); it refuses otherwise,
 * saying why. Its paths through the toolkit's internals are checked then ([WaylandSession.useNativeToolkit]).
 *
 * @param composeOnGpu false keeps Compose in software (a diagnosis of the GPU path).
 * @param log where the window's GPU drawing reports, redacted.
 */
@OptIn(ExperimentalComposeUiApi::class)
public class WaylandWindow(
    private val composeOnGpu: Boolean = true,
    private val log: EngineLog = EngineLog(),
) : JFrame() {
    init {
        check(WaylandSession.active) {
            "a WaylandWindow needs AWT on JetBrains Runtime's Wayland toolkit: call WaylandSession.useNativeToolkit() " +
                "before anything touches AWT, in a Wayland session"
        }
        WaylandRuntime.require()
    }

    /** The window's Compose content. */
    public val compose: ComposePanel = ComposePanel(renderSettings = RenderSettings.SwingGraphics())
    private val paints = CopyOnWriteArrayList<() -> Unit>()
    private val frameStats = LongArray(3) // count, total ns, longest ns; guarded by itself

    /** Compose's GPU drawing while it runs (UI thread). */
    private var gpu: GlComposeLayer? = null
    private var gpuTried = false
    /** The repaint manager [gpu] replaced, put back when it stops. */
    private var swingRepaints: RepaintManager? = null

    /** Where the video plane is, in the window's coordinates; null while it shows none. */
    @Volatile internal var videoHole: Rectangle? = null
        set(value) {
            if (field == value) return
            field = value
            // During Compose's frame (its layout places the plane): that frame lands with the window's commit.
            if (SwingUtilities.isEventDispatchThread()) gpu?.syncWithWindow()
            repaint()
        }

    private val root = object : JPanel(BorderLayout()) {
        override fun paintComponent(g: Graphics) {
            paints.forEach { it() }
            val g2 = g.create() as Graphics2D
            try {
                g2.color = this@WaylandWindow.background
                g2.fillRect(0, 0, width, height)
                videoHole?.let { hole ->
                    val at = SwingUtilities.convertPoint(this@WaylandWindow, hole.x, hole.y, this)
                    // In device pixels: Java2D has no loop clearing a scaled (parallelogram) fill on this surface.
                    val t = g2.transform
                    val x0 = floor(t.translateX + at.x * t.scaleX).toInt()
                    val y0 = floor(t.translateY + at.y * t.scaleY).toInt()
                    val x1 = ceil(t.translateX + (at.x + hole.width) * t.scaleX).toInt()
                    val y1 = ceil(t.translateY + (at.y + hole.height) * t.scaleY).toInt()
                    g2.transform = AffineTransform()
                    g2.composite = AlphaComposite.Clear
                    g2.fillRect(x0, y0, x1 - x0, y1 - y0)
                }
            } finally {
                g2.dispose()
            }
        }

        // Compose draws in here: on its GPU layer, or through Swing's graphics into the window's buffer.
        override fun paintChildren(g: Graphics) {
            val layer = gpu ?: startGpu()
            if (layer != null) {
                try {
                    layer.paint()
                } catch (t: Throwable) {
                    stopGpu(t)
                }
                return
            }
            val start = System.nanoTime()
            super.paintChildren(g)
            recordFrame(System.nanoTime() - start)
        }
    }

    init {
        RepaintManager.currentManager(this).isDoubleBufferingEnabled = false
        rootPane.isOpaque = false
        root.isOpaque = false
        compose.isOpaque = false
        root.add(compose, BorderLayout.CENTER)
        contentPane = root
    }

    /** Sets the window's Compose content ([ComposePanel.setContent]). */
    public fun setContent(content: @Composable () -> Unit): Unit = compose.setContent(content)

    /** Runs [hook] on the UI thread at each paint of the window, which is followed by the window's commit. */
    internal fun onPaint(hook: () -> Unit) {
        paints += hook
    }

    internal fun removeOnPaint(hook: () -> Unit) {
        paints -= hook
    }

    /**
     * A paint of the window soon (one pixel of its background), which its commit follows: what a subsurface in
     * synchronized mode waits for (the video plane's frames, and Compose's [GlComposeLayer] renders its frame in it).
     * Any thread.
     */
    internal fun requestCommit() = root.repaint(0, 0, 1, 1)

    /**
     * Physical pixels per unit of the window's `wl_surface` (its subsurfaces' positions and viewport destinations):
     * the toolkit's display scale. AWT's units are physical pixels over `defaultTransform`'s scale, which differs from
     * it under `sun.java2d.uiScale`.
     */
    internal fun surfaceScale(): Double = (displayScale.invoke(graphicsConfiguration) as Int).toDouble()

    private val displayScale by lazy { Class.forName("sun.awt.wl.WLGraphicsConfig").getMethod("getDisplayScale") }

    /**
     * Starts Compose's GPU drawing once the window has its `wl_surface` and Compose its Skia layer; null (and Compose in
     * software for good) when it can't, saying why.
     */
    private fun startGpu(): GlComposeLayer? {
        if (gpuTried) return null
        val parent = WaylandSession.surface(this) ?: return null
        val layer = compose.skiaLayer() ?: return null
        gpuTried = true
        if (!composeOnGpu) {
            log.i(TAG) { "Compose draws in software (composeOnGpu = false)" }
            return null
        }
        val started = try {
            GlComposeLayer.create(this, layer, WaylandSession.display(), parent, log, ::recordFrame)
        } catch (t: Throwable) {
            log.i(TAG) { "Compose draws in software: ${t.message ?: t}" }
            return null
        }
        gpu = started
        swingRepaints = RepaintManager.currentManager(this)
        RepaintManager.setCurrentManager(GpuRepaints(started))
        log.i(TAG) { "Compose draws on the GPU: ${started.renderer}" }
        // Whatever Compose drew in software before goes: the window's surface keeps only the background and the hole.
        repaint()
        return started
    }

    /** Compose goes back to Swing's software drawing: GPU drawing failed ([failure]) or the window goes away. */
    private fun stopGpu(failure: Throwable?) {
        val layer = gpu ?: return
        gpu = null
        swingRepaints?.let(RepaintManager::setCurrentManager)
        swingRepaints = null
        if (failure != null) log.e(TAG, failure) { "Compose's GPU drawing failed; it draws in software from now on" }
        layer.destroy()
        repaint()
    }

    override fun removeNotify() {
        stopGpu(null)
        gpuTried = false
        super.removeNotify()
    }

    private fun recordFrame(nanos: Long) = synchronized(frameStats) {
        frameStats[0]++
        frameStats[1] += nanos
        frameStats[2] = maxOf(frameStats[2], nanos)
    }

    /**
     * Compose's frames since the last call, for diagnostics: `paints` (how many), `meanMs` and `maxMs` (their mean and
     * longest time to render) and `renderer` (`gpu: <the OpenGL renderer>`, or `software`).
     */
    public fun takePaintStats(): Map<String, Any> = synchronized(frameStats) {
        val (count, total, longest) = frameStats.toList()
        frameStats.fill(0)
        linkedMapOf(
            "paints" to count, "meanMs" to if (count == 0L) 0.0 else total / count / 1e6, "maxMs" to longest / 1e6,
            "renderer" to (gpu?.let { "gpu: ${it.renderer}" } ?: "software"),
        )
    }

    /** Swing's repaint manager while Compose draws on the GPU: repaints of Compose's components are [gpu]'s frames. */
    private inner class GpuRepaints(private val layer: GlComposeLayer) : RepaintManager() {
        init {
            isDoubleBufferingEnabled = false
        }

        override fun addDirtyRegion(c: JComponent, x: Int, y: Int, w: Int, h: Int) {
            if (SwingUtilities.isDescendingFrom(c, compose)) layer.requestFrame() else super.addDirtyRegion(c, x, y, w, h)
        }
    }

    private companion object {
        const val TAG = "WaylandWindow"
    }
}

/** The Skia layer Compose draws through, once the panel has built it. */
private fun Container.skiaLayer(): SkiaSwingLayer? =
    components.firstNotNullOfOrNull { it as? SkiaSwingLayer ?: (it as? Container)?.skiaLayer() }

/**
 * The Wayland session an app runs in natively, through JetBrains Runtime's WLToolkit: its windows are [WaylandWindow]s,
 * under which the engine shows video. X11 sessions (and Windows) run on AWT's other toolkits; in an X11 session the app
 * runs, but every playback fails, saying video needs a Wayland session. [useNativeToolkit] picks the toolkit before AWT
 * starts; [active] says which it got.
 */
public object WaylandSession {
    private const val TOOLKIT = "sun.awt.wl.WLToolkit"
    private const val TAG = "WaylandSession"
    private val log = EngineLog()

    /**
     * On Linux in a Wayland session (`WAYLAND_DISPLAY`), makes AWT a native Wayland client. Call first thing in `main`,
     * before anything touches AWT; it does nothing elsewhere. The runtime presets `awt.toolkit.name` to `XToolkit`
     * itself, so the choice overrides it.
     *
     * In a Wayland session it first checks what the Wayland window and video plane need of the JVM, and throws, naming
     * each piece missing: JetBrains Runtime 25 with its Wayland toolkit, the JVM flags
     * `--add-exports=java.desktop/sun.awt=ALL-UNNAMED`, `--add-exports=java.desktop/sun.awt.wl=ALL-UNNAMED` and
     * `--enable-native-access=ALL-UNNAMED`, and the Compose Multiplatform (and its Skiko) the library is built against.
     *
     * AWT then draws at each output's `wl_output.scale`, which compositors round up at a fractional scale (2 at
     * 125 %), and the compositor scales the window down to the output's own scale, as it does GTK's windows. Never
     * `sun.java2d.uiScale` here: the runtime draws at that scale but still presents its buffers at the output's whole
     * scale, which shrinks the window by their ratio (to 62.5 % at 125 %).
     */
    public fun useNativeToolkit() {
        if (!System.getProperty("os.name").startsWith("Linux") || System.getenv("WAYLAND_DISPLAY").isNullOrEmpty()) return
        WaylandRuntime.require()
        System.setProperty("awt.toolkit.name", "WLToolkit")
    }

    /** AWT runs on WLToolkit: the windows are native Wayland toplevels, and video shows under a [WaylandWindow]. */
    public val active: Boolean by lazy { System.getProperty("os.name").startsWith("Linux") && Toolkit.getDefaultToolkit().javaClass.name == TOOLKIT }

    /** AWT's Wayland connection (`wl_display`). */
    internal fun display(): MemorySegment {
        val cls = Class.forName("sun.awt.wl.WLDisplay")
        return MemorySegment.ofAddress(cls.getMethod("getDisplayPtr").invoke(cls.getMethod("getInstance").invoke(null)) as Long)
    }

    /**
     * The compositor can show an HDR video plane: its colour manager (color-management-v1) takes parametric
     * descriptions, the perceptual intent, BT.2020 primaries and the PQ curve. Whether the output is in HDR mode is
     * a playback's own question (the plane asks the compositor for its output's description). False outside a Wayland
     * session ([active]).
     */
    public val compositorDescribesHdr: Boolean by lazy {
        if (!active) return@lazy false
        val display = display()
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
        }
    }

    /** [window]'s `wl_surface`, or null while it has none (not shown yet). */
    internal fun surface(window: Window): MemorySegment? {
        val accessor = Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null)
        val peer = Class.forName("sun.awt.AWTAccessor\$ComponentAccessor").getMethod("getPeer", Component::class.java).invoke(accessor, window) ?: return null
        val surface = peer.javaClass.getMethod("getSurface").invoke(peer) ?: return null
        val ptr = surface.javaClass.getMethod("getWlSurfacePtr").invoke(surface) as Long
        return if (ptr == 0L) null else MemorySegment.ofAddress(ptr)
    }

    /**
     * [window]'s parent for an XDG desktop portal dialog (the `parent_window` of `FileChooser.OpenFile` and the like):
     * `wayland:<handle>`, the window exported through xdg-foreign-unstable-v2, so the compositor shows the portal's
     * dialog attached to the window, modal to it. Null outside a Wayland session ([active]), before the window first
     * shows (it has no `wl_surface` yet), and where the compositor has no `zxdg_exporter_v2`. The window is exported
     * once (again only once it has a new surface, shown again after being hidden), and the export lasts until the
     * window is disposed. Fits kmp-kit's `FileDialogs(portalParent = WaylandSession::portalParent)`. Any thread.
     */
    public fun portalParent(window: Window): String? {
        if (!active) return null
        synchronized(exports) {
            val surface = surface(window) ?: return null
            exports[window]?.let { if (it.surface == surface.address()) return it.parent }
            releaseExport(window)
            val export = exportToplevel(surface) ?: return null
            exports[window] = export
            window.removeWindowListener(releaseOnDispose)
            window.addWindowListener(releaseOnDispose)
            return export.parent
        }
    }

    /** A window's xdg-foreign export ([portalParent]): its `zxdg_exported_v2` on its own [queue], of [surface]. */
    private class Export(val surface: Long, val proxy: MemorySegment, val queue: MemorySegment, val parent: String)

    /** Each window's export ([portalParent]), until the window is disposed; guarded by itself. */
    private val exports: MutableMap<Window, Export> = WeakHashMap()

    /** The compositor turned out to have no `zxdg_exporter_v2` ([portalParent]). Guarded by [exports]. */
    private var noExporter = false

    private val releaseOnDispose = object : WindowAdapter() {
        override fun windowClosed(e: WindowEvent) {
            synchronized(exports) { releaseExport(e.window) }
        }
    }

    /** Exports the toplevel [surface]; null where the compositor can't. Under [exports]'s lock. */
    private fun exportToplevel(surface: MemorySegment): Export? {
        if (noExporter) return null
        val display = display()
        val queue = Wl.createQueue(display)
        val wrapper = Wl.wrapper(display, queue)
        // The export, when there is one, lives on this queue until the window is disposed.
        var exported = MemorySegment.NULL
        try {
            var exporter = MemorySegment.NULL
            val registry = Wl.globals(wrapper, log) { global ->
                if (global.iface == "zxdg_exporter_v2" && exporter.address() == 0L) exporter = global.bind(Protocols["zxdg_exporter_v2"], 1)
            }
            Wl.roundtrip(display, queue)
            Wl.forget(registry)
            if (exporter.address() == 0L) {
                noExporter = true
                log.i(TAG) { "the compositor has no xdg-foreign exporter: portal dialogs open unattached" }
                return null
            }
            var handle: String? = null
            exported = Wl.request(exporter, 1, null, surface, newInterface = Protocols["zxdg_exported_v2"])
            Wl.listen(exported, log) { event, args -> if (event == 0) handle = args.string(0) }
            // The export outlives its exporter.
            Wl.destroy(exporter, 0)
            Wl.roundtrip(display, queue)
            val parent = handle?.let { "wayland:$it" }
            if (parent == null) {
                log.w(TAG) { "the compositor sent no handle for the exported window: portal dialogs open unattached" }
                Wl.destroy(exported, 0)
                exported = MemorySegment.NULL
                return null
            }
            return Export(surface.address(), exported, queue, parent)
        } finally {
            Wl.destroyWrapper(wrapper)
            if (exported.address() == 0L) Wl.destroyQueue(queue)
        }
    }

    /** Ends [window]'s export, if any. Under [exports]'s lock. */
    private fun releaseExport(window: Window) {
        val export = exports.remove(window) ?: return
        Wl.destroy(export.proxy, 0)
        Wl.flush(display())
        Wl.destroyQueue(export.queue)
    }

    /**
     * Draws the server-side title bar and frame of every decorated window the process shows, now and from now on, [dark]
     * or light, as the app's theme is, whatever the desktop's: KWin's decoration palette (Breeze Dark's or Breeze Light's
     * colour scheme), where the compositor has it; elsewhere the compositor's own. Again with the other brightness as the
     * app's theme changes. Nothing outside a Wayland session ([active]): X11 and Windows windows take their chrome from
     * kmp-kit's `DesktopWindow.useChrome`. Call on the AWT event thread.
     *
     * A window with the palette also keeps a KDE server decoration in mode Server: JetBrains Runtime destroys the
     * window's xdg-decoration as it goes fullscreen and asks for none as it leaves, and KWin then falls back to this one
     * rather than drawing no title bar.
     */
    public fun useChrome(dark: Boolean) {
        if (!active || chromeDark == dark) return
        val first = chromeDark == null
        chromeDark = dark
        if (first) {
            Toolkit.getDefaultToolkit().addAWTEventListener({ event ->
                val e = event as HierarchyEvent
                val window = e.changed as? Window
                // The window's wl_surface comes with its first show.
                val shown = e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && window?.isShowing == true
                if (window != null && e.component === window && shown && window.isDecorated && window !in palettes) {
                    SwingUtilities.invokeLater { applyChrome(window) }
                }
            }, AWTEvent.HIERARCHY_EVENT_MASK)
        }
        for (window in Window.getWindows()) if (window.isDecorated && window.isShowing) applyChrome(window)
    }

    private fun applyChrome(window: Window) {
        val dark = chromeDark ?: return
        useDecorationPalette(window, if (dark) BREEZE_DARK else BREEZE_LIGHT)
    }

    /** The brightness [useChrome] asked for; null before its first call. */
    private var chromeDark: Boolean? = null

    /** Each window's decoration palette object ([useDecorationPalette]), kept for the window's lifetime. */
    private val palettes: MutableMap<Window, MemorySegment> = WeakHashMap()

    /**
     * Asks KWin to draw [window]'s server-side decoration in the colour scheme [scheme] (KDE's decoration palette, a
     * scheme file's path); again with another scheme. False where the compositor has no such protocol. On the AWT event
     * thread.
     */
    private fun useDecorationPalette(window: Window, scheme: String): Boolean {
        palettes[window]?.let { palette ->
            Wl.request(palette, 0, scheme)
            Wl.flush(display())
            return true
        }
        val surface = surface(window) ?: return false
        val display = display()
        val queue = Wl.createQueue(display)
        val wrapper = Wl.wrapper(display, queue)
        // The palette, when there is one, lives on this queue for the window's lifetime.
        var palette = MemorySegment.NULL
        try {
            var manager = MemorySegment.NULL
            var decorations = MemorySegment.NULL
            val registry = Wl.globals(wrapper, log) { global ->
                when (global.iface) {
                    "org_kde_kwin_server_decoration_palette_manager" ->
                        manager = global.bind(Protocols["org_kde_kwin_server_decoration_palette_manager"], 1)
                    "org_kde_kwin_server_decoration_manager" ->
                        decorations = global.bind(Protocols["org_kde_kwin_server_decoration_manager"], 1)
                }
            }
            Wl.roundtrip(display, queue)
            Wl.forget(registry)
            if (manager.address() == 0L) {
                if (decorations.address() != 0L) Wl.forget(decorations)
                log.i(TAG) { "the compositor has no decoration palette: windows keep its own chrome" }
                return false
            }
            // The palette object stays for the window's lifetime: releasing it puts the default palette back.
            palette = Wl.request(manager, 0, null, surface, newInterface = Protocols["org_kde_kwin_server_decoration_palette"])
            Wl.request(palette, 0, scheme)
            Wl.forget(manager)
            // So does the server decoration (request_mode Server).
            if (decorations.address() != 0L) {
                val decoration = Wl.request(decorations, 0, null, surface, newInterface = Protocols["org_kde_kwin_server_decoration"])
                Wl.request(decoration, 1, DECORATION_MODE_SERVER)
                Wl.forget(decorations)
            }
            Wl.flush(display)
            palettes[window] = palette
            return true
        } finally {
            Wl.destroyWrapper(wrapper)
            if (palette.address() == 0L) Wl.destroyQueue(queue)
        }
    }

    /** org_kde_kwin_server_decoration's mode Server: the compositor draws the title bar and frame. */
    private const val DECORATION_MODE_SERVER = 2

    /** KWin reads the file itself: a path on the host (a Flatpak's own /usr is not), where KDE installs Breeze's schemes. */
    private const val BREEZE_DARK = "/usr/share/color-schemes/BreezeDark.colors"
    private const val BREEZE_LIGHT = "/usr/share/color-schemes/BreezeLight.colors"

    private val Window.isDecorated get() = (this as? Frame)?.isUndecorated == false || (this as? Dialog)?.isUndecorated == false
}
