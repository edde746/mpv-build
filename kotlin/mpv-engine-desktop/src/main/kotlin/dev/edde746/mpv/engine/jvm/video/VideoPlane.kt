package dev.edde746.mpv.engine.jvm.video

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.internal.ffi.MpvFfi
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_opengl_fbo
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_opengl_init_params
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_render_param
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_render_update_fn
import dev.edde746.mpv.engine.jvm.os.Egl
import dev.edde746.mpv.engine.jvm.os.Gles
import dev.edde746.mpv.engine.jvm.os.Posix
import dev.edde746.mpv.engine.jvm.os.Protocols
import dev.edde746.mpv.engine.jvm.os.QueueWait
import dev.edde746.mpv.engine.jvm.os.WakeFd
import dev.edde746.mpv.engine.jvm.os.WaylandFrames
import dev.edde746.mpv.engine.jvm.os.Wl
import dev.edde746.mpv.engine.jvm.os.upcall
import dev.edde746.mpv.engine.jvm.video.hdr.CompositorColorSupport
import dev.edde746.mpv.engine.jvm.video.hdr.CompositorLuminanceSupport
import dev.edde746.mpv.engine.jvm.video.hdr.HdrDecision
import dev.edde746.mpv.engine.jvm.video.hdr.HdrInputs
import dev.edde746.mpv.engine.jvm.video.hdr.HdrMetadata
import dev.edde746.mpv.engine.jvm.video.hdr.HdrToneMapping
import dev.edde746.mpv.engine.jvm.video.hdr.OutputColour
import dev.edde746.mpv.engine.jvm.video.hdr.SourceTransfer
import dev.edde746.mpv.engine.jvm.video.hdr.bufferExtent
import dev.edde746.mpv.engine.jvm.video.hdr.bufferScale
import dev.edde746.mpv.engine.jvm.video.hdr.decideHdr
import dev.edde746.mpv.engine.jvm.video.hdr.describeTonemappedTo
import dev.edde746.mpv.engine.jvm.video.hdr.outputHasHdrHeadroom
import dev.edde746.mpv.engine.jvm.video.hdr.planHdrLuminance
import dev.edde746.mpv.engine.jvm.video.hdr.sourceIsDescribable
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/**
 * mpv's video on a Wayland subsurface stacked below a window's own surface: the window draws the UI with alpha, and
 * the video shows wherever the UI is transparent. The plane has an empty input region (every pointer event goes to the
 * window), an opaque region over all of it, its own EGL window surface and OpenGL ES 3 context, and a viewport, so its
 * buffer is the video's size in the output's pixels at any desktop scale: at the output's own scale where the compositor
 * says it (fractional-scale-v1; 1.15 at 115 %, where the window draws at 2), as [bufferScale] picks.
 *
 * Threads: [create] and the geometry calls ([setRect], [setVisible], [parentFrame]) run on the UI thread; everything
 * else (the plane's private event queue, EGL, mpv's render API, the colour management) on the plane's own [PlaneLoop].
 * Every request that changes the plane surface's committed state holds [surfaceLock], so a UI-side geometry change never
 * lands between a frame request and the commit of the frame it paces. [destroy] never takes it ([PlaneGuard]).
 *
 * Presentation is paced by the surface's own frame callbacks ([WaylandFrames]) with a swap interval of 0: a frame is
 * presented only when mpv has a new one (or the plane owes a redraw: a new size, shown again, a colour change), and the
 * very first present waits for mpv's first frame. An occluded surface gets no frame callbacks, so a frame not
 * acknowledged within 500 ms is given up on; after five misses in a row the plane re-presents at most once a second
 * until the compositor answers. A frame presented out of turn (an HDR change, [applyHdr]) replaces the pending
 * callback, which is destroyed with it.
 *
 * A size change switches the plane to synchronized mode and stages the new viewport destination, so the window's next
 * commit applies the new window size and the new video size together; the plane goes back to desynchronized once a
 * frame at the new size has been carried by a window commit. Each frame presented in synchronized mode asks the window
 * for a commit ([commitParent]): the window commits only when it draws, and a static UI draws nothing.
 *
 * HDR: the plane is described to the compositor (color-management-v1, parametric PQ or HLG over BT.2020) only when the
 * app allows it, this client can describe it (the compositor advertises the parametric creator, the perceptual intent,
 * BT.2020 and an HDR curve, and the plane got a 10-bit or fp16 config), the output has headroom above SDR white, and the
 * source itself is PQ or HLG in BT.2020 ([decideHdr]). A change is one transaction ([applyHdr]): the description is
 * created and validated first, then mpv's output colour is switched ([OutputColour]), and only then is the description
 * attached, committed together with mpv's first frame in the new colour space. A failure anywhere leaves both halves as
 * they were, or both in SDR.
 *
 * The plane's thread never sets a property itself: mpv answers some of them only once this thread rendered the frame it
 * has out (render.h, Threading). The writes go to the engine's mpv thread ([onMpvThread]), and until mpv's colours
 * answered the plane takes its frames without showing them ([takeFrame]), so none shows in the old colours. A file's
 * first frames wait the same way for its colours to be known ([setSource]); the last file's picture stays meanwhile, as
 * it was described, unless mpv has no video any more ([clear]).
 */
internal class VideoPlane private constructor(
    private val display: MemorySegment,
    private val parent: MemorySegment,
    /** Asks the window for a commit soon (any thread), which carries the plane's synchronized state. */
    private val commitParent: () -> Unit,
    /** Whether mpv is told the output's refresh rate ([applyRefresh]). */
    private val tellsRefresh: Boolean,
    private val log: EngineLog,
) {
    private val queue = Wl.createQueue(display)
    private val displayWrapper = Wl.wrapper(display, queue)
    private val registry = Wl.globals(displayWrapper, log, ::global)
    private val wake = WakeFd()
    private val events = QueueWait(Wl.eventQueue(display, queue), wake.fd, "video plane", log)

    // Globals.
    private var compositor = MemorySegment.NULL
    private var subcompositor = MemorySegment.NULL
    private var viewporter = MemorySegment.NULL
    private var fractionalScaleManager = MemorySegment.NULL
    private var colorManager = MemorySegment.NULL
    private val outputs = HashMap<Long, MemorySegment>()
    private val surfaceOutputs = SurfaceOutputs()

    // What the compositor's colour manager advertised.
    private var parametric = false
    private var perceptual = false
    private var mastering = false
    private var extendedTargetVolume = false
    private var pq = false
    private var hlg = false
    private var bt2020 = false

    // The plane's objects.
    private var surface = MemorySegment.NULL
    private var subsurface = MemorySegment.NULL
    private var viewport = MemorySegment.NULL
    private var fractionalScale = MemorySegment.NULL
    private var colorSurface = MemorySegment.NULL
    private var feedback = MemorySegment.NULL
    private var eglWindow = MemorySegment.NULL

    // EGL.
    private var eglDisplay = MemorySegment.NULL
    private var eglConfig = MemorySegment.NULL
    private var eglContext = MemorySegment.NULL
    private var eglSurface = MemorySegment.NULL
    private val surfaceSize = SurfaceSize(::openSurface) { w, h -> Egl.resizeWindow(eglWindow, w, h) }

    /** Bits per colour channel of the plane's buffer: 10 (unorm), 16 (float) or 8. */
    var depthBits = 8
        private set

    private val loop = PlaneLoop("video-plane", log, ::turn, ::waitForEvents, wake = wake::signal)
    private val guard = PlaneGuard(loop)
    private val surfaceLock = guard.lock
    private val destroyed get() = guard.destroyed

    // Geometry (under surfaceLock): logical units in the window's surface, the buffer in physical pixels at the window's
    // scale or the output's own (bufferScale).
    private var x = Int.MIN_VALUE
    private var y = Int.MIN_VALUE
    private var width = 0
    private var height = 0
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var hasRect = false
    private var surfaceScale = 1.0
    /** The compositor's preferred scale for the plane (the output it is on), fractional; null until it says one. */
    @Volatile private var outputScale: Double? = null
    private var visible = true
    private var syncMode = false
    private var resizeSerial = 0L
    private var resizedFrameSerial = -1L
    private var parentFramesSinceResizedFrame = 0

    /** A [setRect] and a [setVisible] the UI thread couldn't apply at once, for the plane's thread ([PlaneGuard.applyOrQueue]). */
    private class Rect(val x: Int, val y: Int, val width: Int, val height: Int, val surfaceScale: Double)
    private val queuedRect = AtomicReference<Rect?>()
    private val queuedVisible = AtomicReference<Boolean?>()

    // Plane thread.
    private var core: MpvCore? = null
    /** Queues a block for the engine's mpv thread, where [core]'s properties are set; set with [core]. */
    private var onMpvThread: ((block: () -> Unit) -> Unit) = {}
    private var render = MemorySegment.NULL
    private var renderArena: Arena? = null
    private val mpvUpdate = AtomicBoolean(false)
    private val gate = FrameGate()
    private var frameReady = false
    /** The plane surface's frame callbacks: requested under [surfaceLock], answered and given up on on the plane's thread. */
    private val frames = WaylandFrames(
        frame = { onDone ->
            Wl.request(surface, 3, null, newInterface = Wl.coreInterface("wl_callback"), newVersion = 1)
                .also { callback -> Wl.listen(callback, log) { _, _ -> onDone(callback) } }
        },
        destroy = Wl::forget,
    )
    /** mpv_render_context_render's latest failure, logged once until a render succeeds again. */
    private var renderError = 0
    private var outputRefresh = 0

    /**
     * mpv's first frame (since the plane was last shown) is on screen; until then the UI shows black where the video
     * goes. The frame that sets it asks the window for a commit, after which the UI reads it.
     */
    @Volatile var firstFramePresented = false
        private set

    @Volatile var frameCount = 0L
        private set

    // The compositor's preferred description for the plane (the output it is on).
    private class Preferred(
        var valid: Boolean = false,
        var tf: Long = 0,
        var primaries: Long = 0,
        var reference: Long = 0,
        var targetMinScaled: Long = 0,
        var targetMax: Long = 0,
    )

    @Volatile private var preferred = Preferred()
    private var pendingPreferred = Preferred()
    private var preferredDescription = MemorySegment.NULL
    private var preferredInfo = MemorySegment.NULL

    // HDR: what the app allows and asks for (any thread), what the source is (mpv thread), what is in force (plane thread).
    @Volatile private var hdrAllowed = false
    @Volatile private var toneMapping = HdrToneMapping.COMPOSITOR
    @Volatile private var source = HdrMetadata()
    /** The latest [setSource] was of a known source (mpv thread). */
    private var sourceKnown = true
    private val hdrReapply = AtomicBoolean(false)
    @Volatile var hdrActive = false
        private set
    private var activeDescription = HdrMetadata()
    private var appliedTargetPeak = 0L
    @Volatile private var lastHdrDecision: HdrDecision? = null
    private var stagedDescription = MemorySegment.NULL
    private var stagedState = Staged.NONE
    private var stagedError: String? = null
    private var outputColour: OutputColour? = null

    private enum class Staged { NONE, PENDING, READY, FAILED }

    /**
     * This client can describe an HDR plane at all: the compositor advertises what an HDR description needs, and the
     * plane got a deep (10-bit or fp16) config. Whether the output is in HDR is [outputIsHdr].
     */
    var supportsHdr = false
        private set

    /** The output the plane is on shows highlights above SDR white ([outputHasHdrHeadroom]). */
    val outputIsHdr: Boolean get() = preferred.let { it.valid && outputHasHdrHeadroom(it.targetMax, it.reference) }

    private fun create() {
        // The globals, then what the colour manager and the outputs announce on binding.
        check(Wl.roundtrip(display, queue) >= 0 && Wl.roundtrip(display, queue) >= 0) { "the Wayland connection failed" }
        if (compositor.address() == 0L || subcompositor.address() == 0L || viewporter.address() == 0L) {
            error("the compositor lacks wl_subcompositor or wp_viewporter, which the video plane needs")
        }
        initEgl()
        surface = Wl.request(compositor, 0, null, newInterface = Wl.coreInterface("wl_surface"))
        Wl.listen(surface, log) { opcode, args ->
            val output = args.obj(0).address()
            when (opcode) {
                0 -> surfaceOutputs.enter(output)
                1 -> surfaceOutputs.leave(output)
                else -> return@listen
            }
            applyRefresh()
        }
        // Input belongs to the window: an empty input region passes every pointer event through.
        val empty = Wl.request(compositor, 1, null, newInterface = Wl.coreInterface("wl_region"))
        Wl.request(surface, 5, empty)
        Wl.destroy(empty)
        // Video is opaque: with an alpha-carrying (fp16) config the compositor must not blend it.
        val opaque = Wl.request(compositor, 1, null, newInterface = Wl.coreInterface("wl_region"))
        Wl.request(opaque, 1, 0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        Wl.request(surface, 4, opaque)
        Wl.destroy(opaque)
        subsurface = Wl.request(subcompositor, 1, null, surface, parent, newInterface = Wl.coreInterface("wl_subsurface"))
        Wl.request(subsurface, 3, parent) // place_below
        Wl.request(subsurface, 5) // set_desync
        viewport = Wl.request(viewporter, 1, null, surface, newInterface = Protocols["wp_viewport"])
        if (fractionalScaleManager.address() != 0L) {
            fractionalScale = Wl.request(fractionalScaleManager, 1, null, surface, newInterface = Protocols["wp_fractional_scale_v1"])
            // preferred_scale, in 120ths.
            Wl.listen(fractionalScale, log) { _, args -> outputScaleChanged(args.uint(0) / 120.0) }
        }
        supportsHdr = colorManager.address() != 0L && parametric && perceptual && bt2020 && (pq || hlg) && depthBits >= 10
        if (colorManager.address() != 0L) {
            colorSurface = Wl.request(colorManager, 2, null, surface, newInterface = Protocols["wp_color_management_surface_v1"])
            feedback = Wl.request(colorManager, 3, null, surface, newInterface = Protocols["wp_color_management_surface_feedback_v1"])
            Wl.listen(feedback, log) { _, _ -> beginPreferredQuery() }
            // Bootstrapped before the plane starts, so the first HDR decision has the output's answer.
            beginPreferredQuery()
            repeat(4) { if (!preferred.valid) Wl.roundtrip(display, queue) }
        }
        Wl.flush(display)
        val colourVersion = if (colorManager.address() != 0L) Wl.version(colorManager) else 0
        log.i(TAG) {
            "video plane: $depthBits-bit, colour management v$colourVersion (parametric=$parametric perceptual=$perceptual " +
                "pq=$pq hlg=$hlg bt2020=$bt2020 mastering=$mastering), HDR ${if (supportsHdr) "available" else "unavailable"}, " +
                "output HDR $outputIsHdr"
        }
        loop.start()
    }

    private fun global(global: Wl.Global) {
        val version = global.version
        val bind = global::bind
        when (global.iface) {
            "wl_compositor" -> compositor = bind(Wl.coreInterface("wl_compositor"), minOf(version, 4))
            "wl_subcompositor" -> subcompositor = bind(Wl.coreInterface("wl_subcompositor"), 1)
            "wp_viewporter" -> viewporter = bind(Protocols["wp_viewporter"], 1)
            "wp_fractional_scale_manager_v1" -> fractionalScaleManager = bind(Protocols["wp_fractional_scale_manager_v1"], 1)
            "wp_color_manager_v1" -> if (colorManager.address() == 0L) {
                colorManager = bind(Protocols["wp_color_manager_v1"], minOf(version, COLOR_MANAGER_MAX_VERSION))
                Wl.listen(colorManager, log) { opcode, args ->
                    val value = args.uint(0)
                    when (opcode) {
                        0 -> if (value == INTENT_PERCEPTUAL) perceptual = true
                        1 -> when (value) {
                            FEATURE_PARAMETRIC -> parametric = true
                            FEATURE_MASTERING -> mastering = true
                            FEATURE_EXTENDED_TARGET_VOLUME -> extendedTargetVolume = true
                        }
                        2 -> when (value) {
                            TF_PQ -> pq = true
                            TF_HLG -> hlg = true
                        }
                        3 -> if (value == PRIMARIES_BT2020) bt2020 = true
                    }
                }
            }
            "wl_output" -> {
                val output = bind(Wl.coreInterface("wl_output"), minOf(version, Wl.interfaceVersion(Wl.coreInterface("wl_output")), 3))
                outputs[output.address()] = output
                Wl.listen(output, log) { opcode, args ->
                    // mode: flags, width, height, refresh in mHz; the current mode has flag 1.
                    if (opcode == 1 && args.uint(0) and 1L != 0L) {
                        surfaceOutputs.mode(output.address(), args.int(3))
                        applyRefresh()
                    }
                }
            }
        }
    }

    private fun initEgl() {
        eglDisplay = Egl.display(display)
        val float = "EGL_EXT_pixel_format_float" in Egl.extensions(eglDisplay)
        // Deepest first: 10-bit unorm, then fp16 (NVIDIA offers no 10-bit window config on Wayland), then 8-bit, which
        // carries no HDR.
        for ((bits, floating) in listOf(10 to false, 16 to true, 8 to false)) {
            if (floating && !float) continue
            val attrs = intArrayOf(
                Egl.SURFACE_TYPE, Egl.WINDOW_BIT, Egl.RENDERABLE_TYPE, Egl.OPENGL_ES3_BIT,
                Egl.RED_SIZE, bits, Egl.GREEN_SIZE, bits, Egl.BLUE_SIZE, bits,
            ) + if (floating) intArrayOf(Egl.COLOR_COMPONENT_TYPE_EXT, Egl.COLOR_COMPONENT_TYPE_FLOAT_EXT) else intArrayOf(Egl.ALPHA_SIZE, 0)
            // Configs come deepest first for "at least" sizes: take the tier asked for exactly.
            val config = Egl.configs(eglDisplay, attrs).firstOrNull { Egl.attribute(eglDisplay, it, Egl.RED_SIZE) == bits } ?: continue
            eglContext = Egl.context(eglDisplay, config) ?: continue
            eglConfig = config
            depthBits = bits
            return
        }
        error("no EGL config with an OpenGL ES 3 context for the video plane")
    }

    /** The plane's EGL surface at [w] × [h], current on the plane's thread, in the place of an earlier one. */
    private fun openSurface(w: Int, h: Int) {
        closeSurface()
        eglWindow = Egl.window(surface, w, h)
        eglSurface = Egl.windowSurface(eglDisplay, eglConfig, eglWindow)
        check(Egl.makeCurrent(eglDisplay, eglSurface, eglContext)) { "eglMakeCurrent failed: 0x%x".format(Egl.error()) }
        // Never block this thread on the compositor: the frame callbacks pace it.
        Egl.swapInterval(eglDisplay, 0)
    }

    private fun closeSurface() {
        Egl.releaseCurrent(eglDisplay)
        if (eglSurface.address() != 0L) Egl.destroySurface(eglDisplay, eglSurface)
        if (eglWindow.address() != 0L) Egl.destroyWindow(eglWindow)
        eglSurface = MemorySegment.NULL
        eglWindow = MemorySegment.NULL
    }

    // ---- the UI thread -------------------------------------------------------------------------------------------------

    /**
     * Places the plane at [x], [y] in the window's surface, [width] × [height] logical units, in a window of
     * [surfaceScale] pixels per unit; its buffer is at [bufferScale]. Call before the window's next commit (during its
     * layout or draw): the position is window state, and a size change lands with the window's commit. Never waits on
     * a stalled present: the plane's thread then applies the latest one before its next frame ([PlaneGuard.applyOrQueue]).
     */
    fun setRect(x: Int, y: Int, width: Int, height: Int, surfaceScale: Double): Unit =
        guard.applyOrQueue(queuedRect, Rect(x, y, width, height, surfaceScale), ::applyRect)

    /** [setRect]'s change, under [surfaceLock]. */
    private fun applyRect(rect: Rect) {
        if (rect.x != x || rect.y != y) {
            Wl.request(subsurface, 1, rect.x, rect.y)
            x = rect.x
            y = rect.y
        }
        surfaceScale = rect.surfaceScale
        resize(rect.width, rect.height)
        hasRect = true
        Wl.flush(display)
        loop.post {}
    }

    /** The output's scale for the plane changed (the window moved to another output, or its scale changed). */
    private fun outputScaleChanged(scale: Double): Unit = surfaceLock.withLock {
        if (destroyed || scale == outputScale) return
        outputScale = scale
        log.i(TAG) { "video plane: output scale $scale" }
        if (!hasRect) return
        resize(width, height)
        Wl.flush(display)
        loop.post {}
    }

    /** The plane at [width] × [height] logical units with its buffer at [bufferScale], under [surfaceLock]. */
    private fun resize(width: Int, height: Int) {
        val scale = bufferScale(surfaceScale, outputScale)
        val bufferWidth = bufferExtent(width, scale)
        val bufferHeight = bufferExtent(height, scale)
        if (width == this.width && height == this.height && bufferWidth == this.bufferWidth && bufferHeight == this.bufferHeight) return
        if (!syncMode) {
            Wl.request(subsurface, 4) // set_sync
            syncMode = true
        }
        Wl.request(viewport, 2, width, height)
        Wl.request(surface, 6) // commit: cached until the window's commit
        this.width = width
        this.height = height
        this.bufferWidth = bufferWidth
        this.bufferHeight = bufferHeight
        resizeSerial++
        gate.owe()
    }

    /**
     * Shows or hides the plane (hidden: no buffer, so nothing of a last frame stays on screen). Never waits on a stalled
     * present, as [setRect].
     */
    fun setVisible(visible: Boolean): Unit = guard.applyOrQueue(queuedVisible, visible, ::applyVisible)

    /** [setVisible]'s change, under [surfaceLock]. */
    private fun applyVisible(visible: Boolean) {
        if (visible == this.visible) return
        this.visible = visible
        if (!visible) {
            Wl.request(surface, 1, null, 0, 0) // attach(null)
            Wl.request(surface, 6)
            Wl.flush(display)
            firstFramePresented = false
        }
        // Shown again: the last frame goes out again at once, paused or not ([presents]).
        gate.owe()
        loop.post {}
    }

    /**
     * The window committed. Once a frame at a new size has been carried by a window commit, the plane goes back to
     * presenting on its own. Skipped while a present holds the surface lock: the next commit counts.
     */
    fun parentFrame() {
        if (!surfaceLock.tryLock()) return
        try {
            if (destroyed || !syncMode || resizedFrameSerial != resizeSerial) return
            if (++parentFramesSinceResizedFrame < 2) return
            Wl.request(subsurface, 5) // set_desync
            Wl.flush(display)
            syncMode = false
        } finally {
            surfaceLock.unlock()
        }
    }

    // ---- any thread ------------------------------------------------------------------------------------------------------

    /** Whether the app allows HDR on the plane (the engine's HDR output). */
    fun setHdrAllowed(allowed: Boolean) {
        hdrAllowed = allowed
        requestHdr()
    }

    /** Who tone-maps an HDR source shown as HDR: the compositor (passthrough) or mpv, to the output's peak. */
    fun setToneMapping(mode: HdrToneMapping) {
        toneMapping = mode
        requestHdr()
    }

    /**
     * The source's colour space and HDR10 metadata changed (mpv's `video-params`). Not [known]: a file whose first frame
     * mpv hasn't told of yet, or none; a frame that comes before its colours do isn't shown until then ([FrameGate]).
     */
    fun setSource(metadata: HdrMetadata, known: Boolean) {
        val changed = metadata != source
        if (!changed && known == sourceKnown) return
        source = metadata
        sourceKnown = known
        gate.source(known)
        if (changed) {
            log.i(TAG) {
                "video plane: source ${metadata.transfer}/${metadata.primaries} MaxCLL=${metadata.maxCll} MaxFALL=${metadata.maxFall} " +
                    "mastering=${metadata.minLuminance}-${metadata.maxLuminance} nits"
            }
        }
        requestHdr()
    }

    /** mpv has no video any more: the last picture goes, and the UI shows black again. */
    fun clear() {
        loop.post {
            if (destroyed) return@post
            gate.noFrame()
            surfaceLock.withLock {
                if (!firstFramePresented) return@post
                Wl.request(surface, 1, null, 0, 0) // attach(null)
                Wl.request(surface, 6)
                firstFramePresented = false
            }
            Wl.flush(display)
            commitParent()
        }
    }

    /** A new file or a seek: a fresh chance to name the output, whatever the last one ended in. */
    fun playbackRestarted() = requestHdr()

    private fun requestHdr() {
        if (hdrReapply.compareAndSet(false, true)) loop.post { if (hdrReapply.getAndSet(false)) applyHdr() }
    }

    /**
     * Creates mpv's render context for [core] on the plane's thread (render API on its EGL context, with the Wayland
     * connection for hardware-decoding interop); its properties are set through [onMpvThread]. Returns null once it is
     * ready, or why it failed.
     */
    fun attach(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit): String? {
        val done = CountDownLatch(1)
        var failure: String? = "the video plane stopped"
        if (!loop.post {
                failure = try {
                    attachOnLoop(core, onMpvThread)
                    null
                } catch (t: Throwable) {
                    log.e(TAG, t) { "video plane: mpv's render context failed" }
                    t.message ?: t.toString()
                }
                done.countDown()
            }
        ) return failure
        if (!done.await(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return "the video plane did not answer within $ATTACH_TIMEOUT_SECONDS s"
        return failure
    }

    /**
     * Frees mpv's render context on the plane's thread and takes the video off screen, then calls [done] with true;
     * with false when that failed or the plane's thread had stopped, when the context may still be on mpv's core (and
     * mpv_terminate_destroy must not run).
     */
    fun detach(done: (detached: Boolean) -> Unit) {
        guard.acknowledged(::detachOnLoop, done)
    }

    /**
     * Destroys the plane: every Wayland and EGL object, then the thread. False when the thread didn't finish within 5 s
     * (stuck in a driver call, eglSwapBuffers under [surfaceLock] included): then nothing it might still touch is freed,
     * mpv's core included. Never waits on [surfaceLock].
     */
    fun destroy(): Boolean = guard.destroy(::destroyOnLoop, SHUTDOWN_TIMEOUT_MS)

    /** The plane's state for diagnostics and test reports. */
    fun stats(): Map<String, Any?> {
        val p = preferred
        return linkedMapOf(
            "frames" to frameCount, "firstFrame" to firstFramePresented, "depthBits" to depthBits, "buffer" to listOf(surfaceSize.width, surfaceSize.height),
            "supportsHdr" to supportsHdr, "outputHdr" to outputIsHdr, "hdrAllowed" to hdrAllowed, "toneMapping" to toneMapping.name,
            "described" to hdrActive, "decision" to lastHdrDecision?.let { mapOf("describe" to it.describe, "toneMapInPlayer" to it.toneMapInPlayer, "targetPeak" to it.targetPeakNits) },
            "preferred" to mapOf("valid" to p.valid, "tf" to p.tf, "primaries" to p.primaries, "reference" to p.reference, "targetMax" to p.targetMax, "targetMin" to p.targetMinScaled / 10000.0),
            "source" to source.let { mapOf("transfer" to it.transfer.name, "primaries" to it.primaries.name, "maxCll" to it.maxCll, "maxFall" to it.maxFall, "maxLuminance" to it.maxLuminance) },
            "outputRefreshMilliHz" to outputRefresh, "outputScale" to outputScale,
        )
    }

    // ---- the plane's thread ----------------------------------------------------------------------------------------------

    private fun attachOnLoop(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit) {
        // mpv's context is made on a current surface, of whatever size before the plane is laid out.
        val (w, h) = surfaceLock.withLock { bufferWidth to bufferHeight }
        surfaceSize.set(w.coerceAtLeast(1), h.coerceAtLeast(1))
        val a = Arena.ofShared().also { renderArena = it }
        val getProcAddress = mpv_opengl_init_params.get_proc_address.allocate({ _, name -> upcall(MemorySegment.NULL) { Egl.procAddress(name) } }, a)
        val init = mpv_opengl_init_params.allocate(a)
        mpv_opengl_init_params.get_proc_address(init, getProcAddress)
        mpv_opengl_init_params.get_proc_address_ctx(init, MemorySegment.NULL)
        val params = mpv_render_param.allocateArray(4, a)
        param(params, 0, MpvFfi.MPV_RENDER_PARAM_API_TYPE(), MpvFfi.MPV_RENDER_API_TYPE_OPENGL())
        param(params, 1, MpvFfi.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS(), init)
        param(params, 2, MpvFfi.MPV_RENDER_PARAM_WL_DISPLAY(), display)
        param(params, 3, MpvFfi.MPV_RENDER_PARAM_INVALID(), MemorySegment.NULL)
        val out = a.allocate(ValueLayout.ADDRESS)
        val rc = MpvFfi.mpv_render_context_create(out, core.handle, params)
        check(rc >= 0) { "mpv_render_context_create: ${MpvCore.errorString(rc)}" }
        render = out.get(ValueLayout.ADDRESS, 0)
        // Called on mpv's threads ([upcall]).
        val onUpdate = mpv_render_update_fn.allocate({ _ -> upcall(Unit) { mpvUpdate.set(true); wake.signal() } }, a)
        MpvFfi.mpv_render_context_set_update_callback(render, onUpdate, MemorySegment.NULL)
        this.core = core
        this.onMpvThread = onMpvThread
        outputColour = OutputColour(core::setString)
        applyRefresh()
        log.i(TAG) { "video plane: mpv renders on ${Gles.describe()}, $depthBits-bit plane" }
        applyHdr()
    }

    private fun detachOnLoop() {
        if (render.address() != 0L) {
            MpvFfi.mpv_render_context_set_update_callback(render, MemorySegment.NULL, MemorySegment.NULL)
            MpvFfi.mpv_render_context_free(render)
            render = MemorySegment.NULL
        }
        renderArena?.close()
        renderArena = null
        core = null
        outputColour = null
        gate.switching = false
        surfaceLock.withLock {
            if (surface.address() != 0L) {
                Wl.request(surface, 1, null, 0, 0)
                Wl.request(surface, 6)
            }
        }
        firstFramePresented = false
        gate.noFrame()
        Wl.flush(display)
    }

    private fun destroyOnLoop() {
        // Its surfaceLock waits out a geometry call already in it; every later one sees destroyed.
        detachOnLoop()
        closeSurface()
        if (eglContext.address() != 0L) Egl.destroyContext(eglDisplay, eglContext)
        frames.release()
        if (stagedDescription.address() != 0L) Wl.destroy(stagedDescription)
        if (preferredInfo.address() != 0L) Wl.forget(preferredInfo)
        if (preferredDescription.address() != 0L) Wl.destroy(preferredDescription)
        for (proxy in listOf(feedback, colorSurface, fractionalScale, viewport, subsurface, surface)) if (proxy.address() != 0L) Wl.destroy(proxy)
        if (colorManager.address() != 0L) Wl.destroy(colorManager)
        if (viewporter.address() != 0L) Wl.destroy(viewporter)
        if (fractionalScaleManager.address() != 0L) Wl.destroy(fractionalScaleManager)
        if (subcompositor.address() != 0L) Wl.destroy(subcompositor)
        outputs.values.forEach { if (Wl.version(it) >= 3) Wl.destroy(it, 0) else Wl.forget(it) }
        if (compositor.address() != 0L) Wl.forget(compositor)
        Wl.forget(registry)
        Wl.destroyWrapper(displayWrapper)
        Wl.flush(display)
        Wl.destroyQueue(queue)
        wake.close()
    }

    /** One turn between jobs: the frame callback's watchdog, then a present if one is due. Returns how long the next wait may last. */
    private fun turn(): Int {
        if (destroyed || events.lost) return -1
        // What the UI thread left while a present held the surface lock, before this turn's frame.
        surfaceLock.withLock {
            guard.applyQueued(queuedRect, ::applyRect)
            guard.applyQueued(queuedVisible, ::applyVisible)
        }
        if (gate.holds) {
            takeFrame()
            return -1
        }
        when (val wait = frames.watch()) {
            -1 -> Unit
            // Never acknowledged (occluded, minimized): the callback is given up on, so presenting resumes on its own.
            0 -> if (frames.misses == WaylandFrames.MAX_MISSES) {
                log.w(TAG) { "video plane: the compositor isn't acknowledging frames; presenting at most once a second" }
            }
            else -> return wait
        }
        if (render.address() == 0L) return -1
        updateFromMpv()
        val (shown, size) = surfaceLock.withLock { (hasRect && visible) to (bufferWidth to bufferHeight) }
        if (!shown) return -1
        if (gate.presents(frameReady)) present(size.first, size.second)
        return -1
    }

    /** What mpv's update callback announced, a new frame among it ([frameReady]). */
    private fun updateFromMpv() {
        if (mpvUpdate.getAndSet(false)) {
            if (MpvFfi.mpv_render_context_update(render) and MpvFfi.MPV_RENDER_UPDATE_FRAME().toLong() != 0L) frameReady = true
        }
    }

    /**
     * Takes mpv's new frame, if there is one, without drawing it: mpv goes on (and answers the mpv thread's writes), and
     * the next [present] shows the latest frame taken.
     */
    private fun takeFrame() {
        if (render.address() == 0L) return
        updateFromMpv()
        if (!frameReady) return
        frameReady = false
        Arena.ofConfined().use { a ->
            val params = mpv_render_param.allocateArray(3, a)
            param(params, 0, MpvFfi.MPV_RENDER_PARAM_SKIP_RENDERING(), a.allocateFrom(ValueLayout.JAVA_INT, 1))
            param(params, 1, MpvFfi.MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME(), a.allocateFrom(ValueLayout.JAVA_INT, 0))
            param(params, 2, MpvFfi.MPV_RENDER_PARAM_INVALID(), MemorySegment.NULL)
            MpvFfi.mpv_render_context_render(render, params)
        }
        MpvFfi.mpv_render_context_report_swap(render)
        gate.gotFrame()
    }

    /**
     * Renders mpv's frame at [w] × [h] and commits it with a new frame callback, which replaces (and destroys) one still
     * pending: [finishHdr] presents out of turn.
     */
    private fun present(w: Int, h: Int) {
        gate.presenting()
        frameReady = false
        surfaceSize.set(w, h)
        val rc = Arena.ofConfined().use { a ->
            val fbo = mpv_opengl_fbo.allocate(a)
            mpv_opengl_fbo.fbo(fbo, 0)
            mpv_opengl_fbo.w(fbo, w)
            mpv_opengl_fbo.h(fbo, h)
            mpv_opengl_fbo.internal_format(fbo, if (depthBits >= 16) Gles.RGBA16F else if (depthBits >= 10) Gles.RGB10_A2 else Gles.RGBA8)
            val params = mpv_render_param.allocateArray(4, a)
            param(params, 0, MpvFfi.MPV_RENDER_PARAM_OPENGL_FBO(), fbo)
            param(params, 1, MpvFfi.MPV_RENDER_PARAM_FLIP_Y(), a.allocateFrom(ValueLayout.JAVA_INT, 1))
            // Without it mpv dithers to 8 bits whatever the buffer holds.
            param(params, 2, MpvFfi.MPV_RENDER_PARAM_DEPTH(), a.allocateFrom(ValueLayout.JAVA_INT, depthBits))
            param(params, 3, MpvFfi.MPV_RENDER_PARAM_INVALID(), MemorySegment.NULL)
            MpvFfi.mpv_render_context_render(render, params)
        }
        if (rc < 0) {
            // The buffer holds no frame: the last one stays on screen until mpv renders again.
            if (rc != renderError) log.e(TAG) { "video plane: mpv_render_context_render: ${MpvCore.errorString(rc)}" }
            renderError = rc
            return
        }
        if (renderError != 0) log.i(TAG) { "video plane: mpv renders again" }
        renderError = 0
        // Under the lock that hides the plane: a frame rendered as it hid never reaches the screen, and the plane shows a
        // frame (firstFramePresented) exactly while it is visible with one swapped in.
        val (swapped, synced, first) = surfaceLock.withLock {
            if (destroyed) return
            if (!visible) {
                // Redisplayed once shown again ([applyVisible] forces it).
                gate.gotFrame()
                return
            }
            frames.request(::frameDone)
            val ok = Egl.swap(eglDisplay, eglSurface)
            if (ok && syncMode && resizedFrameSerial != resizeSerial && w == bufferWidth && h == bufferHeight) {
                resizedFrameSerial = resizeSerial
                parentFramesSinceResizedFrame = 0
            }
            val first = ok && !firstFramePresented
            if (ok) firstFramePresented = true
            Triple(ok, syncMode, first)
        }
        MpvFfi.mpv_render_context_report_swap(render)
        if (!swapped) {
            log.w(TAG) { "video plane: eglSwapBuffers failed: 0x${Integer.toHexString(Egl.error())}" }
            gate.owe()
            return
        }
        gate.gotFrame()
        surfaceSize.presented()
        frameCount++
        Wl.flush(display)
        if (synced || first) commitParent()
    }

    /** A frame callback's `done`, on the plane's thread: the next frame may go. */
    private fun frameDone(callback: MemorySegment) {
        frames.done(callback)
    }

    /** Waits for the plane's events or a wake-up, at most [timeoutMs] (-1: until one), and dispatches its queue. */
    private fun waitForEvents(timeoutMs: Int) {
        if (destroyed) return
        events.await(timeoutMs)
    }

    /**
     * vo=libmpv has no display of its own to time against, so mpv is told the refresh rate of the output the plane is
     * on ([SurfaceOutputs]; `display-fps-override`), whenever it changes, unless the user's mpv.conf names one.
     */
    private fun applyRefresh() {
        val c = core ?: return
        val refresh = surfaceOutputs.refreshMilliHz ?: return
        if (refresh == outputRefresh) return
        outputRefresh = refresh
        if (!tellsRefresh) return
        onMpvThread {
            val rc = c.setString("display-fps-override", String.format(Locale.ROOT, "%.3f", refresh / 1000.0))
            if (rc < 0) log.w(TAG) { "video plane: display-fps-override: ${MpvCore.errorString(rc)}" }
        }
    }

    // ---- the compositor's preferred description ------------------------------------------------------------------------

    private fun beginPreferredQuery() {
        if (preferredInfo.address() != 0L) Wl.forget(preferredInfo)
        if (preferredDescription.address() != 0L) Wl.destroy(preferredDescription)
        preferredInfo = MemorySegment.NULL
        // The parametric form: only parameters can be read, an ICC preferred description would say nothing.
        val description = Wl.request(feedback, 2, null, newInterface = Protocols["wp_image_description_v1"])
        preferredDescription = description
        Wl.listen(description, log) { opcode, args ->
            if (description != preferredDescription) return@listen
            when (opcode) {
                0 -> {
                    // failed: no output, or a version the compositor won't describe; the output then reads as SDR.
                    log.i(TAG) { "video plane: no preferred description (${args.uint(0)}: ${args.string(1)})" }
                    Wl.destroy(description)
                    preferredDescription = MemorySegment.NULL
                    preferred = Preferred()
                    preferredChanged()
                }
                1, 2 -> readPreferred(description)
            }
        }
    }

    private fun readPreferred(description: MemorySegment) {
        pendingPreferred = Preferred()
        val info = Wl.request(description, 1, null, newInterface = Protocols["wp_image_description_info_v1"])
        preferredInfo = info
        Wl.listen(info, log) { opcode, args ->
            if (info != preferredInfo) return@listen
            val p = pendingPreferred
            when (opcode) {
                0 -> {
                    p.valid = true
                    val before = preferred
                    preferred = p
                    Wl.forget(info)
                    preferredInfo = MemorySegment.NULL
                    if (preferredDescription.address() != 0L) Wl.destroy(preferredDescription)
                    preferredDescription = MemorySegment.NULL
                    // KWin re-announces its preference dozens of times a second for seconds after an HDR description
                    // lands, moving only the black level: logged when anything the HDR decision reads changes.
                    if (!before.valid || before.tf != p.tf || before.primaries != p.primaries || before.reference != p.reference || before.targetMax != p.targetMax) {
                        log.i(TAG) {
                            "video plane: preferred tf=${p.tf} primaries=${p.primaries} reference=${p.reference} " +
                                "target=${p.targetMinScaled / 10000.0}-${p.targetMax} nits"
                        }
                    }
                    preferredChanged()
                }
                1 -> Posix.close(args.int(0)) // an ICC file: never read
                3 -> p.primaries = args.uint(0)
                5 -> p.tf = args.uint(0)
                6 -> p.reference = args.uint(2)
                // The output's peak: the transfer's own luminances are the curve's, 0.005-10000 for PQ.
                8 -> {
                    p.targetMinScaled = args.uint(0)
                    p.targetMax = args.uint(1)
                }
            }
        }
    }

    /** The output (or its HDR state) changed under the plane: re-decide only when the answer moved. */
    private fun preferredChanged() {
        if (core == null) return
        val decision = decide(source)
        if (decision.describe != hdrActive || decision.targetPeakNits != appliedTargetPeak) requestHdr()
    }

    // ---- HDR ------------------------------------------------------------------------------------------------------------

    private fun decide(source: HdrMetadata): HdrDecision {
        return decideHdr(
            HdrInputs(
                allowed = hdrAllowed,
                clientCanDescribe = supportsHdr,
                outputIsHdr = outputIsHdr,
                sourceDescribable = sourceIsDescribable(source, CompositorColorSupport(bt2020 = bt2020, pq = pq, hlg = hlg)),
                requested = toneMapping,
                displayPeakNits = preferred.targetMax,
            ),
            source,
        )
    }

    /**
     * The HDR transaction, on the plane's thread: decide, stage and validate a description, switch mpv on its own thread
     * while this one takes mpv's frames unshown, then attach the description and present mpv's first frame in the new
     * colour space in one commit ([finishHdr]). One at a time: a request meanwhile is decided when it ended. Nothing
     * changes while the source isn't known, so the picture still up keeps the colours it was drawn in.
     */
    private fun applyHdr() {
        val colour = outputColour ?: return
        if (gate.switching) {
            hdrReapply.set(true)
            return
        }
        if (!gate.decide()) return
        val source = source
        val decision = decide(source)
        lastHdrDecision = decision
        val described = if (decision.toneMapInPlayer) describeTonemappedTo(source, decision.targetPeakNits) else source
        val transfer = if (decision.describe) described.transfer else SourceTransfer.SDR
        val description = if (decision.describe && !(hdrActive && activeDescription == described)) {
            stageDescription(described) ?: run {
                log.w(TAG) { "video plane: HDR description refused ($stagedError); HDR stays as it was" }
                gate.owe()
                return
            }
        } else {
            null
        }
        val peak = decision.targetPeakNits
        if (colour.holds(transfer, peak, source.isHdr)) {
            finishHdr(decision, described, description, OutputColour.Result.APPLIED)
            return
        }
        gate.switching = true
        onMpvThread {
            val result = colour.apply(transfer, peak, source.isHdr)
            loop.post {
                // Detached meanwhile: the staged description goes with the plane.
                if (outputColour === colour) {
                    gate.switching = false
                    finishHdr(decision, described, description, result)
                }
            }
        }
    }

    /** The end of [applyHdr]: mpv's colours answered [result], and [description] (null for none new) follows it. */
    private fun finishHdr(decision: HdrDecision, described: HdrMetadata, description: MemorySegment?, result: OutputColour.Result) {
        when (result) {
            OutputColour.Result.APPLIED -> {
                surfaceLock.withLock {
                    if (description != null) {
                        Wl.request(colorSurface, 1, description, INTENT_PERCEPTUAL)
                    } else if (!decision.describe && hdrActive) {
                        Wl.request(colorSurface, 2)
                    }
                }
                if (decision.describe != hdrActive || description != null) {
                    log.i(TAG) {
                        "video plane: HDR " + if (decision.describe) {
                            "on, tone mapping by " + if (decision.toneMapInPlayer) "the player" else "the compositor"
                        } else {
                            "off"
                        }
                    }
                }
                hdrActive = decision.describe
                if (decision.describe) activeDescription = described
                appliedTargetPeak = decision.targetPeakNits
            }
            OutputColour.Result.RESTORED ->
                log.w(TAG) { "video plane: mpv refused the ${if (decision.describe) "HDR" else "SDR"} output colour space and was put back" }
            OutputColour.Result.FORCED_SDR, OutputColour.Result.UNKNOWN -> {
                // Whatever mpv emits now, no HDR claim may stand over it: the plane shows it undescribed.
                if (hdrActive) surfaceLock.withLock { Wl.request(colorSurface, 2) }
                hdrActive = false
                appliedTargetPeak = 0
                log.w(TAG) { "video plane: mpv's output colour space is $result; HDR withdrawn" }
            }
        }
        if (description != null) Wl.destroy(description)
        stagedDescription = MemorySegment.NULL
        // The new colour space and its description reach the screen together, with the next frame: now, whatever frame
        // callback is pending (present replaces it).
        gate.owe()
        if (hdrReapply.getAndSet(false)) {
            applyHdr()
            return
        }
        if (gate.holds) return
        if (render.address() != 0L && surfaceLock.withLock { hasRect && visible } && firstFramePresented) {
            val (w, h) = surfaceLock.withLock { bufferWidth to bufferHeight }
            present(w, h)
        }
    }

    /**
     * A parametric PQ or HLG / BT.2020 description of [metadata], with only the luminances the compositor will accept
     * ([planHdrLuminance]), once the compositor has validated it; null when it refused it or didn't answer within 5 s.
     */
    private fun stageDescription(metadata: HdrMetadata): MemorySegment? {
        val creator = Wl.request(colorManager, 5, null, newInterface = Protocols["wp_image_description_creator_params_v1"])
        Wl.request(creator, 1, if (metadata.transfer == SourceTransfer.HLG) TF_HLG else TF_PQ)
        Wl.request(creator, 3, PRIMARIES_BT2020)
        val plan = planHdrLuminance(metadata, CompositorLuminanceSupport(mastering, extendedTargetVolume, Wl.version(colorManager)))
        if (plan.sendMastering) Wl.request(creator, 7, plan.masteringMinScaled, plan.masteringMax)
        if (plan.sendMaxCll) Wl.request(creator, 8, plan.maxCll)
        if (plan.sendMaxFall) Wl.request(creator, 9, plan.maxFall)
        val description = Wl.request(creator, 0, null, newInterface = Protocols["wp_image_description_v1"], destroy = true)
        stagedDescription = description
        stagedState = Staged.PENDING
        stagedError = null
        Wl.listen(description, log) { opcode, args ->
            if (description != stagedDescription) return@listen
            when (opcode) {
                0 -> {
                    stagedState = Staged.FAILED
                    stagedError = "${args.uint(0)}: ${args.string(1)}"
                }
                1, 2 -> stagedState = Staged.READY
            }
        }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(TRANSITION_TIMEOUT_SECONDS)
        while (stagedState == Staged.PENDING && System.nanoTime() < until && !destroyed && !events.lost) {
            waitForEvents(50)
            takeFrame()
        }
        if (stagedState == Staged.READY) return description
        if (stagedState == Staged.PENDING) stagedError = "no answer within $TRANSITION_TIMEOUT_SECONDS s"
        Wl.destroy(description)
        stagedDescription = MemorySegment.NULL
        return null
    }

    private fun param(params: MemorySegment, i: Long, type: Int, data: MemorySegment) {
        val p = mpv_render_param.asSlice(params, i)
        mpv_render_param.type(p, type)
        mpv_render_param.data(p, data)
    }

    companion object {
        private const val TAG = "VideoPlane"

        /** The highest wp_color_manager_v1 version this client describes. */
        private const val COLOR_MANAGER_MAX_VERSION = 3
        private const val INTENT_PERCEPTUAL = 0L
        private const val FEATURE_PARAMETRIC = 1L
        private const val FEATURE_MASTERING = 5L
        private const val FEATURE_EXTENDED_TARGET_VOLUME = 6L
        private const val TF_PQ = 11L
        private const val TF_HLG = 13L
        private const val PRIMARIES_BT2020 = 6L
        private const val TRANSITION_TIMEOUT_SECONDS = 5L
        private const val ATTACH_TIMEOUT_SECONDS = 10L
        private const val SHUTDOWN_TIMEOUT_MS = 5000L

        /**
         * A plane under [parent] (the window's `wl_surface`) on the window's Wayland connection [display]. Call on the
         * UI thread. Throws with the reason when the compositor or the GPU can't give one.
         */
        fun create(display: MemorySegment, parent: MemorySegment, commitParent: () -> Unit, tellsRefresh: Boolean, log: EngineLog): VideoPlane =
            VideoPlane(display, parent, commitParent, tellsRefresh, log).apply {
                try {
                    create()
                } catch (t: Throwable) {
                    // What the half-made plane holds goes on its own thread; the first failure is the one to report.
                    try {
                        loop.start()
                        destroy()
                    } catch (cleanup: Throwable) {
                        t.addSuppressed(cleanup)
                    }
                    throw t
                }
            }
    }
}
