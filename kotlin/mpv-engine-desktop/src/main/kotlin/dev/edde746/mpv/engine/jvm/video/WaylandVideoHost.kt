package dev.edde746.mpv.engine.jvm.video

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.jvm.WaylandSession
import dev.edde746.mpv.engine.jvm.WaylandWindow
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.video.hdr.HdrToneMapping
import dev.edde746.mpv.engine.jvm.video.hdr.parseSourceHdrMetadata
import dev.edde746.mpv.engine.jvm.video.hdr.planeRect
import dev.edde746.mpv.engine.jvm.video.hdr.toHdrMetadata
import java.awt.Rectangle
import java.awt.Window
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.math.floor
import kotlinx.coroutines.delay

/**
 * Linux in a Wayland session: `vo=libmpv` rendering into a [VideoPlane] under the [WaylandWindow], the only way video
 * shows on Linux. The video composable is transparent (black until mpv's first frame) and places the plane over its
 * own bounds, and the window clears its background there. The plane's colour management follows the app's HDR
 * permission ([setHdrOutput]), the tone-mapping choice ([setToneMapping]) and the source's `video-params`.
 */
internal class WaylandVideoHost(private val log: EngineLog) : VideoHost {
    @Volatile private var window: WaylandWindow? = null
    @Volatile private var plane: VideoPlane? = null
    @Volatile private var planeError: String? = null
    @Volatile private var bound = false
    private val unbound = CountDownLatch(1)
    /** The plane acknowledged freeing mpv's render context ([unbind]); only then may the core go. */
    @Volatile private var detached = false
    @Volatile private var hdrAllowed = false
    @Volatile private var toneMapping = HdrToneMapping.COMPOSITOR
    private val parentPainted: () -> Unit = { plane?.parentFrame() }

    /** The video's latest layout (UI thread), for a plane that starts after it ([attach]). */
    private var laidOut: LayoutCoordinates? = null

    override fun attach(window: Window, onReady: () -> Unit): Boolean {
        if (this.window != null) return true
        val frame = window as? WaylandWindow
            ?: error("video in a Wayland session shows under the app's WaylandWindow, not a ${window.javaClass.name}")
        val parent = WaylandSession.surface(frame) ?: return false
        this.window = frame
        try {
            plane = VideoPlane.create(WaylandSession.display(), parent, frame::requestCommit, log).also {
                it.setHdrAllowed(hdrAllowed)
                it.setToneMapping(toneMapping)
            }
            frame.onPaint(parentPainted)
            // The video's bounds may have been laid out before the plane existed, with no layout since.
            laidOut?.takeIf { it.isAttached }?.let(::place)
        } catch (t: Throwable) {
            log.e(TAG, t) { "the video plane could not start" }
            planeError = t.message ?: t.toString()
        }
        onReady()
        return true
    }

    override fun options(): Map<String, String> = linkedMapOf(
        "vo" to "libmpv",
        // Peak detection costs nothing while the compositor tone-maps and adapts mpv's own tone mapping once it does.
        "hdr-compute-peak" to "auto",
    )

    override val reservedOptions: Map<String, String> =
        PLANE_OUTPUT.associateWith {
            "the video plane owns the video output (vo=libmpv, drawn under the app's window); a windowed vo can't show " +
                "inside the app"
        } + PLANE_HDR.associateWith { "the video plane sets it from the engine's HDR output and tone-mapping choices" }

    override val hardwareDecoder = HardwareDecoder.LINUX

    override fun bind(core: MpvCore, onVideoReady: (error: String?) -> Unit) {
        val p = plane
        if (p == null) {
            onVideoReady(planeError ?: "no video plane")
            return
        }
        bound = true
        onVideoReady(p.attach(core))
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
        window?.let { w ->
            w.removeOnPaint(parentPainted)
            SwingUtilities.invokeLater { w.videoHole = null }
        }
        return p.destroy()
    }

    override fun videoParams(json: String?) {
        plane?.setSource(parseSourceHdrMetadata(json).toHdrMetadata())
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
    override fun Content(modifier: Modifier) {
        var firstFrame by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            while (plane?.firstFramePresented != true) delay(FIRST_FRAME_POLL_MS)
            firstFrame = true
        }
        DisposableEffect(Unit) {
            onDispose {
                plane?.setVisible(false)
                window?.videoHole = null
            }
        }
        Box(
            modifier
                .onGloballyPositioned(::place)
                .drawBehind { if (!firstFrame) drawRect(Color.Black) },
        )
    }

    /**
     * The plane over the video's bounds, in the window's surface units (on the UI thread, before the window's commit),
     * and the window's hole there, in AWT's units. The plane sizes its buffer itself ([VideoPlane.setRect]).
     */
    private fun place(coordinates: LayoutCoordinates) {
        laidOut = coordinates
        val w = window ?: return
        val p = plane ?: return
        val scale = w.graphicsConfiguration.defaultTransform.scaleX
        val panel = SwingUtilities.convertPoint(w.compose, 0, 0, w)
        val at = coordinates.positionInRoot()
        val size = coordinates.size
        if (size.width <= 0 || size.height <= 0) return
        val x = floor(panel.x * scale + at.x).toInt()
        val y = floor(panel.y * scale + at.y).toInt()
        val surfaceScale = w.surfaceScale()
        val r = planeRect(x = x, y = y, width = size.width, height = size.height, scale = surfaceScale)
        p.setRect(r.x, r.y, r.width, r.height, surfaceScale)
        p.setVisible(true)
        val hole = planeRect(x = x, y = y, width = size.width, height = size.height, scale = scale)
        w.videoHole = Rectangle(hole.x, hole.y, hole.width, hole.height)
    }

    private companion object {
        const val TAG = "WaylandVideoHost"
        const val UNBIND_TIMEOUT_SECONDS = 10L
        const val FIRST_FRAME_POLL_MS = 50L

        /** The video output's options: the plane's, whatever a mpv.conf says. */
        val PLANE_OUTPUT = setOf("vo", "gpu-context", "gpu-api")

        /** mpv's output colour, which the plane sets with the description it gives the compositor. */
        val PLANE_HDR = setOf("target-trc", "target-prim", "target-peak", "tone-mapping")
    }
}
