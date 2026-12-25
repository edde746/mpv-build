package dev.edde746.mpv.engine.jvm.video

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.UnsafeNativeHandleApi
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.MpvState
import dev.edde746.mpv.engine.jvm.WaylandSession
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.video.hdr.HdrToneMapping
import dev.edde746.mpv.engine.jvm.video.hdr.PixelRatio
import dev.edde746.mpv.engine.jvm.video.hdr.parseSourceHdrMetadata
import dev.edde746.mpv.engine.jvm.video.hdr.planeRect
import dev.edde746.mpv.engine.jvm.video.hdr.toHdrMetadata
import java.lang.foreign.MemorySegment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.floor

/**
 * Linux (Wayland): `vo=libmpv` rendering into a [VideoPlane] under the compose-dcomp window's surface, on the window's
 * Wayland connection. The video composable places the plane over its own bounds and clears what Compose drew there, so
 * the plane shows through; it is black until the plane's first frame. The window commits for the plane when it asks
 * ([DirectCompositionWindowScope.requestCommit]) and tells it of each commit
 * ([DirectCompositionWindowScope.addOnFramePresentedListener]). The plane's colour management follows the app's HDR
 * permission ([setHdrOutput]), the tone-mapping choice ([setToneMapping]) and the source's `video-params`.
 */
internal class WaylandVideoHost(
    private val log: EngineLog,
    /** Whether the plane tells mpv its output's refresh rate: not over a `display-fps-override` of the user's mpv.conf. */
    private val tellsRefresh: Boolean,
) : VideoHost {
    @Volatile private var window: DirectCompositionWindowScope? = null
    @Volatile private var plane: VideoPlane? = null
    @Volatile private var planeError: String? = null
    @Volatile private var bound = false
    private val unbound = CountDownLatch(1)
    /** The plane acknowledged freeing mpv's render context ([unbind]); only then may the core go. */
    @Volatile private var detached = false
    @Volatile private var hdrAllowed = false
    @Volatile private var toneMapping = HdrToneMapping.COMPOSITOR
    /** The window's commits reaching the plane ([attach]); closed with the plane. */
    @Volatile private var commits: AutoCloseable? = null

    /** The plane shows a frame (UI thread, after a window commit): the composable stops drawing black. */
    private var showsFrame by mutableStateOf(false)

    /** The video's latest layout (UI thread), for a plane that starts after it ([attach]). */
    private var laidOut: LayoutCoordinates? = null

    @OptIn(UnsafeNativeHandleApi::class)
    override fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit) {
        if (this.window != null) return
        this.window = window
        try {
            val display = MemorySegment.ofAddress(window.nativeDisplayHandle)
            val parent = MemorySegment.ofAddress(window.nativeSurfaceHandle)
            // A window that failed or was lost has no handles, while its UI thread still runs tasks such as this one.
            check(display.address() != 0L && parent.address() != 0L) { "the window has ended" }
            plane = VideoPlane.create(display, parent, window::requestCommit, tellsRefresh, log).also {
                it.setHdrAllowed(hdrAllowed)
                it.setToneMapping(toneMapping)
            }
            commits = window.addOnFramePresentedListener {
                val p = plane ?: return@addOnFramePresentedListener
                p.parentFrame()
                showsFrame = p.firstFramePresented
            }
            // The video's bounds may have been laid out before the plane existed, with no layout since.
            laidOut?.takeIf { it.isAttached }?.let(::place)
        } catch (t: Throwable) {
            log.e(TAG, t) { "the video plane could not start" }
            planeError = t.message ?: t.toString()
        }
        onReady()
    }

    override fun options(): Map<String, String> = linkedMapOf(
        "vo" to "libmpv",
        // Peak detection costs nothing while the compositor tone-maps and adapts mpv's own tone mapping once it does.
        "hdr-compute-peak" to "auto",
        // Image subtitles at SDR white over HDR video too: at mpv's 1000 cd/m² the tone mapping to an SDR output makes a
        // white authored at 203 a grey.
        "image-subs-hdr-peak" to "sdr",
    )

    override val reservedOptions: Map<String, String> =
        PLANE_OUTPUT.associateWith {
            "the video plane owns the video output (vo=libmpv, drawn under the app's window); a windowed vo can't show " +
                "inside the app"
        } + PLANE_HDR.associateWith { "the video plane sets it from the engine's HDR output and tone-mapping choices" }

    override val hardwareDecoder = HardwareDecoder.LINUX

    override fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit) {
        val p = plane
        if (p == null) {
            onVideoReady(planeError ?: "no video plane")
            return
        }
        bound = true
        onVideoReady(p.attach(core, onMpvThread))
    }

    override fun unbind(core: MpvCore) {
        val p = plane
        if (p != null && bound) {
            p.detach { ok ->
                detached = ok
                unbound.countDown()
            }
        } else {
            detached = true
            unbound.countDown()
        }
    }

    override fun awaitUnbound(): Boolean {
        val freed = unbound.await(UNBIND_TIMEOUT_SECONDS, TimeUnit.SECONDS) && detached
        val destroyed = destroyPlane()
        if (!freed || !destroyed) log.e(TAG) { "the video plane did not let go of mpv: the plane and the mpv core are left alive" }
        return freed && destroyed
    }

    /** With a bound core the plane goes in [awaitUnbound], after the render context; without one, here. */
    override fun close(): Boolean = bound || destroyPlane()

    private fun destroyPlane(): Boolean {
        val p = plane ?: return true
        plane = null
        commits?.close()
        commits = null
        return p.destroy()
    }

    override fun videoParams(json: String?) {
        // Before a file's first frame there are none, or the container's size alone.
        plane?.setSource(parseSourceHdrMetadata(json).toHdrMetadata(), known = MpvState.sideways(json) != null)
    }

    override fun videoGone() {
        plane?.clear()
    }

    override fun playbackRestarted() {
        plane?.playbackRestarted()
    }

    override fun setHdrOutput(enabled: Boolean): Boolean {
        hdrAllowed = enabled
        plane?.setHdrAllowed(enabled)
        return true
    }

    /** The plane's own answer once it exists (a 10-bit surface the compositor can describe), else the compositor's. */
    override val carriesHdr: Boolean get() = plane?.supportsHdr ?: WaylandSession.compositorDescribesHdr

    override fun setToneMapping(player: Boolean) {
        toneMapping = if (player) HdrToneMapping.PLAYER else HdrToneMapping.COMPOSITOR
        plane?.setToneMapping(toneMapping)
    }

    override fun stats(): Map<String, Any?> = plane?.stats() ?: mapOf("error" to planeError)

    @Composable
    override fun Content(window: DirectCompositionWindowScope, modifier: Modifier) {
        DisposableEffect(Unit) {
            onDispose { plane?.setVisible(false) }
        }
        Box(
            modifier
                .onGloballyPositioned(::place)
                .drawBehind {
                    if (showsFrame) drawRect(Color.Transparent, blendMode = BlendMode.Clear) else drawRect(Color.Black)
                },
        )
    }

    /**
     * The plane over the video's bounds, in the window's surface units (on the UI thread, before the window's commit).
     * The plane sizes its buffer itself ([VideoPlane.setRect]).
     */
    private fun place(coordinates: LayoutCoordinates) {
        laidOut = coordinates
        val w = window ?: return
        val p = plane ?: return
        val size = coordinates.size
        if (size.width <= 0 || size.height <= 0) return
        val at = coordinates.positionInWindow()
        // Compose lays out in the window's pixels: its surface's units times its (fractional) scale, each axis rounded.
        val scale = w.windowState.dpiScale.toDouble()
        val window = w.windowState.sizePx
        val r = planeRect(
            x = floor(at.x).toInt(), y = floor(at.y).toInt(), width = size.width, height = size.height,
            scaleX = PixelRatio.ofWindow(window.width, scale), scaleY = PixelRatio.ofWindow(window.height, scale),
        )
        p.setRect(r.x, r.y, r.width, r.height, scale)
        p.setVisible(true)
    }

    private companion object {
        const val TAG = "WaylandVideoHost"
        const val UNBIND_TIMEOUT_SECONDS = 10L

        /** The video output's options: the plane's, whatever a mpv.conf says. */
        val PLANE_OUTPUT = setOf("vo", "gpu-context", "gpu-api")

        /** mpv's output colour, which the plane sets with the description it gives the compositor. */
        val PLANE_HDR = setOf("target-trc", "target-prim", "target-peak", "tone-mapping")
    }
}
