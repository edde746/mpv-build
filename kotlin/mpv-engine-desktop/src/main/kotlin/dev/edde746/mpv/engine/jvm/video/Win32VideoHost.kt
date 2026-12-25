package dev.edde746.mpv.engine.jvm.video

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.jvm.MPV_SDR_WHITE
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.os.Dxgi
import dev.edde746.mpv.engine.jvm.os.Win32
import java.util.concurrent.CompletableFuture

/**
 * Windows: mpv (`vo=gpu-next`, d3d11) renders into a disabled child of the compose-dcomp window, whose DirectComposition
 * visuals (Compose, with alpha) sit above every child window, so transparent Compose pixels show the video. The child's
 * own window class paints it black until mpv's first frame (a system control such as `STATIC` paints the system's light
 * grey). `WS_DISABLED` sends all mouse input over the video to the window (Compose); mpv never sees input.
 *
 * The child lives on its own thread with its own message pump, so mpv's window messages never wait on the UI thread,
 * and DestroyWindow must run on the creating thread. It fills the window's client area, refitted as the window's size
 * changes. The video element is black until the child exists and fills the window, then transparent over it.
 *
 * Teardown order ([ChildLife]): mpv terminates first, with its window still there; the child then paints its own black
 * and goes when the video element leaves composition, or at once when the element isn't composed. Nothing on the
 * engine's side waits on the UI thread, and the element is never a transparent hole without the child under it.
 *
 * While a host's child window exists the process is exempt from Windows power throttling (EcoQoS and ignored timer
 * resolution). Without that, a window behind others with nothing audible (muted, or no audio device) played 4K60 HDR10
 * at 0.2× real time with ~4 dropped frames/s on a Ryzen 5 7600X with an RTX 4090; exempt, it plays at 1.0× with no
 * drops after the start.
 * The exemption is one switch for the whole process, so the hosts count themselves: the last one gone hands it back,
 * and a previous playback's slow teardown can't clear it under the next one.
 */
internal class Win32VideoHost(private val windowClass: String, private val log: EngineLog) : VideoHost {
    @Volatile private var hwnd = 0L
    @Volatile private var parentHwnd = 0L
    @Volatile private var pumpThreadId = 0
    /** Completes on the pump thread once its child exists and was fitted (0 if creation failed or was cancelled). */
    @Volatile private var created: CompletableFuture<Long>? = null
    private val life = ChildLife()
    /** Completes once the child was destroyed and its thread ended. */
    private val gone = CompletableFuture<Boolean>()
    /** The element may be transparent (UI thread): [ChildLife.showable] as the UI thread last read it. */
    private var childShown by mutableStateOf(false)

    @OptIn(UnsafeNativeHandleApi::class)
    override fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit) {
        if (parentHwnd != 0L) return
        val parent = window.nativeSurfaceHandle
        parentHwnd = parent
        val created = CompletableFuture<Long>().also { this.created = it }
        Thread({
            val child = if (!life.mayCreate()) 0L else try {
                register(windowClass)
                Win32.createChild(
                    parent, windowClass,
                    Win32.WS_CHILD or Win32.WS_VISIBLE or Win32.WS_CLIPSIBLINGS or Win32.WS_DISABLED,
                    Win32.WS_EX_NOPARENTNOTIFY,
                )
            } catch (e: IllegalStateException) {
                // options() then fails the playback: no window to render into.
                log.e(TAG, e) { "video host window class $windowClass" }
                0L
            }
            pumpThreadId = Win32.currentThreadId()
            if (child != 0L) {
                hwnd = child
                // At once, on the thread that owns it: the child fills the window before the video shows through.
                val fitted = fit(async = false)
                if (!fitted) log.e(TAG) { "could not size the video host window (SetWindowPos): the video stays black" }
                if (life.created(fitted)) window.runOnUiThread { childShown = life.showable() }
                holdExemption()
            }
            created.complete(child)
            onReady()
            if (child == 0L) return@Thread
            Win32.pump { msg ->
                when (msg) {
                    REPAINT -> {
                        Win32.repaint(child)
                        false
                    }
                    DESTROY -> {
                        Win32.hide(child)
                        Win32.destroy(child)
                        true
                    }
                    else -> false
                }
            }
            releaseExemption()
            gone.complete(true)
        }, "mpv-video-host").apply { isDaemon = true; start() }
    }

    override val hardwareDecoder = HardwareDecoder.WINDOWS

    /** The window only: a mpv.conf's own `vo`, `gpu-api` or `gpu-context` still renders into it. */
    override val reservedOptions: Map<String, String> =
        mapOf("wid" to "mpv renders into the video host's own child window under the app's")

    override fun options(): Map<String, String> {
        val child = hwnd
        check(child != 0L) { "could not create the video host window (CreateWindowExW)" }
        val qualcomm = Dxgi.rendersOnQualcomm
        if (qualcomm) log.i(TAG) { "Qualcomm GPU: tone mapping on static HDR10 metadata (hdr-compute-peak=no, vf=format:hdr10plus=no)" }
        return options(child, qualcomm)
    }

    /** The options for mpv rendering into the window [child], on a Qualcomm Adreno when [qualcomm] ([Dxgi.rendersOnQualcomm]). */
    internal fun options(child: Long, qualcomm: Boolean = false): Map<String, String> = linkedMapOf(
        "wid" to child.toString(),
        "vo" to "gpu-next",
        "gpu-api" to "d3d11",
        // The app's own media session (System Media Transport Controls) answers the media keys; mpv's hook would take
        // each key a second time.
        "input-media-keys" to "no",
        // HDR passthrough when Windows HDR is on; tone-mapped otherwise.
        "target-colorspace-hint" to "auto",
        // Black stays absolute black. Under `auto` mpv's d3d11 output takes the
        // black level Windows reports for the display (DXGI MinLuminance) as the target's, and libplacebo since
        // b915882d honours it for PQ output instead of sending zero nits: on a TV whose reported floor sits above
        // what it shows, every video's blacks and shadows come out lifted against black letterbox bars. An HDR10
        // display maps PQ itself. A user's `--mpv-opt target-contrast=…` still wins.
        "target-contrast" to "inf",
        // SDR white, text subtitles and image subtitles at 203 cd/m². mpv's own defaults take the first two from
        // Windows' SDR white level, which also moves the target HDR is tone-mapped to on an SDR display, and draw
        // image subtitles over HDR at 1000. The app sets the white of an HDR output ([MpvPlayerEngine.setSdrWhite]).
        "hdr-reference-white" to MPV_SDR_WHITE,
        "sub-hdr-peak" to "sdr",
        "image-subs-hdr-peak" to "sdr",
        "tone-mapping" to "auto",
        // libplacebo regenerates its tone-mapping LUT whenever the frame's HDR metadata moves, which peak detection and
        // HDR10+ per-scene metadata do every frame. Qualcomm's D3D11 driver has no host-visible upload path, so each
        // regeneration costs tens of milliseconds (4K HDR to SDR drops to single-digit fps and flickers): there both
        // sources are silenced and tone mapping uses the static HDR10 mastering metadata.
        "hdr-compute-peak" to if (qualcomm) "no" else "auto",
    ).apply {
        if (qualcomm) put("vf", "format:hdr10plus=no")
    }

    override fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit) = onVideoReady(null)

    /** mpv still renders into the child until it terminates ([released]). */
    override fun unbind(core: MpvCore) = Unit

    /** mpv renders into the child window on its own thread: nothing of the core is held here. */
    override fun awaitUnbound() = true

    /** The child outlives the engine's release while the video element shows it ([released]). */
    override fun close() = true

    /**
     * mpv let go of the child: no child is made from now on, and one being made is waited for. It goes now if the
     * element isn't composed (answered once it's destroyed), else it paints its black until the element leaves.
     */
    override fun released(): CompletableFuture<Boolean> {
        val destroyNow = life.released()
        val created = created ?: return CompletableFuture.completedFuture(true)
        return created.thenCompose { child ->
            when {
                child == 0L -> CompletableFuture.completedFuture(true)
                !destroyNow -> {
                    post(REPAINT)
                    CompletableFuture.completedFuture(true)
                }
                Win32.postThreadMessage(pumpThreadId, DESTROY) -> gone
                else -> {
                    log.e(TAG) { "could not post the video host window's destruction: it stays on the window" }
                    CompletableFuture.completedFuture(false)
                }
            }
        }
    }

    /** [msg] to the pump thread, once its child exists; nothing without one. Any thread, never waiting. */
    private fun post(msg: Int) {
        created?.thenAccept { child ->
            if (child != 0L && !Win32.postThreadMessage(pumpThreadId, msg)) log.e(TAG) { "could not post message $msg to the video host thread" }
        }
    }

    /** Counts this host among those keeping the process exempt from power throttling; the first one asks Windows. */
    private fun holdExemption() {
        synchronized(Companion) {
            if (exemptHosts++ == 0 && !Win32.exemptFromPowerThrottling(true)) log.w(TAG) { "power throttling exemption failed" }
        }
    }

    /** This host no longer counts; the last one hands the decision back to Windows. */
    private fun releaseExemption() {
        synchronized(Companion) {
            if (--exemptHosts == 0) Win32.exemptFromPowerThrottling(false)
        }
    }

    /** The child over the window's client area: [async] from any thread but the pump's, which owns the child. */
    private fun fit(async: Boolean = true): Boolean {
        val child = hwnd
        if (child == 0L) return false
        val client = Win32.clientRect(parentHwnd)
        return Win32.setPos(
            child, 0, 0, client.width.coerceAtLeast(1), client.height.coerceAtLeast(1),
            Win32.SWP_NOZORDER or Win32.SWP_NOACTIVATE or (if (async) Win32.SWP_ASYNCWINDOWPOS else 0),
        )
    }

    /**
     * Black until the child window exists and fills the window (never the desktop behind the window, at the start or
     * when the child can't be made or sized); then it clears what Compose drew under it, so the child shows through.
     * Refits the child as the window resizes; leaving composition after the engine let go destroys the child.
     */
    @Composable
    override fun Content(window: DirectCompositionWindowScope, modifier: Modifier) {
        DisposableEffect(Unit) {
            life.composed()
            childShown = life.showable()
            onDispose { if (life.disposed()) post(DESTROY) }
        }
        LaunchedEffect(window) { snapshotFlow { window.windowState.sizePx }.collect { fit() } }
        Box(modifier.drawBehind { if (childShown) drawRect(Color.Transparent, blendMode = BlendMode.Clear) else drawRect(Color.Black) })
    }

    private companion object {
        const val TAG = "Win32VideoHost"
        const val DESTROY = Win32.WM_APP + 1
        const val REPAINT = Win32.WM_APP + 2

        /** The hosts whose child window exists ([holdExemption]); guarded by this object. */
        var exemptHosts = 0

        /** The window classes registered in this process; guarded by this object. */
        val registered = HashSet<String>()

        /** Registers the child's window class [name] once per process. */
        fun register(name: String) = synchronized(this) {
            if (name !in registered) {
                Win32.registerBlackClass(name)
                registered += name
            }
        }
    }
}
