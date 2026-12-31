package dev.edde746.mpv.engine.android

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.edde746.mpv.EndFileReason
import com.edde746.mpv.GlCapabilities
import com.edde746.mpv.GpuVoPolicy
import com.edde746.mpv.LogLevel
import com.edde746.mpv.MediaCodecQuery
import com.edde746.mpv.MpvEvent
import com.edde746.mpv.MpvException
import com.edde746.mpv.MpvPlaceholderSurface
import com.edde746.mpv.MpvPlayer
import com.edde746.mpv.PropertyChange
import com.edde746.mpv.PropertyFormat
import com.edde746.mpv.VideoRectPolicy
import dev.edde746.mpv.engine.ANDROID_LOUDNESS_NORMALIZATION_FILTER
import dev.edde746.mpv.engine.AudioChannels
import dev.edde746.mpv.engine.AudioStateReconciler
import dev.edde746.mpv.engine.COMMON_MPV_OPTIONS
import dev.edde746.mpv.engine.DecoderHold
import dev.edde746.mpv.engine.DecoderOperatingRate
import dev.edde746.mpv.engine.DolbyVisionConversion
import dev.edde746.mpv.engine.DolbyVisionRoute
import dev.edde746.mpv.engine.DolbyVisionStats
import dev.edde746.mpv.engine.Downmix
import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.EngineError
import dev.edde746.mpv.engine.EngineErrorKind
import dev.edde746.mpv.engine.EngineFeatures
import dev.edde746.mpv.engine.EngineLogger
import dev.edde746.mpv.engine.EngineState
import dev.edde746.mpv.engine.LiveEnd
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MPV_STATS_INTERVAL_MS
import dev.edde746.mpv.engine.MpvAmbientLighting
import dev.edde746.mpv.engine.MpvLifecycle
import dev.edde746.mpv.engine.MpvLoad
import dev.edde746.mpv.engine.MpvShaderList
import dev.edde746.mpv.engine.MpvState
import dev.edde746.mpv.engine.MpvUserConfig
import dev.edde746.mpv.engine.PictureCrop
import dev.edde746.mpv.engine.PlaybackOptions
import dev.edde746.mpv.engine.PlayerEngine
import dev.edde746.mpv.engine.PlayerEngineListener
import dev.edde746.mpv.engine.ShownPicture
import dev.edde746.mpv.engine.SubtitleFrame
import dev.edde746.mpv.engine.SubtitleStyle
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoInfo
import dev.edde746.mpv.engine.VideoLayout
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [PlayerEngine] on libmpv for Android and Android TV.
 *
 * Output: `vo=mediacodec` puts MediaCodec buffers straight on the video plane (10-bit and the decoder's dataspace
 * intact, no GLES pass) and renders subtitles/OSD on a sibling OSD Surface. A per-file decode fallback moves the
 * session to `vo=gpu` ([GpuVoPolicy]), and so does software decoding by choice. [MpvVideoView] hosts both Surfaces; a
 * host without an OSD plane can drive [attachSurface]/[detachSurface] directly.
 *
 * Each file's `hwdec`, demuxer cache and stream options come with its [LoadRequest] ([PlaybackOptions], [MpvLoad]).
 * While the app leaves the cache's size to the engine ([PlaybackOptions.cacheAutomatic]) the demuxer cache is the
 * session's [DemuxerBudget]: smaller on a device with little memory, narrowed under Android's memory pressure
 * ([trimMemory]) and walked back once the memory is there again. A `content://` file (a document the user picked)
 * opens as a file descriptor (`fdclose://`).
 *
 * HTTPS verifies against the roots the app's own HTTPS trusts ([AndroidEngineOptions.tlsCaFile]). Text subtitles draw
 * in the fonts this library bundles unless the style picks another ([AndroidSubtitleFonts]).
 *
 * The picture's [VideoLayout] is view geometry on the plane ([MpvVideoView], [VideoRectPolicy]) and mpv's properties
 * on a GL vo; both follow the host's shape. The engine votes for the video's frame rate on its Surface while it plays
 * (`Surface.setFrameRate`, [setFrameRateSwitching]). Audio stays with the platform's route: no devices to pick,
 * passthrough ([setAudioPassthrough]) only while the audio is neither normalized, mixed down to stereo nor played at
 * another speed than 1.
 *
 * Threading: every mpv call runs on this engine's serial executor, never on the Android main thread. The public
 * [PlayerEngine] calls may come from any thread. The surface calls are made from the main thread (SurfaceHolder
 * callbacks); [detachSurface] and [detachOsdSurface] block it until mpv has let go of the Surface, at most
 * [SURFACE_HANDOFF_TIMEOUT_MS]. After [release] that is the teardown's first step, which moves mpv to the placeholder
 * before terminating it: the termination itself can take seconds and holds no host Surface.
 * mpv's callbacks run one at a time, in mpv's order, on the engine's event lane (a thread named
 * `mpv-engine-events-<n>`, replaced by a new one of the same name after idling, and never the executor), which only
 * publishes state and queues work on the executor: the library's delivery thread hands them over without waiting.
 * [PlayerEngineListener.onState] fires on that lane or the executor; a listener that throws is logged, and the engine
 * goes on.
 *
 * @param options how the engine is set up ([AndroidEngineOptions]).
 */
public class MpvPlayerEngine(
    context: Context,
    private val options: AndroidEngineOptions = AndroidEngineOptions.DEFAULT,
) : PlayerEngine {
    public companion object {
        private const val TAG = "MpvPlayerEngine"

        /**
         * How long a surface destruction may hold the Android main thread for mpv to let go of the surface. A budget
         * for the main looper, never a verdict on the core: an unacknowledged handoff stays queued.
         */
        public const val SURFACE_HANDOFF_TIMEOUT_MS: Long = 2_000L

        /** Plane first; gpu stays in the chain for preinit failure. */
        private const val VIDEO_OUTPUT = "mediacodec,gpu"

        /**
         * Whether [vo] (mpv's `current-vo`, or its `vo` list, of which mpv takes the first that works) draws with GL: it
         * lays the picture out in the whole Surface itself.
         */
        internal fun drawsWithGl(vo: String): Boolean = vo.startsWith("gpu")

        /** The GL vo's reason while ambient lighting is on: the plane runs no user shaders. */
        internal const val REASON_AMBIENT_LIGHTING = "ambient-lighting"

        /**
         * The GL vo's reasons a P5 file on its decoder does without: shaders and ambient lighting, and mpv's tone
         * mapping, whether this file's or the last one's, which the platform does for the plane instead.
         */
        private val P5_LEAVES_OUT = setOf(GpuVoPolicy.REASON_SHADERS, REASON_AMBIENT_LIGHTING, GpuVoPolicy.REASON_TONE_MAP)

        /** The GL vo for [reasons], null for the plane; [p5NeedsPlane] for a P5 file on a decoder that converts it. */
        internal fun gpuVoTarget(reasons: Set<String>, p5NeedsPlane: Boolean): String? =
            GpuVoPolicy.targetFor(if (p5NeedsPlane) reasons - P5_LEAVES_OUT else reasons)

        /**
         * Whether a single-layer file of [doviProfile] (5 or 8) opens a Dolby Vision decoder of [candidates], as FFmpeg
         * reads [decoderOptions] (`vd-lavc-o`, mpv.conf's own among them).
         */
        internal fun opensDvDecoder(doviProfile: Int?, decoderOptions: String, candidates: List<GpuVoPolicy.DvDecoderCandidate>): Boolean =
            GpuVoPolicy.nativeDvDecoder(candidates, doviProfile) != null &&
                GpuVoPolicy.dvRoute(doviProfile, decoderOptions, candidates, hwdecCurrent = "mediacodec", currentVo = null) ==
                GpuVoPolicy.DvRoute.DV_DECODER

        /** The GL vo's reason for a file whose video shows turned: MediaCodec's Surface output shows it as it is coded. */
        private const val REASON_ROTATION = "rotation"

        /** mpv's accepted `speed` range. */
        private const val MIN_SPEED = 0.01
        private const val MAX_SPEED = 100.0

        /** How often a loaded file is looked at for a stalled decoder ([checkDecodeStall]). */
        private const val STALL_SAMPLE_MS = 1_000L

        /** How far `estimated-vf-fps` may move, as a part of it, before it is another rate. */
        private const val RATE_NOISE = 1e-4

        /**
         * The longest a file's decoder waits at `on_preloaded` for the display ([holdDecoder]): an output's own wait
         * (a switch's settle, the longest display switch delay and a display that never lands: 16 s) and some to spare.
         */
        private const val DECODER_HOLD_TIMEOUT_MS = 20_000L

        private const val CONTENT_SCHEME = "content://"

        /**
         * Downloads on the app's own storage, which mpv reads uncached; a memory card's, behind FUSE, keeps mpv's
         * hysteresis. As a URL and as a path.
         */
        private val UNCACHED_ROOTS = MpvLoad.ANDROID_UNCACHED_ROOTS + "/data/"

        /**
         * Paces every engine's stats readings ([setStatsWanted]), decode stall checks ([watchDecodeStall]) and memory
         * samples with them, budget walk backs, live reloads and decoder hold timeouts. A tick only queues the work on its
         * engine's executor, so one daemon thread serves them all.
         */
        private val statsClock: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { Thread(it, "mpv-stats-clock").apply { isDaemon = true } }
        }

        /**
         * mpv's decoder thread and frame queue for hardware sessions: a MediaCodec decoder is a pipeline with a
         * declared output delay (12 frames on Tensor AV1), which mpv's on-demand decode otherwise shows late.
         */
        private val DECODER_QUEUE_OPTIONS = listOf(
            "vd-queue-enable" to "yes",
            "vd-queue-max-samples" to "12",
            "vd-queue-max-secs" to "0.5",
            "vd-queue-max-bytes" to "48MiB",
        )

        /**
         * The codecs mpv may decode in hardware: every MediaCodec video decoder FFmpeg wraps but mpeg4, whose Xvid and
         * DivX keep software decoding. mpv's default list leaves MPEG-2 out, which sent broadcast HD and DVD remuxes to
         * software decoding on the GL vo; a device without an MPEG-2 decoder still falls back to software.
         */
        private const val HWDEC_CODECS = "h264,hevc,mpeg2video,vp8,vp9,av1"

        /**
         * What this engine observes besides [MpvLifecycle]'s properties, for the plane's routing, its geometry and the
         * log.
         */
        private val OBSERVED = listOf(
            "current-vo" to PropertyFormat.String,
            // The picture's display size, its turn and its crop, as the output has them (MpvState.shownPicture).
            "video-out-params" to PropertyFormat.String,
            // A GL vo's render target: what the display gets from it (EngineState.outputDynamicRange).
            "video-target-params" to PropertyFormat.String,
            "osd-dimensions" to PropertyFormat.String,
            // The subtitle shown: whether the style's own place applies to it (SubtitleStyle.position).
            "current-tracks/sub/codec" to PropertyFormat.String,
            // mpv-build's: vo_mediacodec cannot show the decoded frames and the video chain waits for a vo switch.
            "vo-format-rejected" to PropertyFormat.Flag,
            // An automatic value set later (a profile, input.conf, a script) takes the engine's list too (androidHwdec).
            "hwdec" to PropertyFormat.String,
        )

        private val ids = AtomicInteger()

        /** The engines not released yet, which the app's memory pressure reaches ([trimMemory]). */
        private val live = CopyOnWriteArraySet<MpvPlayerEngine>()

        /**
         * Android's memory pressure (`ComponentCallbacks2.onTrimMemory`'s level; `onLowMemory` as
         * `TRIM_MEMORY_RUNNING_LOW`), from the application: every live engine narrows its demuxer cache
         * ([DemuxerBudget.forTrimLevel]). From Android 14 the system reports none while the app is in the foreground, and
         * an engine samples the memory itself while a file plays. Any thread.
         */
        public fun trimMemory(level: Int) {
            for (engine in live) engine.onTrimMemory(level)
        }

        private const val MIB = 1024L * 1024

        /**
         * The bundled FFmpeg's MediaCodec decoder options: the Java MediaCodec wrapper (`ndk_codec=0`, the only one
         * that reads crop rectangles below API 28), asynchronous where the platform is trusted to be (API 31+,
         * Media3's threshold), realtime priority, and per file the Dolby Vision decoder routing ([dv]; FFmpeg's own
         * defaults until the first file decides).
         */
        private fun decoderOptions(sdkInt: Int, dv: GpuVoPolicy.DvDecoderOptions? = null): String = buildList {
            add("ndk_codec=0")
            if (sdkInt >= Build.VERSION_CODES.S) add("async=1")
            add("priority=0")
            if (dv != null) {
                add("dolby_vision=${if (dv.dolbyVision) 1 else 0}")
                add("dv_p7_mode=${dv.p7Mode}")
            }
        }.joinToString(",")

        private fun yesNo(value: Boolean) = if (value) "yes" else "no"
    }

    private val appContext = context.applicationContext
    private val log = options.log
    private val extraOptions = options.extraOptions
    private val userConfig = options.userConfig
    private val subtitleFonts = options.subtitleFonts ?: AndroidSubtitleFonts(appContext)
    private val engineId = ids.incrementAndGet()

    /** The [executor]'s thread: [properties] called on it reads at once instead of waiting on itself. */
    @Volatile private var executorThread: Thread? = null
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mpv-engine-$engineId").also { executorThread = it }
    }

    /**
     * Whether the user's mpv.conf `vd-lavc-o` text goes with the engine's own decoder options
     * ([MpvUserConfig.decoderOptions]): off once mpv refused the two together at start ([initialize]).
     */
    @Volatile private var mergesDecoderConfig = true

    /**
     * mpv's `volume-max`, which [setVolume] stays within: [AndroidEngineOptions.volumeMax], or a mpv.conf line's that mpv
     * took, read from mpv once it started; executor.
     */
    private var volumeMax = options.volumeMax

    /** The OSD plane's share of its view's size ([MpvVideoView]). */
    internal val osdRenderScale: Double = options.osdRenderScale

    /** What the decoder makes of Dolby Vision Profile 7 ([GpuVoPolicy.DV_CONVERSION_MODES]); from the next file's routing. */
    @Volatile private var dvConversionMode = options.dolbyVisionConversion.mpv

    /** The output's hold on the next file's video decoder ([holdDecoder]). */
    private val decoderHolds = DecoderHoldGate()

    /**
     * The load each of mpv's playlist entries belongs to: what mpv's file events and hooks count for. Every mpv
     * callback runs on its event lane, threads named `mpv-engine-events-<n>`, one at a time in mpv's order.
     */
    private val loadEntries = LoadEntries(deliveryLane("mpv-engine-events-$engineId")) { e ->
        log.w(TAG, e) { "Handling an mpv callback failed" }
    }

    private val decoderHoldTokens = AtomicLong()

    /** The device's memory (`ActivityManager.MemoryInfo.totalMem`), 0 where unknown. */
    private val totalMemBytes = memoryInfo()?.totalMem ?: 0L

    /**
     * The demuxer cache the session comes back to while the file's cache is Automatic ([DemuxerBudget.forDeviceMemory],
     * else the file's own; null for a cache the setting sizes) and the one it holds now, narrowed under memory
     * pressure; executor.
     */
    private val deviceBudget = DemuxerBudget.forDeviceMemory(totalMemBytes)
    private var steadyBudget: DemuxerBudget? = null
    private var appliedBudget: DemuxerBudget? = null
    private var lastNarrowAtMs = 0L
    private var lastPressureSampleAtMs = 0L

    /** The walk back to [steadyBudget] while the budget is narrowed ([scheduleBudgetRestore]); executor. */
    private var budgetRestore: ScheduledFuture<*>? = null
    private val released = AtomicBoolean()

    private val contentFds = AndroidContentFds(appContext)

    /** The first file decided the GL vo's surface colorspace for the session ([decideHdrSurface]); executor. */
    private var hdrSurfaceDecided = false

    /**
     * Open once a released engine's mpv holds none of its host's Surfaces: the teardown moved it to the placeholder, or
     * mpv is gone.
     */
    private val hostSurfacesReleased = CountDownLatch(1)

    // Published by the main thread, read on the executor.
    @Volatile private var videoSurface: Surface? = null
    @Volatile private var videoGeneration = 0L
    @Volatile private var osdSurface: Surface? = null
    @Volatile private var osdGeneration = 0L
    @Volatile private var surfaceSize: String? = null
    @Volatile private var surfaceAspect: Double? = null
    @Volatile private var viewportAspect: Double? = null
    @Volatile private var videoRect: String? = null
    @Volatile private var host: MpvVideoView? = null

    /** The latest layout, from any thread; the host lays the plane out by it. */
    @Volatile private var videoLayout = VideoLayout.DEFAULT

    // Published by the delivery lane / executor for a (re)binding host.
    @Volatile private var shownPicture: ShownPicture? = null

    /** The device's subtitle plane leaves the bars transparent ([osdPlaneOptions]), but for a crop's: [letterboxFilled]. */
    @Volatile private var transparentLetterbox = false
    private var letterboxFilled = false

    /** mpv draws with GL, for a route ([appliedGpuVo]) or by its own `vo` ([ownGlVo]), as the host was told; executor. */
    private var gpuVoActive = false
    @Volatile private var surfaceHints = SurfaceHints(sdr = !options.hdrOutput)

    /** The frame-rate vote on the real video Surface; guarded by stateLock, like the state it follows. */
    private val frameRateVote = SurfaceFrameRateVote(::setSurfaceFrameRate)

    /** The vote may switch the display even where that blanks it ([setFrameRateSwitching]). */
    @Volatile private var frameRateChangeAlways = false

    // Confined to the executor.
    private var player: MpvPlayer? = null

    /** The ambient lighting shader the app asked for ([setAmbientLighting]), null for off (executor). */
    private var ambientShader: String? = null

    /** Ambient lighting on [player] (executor). */
    private val ambientLighting = MpvAmbientLighting(
        set = { name, value -> mpvCall(name) { it.setProperty(name, value) } },
        command = ::mpvCommand,
        log = log,
    )

    /** The app's shaders on [player], after mpv.conf's (executor; [setShaders]). */
    private val shaderList = MpvShaderList(::mpvCommand)

    /** mpv.conf lists shaders of its own: the session stays on the GL vo for them ([GpuVoPolicy.REASON_SHADERS]). */
    private var confShaders = false

    /** Why mpv didn't start ([initialize]): with no mpv to play, each [load] fails with it. */
    private var initFailure: EngineError? = null
    private var placeholder: MpvPlaceholderSurface? = null

    /** mpv's `display-fps-override`: the default display's refresh rate as last set ([followDisplayRate]). */
    private var appliedDisplayFps: Float? = null
    private var attachedVideo: Surface? = null
    private var attachedVideoGeneration = -1L
    private var attachedOsd: Surface? = null
    private var attachedOsdGeneration = -1L
    private var appliedSurfaceSize: String? = null
    private var appliedVideoRect: String? = null
    private var pausedForSurfaceLoss = false
    private var videoOutputFailed = false
    private val gpuVoReasons = LinkedHashSet<String>()
    private var appliedGpuVo: String? = null

    /**
     * mpv draws with GL though no route asked for it: mpv.conf or an option names that vo, or the plane's failed and mpv
     * went on to the next of [VIDEO_OUTPUT] ([followVideoOutput]).
     */
    private var ownGlVo = false

    private val onVideoPlane get() = appliedGpuVo == null && !ownGlVo

    /** The layout's mpv properties as last written, and whether that layout runs past the surface. */
    private val appliedLayout = HashMap<String, String>()
    private var layoutOverflows = false

    /**
     * mpv turns the current picture by a quarter, or shows a part of its coded frame: a stretch counts both
     * ([VideoLayout.properties]).
     */
    private var pictureSideways = false
    private var pictureCrop: PictureCrop? = null

    /** The route's passthrough formats as last reported ([setAudioPassthrough]), for `audio-spdif`. */
    private var passthroughCodecs = emptyList<String>()

    /** The engine writes `audio-spdif`: neither mpv.conf nor [extraOptions] set it. */
    private val spdifOwned = userConfig.appWrites("audio-spdif") && "audio-spdif" !in extraOptions

    /**
     * The audio options and the speed, applied in an order that never hands a bitstream to the filter, a fold or
     * another speed (executor).
     */
    private val audio = AudioStateReconciler(
        normalizationFilter = ANDROID_LOUDNESS_NORMALIZATION_FILTER,
        // None where mpv.conf or extraOptions set it, which stay: the app's passthrough is then never in effect.
        codecs = { if (spdifOwned) passthroughCodecs.joinToString(",") else "" },
        warn = { message, e -> log.w(TAG, e) { "mpv $message" } },
    ) { name, value ->
        // The speed is the player's own; the filter, the channels and passthrough yield to mpv.conf's.
        if (name != "speed" && !userConfig.appWrites(name)) return@AudioStateReconciler
        checkNotNull(player).setProperty(name, value)
        if (name != "speed") log.i(TAG) { "$name=${value.ifEmpty { "(none)" }}" }
    }

    /**
     * The current file's video rate (`demux-fps`) and its hardware decoder's advertised maximum at its size, set in
     * `on_preloaded`: with the speed, the operating rate the decoder is told ([DecoderOperatingRate]).
     */
    private var decoderContentFps: Double? = null
    private var decoderMaxFps: Int? = null

    /**
     * The latest subtitle style, the controls' lift, the picture's frame in the subtitle plane (`osd-dimensions`) and
     * the shown subtitle's codec, which `sub-pos` combines ([applySubtitlePosition]).
     */
    private var subtitleStyle = SubtitleStyle.DEFAULT
    private var controlsLift = 0.0
    private var subtitleFrame = SubtitleFrame.SCREEN
    private var subtitleCodec: String? = null

    /** mpv option -> the default it had before the cheap render tier replaced it; empty while the tier is off. */
    private val cheapRenderRestore = LinkedHashMap<String, String>()
    private var cheapRenderTierActive = false

    /** Per-file reasons holding `hwdec` at `no`; the session's own value is parked meanwhile. */
    private val hwdecHoldReasons = LinkedHashSet<String>()
    private var parkedHwdec: String? = null

    /** The `hwdec` the file loaded last asked for (the session's own value). */
    private var requestedHwdec: String? = null

    /** `dolby-vision-profile` of the current file's video track, set in `on_preloaded`; read on the delivery lane. */
    @Volatile private var pendingDoviProfile: Int? = null

    // Guarded by stateLock. onState runs under it, so listeners see states in order.
    private val stateLock = Any()
    private var listener: PlayerEngineListener? = null

    /**
     * Each file's lifecycle and the state mpv's properties make ([MpvLifecycle]). Its hold ([MpvLifecycle.hold]) is the
     * output's while the display switches mode ([holdForDisplay]): mpv is paused and the state reports buffering, its
     * `paused` the pause the viewer asked for, which the release leaves.
     */
    private val lifecycle = MpvLifecycle(log)

    /**
     * Where the picture goes ([MpvState.androidOutputRange]): the video plane or a GL vo, the display's HDR formats,
     * a Dolby Vision decoder, the compositor's SDR headroom.
     */
    private data class PictureOutput(
        val videoPlane: Boolean,
        val displayHdr: Set<DynamicRange>,
        val dolbyVisionDecoder: Boolean,
        val sdrHeadroom: Boolean,
    )

    /**
     * The last `video-target-params` and where the picture goes ([refreshPictureOutput]; null until the first refresh):
     * with the frames' transfer ([MpvLifecycle.transfer]), what [EngineState.outputDynamicRange] is made of.
     */
    private var targetParams: String? = null
    private var pictureOutput: PictureOutput? = null

    /** `video-params` reported an HDR transfer since the current file started ([GpuVoPolicy.hardwareDroppedHdr]). */
    private var hdrTransferSeen = false

    /**
     * File events a refusal applied for the load current again ([MpvLifecycle.keepOutgoing]), not told to the app yet:
     * the event lane tells them ([tellKept]) before any file event it handles after the refusal, so each of mpv's
     * events is told once and in mpv's order.
     */
    private val untoldKept = ArrayList<MpvLifecycle.KeptEvents>()

    /**
     * A load mpv hasn't been sent ([id] and [request]), with the one it replaced that mpv hasn't been sent either
     * ([replaced]) and the subtitles that waited for the replaced load's file ([outgoingSubtitles]): a refusal of this
     * load gives them back ([keepPlayingFile]).
     */
    private class UnsentLoad(
        val id: Long,
        val request: LoadRequest,
        val replaced: UnsentLoad?,
        val outgoingSubtitles: List<List<String>>,
    )

    /** The current load's `sub-add` commands, held until its file is open ([onLoadFileOpen]); executor-confined. */
    private val subtitles = LoadSubtitles { args -> mpvCall("sub-add") { it.command(*args.toTypedArray()) } }

    /** A load waiting for the bound host's first video Surface; executor-confined. */
    private var pendingLoad: UnsentLoad? = null

    /** The file mpv took last, which a live reload sends again ([reloadLive]); executor-confined. */
    private var sentRequest: LoadRequest? = null

    /** The live reload scheduled last ([onLiveEnd]), the only one that can still be due. */
    @Volatile private var lastReload: LiveEnd.Reload? = null

    /** A live reload whose delay passed while the bound host had no video Surface; executor-confined. */
    private var pendingReload: LiveEnd.Reload? = null

    /**
     * The current file decodes on a Dolby Vision decoder ([applyDvRouting]), which hands the video plane a Dolby
     * Vision picture; executor-confined.
     */
    private var dolbyVisionDecoder = false

    /**
     * The current file is Dolby Vision P5 on a decoder that converts it ([applyDvRouting]). Such a decoder converts for
     * the plane alone: into the GL vo it hands the unconverted base layer (Shield, Google TV Streamer) or doesn't start
     * (Amlogic), and the boxes that have one can't decode 4K in software. So the file stays on the plane, without the
     * shaders and the ambient lighting that run only on the GL vo; executor-confined.
     */
    private var p5NeedsPlane = false

    /** The hook of a P5 file waiting for the plane ([continueOnPlane]): lets mpv go on; executor-confined. */
    private var planeHook: (() -> Unit)? = null

    /** The [statsClock] tick while the playback info shows ([setStatsWanted]); written on the executor. */
    @Volatile private var statsTick: ScheduledFuture<*>? = null

    /** A stats reading waits on the executor: a busy executor gets one, not a backlog. */
    private val statsReadQueued = AtomicBoolean()

    /** The [statsClock] tick while a file is loaded ([watchDecodeStall]); written on the executor. */
    @Volatile private var stallTick: ScheduledFuture<*>? = null

    /** A stall check waits on the executor: a busy executor gets one, not a backlog. */
    private val stallCheckQueued = AtomicBoolean()

    /** How long [checkDecodeStall]'s looks have been the same; executor-only. */
    private val stallClock = GpuVoPolicy.DecodeStallClock()

    /** The current file's decoder stalled once and was replaced by a new one ([checkDecodeStall]); executor-only. */
    private var stallRetried = false

    /** mpv's `time-pos` as last reported. */
    @Volatile
    private var shownPosition = 0.0

    /** [shownPosition] at [checkDecodeStall]'s last look; executor-only. */
    private var stallPosition = -1.0

    /** [args] as a command on [player], false when there's none or mpv refuses it (logged). */
    private fun mpvCommand(args: List<String>): Boolean = mpvCall(args.joinToString(" ")) { it.command(*args.toTypedArray()) }

    /** [call] on [player], false when there's none or mpv refuses it (logged). */
    private inline fun mpvCall(what: String, call: (MpvPlayer) -> Unit): Boolean {
        val p = player ?: return false
        return try {
            call(p)
            true
        } catch (e: MpvException) {
            log.w(TAG, e) { "mpv $what failed" }
            false
        }
    }

    /** An engine write after mpv started: skipped where a line of the user's mpv.conf sets [name] ([MpvUserConfig.appWrites]). */
    private fun MpvPlayer.setAppProperty(name: String, value: String) {
        if (userConfig.appWrites(name)) setProperty(name, value)
    }

    /** Tells the app's [MpvEngineEvents] of a moment; one that throws is logged. */
    private inline fun event(name: String, call: (MpvEngineEvents) -> Unit) {
        val events = options.events ?: return
        try {
            call(events)
        } catch (e: Exception) {
            log.e(TAG, e) { "The app's $name event handler threw" }
        }
    }

    /**
     * Applies [request] ([audio]) and tells the app's events the state mpv took ([MpvEngineEvents.onAudioState]), the
     * one kept when mpv refused a write, whose error goes on to the caller.
     */
    private fun reconcileAudio(request: AudioStateReconciler.Request) {
        try {
            audio.reconcile(request)
        } finally {
            val applied = audio.accepted
            event("audio state") { it.onAudioState(applied) }
        }
    }

    // PlayerEngine

    /**
     * With a host bound ([MpvVideoView]) and no video Surface from it yet, the file opens once that Surface is
     * attached: opening on the placeholder would make the fork vo repoint a decoder mid-initialization.
     */
    override fun load(request: LoadRequest): Long {
        event("load") { it.onLoad() }
        val id = lifecycle.nextLoadId()
        decoderHolds.onLoad(id)
        submit("load") {
            publish {
                frameRateVote.onLoad()
                load(id, request.live)
                initFailure?.let { fail(it) }
            }
            // A load still waiting is replaced, but a refusal of this one gives it back.
            val unsent = UnsentLoad(id, request, replaced = pendingLoad, outgoingSubtitles = subtitles.replaced())
            if (host != null && !onRealSurface()) {
                pendingLoad = unsent
                return@submit
            }
            pendingLoad = null
            loadFile(unsent)
        }
        return id
    }

    /** Opens [load]'s file ([openFile]); a decoder hold armed for it is answered when mpv never took the file. */
    private fun loadFile(load: UnsentLoad) {
        var opened = false
        try {
            opened = openFile(load)
        } finally {
            if (!opened) decoderHolds.onLoadRefused(load.id)
        }
    }

    /**
     * Sends [load]'s file to mpv ([sendFile]). One that is refused fails with the reason, then the file mpv plays on is
     * current again ([MpvLifecycle.keepOutgoing]), or the load it replaced that mpv was never sent goes to mpv in turn
     * ([keepPlayingFile]). True once mpv took the file.
     */
    private fun openFile(load: UnsentLoad): Boolean = sendFile(load.id, load.request) { error ->
        publish { fail(error) }
        keepPlayingFile(load)
    }

    /**
     * The live stream ended ([MpvLifecycle.takeLiveEnd]): its reload goes to mpv once its delay passed, or mpv pauses at
     * the end. Any thread, under stateLock.
     */
    private fun onLiveEnd(end: LiveEnd) {
        when (end) {
            is LiveEnd.Reload -> {
                lastReload = end
                statsClock.schedule({ submit("live reload") { reloadLive(end) } }, end.delayMs, TimeUnit.MILLISECONDS)
            }
            // Not once a load queued before it replaced the stream: that file would open paused.
            LiveEnd.Pause -> submit("live end") {
                if (synchronized(stateLock) { lifecycle.state.eof }) player?.setProperty("pause", true)
            }
        }
    }

    /** Sends the live stream's file again if [reload] is still due; like a load, never while the host has no Surface. */
    private fun reloadLive(reload: LiveEnd.Reload) {
        // A replaced stream's delay can pass after the current one's: it must not take that one's place below.
        if (reload !== lastReload) return
        pendingReload = reload.takeIf { host != null && !onRealSurface() }
        if (pendingReload != null) return
        val request = sentRequest ?: return
        val id = synchronized(stateLock) { lifecycle.state.loadId.takeIf { lifecycle.reload(reload) } } ?: return
        subtitles.reopening()
        sendFile(id, request) { error -> publish { fail(error) } }
    }

    /**
     * The file's values as mpv's properties ([MpvLoad]; the stream ring within the device's cap,
     * [DemuxerBudget.streamRingCapBytes]), then a plain loadfile: the files mpv opens from this one's playlist keep
     * them. A `content://` document opens as a descriptor mpv takes over (`fdclose://`): mpv can't open the URI. A value
     * ([MpvLoad.refusalFailsLoad]), header list or loadfile mpv refuses, or a document that doesn't open, refuses the
     * file, and [refused] gets the reason: nothing replaced the file mpv plays. A refused playback default is only
     * logged. True once mpv took the file.
     */
    private fun sendFile(id: Long, request: LoadRequest, refused: (EngineError) -> Unit): Boolean {
        val p = player ?: return false
        val fd = if (request.url.startsWith(CONTENT_SCHEME)) {
            try {
                contentFds.open(request.url)
            } catch (e: Exception) {
                log.w(TAG, e) { "Opening ${request.url} failed" }
                refused(EngineError(log.redact("The file can't be opened: ${e.message}"), kind = EngineErrorKind.OPEN))
                return false
            }
        } else {
            null
        }
        // mpv never took the descriptor.
        fun refuse(e: Throwable): Boolean {
            fd?.let(contentFds::close)
            // mpv-build's MpvException carries no error code to tell the kind by.
            refused(EngineError(log.redact(e.message ?: "loadfile failed")))
            return false
        }
        try {
            applyFileOptions(p, request.options, request.live)
            decideHdrSurface(p, request)
            if (request.headers.isEmpty()) {
                p.command(*MpvLoad.CLEAR_HEADERS.toTypedArray())
            } else {
                p.setProperty("http-header-fields", MpvLoad.headerFields(request.headers))
            }
            val fileProperties = MpvLoad.fileProperties(
                request,
                DemuxerBudget.streamRingCapBytes(totalMemBytes),
                UNCACHED_ROOTS,
                cacheForced = userConfig["cache"] == "yes",
            ) + synchronized(stateLock) { lifecycle.fileProperties }
            for ((name, value) in fileProperties) {
                if (MpvLoad.refusalFailsLoad(name)) p.setAppProperty(name, value) else mpvCall(name) { it.setAppProperty(name, value) }
            }
        } catch (e: Exception) {
            return refuse(e)
        }
        // mpv's events of the entry loadfile creates wait for it ([LoadEntries]), and go on once the engine took the
        // outcome: the load's own state set and onLoadfile told, or the playing file current again. However that ends.
        return loadEntries.issue(id, { p.command("loadfile", if (fd != null) "fdclose://$fd" else request.url, "replace") }) { outcome ->
            outcome.fold(
                onSuccess = {
                    sentRequest = request
                    event("loadfile") { it.onLoadfile() }
                    true
                },
                onFailure = ::refuse,
            )
        }
    }

    /**
     * After [refused], the file mpv plays on is current again ([MpvLifecycle.keepOutgoing]), with the file events mpv
     * reported of it meanwhile, which answered nothing then: the event lane tells the app of them ([tellKept]). When
     * the load current again is one mpv was never sent ([UnsentLoad.replaced]), it goes to mpv now, or once the host's
     * Surface comes.
     */
    private fun keepPlayingFile(refused: UnsentLoad) {
        publish {
            val kept = keepOutgoing()
            if (MpvLifecycle.KeptEvent.STARTED in kept.events) hdrTransferSeen = false
            untoldKept += kept
        }
        subtitles.refused(refused.outgoingSubtitles)
        // The refused load may have written its own demuxer.
        if (synchronized(stateLock) { lifecycle.isFileLoaded }) onLoadFileOpen()
        loadEntries.deliverInOrder { tellKept(synchronized(stateLock) { takeKept() }) }
        refused.replaced?.let { givenBack ->
            pendingLoad = givenBack
            // After this load's own refusal has run its course; a newer load meanwhile replaces it again.
            submit("given-back load") { if (host == null || onRealSurface()) runPendingLoad() }
        }
    }

    /**
     * The current load's file is open: a demuxer it asked for by name ([LoadRequest.demuxerFormat]) is not for what mpv
     * opens beside it, as the hls one refuses a subtitle file. The next load, a live reload too, writes its own. The
     * subtitles that waited for the file follow. Executor.
     */
    private fun onLoadFileOpen() {
        mpvCall("demuxer-lavf-format") { it.setAppProperty("demuxer-lavf-format", "") }
        subtitles.opened()
    }

    /** What [untoldKept] holds, now emptied; under stateLock. */
    private fun takeKept(): List<MpvLifecycle.KeptEvents> = untoldKept.toList().also { untoldKept.clear() }

    /** Tells the app of [kept]'s file events, each once and in order ([tellTo]), on the event lane. */
    private fun tellKept(kept: List<MpvLifecycle.KeptEvents>) {
        for (k in kept) k.tellTo { name, call -> event(name, call) }
    }

    /**
     * The file's decoding and cache options ([MpvLoad.decodingOptions]), written before its loadfile and each only when
     * it changes: a `hwdec` write re-creates the playing file's decoder. An Automatic cache is the session's budget
     * ([appliedBudget]), recorded once mpv took the writes: a budget mpv refuses (a negative size) fails its load and
     * leaves the session's as it was, instead of narrowing every later file's to it, which mpv would refuse too. An
     * [extraOptions] entry of the same name wins, and so does a mpv.conf line. While a per-file hold keeps `hwdec` at
     * `no`, the file's value is parked for the hold to give back.
     */
    private fun applyFileOptions(p: MpvPlayer, options: PlaybackOptions, live: Boolean) {
        val hwdec = extraOptions["hwdec"] ?: userConfig["hwdec"]?.let(::androidHwdec) ?: options.hwdec
        requestedHwdec = hwdec
        val steady = if (options.cacheAutomatic) deviceBudget ?: DemuxerBudget(options.demuxerMaxBytes, options.demuxerMaxBackBytes) else null
        val budget = steady?.let { appliedBudget?.narrowedTo(it) ?: it }
        val decoding = MpvLoad.decodingOptions(options, live) + if (budget != null) budgetOptions(budget) else emptyMap()
        for ((name, value) in decoding) {
            when {
                name in extraOptions -> Unit
                // A mpv.conf value keeps the effective one the hold or remap parked, as an unheld load yields to it.
                name == "hwdec" && parkedHwdec != null -> if (userConfig.appWrites(name)) parkedHwdec = value
                p.getString(name) != value -> p.setAppProperty(name, value)
            }
        }
        steadyBudget = steady
        appliedBudget = budget
        log.i(TAG) {
            "File options: hwdec=$hwdec demuxer-max-bytes=${decoding["demuxer-max-bytes"]} " +
                "demuxer-max-back-bytes=${decoding["demuxer-max-back-bytes"]} deinterlace=${decoding["deinterlace"]}"
        }
    }

    private fun budgetOptions(budget: DemuxerBudget) = mapOf(
        "demuxer-max-bytes" to budget.aheadBytes.toString(),
        "demuxer-max-back-bytes" to budget.backBytes.toString(),
    )

    /**
     * Narrows the demuxer cache for memory pressure at [level] ([DemuxerBudget.forTrimLevel]; read-ahead in seconds of
     * the playing stream, [DemuxerBudget.streamByteRate]) and starts the walk back ([scheduleBudgetRestore]). mpv frees
     * what the smaller bounds leave over at once. Only narrows; a file with the setting's own cache keeps it.
     */
    private fun narrowBudget(level: Int) {
        val p = player ?: return
        val steady = steadyBudget ?: return
        val current = appliedBudget ?: return
        val rate = DemuxerBudget.streamByteRate(
            cachedBytes = p.getString("demuxer-cache-state/fw-bytes")?.toLongOrNull() ?: 0L,
            cachedSeconds = p.getDouble("demuxer-cache-duration") ?: 0.0,
            fileBytes = p.getString("file-size")?.toLongOrNull() ?: 0L,
            fileSeconds = p.getDouble("duration") ?: 0.0,
        )
        val wanted = DemuxerBudget.forTrimLevel(steady, level, rate) ?: return
        lastNarrowAtMs = SystemClock.elapsedRealtime()
        val next = current.narrowedTo(wanted)
        if (next == current) return
        writeBudget(p, next, "trim level $level (stream ${rate / 1000} kB/s)")
        scheduleBudgetRestore()
    }

    private fun onTrimMemory(level: Int) {
        submit("memory trim") { narrowBudget(level) }
    }

    /**
     * Android's memory pressure where it no longer reports it (API 34, [DemuxerBudget.pressureLevel]): sampled every
     * [DemuxerBudget.PRESSURE_POLL_MS] while a file is loaded, with the stall check's tick ([queueStallCheck]; executor).
     */
    private fun samplePressure() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || steadyBudget == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPressureSampleAtMs < DemuxerBudget.PRESSURE_POLL_MS) return
        lastPressureSampleAtMs = now
        val memory = memoryInfo() ?: return
        DemuxerBudget.pressureLevel(memory.availMem, memory.threshold, memory.lowMemory)?.let(::narrowBudget)
    }

    /**
     * Walks the budget back toward [steadyBudget] a rung per [DemuxerBudget.RESTORE_POLL_MS], each step only once
     * [DemuxerBudget.RESTORE_QUIET_MS] passed since the last narrowing and the memory allows it
     * ([DemuxerBudget.canWiden]); ends at the steady budget, or when a file's cache is the setting's own.
     */
    private fun scheduleBudgetRestore() {
        if (budgetRestore != null) return
        budgetRestore = statsClock.scheduleWithFixedDelay({
            submit("demuxer budget restore") { restoreBudgetStep() }
        }, DemuxerBudget.RESTORE_POLL_MS, DemuxerBudget.RESTORE_POLL_MS, TimeUnit.MILLISECONDS)
    }

    private fun restoreBudgetStep() {
        val p = player ?: return
        val current = appliedBudget
        val steady = steadyBudget
        val next = if (current != null && steady != null) current.widenedToward(steady) else null
        if (current == null || next == null) {
            budgetRestore?.cancel(false)
            budgetRestore = null
            return
        }
        if (SystemClock.elapsedRealtime() - lastNarrowAtMs < DemuxerBudget.RESTORE_QUIET_MS) return
        val memory = memoryInfo() ?: return
        if (!current.canWiden(next, memory.availMem, memory.threshold, memory.lowMemory)) return
        writeBudget(p, next, "memory recovered (${memory.availMem / MIB} MiB free, threshold ${memory.threshold / MIB} MiB)")
    }

    private fun writeBudget(p: MpvPlayer, budget: DemuxerBudget, why: String) {
        appliedBudget = budget
        for ((name, value) in budgetOptions(budget)) {
            if (name !in extraOptions) p.setAppProperty(name, value)
        }
        log.i(TAG) { "Demuxer budget ${budget.aheadBytes / MIB} MiB ahead, ${budget.backBytes / MIB} MiB back: $why" }
    }

    private fun memoryInfo(): ActivityManager.MemoryInfo? =
        appContext.getSystemService(ActivityManager::class.java)?.let { manager -> ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) } }

    private fun onRealSurface(): Boolean = attachedVideo != null && attachedVideo !== placeholder?.surface

    override fun setPaused(paused: Boolean) {
        submit("pause") {
            // An explicit choice wins over the automatic resume after a surface loss.
            pausedForSurfaceLoss = false
            // Held for a display switch: the choice is the release's to apply.
            if (synchronized(stateLock) { lifecycle.held }) {
                publish { hold(paused) }
            } else {
                player?.setProperty("pause", paused)
            }
        }
    }

    /**
     * Holds the video decoder of the file the next [load] opens at `on_preloaded`, once the demuxer has read the file
     * and before any decoder exists, so the display can switch for it first ([DecoderHold]): a decoder made before an
     * HDMI mode switch can stay bound to the old mode. Any thread; arm it right before the load: the hold is that
     * load's. The hold answers the file's video as its container declares it (`demux-fps`, its size), or null when
     * nothing was held: the load failed before mpv opened the file, the file failed before the hook, a newer hold or
     * load came first, or the engine was released. The decoder opens on [DecoderHold.release], at the latest
     * [DECODER_HOLD_TIMEOUT_MS] later.
     */
    public fun holdDecoder(): DecoderHold {
        val token = decoderHoldTokens.incrementAndGet()
        val declared = CompletableDeferred<VideoInfo?>()
        decoderHolds.arm(token) { declared.complete(it) }
        return object : DecoderHold {
            override suspend fun video(): VideoInfo? = declared.await()

            override fun release() = decoderHolds.release(token)
        }
    }

    /**
     * Keeps the hook [id] of [p]'s file (its `on_preloaded`) waiting until [hold] is released or
     * [DECODER_HOLD_TIMEOUT_MS] passed, then lets mpv go on, on the executor (before a teardown queued after it).
     */
    private fun continueAfterRelease(p: MpvPlayer, id: Long, hold: DecoderHoldGate.Hold, track: MpvState.VideoTrack) {
        val started = System.nanoTime()
        val done = AtomicBoolean()
        lateinit var timeout: ScheduledFuture<*>
        fun goOn(released: Boolean) {
            if (!done.compareAndSet(false, true)) return
            timeout.cancel(false)
            decoderHolds.finish(hold)
            val heldMs = (System.nanoTime() - started) / 1_000_000
            log.i(TAG) {
                if (released) "Video decoder held $heldMs ms for the display (${track.fps} fps, ${track.width}x${track.height})"
                else "Display not ready after $heldMs ms; opening the video decoder"
            }
            // Once the engine is released its teardown destroys mpv, the waiting hook with it.
            submit("decoder hold end") { continueOnPlane(p, id) }
        }
        timeout = statsClock.schedule({ goOn(released = false) }, DECODER_HOLD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        hold.released.invokeOnCompletion { goOn(released = true) }
    }

    /**
     * Lets mpv go on from the hook [id] of [p]'s file, whose decoder then opens on the output there is. A P5 file that
     * needs the plane ([p5NeedsPlane]) waits for a GL vo to make way first, whose switch waits for the OSD Surface
     * ([applyGpuVoTarget]); after [DECODER_HOLD_TIMEOUT_MS] it takes the plane without one. A host or video Surface
     * that goes or comes meanwhile switches again ([switchForPlaneHook]); executor.
     */
    private fun continueOnPlane(p: MpvPlayer, id: Long) {
        if (!p5NeedsPlane || appliedGpuVo == gpuVoTarget() || videoOutputFailed) {
            p.continueHook(id)
            return
        }
        val hook = { p.continueHook(id) }
        planeHook = hook
        statsClock.schedule(
            { submit("plane wait end") { if (planeHook === hook) applyGpuVoTarget(awaitOsd = false) } },
            DECODER_HOLD_TIMEOUT_MS,
            TimeUnit.MILLISECONDS,
        )
        // The host or the video Surface may have changed since the switch was asked for (a hold for the display).
        applyGpuVoTarget()
    }

    private fun switchForPlaneHook() {
        if (planeHook != null) applyGpuVoTarget()
    }

    private fun runPlaneHook() {
        val hook = planeHook ?: return
        planeHook = null
        hook()
    }

    /**
     * Holds playback while the display switches mode ([held]), so the picture doesn't go blank under the sound: the
     * output host's call, from any thread. mpv pauses and the state reports buffering, with [EngineState.paused] the
     * viewer's own; a pause or play asked for meanwhile ([setPaused]) is what the release leaves. Released, playback
     * goes on unless the viewer paused (once the video Surface is back, if it went meanwhile). The frame-rate vote stands
     * through the hold, since the display switches for it: [withdrawFrameRateVote] takes it back.
     */
    public fun holdForDisplay(held: Boolean) {
        submit("display hold") {
            val p = player ?: return@submit
            if (held == synchronized(stateLock) { lifecycle.held }) return@submit
            if (held) {
                // A pause for a lost Surface is the engine's, not the viewer's: the release resumes it.
                val paused = p.getFlag("pause") == true && !pausedForSurfaceLoss
                pausedForSurfaceLoss = false
                publish { hold(paused) }
                p.setProperty("pause", true)
                log.i(TAG) { "Display hold: paused at ${p.getString("time-pos")} s while the display switches${if (paused) " (the viewer's pause kept)" else ""}" }
            } else {
                // While held, the state's pause is the viewer's.
                val paused = synchronized(stateLock) { lifecycle.state.paused }
                publish { endHold(paused) }
                when {
                    paused -> Unit
                    onRealSurface() -> p.setProperty("pause", false)
                    else -> pausedForSurfaceLoss = true
                }
                log.i(TAG) { "Display hold released at ${p.getString("time-pos")} s: ${if (paused) "stays paused" else "plays"}" }
            }
        }
    }

    /**
     * Starts the hardware decoder over against the display's new mode, before a hold for the switch is released
     * ([holdForDisplay]): a seek to where playback is, which resets the decoder as `drop-buffers` does but keeps what
     * is read ahead (on a live stream, where the cache still holds the position). A live position gone from the cache
     * drops the buffers instead, so playback goes on from what the stream sends next.
     */
    public fun refreshDecoder() {
        submit("decoder refresh") {
            val p = player ?: return@submit
            val state = synchronized(stateLock) { lifecycle.state }
            if (!state.loaded) return@submit
            val position = state.positionSeconds
            val start = state.cacheStartSeconds
            val end = state.cacheEndSeconds
            // A live file's position may be gone from the cache.
            if (sentRequest?.live != true || (start != null && end != null && position in start..end)) {
                p.command("seek", String.format(Locale.ROOT, "%.3f", position), "absolute+exact")
                log.i(TAG) { "Decoder refreshed after the display switch: seek to $position s" }
            } else {
                p.command("drop-buffers")
                log.i(TAG) { "Decoder refreshed after the display switch: $position s no longer cached, buffers dropped" }
            }
        }
    }

    override fun seek(seconds: Double, exact: Boolean) {
        submit("seek") {
            player?.command("seek", String.format(Locale.ROOT, "%.3f", seconds), if (exact) "absolute+exact" else "absolute+keyframes")
        }
    }

    /** Passthrough leaves before any speed but 1 and comes back after 1 ([audio]). */
    override fun setSpeed(speed: Double) {
        if (!speed.isFinite()) return
        submit("speed") {
            val p = player ?: return@submit
            reconcileAudio(audio.requestRate(speed.coerceIn(MIN_SPEED, MAX_SPEED)))
            applyOperatingRate(p)
        }
    }

    override fun setSubtitleDelay(seconds: Double) {
        if (!seconds.isFinite()) return
        submit("subtitle delay") {
            player?.setProperty("sub-delay", seconds)
            player?.setProperty("secondary-sub-delay", seconds)
        }
    }

    override fun setAudioDelay(seconds: Double) {
        if (!seconds.isFinite()) return
        submit("audio delay") { player?.setProperty("audio-delay", seconds) }
    }

    override fun setSubtitleLift(fraction: Double) {
        if (!fraction.isFinite()) return
        submit("subtitle lift") {
            controlsLift = fraction
            applySubtitlePosition()
        }
    }

    /**
     * The style's properties, its margins ([applyVideoLayout]) and position; a property mpv refuses is logged and
     * skipped. Another font gets a fonts directory with its files (`sub-fonts-dir`) unless mpv.conf sets one: libass
     * reads the directory as a subtitle track starts, so a system font picked while one plays shows from the next track
     * or video on.
     */
    override fun setSubtitleStyle(style: SubtitleStyle) {
        submit("subtitle style") {
            val fontChanged = style.font != subtitleStyle.font
            subtitleStyle = style
            val p = player ?: return@submit
            if (fontChanged && userConfig.appWrites("sub-fonts-dir")) {
                try {
                    p.setProperty("sub-fonts-dir", subtitleFonts.directory(style.font ?: AndroidSubtitleFonts.BUNDLED_FAMILY).absolutePath)
                } catch (e: Exception) {
                    log.w(TAG, e) { "The fonts for ${style.font} couldn't be set up; the subtitles keep the last ones" }
                }
            }
            for ((name, value) in style.properties(engineFont = AndroidSubtitleFonts.BUNDLED_FAMILY)) {
                mpvCall("$name=$value") { it.setAppProperty(name, value) }
            }
            applyVideoLayout()
            applySubtitlePosition()
        }
    }

    /** Text subtitles may use the margins: the style asks for it, or the picture runs past the surface. */
    private fun subtitleMargins() = subtitleStyle.useMargins || layoutOverflows

    /** `sub-pos` for the latest style and controls, in the screen with margins and in the picture without (executor). */
    private fun applySubtitlePosition() {
        val frame = if (subtitleMargins()) SubtitleFrame.SCREEN else subtitleFrame
        player?.setAppProperty("sub-pos", subtitleStyle.position(controlsLift, frame, subtitleCodec).toString())
    }

    override fun setVideoLayout(layout: VideoLayout) {
        videoLayout = layout
        host?.onVideoLayout(layout)
        submit("video layout") { applyVideoLayout() }
    }

    /**
     * The layout's mpv properties for the host's shape ([VideoLayout.properties]), each written when it changes. On the
     * plane the host sizes the picture and these place the subtitles and OSD to match (the aspect override gives a
     * stretch its display size, `dwidth`×`dheight`); a GL vo lays the picture out by them. Text subtitles go by the
     * picture, or by the surface (`sub-use-margins`) where the style asks for it or the picture runs past the surface,
     * so they stay on screen.
     */
    private fun applyVideoLayout() {
        val p = player ?: return
        val layout = videoLayout
        val properties = layout.properties(viewportAspect ?: surfaceAspect, pictureSideways, pictureCrop) +
            ("sub-use-margins" to yesNo(subtitleStyle.useMargins || layout.overflows))
        for ((name, value) in properties) {
            if (appliedLayout[name] == value) continue
            if (mpvCall("$name=$value") { it.setAppProperty(name, value) }) appliedLayout[name] = value
        }
        if (layout.overflows != layoutOverflows) {
            layoutOverflows = layout.overflows
            applySubtitlePosition()
        }
        log.i(TAG) { "Video layout: ${layout.fit} zoom=${layout.zoom} $properties" }
    }

    /**
     * mpv's `glsl-shaders`, a session option that stays for the files after this one: the app's shaders after the ones
     * mpv.conf lists ([MpvShaderList]). The video plane renders no user shaders, so a non-empty list holds the session
     * on the GL vo ([GpuVoPolicy.REASON_SHADERS]), which no file change clears; an empty one lets it back onto the plane.
     * A file that needs the plane ([p5NeedsPlane]) plays there without them.
     */
    override fun setShaders(paths: List<String>) {
        submit("shaders") {
            if (player == null) return@submit
            shaderList.set(paths)
            ambientLighting.afterShadersRebuilt()
            log.i(TAG) { "glsl-shaders: ${paths.size} file(s)" }
            setGpuVoRequirement(GpuVoPolicy.REASON_SHADERS, paths.isNotEmpty() || confShaders)
        }
    }

    /**
     * Ambient lighting ([MpvAmbientLighting]): its shader runs on the GL vo, so while it is on the session holds that
     * ([REASON_AMBIENT_LIGHTING]), which lays the picture out across the whole view. A file that needs the plane
     * ([p5NeedsPlane]) plays there without it.
     */
    override fun setAmbientLighting(shaderPath: String?) {
        submit("ambient lighting") {
            ambientShader = shaderPath
            setGpuVoRequirement(REASON_AMBIENT_LIGHTING, shaderPath != null)
            if (!p5NeedsPlane) ambientLighting.set(shaderPath)
            log.i(TAG) { "Ambient lighting: ${if (shaderPath != null) "on" else "off"}" }
        }
    }

    /** [ANDROID_LOUDNESS_NORMALIZATION_FILTER] in mpv's `af` (empty for off), with passthrough out of its way. */
    override fun setAudioNormalization(enabled: Boolean) {
        submit("audio normalization") {
            if (player != null) reconcileAudio(audio.requestNormalization(enabled))
        }
    }

    override fun setAudioChannels(channels: AudioChannels, downmix: Downmix) {
        submit("audio channels") {
            if (player != null) reconcileAudio(audio.requestChannels(channels, downmix))
        }
    }

    /** Android routes the audio itself: no devices are reported, so none is picked. */
    override fun setAudioDevice(name: String): Unit = Unit

    /**
     * Reads the stats at once and then every [MPV_STATS_INTERVAL_MS] while [wanted] ([MpvState.stats]): a [statsClock]
     * tick queues each reading on the executor. The display's mode comes from the platform.
     */
    override fun setStatsWanted(wanted: Boolean) {
        submit("stats") {
            if (wanted == (statsTick != null)) return@submit
            if (wanted) {
                // None after the teardown (a call racing release) or without a player.
                if (player == null) return@submit
                readStats()
                statsTick = statsClock.scheduleWithFixedDelay({ queueStatsReading() }, MPV_STATS_INTERVAL_MS, MPV_STATS_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } else {
                statsTick?.cancel(false)
                statsTick = null
                publish { stats(null) }
            }
        }
    }

    /** A [statsClock] tick: queues a reading unless one still waits; a released engine's tick stops itself. */
    private fun queueStatsReading() {
        if (!statsReadQueued.compareAndSet(false, true)) return
        val queued = submit("stats reading") {
            statsReadQueued.set(false)
            if (statsTick != null) readStats()
        }
        if (!queued) statsTick?.cancel(false)
    }

    /**
     * Reads and publishes the stats (executor); a reading while a load waits for its file to start is the replaced
     * file's, which the lifecycle drops.
     */
    private fun readStats() {
        val p = player ?: return
        val reading = MpvState.stats(p::getString, p::getDouble, displayMode()).copy(dolbyVision = dolbyVisionStats(p))
        publish { stats(reading) }
    }

    /**
     * What decodes the file's Dolby Vision ([GpuVoPolicy.dvRoute]): the DV decoder, the bare base layer or gpu-next
     * reshaping. The track's profile is the bitstream's DOVI record: a file without one reports nothing.
     */
    private fun dolbyVisionStats(p: MpvPlayer): DolbyVisionStats? {
        val profile = pendingDoviProfile ?: return null
        val route = GpuVoPolicy.dvRoute(
            profile,
            p.getString("vd-lavc-o"),
            MediaCodecQuery.dvDecoderCandidates,
            p.getString("hwdec-current"),
            p.getString("current-vo"),
        )
        return DolbyVisionStats(sourceProfile = profile, route = DolbyVisionRoute.of(route?.id))
    }

    /** The default display's current mode, its size as well as its rate (mpv's `display-fps` is our override). */
    private fun displayMode(): MpvState.DisplayMode? {
        val mode = defaultDisplay()?.mode ?: return null
        // The decimal the float stands for (59.94, not 59.939998626708984).
        return MpvState.DisplayMode(mode.physicalWidth, mode.physicalHeight, mode.refreshRate.toString().toDouble())
    }

    /** The HDR formats the default display takes ([DisplayHdr.hdrTypes]). */
    private fun displayHdr(): Set<DynamicRange> = buildSet {
        for (type in DisplayHdr.hdrTypes(appContext)) {
            when (type) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> add(DynamicRange.DOLBY_VISION)
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> add(DynamicRange.HDR10)
                Display.HdrCapabilities.HDR_TYPE_HLG -> add(DynamicRange.HLG)
            }
        }
    }

    /** Within 0 and the session's `volume-max` ([volumeMax]); mpv refuses a volume above it instead of clamping it. */
    override fun setVolume(volume: Double) {
        if (!volume.isFinite()) return
        submit("volume") { player?.setProperty("volume", volume.coerceIn(0.0, volumeMax)) }
    }

    override fun setMuted(muted: Boolean) {
        submit("mute") { player?.setProperty("mute", muted) }
    }

    override fun selectTrack(kind: TrackKind, id: Long?) {
        val property = when (kind) {
            TrackKind.VIDEO -> "vid"
            TrackKind.AUDIO -> "aid"
            TrackKind.SUBTITLE -> "sid"
        }
        submit("track selection") { player?.setProperty(property, id?.toString() ?: "no") }
    }

    override fun selectSecondSubtitle(id: Long?) {
        submit("second subtitle") { player?.setProperty("secondary-sid", id?.toString() ?: "no") }
    }

    override fun addSubtitle(url: String, title: String?, lang: String?) {
        submit("subtitle") {
            subtitles.add(buildList {
                add("sub-add")
                add(url)
                add("auto")
                if (title != null || lang != null) add(title.orEmpty())
                if (lang != null) add(lang)
            })
        }
    }

    /**
     * Saves a screenshot with its subtitles to mpv's `screenshot-directory` (unset on Android: an app that offers
     * screenshots sets it, through [AndroidEngineOptions.extraOptions] or mpv.conf).
     */
    override fun screenshot(onResult: (saved: Boolean) -> Unit) {
        val queued = submit("screenshot") {
            val saved = mpvCall("screenshot") { it.command("screenshot", "subtitles") }
            onResult(saved)
        }
        if (!queued) onResult(false)
    }

    override fun stop() {
        submit("stop") {
            publish { stop() }
            player?.command("stop")
        }
    }

    override fun subtitleSeek(forward: Boolean) {
        submit("sub-seek") { player?.command("sub-seek", if (forward) "1" else "-1") }
    }

    /**
     * Android routes the audio itself: no output list. HDR output switches while playing from API 35, where the
     * video Surface's headroom can drop to SDR. Dolby Vision conversion follows from the next file's routing.
     */
    override val features: EngineFeatures = EngineFeatures(
        hdrControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM,
        dolbyVisionConversion = true,
    )

    override fun setDolbyVisionConversion(mode: DolbyVisionConversion) {
        dvConversionMode = mode.mpv
    }

    override fun setListener(listener: PlayerEngineListener?) {
        synchronized(stateLock) {
            this.listener = listener
            lifecycle.republish()
            lifecycle.publishable()?.let(::tell)
        }
    }

    /** The engine's latest state: the listener's with the position mpv reported last. */
    public val currentState: EngineState get() = synchronized(stateLock) { lifecycle.state }

    /**
     * HDR output as the app has it: off caps the video Surface's HDR headroom at SDR (API 35+, [MpvVideoView]) and,
     * below API 35, moves HDR video to the GL vo, where mpv tone-maps it ([applyToneMapRoute]). The bound
     * [MpvVideoView] applies it now and to every Surface it creates later; a view bound later gets it on binding.
     * Always taken.
     */
    override fun setHdrOutput(enabled: Boolean, onResult: (applied: Boolean) -> Unit) {
        val hints = SurfaceHints(sdr = !enabled)
        surfaceHints = hints
        submit("picture output") { refreshPictureOutput() }
        host?.onSurfaceHints(hints)
        submit("tone-map route") { applyToneMapRoute() }
        onResult(true)
    }

    /**
     * How the engine's frame-rate vote may switch the display (API 31+): only where the switch is seamless
     * ([seamlessOnly], the default), or even where it blanks the screen for a moment. The vote is the presented frame
     * rate times the speed while playback runs (Android 11+), as Media3 places it ([SurfaceFrameRateVote]); it stands
     * while a display hold, a seek or the cache keeps playback waiting, and goes with the viewer's pause, the end, the
     * Surface and [withdrawFrameRateVote]. The system's own "match content frame rate" setting decides whether the display
     * follows. Any thread.
     */
    public fun setFrameRateSwitching(seamlessOnly: Boolean) {
        if (frameRateChangeAlways == !seamlessOnly) return
        frameRateChangeAlways = !seamlessOnly
        synchronized(stateLock) { frameRateVote.revote() }
    }

    /**
     * Clears the frame-rate vote ([setFrameRateSwitching]) until the next [load], so a display that switched for it goes
     * back to its own mode: for a player that waits for that before it leaves, with playback held ([holdForDisplay]).
     * Any thread.
     */
    public fun withdrawFrameRateVote() {
        submit("frame-rate vote withdrawal") { synchronized(stateLock) { frameRateVote.withdraw() } }
    }

    /**
     * How bright subtitles are drawn over HDR video, for a TV that shows them too bright there: [percent] (0–100) of
     * their sRGB values, so 50 leaves about a fifth of the light. 100, the default, changes nothing, and nothing changes
     * their opacity or how they look over SDR video. It takes effect at once, a paused picture included, and outlives
     * files. Only the video plane has it (mpv-build's `vo-mediacodec-osd-hdr-brightness`): on the GL vo mpv.conf's
     * `sub-hdr-peak` does this with `vo=gpu-next`. Any thread.
     */
    public fun setHdrSubtitleBrightness(percent: Int) {
        val value = percent.coerceIn(0, 100).toString()
        submit("HDR subtitle brightness") {
            mpvCall("vo-mediacodec-osd-hdr-brightness=$value") { it.setAppProperty("vo-mediacodec-osd-hdr-brightness", value) }
        }
    }

    /**
     * The compressed formats (`ac3`, `eac3`, `dts`, `dts-hd`, `truehd`) the audio route takes undecoded
     * ([supportedPassthroughCodecs] reads them from the device); empty decodes everything. mpv's `audio-spdif` lists
     * them while the audio is neither normalized, mixed down to stereo nor played at another speed than 1, which need
     * decoded PCM: while normalized, a route that changes its formats mid-playback leaves `audio-spdif` empty, so no
     * bitstream reaches the `af` filter. A change while playing reopens the audio output, and the video waits for it;
     * [AndroidEngineOptions.audioPassthrough] has the route's formats in place before the first file opens. Whether the
     * playing audio goes out undecoded is [EngineState.audioPassthrough], from the output's format: mpv decodes a codec
     * the list doesn't name, and falls back to decoding when AudioTrack refuses the bitstream.
     */
    public fun setAudioPassthrough(codecs: List<String>) {
        submit("audio passthrough") {
            passthroughCodecs = codecs
            if (player != null) reconcileAudio(audio.requestPassthrough(codecs.isNotEmpty()))
        }
    }

    /**
     * Diagnostics for test reports: reads [names] as strings on the engine's thread, null for a property mpv has no
     * value for. Empty when the engine is released or busy for longer than [timeoutMs] (a surface handoff). Blocks
     * the caller, so never call it on the main thread. Called on the engine's executor (an [MpvEngineEvents] method
     * told there), it reads at once rather than wait on itself; mpv's callbacks ([MpvEngineEvents.onFileOpened],
     * [MpvEngineEvents.onPlaying]) run on the delivery lane, which may wait on the executor.
     */
    public fun properties(names: List<String>, timeoutMs: Long = 1_000): Map<String, String?> {
        if (Thread.currentThread() === executorThread) return names.associateWith { player?.getString(it) }
        val read = FutureTask { names.associateWith { player?.getString(it) } }
        try {
            executor.execute(read)
        } catch (e: RejectedExecutionException) {
            return emptyMap()
        }
        return try {
            read.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            emptyMap()
        } catch (e: ExecutionException) {
            emptyMap()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            emptyMap()
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        live.remove(this)
        // An armed hold is answered; a held decoder goes, its hook continued ahead of the teardown.
        decoderHolds.close()
        statsTick?.cancel(false)
        stallTick?.cancel(false)
        submit("demuxer budget restore stop") { budgetRestore?.cancel(false) }
        event("released") { it.onReleased() }
        appContext.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        synchronized(stateLock) { listener = null }
        host = null
        // Per-session isolation: the teardown blocks only this engine's own thread, and on a wedged decoder may
        // never return; a Surface destruction waits only for its first step, the move to the placeholder.
        try {
            executor.execute(::teardown)
        } catch (e: RejectedExecutionException) {
            hostSurfacesReleased.countDown()
        }
        executor.shutdown()
    }

    // Surfaces (main thread)

    /** `SurfaceHolder.Callback.surfaceCreated` of the video SurfaceView. */
    public fun attachSurface(surface: Surface) {
        videoGeneration += 1
        videoSurface = surface
        submit("surface attach") { syncSurfaces() }
    }

    /**
     * `SurfaceHolder.Callback.surfaceDestroyed` of the video SurfaceView: moves mpv to the placeholder surface and
     * returns once it has let go of this one, or after [SURFACE_HANDOFF_TIMEOUT_MS]. Playback pauses until a real
     * surface returns, then resumes if this pause was the engine's.
     */
    public fun detachSurface() {
        videoSurface = null
        handOff("surface detach")
    }

    /** `surfaceCreated` of the `vo=mediacodec` subtitle/OSD plane: a transparent SurfaceView above the video. */
    public fun attachOsdSurface(surface: Surface) {
        osdGeneration += 1
        osdSurface = surface
        submit("OSD attach") {
            syncSurfaces()
            // A return to the plane waits for its OSD Surface.
            if (appliedGpuVo != gpuVoTarget()) applyGpuVoTarget()
        }
    }

    /** `surfaceDestroyed` of the OSD plane; same contract as [detachSurface]. */
    public fun detachOsdSurface() {
        osdSurface = null
        handOff("OSD detach")
    }

    /** `surfaceChanged` of the video SurfaceView; GL video outputs size their drawable from it. */
    public fun setSurfaceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surfaceSize = "${width}x$height"
        surfaceAspect = width.toDouble() / height
        submit("surface size") {
            applySurfaceSize()
            // A host without a viewport of its own (no MpvVideoView): a stretch takes the surface's shape.
            if (viewportAspect == null) applyVideoLayout()
        }
    }

    /** The host's size (main thread; [MpvVideoView]'s, which the plane's surface is laid out in): a stretch's shape. */
    internal fun setViewportSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val aspect = width.toDouble() / height
        if (aspect == viewportAspect) return
        viewportAspect = aspect
        submit("viewport size") { applyVideoLayout() }
    }

    internal fun setVideoRect(rect: VideoRectPolicy.Rect) {
        val value = rect.propertyValue()
        if (value == videoRect) return
        videoRect = value
        submit("video rectangle") { applyVideoRect() }
    }

    /** Binds the view that hosts this engine's Surfaces (main thread). Unbinding opens a load still waiting for it. */
    internal fun bindHost(host: MpvVideoView?) {
        this.host = host.takeUnless { released.get() }
        shownPicture?.let { host?.onPicture(it) }
        // In the order of the outputs' own changes: read here, a change meanwhile would reach the host before the old value.
        if (host != null) submit("host output") { if (this.host === host) host.onGpuVo(gpuVoActive) }
        host?.onSurfaceHints(surfaceHints)
        host?.onVideoLayout(videoLayout)
        host?.onVideoTall(synchronized(stateLock) { lifecycle.state.video?.tall == true })
        submit("plane wait") { switchForPlaneHook() }
        if (host == null) submit("pending load") { runPendingLoad() }
    }

    private fun runPendingLoad() {
        pendingReload?.let(::reloadLive)
        val load = pendingLoad ?: return
        pendingLoad = null
        loadFile(load)
    }

    private fun handOff(reason: String) {
        if (released.get()) {
            awaitHostSurfacesReleased()
            return
        }
        val retired = CountDownLatch(1)
        val queued = submit(reason) {
            try {
                syncSurfaces(onRetired = retired::countDown)
            } finally {
                retired.countDown()
            }
        }
        if (!queued) {
            awaitHostSurfacesReleased()
            return
        }
        try {
            if (!retired.await(SURFACE_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.w(TAG) { "Surface handoff ($reason) unacknowledged after ${SURFACE_HANDOFF_TIMEOUT_MS}ms; it stays queued" }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** A Surface destroyed after [release]: the teardown's first step moves mpv off it ([teardown]). */
    private fun awaitHostSurfacesReleased() {
        try {
            if (!hostSurfacesReleased.await(SURFACE_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.e(TAG) { "Teardown did not move mpv off the destroyed surface within ${SURFACE_HANDOFF_TIMEOUT_MS}ms" }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // Executor

    /** Queues [block] on the executor; false once the engine is released. */
    private fun submit(name: String, block: () -> Unit): Boolean = try {
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                log.w(TAG, e) { "mpv $name failed" }
            }
        }
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    /**
     * Creates mpv: [COMMON_MPV_OPTIONS] first, then Android's, the user's mpv.conf after the engine's own and the
     * app's [extraOptions] last. Its TLS trusts the app's roots ([TrustedRoots]) and its subtitles get the fonts
     * directory ([AndroidSubtitleFonts]); either failing fails the engine, as mpv not starting does: every [load] then
     * fails with the reason.
     */
    private fun initialize() {
        try {
            val surface = MpvPlaceholderSurface.create()
            placeholder = surface
            val displayFps = displayRefreshRate()
            val caFile = options.tlsCaFile ?: TrustedRoots.pemFile(appContext.cacheDir).path
            val fontsDirectory = subtitleFonts.directory(subtitleStyle.font ?: AndroidSubtitleFonts.BUNDLED_FAMILY)
            // The GL vo's compiled shader programs, kept across playbacks: with them, Anime4K's first frame came about
            // 1.3 s sooner on a Fire TV Stick 4K.
            val shaderCache = File(appContext.cacheDir, "mpv-shaders").apply { mkdirs() }
            val p = MpvPlayer.create(appContext, callbacks) {
                // The options every engine sets first; Android's own, the user's and a test run's after them win.
                for ((name, value) in COMMON_MPV_OPTIONS) setOption(name, value)
                // The roots the app's HTTPS trusts, for COMMON_MPV_OPTIONS' tls-verify.
                setOption("tls-ca-file", caFile)
                setOption("vo", VIDEO_OUTPUT)
                setOption("gpu-context", "android")
                setOption("opengl-es", "yes")
                setOption("hwdec-codecs", HWDEC_CODECS)
                val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.takeUnless { it == Build.UNKNOWN } else null
                val planeOptions = osdPlaneOptions(soc, Build.HARDWARE, Build.MANUFACTURER, options.tv)
                for ((name, value) in planeOptions) setOption(name, value)
                transparentLetterbox = planeOptions[LETTERBOX_FILL] == "no" && LETTERBOX_FILL !in extraOptions
                for ((name, value) in DECODER_QUEUE_OPTIONS) setOption(name, value)
                // AV1 film grain stays in the decoder: gpu-next's GLES raster grain renders luma upside-down.
                setOption("vd-lavc-film-grain", "cpu")
                setOption("gpu-shader-cache-dir", shaderCache.path)
                if (displayFps != null) setOption("display-fps-override", displayFps.toString())
                setOption("ao", "audiotrack,opensles")
                setOption("volume-max", options.volumeMax.toString())
                setOption("sub-fonts-dir", fontsDirectory.absolutePath)
                setOption("sub-font", subtitleStyle.font ?: AndroidSubtitleFonts.BUNDLED_FAMILY)
                // The bundled family draws what a picked font lacks (Chinese, Japanese, Korean in a Latin font).
                setOption("sub-fallback-font", AndroidSubtitleFonts.BUNDLED_FAMILY)
                // On an upright phone the surface is the whole screen and the video a band across it: text subtitles
                // sized by the screen came out about three times the video's size, below the band. Sized and placed by
                // the video (as the Apple engine on iOS), they keep the video's proportions on every screen shape, and
                // `sub-pos` moves them by shares of the picture: the controls' lift is the part of them over it
                // (subtitleFrame, from osd-dimensions). The style's margins (and a picture running past the surface,
                // applyVideoLayout) place them by the screen instead. A TV is always landscape and the screen's shape is
                // the one subtitles are authored for: sized by the video, a letterboxed film's text shrinks with its
                // picture, so a TV keeps mpv's sizing by the screen (as the Apple engine on tvOS); `sub-pos` still
                // places them in the picture.
                if (!options.tv) setOption("sub-scale-with-window", "no")
                setOption("sub-use-margins", yesNo(subtitleStyle.useMargins))
                options.logLevel?.let(::setLogLevel)
                // The user's mpv.conf after the engine's own options; every later engine write yields to it
                // (setAppProperty). The decoder options after it: the engine's with the user's own, or the engine's
                // alone where mpv refuses the user's text, as it refused (and logged) the line itself.
                for ((name, value) in userConfig.options) setOption(name, value)
                val ownDecoderOptions = decoderOptions(Build.VERSION.SDK_INT)
                try {
                    setOption(MpvUserConfig.DECODER_OPTIONS, userConfig.decoderOptions(ownDecoderOptions))
                } catch (e: MpvException) {
                    log.w(TAG, e) { "mpv.conf's ${MpvUserConfig.DECODER_OPTIONS} refused; the engine's own decoder options apply" }
                    mergesDecoderConfig = false
                    setOption(MpvUserConfig.DECODER_OPTIONS, ownDecoderOptions)
                }
                for ((name, value) in extraOptions) setOption(name, value)
            }
            player = p
            volumeMax = p.getDouble("volume-max") ?: options.volumeMax
            // Before any load reaches this executor: the first file opens its audio with the route's formats.
            if (options.audioPassthrough && spdifOwned) {
                passthroughCodecs = supportedPassthroughCodecs(appContext)
                mpvCall("audio-spdif at the start") { reconcileAudio(audio.requestPassthrough(passthroughCodecs.isNotEmpty())) }
            }
            // mpv.conf's effective value, before any file has a decoder to re-create.
            remapAutomaticHwdec(p)
            event("started") { it.onStarted() }
            appliedDisplayFps = displayFps
            for (name in MpvLifecycle.DOUBLES) p.observeProperty(name, PropertyFormat.Double)
            for (name in MpvLifecycle.FLAGS) p.observeProperty(name, PropertyFormat.Flag)
            for (name in MpvLifecycle.TEXTS) p.observeProperty(name, PropertyFormat.String)
            for ((name, format) in OBSERVED) p.observeProperty(name, format)
            log.i(TAG) {
                "mpv started: ${totalMemBytes / MIB} MiB of memory, demuxer budget " +
                    "${deviceBudget?.let { "${it.aheadBytes / MIB}/${it.backBytes / MIB} MiB" } ?: "the files' own"}, volume-max $volumeMax"
            }
            // Before the host shows the OSD plane; what mpv then opens is reported (`current-vo`).
            followVideoOutput(p.getString("vo"))
            // mpv always holds a valid Surface: the placeholder until the host's first surfaceCreated.
            syncSurfaces()
            // Shaders mpv.conf lists run on the GL vo alone, as the app's own do (setShaders): moved there once mpv
            // holds a Surface.
            confShaders = !p.getString("glsl-shaders").isNullOrEmpty()
            if (confShaders) setGpuVoRequirement(GpuVoPolicy.REASON_SHADERS, true)
        } catch (e: Throwable) {
            // A native library that doesn't load (an ABI the AAR lacks) is a LinkageError: the same failure here.
            if (e !is Exception && e !is LinkageError) throw e
            log.e(TAG, e) { "mpv initialization failed" }
            val error = EngineError(log.redact("mpv initialization failed: ${e.message}"))
            initFailure = error
            publish { fail(error) }
        }
    }

    /**
     * Moves mpv to the placeholder, as a surface loss does, then terminates it. A Surface destroyed after [release]
     * waits for the move alone: termination first joins the decoder thread, which a hardware decoder draining at the
     * end of a paused file holds a second per output dequeue, and then frees the codec, the audio track and the video
     * output.
     */
    private fun teardown() {
        val p = player
        player = null
        budgetRestore?.cancel(false)
        budgetRestore = null
        if (p != null && letGoOfHostSurfaces(p)) hostSurfacesReleased.countDown()
        event("terminate") { it.onTerminate() }
        try {
            // Blocks through decoder and video-output teardown. The MediaCodec vo can hold a Surface until final
            // decoder teardown, so the placeholder is only closed once this returns.
            p?.close()
            placeholder?.close()
            placeholder = null
        } catch (e: Exception) {
            // A failed close is not permission to free a Surface a producer may still use.
            log.w(TAG, e) { "mpv close failed" }
        } finally {
            hostSurfacesReleased.countDown()
        }
    }

    /** False when mpv may still hold a host Surface: the move failed, and only the termination lets go of it. */
    private fun letGoOfHostSurfaces(p: MpvPlayer): Boolean {
        val placeholderSurface = placeholder?.surface ?: return false
        if ((attachedVideo == null || attachedVideo === placeholderSurface) && attachedOsd == null) return true
        return try {
            p.attachSurfaces(placeholderSurface, null, 0L, osdGeneration)
            attachedVideo = placeholderSurface
            synchronized(stateLock) { frameRateVote.onSurfaceChanged(null) }
            attachedOsd = null
            true
        } catch (e: Exception) {
            log.w(TAG, e) { "Teardown could not move mpv to the placeholder; the host's surfaces wait for its termination" }
            false
        }
    }

    private fun displayRefreshRate(): Float? = defaultDisplay()?.mode?.refreshRate?.takeIf { it > 0f }

    /**
     * A vote of [rate] (0 for none) on [surface] ([SurfaceFrameRateVote]): a fixed source, switching only seamlessly
     * unless the app allows more ([setFrameRateSwitching]). `Surface.setFrameRate` came with Android 11.
     */
    private fun setSurfaceFrameRate(surface: Surface, rate: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !surface.isValid) return
        val compatibility = if (rate == 0f) Surface.FRAME_RATE_COMPATIBILITY_DEFAULT else Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
        val always = frameRateChangeAlways
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val strategy = if (always) Surface.CHANGE_FRAME_RATE_ALWAYS else Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                surface.setFrameRate(rate, compatibility, strategy)
            } else {
                surface.setFrameRate(rate, compatibility)
            }
            log.i(TAG) { "Frame rate vote: ${if (rate > 0f) "$rate fps${if (always) ", always" else ""}" else "none"}" }
        } catch (e: IllegalStateException) {
            // The Surface was abandoned between the validity check and the call.
            log.w(TAG, e) { "Frame rate vote $rate failed" }
        } catch (e: IllegalArgumentException) {
            log.w(TAG, e) { "Frame rate vote $rate refused" }
        }
    }

    /** The Dolby Vision conversion as the options and the display decide it ([GpuVoPolicy.dvRouting]). */
    private fun dvRouting(): GpuVoPolicy.DvRouting =
        GpuVoPolicy.dvRouting(dvConversionMode, DisplayHdr.supportsDolbyVision(appContext), options.dolbyVisionOutput)

    /**
     * The default display's mode changes under a playback once the video's rate is known: the system follows the
     * video Surface's frame-rate vote (`Surface.setFrameRate`, API 30+), or the window's preferred mode forces it on a
     * TV, after mpv started at the old rate (the output host holds playback through the switch, [holdForDisplay]).
     * Main thread.
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val rate = displayRefreshRate() ?: return
            submit("display rate") { followDisplayRate(rate) }
        }
    }

    /** `display-fps-override` at the display's [rate], which mpv times frames and their drops by (executor). */
    private fun followDisplayRate(rate: Float) {
        val p = player ?: return
        if (rate == appliedDisplayFps) return
        p.setAppProperty("display-fps-override", rate.toString())
        appliedDisplayFps = rate
    }

    private fun defaultDisplay(): Display? = appContext.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    /**
     * Binds mpv to the current Surfaces: the host's video Surface when there is one, else the placeholder; the OSD
     * plane only with a real video Surface on the plane. [onRetired] fires as soon as the Surfaces mpv held before
     * are released — the barrier a `surfaceDestroyed` caller waits for — before any pause or resume write.
     */
    private fun syncSurfaces(onRetired: () -> Unit = {}) {
        val p = player ?: return
        val placeholderSurface = placeholder?.surface ?: return
        if (videoOutputFailed) return
        val real = videoSurface?.takeIf { it.isValid }
        val video = real ?: placeholderSurface
        val videoGen = if (real != null) videoGeneration else 0L
        val osd = if (real != null && onVideoPlane) osdSurface?.takeIf { it.isValid } else null
        val osdGen = osdGeneration
        val wasReal = attachedVideo != null && attachedVideo !== placeholderSurface
        val videoChanged = video !== attachedVideo || videoGen != attachedVideoGeneration
        val changed = videoChanged || osd !== attachedOsd || (osd != null && osdGen != attachedOsdGeneration)
        if (changed) {
            try {
                parkingVideoForRebuild(p) { p.attachSurfaces(video, osd, videoGen, osdGen) }
            } catch (e: Exception) {
                failVideoOutput(e)
                return
            }
            attachedVideo = video
            attachedVideoGeneration = videoGen
            attachedOsd = osd
            attachedOsdGeneration = osdGen
            appliedSurfaceSize = null
            appliedVideoRect = null
            log.i(TAG) { "Surfaces attached: video=${if (real != null) "real#$videoGen" else "placeholder"} osd=${if (osd != null) "#$osdGen" else "none"}" }
        }
        onRetired()
        synchronized(stateLock) { frameRateVote.onSurfaceChanged(real) }
        if (real == null) {
            if (wasReal && p.getFlag("pause") == false) {
                p.setProperty("pause", true)
                pausedForSurfaceLoss = true
            }
            switchForPlaneHook()
            return
        }
        applySurfaceSize()
        applyVideoRect()
        if (pausedForSurfaceLoss) {
            pausedForSurfaceLoss = false
            // Held for a display switch meanwhile: the hold's release plays on.
            if (!synchronized(stateLock) { lifecycle.held }) p.setProperty("pause", false)
        } else if (videoChanged && appliedGpuVo == null && p.getString("dwidth") != null && p.getFlag("pause") == true) {
            // The video plane shows only what the decoder renders into it: a Surface that arrives while paused (back
            // from Home or a stopped picture-in-picture) stays black until playback goes on. An exact seek to the
            // current position decodes the shown frame into it again. On a GL vo of mpv's own choice too: what the
            // hand-over makes of its `vo` list shows only later.
            p.command("seek", "0", "relative+exact")
            log.i(TAG) { "Paused on a new video Surface: the frame redrawn" }
        }
        runPendingLoad()
    }

    private fun failVideoOutput(error: Exception) {
        log.e(TAG, error) { "mpv video output failed" }
        videoOutputFailed = true
        publish { fail(EngineError(log.redact("Video output failed: ${error.message}"), kind = EngineErrorKind.DECODE)) }
    }

    private fun applySurfaceSize() {
        val p = player ?: return
        if (attachedVideo == null || attachedVideo === placeholder?.surface) return
        val size = surfaceSize ?: return
        if (size == appliedSurfaceSize) return
        p.setProperty("android-surface-size", size)
        appliedSurfaceSize = size
    }

    /** The picture's bounds in the OSD plane, so the plane's subtitles and margins line up with the video. */
    private fun applyVideoRect() {
        val p = player ?: return
        if (!onVideoPlane || attachedOsd == null) return
        val rect = videoRect ?: return
        if (rect == appliedVideoRect) return
        p.setProperty("vo-mediacodec-video-rect", rect)
        appliedVideoRect = rect
    }

    /** Paints the bars where a crop's cut-off part lies in them, on a device that leaves them transparent ([cropLetterboxFill]). */
    private fun applyLetterboxFill() {
        if (!transparentLetterbox) return
        val fill = cropLetterboxFill(shownPicture?.crop != null, synchronized(stateLock) { lifecycle.state.outputDynamicRange })
        if (fill == letterboxFilled) return
        if (mpvCall(LETTERBOX_FILL) { it.setAppProperty(LETTERBOX_FILL, yesNo(fill)) }) letterboxFilled = fill
    }

    private fun setGpuVoRequirement(reason: String, active: Boolean) {
        val changed = if (active) gpuVoReasons.add(reason) else gpuVoReasons.remove(reason)
        if (!changed) return
        logVideoRoute()
        applyGpuVoTarget()
    }

    /** Holds the file on the plane, its shaders and ambient lighting left out, or lets it go where they run again. */
    private fun setP5NeedsPlane(needed: Boolean) {
        if (needed == p5NeedsPlane) return
        p5NeedsPlane = needed
        logVideoRoute()
        applyGpuVoTarget()
        ambientLighting.set(if (needed) null else ambientShader)
    }

    private fun gpuVoTarget(): String? = gpuVoTarget(gpuVoReasons, p5NeedsPlane)

    private fun logVideoRoute() {
        log.i(TAG) {
            "Video route: ${appliedGpuVo ?: "mediacodec"} -> ${gpuVoTarget() ?: "mediacodec"} " +
                "(reasons=$gpuVoReasons${if (p5NeedsPlane) ", P5 on its decoder" else ""})"
        }
    }

    /**
     * Moves the session between the video plane and a GL vo. The `vo` switch rebuilds the video chain on the Surface
     * mpv already holds; the plane gets its OSD Surface back in the same write, and a host waiting to show the OSD
     * plane again retries from [attachOsdSurface]. Without [awaitOsd] the plane comes up with no OSD Surface yet, which
     * [syncSurfaces] attaches when it does.
     */
    private fun applyGpuVoTarget(awaitOsd: Boolean = true) {
        val target = gpuVoTarget()
        if (target == appliedGpuVo || videoOutputFailed) return runPlaneHook()
        val p = player ?: return
        val placeholderSurface = placeholder?.surface ?: return
        val video = attachedVideo ?: placeholderSurface
        val onReal = video !== placeholderSurface
        val osd = if (target == null && onReal) osdSurface?.takeIf { it.isValid } else null
        val currentHost = host
        if (awaitOsd && target == null && onReal && osd == null && currentHost != null) {
            // Show the OSD plane first; its surfaceCreated comes back here.
            currentHost.onGpuVo(false)
            return
        }
        try {
            parkingVideoForRebuild(p) { p.attachSurfaces(video, osd, attachedVideoGeneration, osdGeneration, target ?: "mediacodec") }
        } catch (e: Exception) {
            failVideoOutput(e)
            runPlaneHook()
            return
        }
        attachedOsd = osd
        attachedOsdGeneration = osdGeneration
        appliedGpuVo = target
        ownGlVo = false
        refreshPictureOutput()
        appliedSurfaceSize = null
        appliedVideoRect = null
        gpuVoActive = target != null
        applyRenderTier(p, glVoActive = target != null)
        if (target != null && p.getString("vid").let { it == null || it == "no" }) {
            // A failed chain deselects video before this switch; re-select it by id.
            val videoTrack = synchronized(stateLock) { lifecycle.state.tracks.firstOrNull { it.kind == TrackKind.VIDEO } }
            if (videoTrack != null) p.setProperty("vid", videoTrack.id.toString())
        }
        applySurfaceSize()
        applyVideoRect()
        host?.onGpuVo(target != null)
        runPlaneHook()
    }

    /**
     * Follows the output mpv has when no route chose it ([ownGlVo]): the host lays the Surface out for the plane or for a
     * GL vo, and laid out for the wrong one a cropped picture is fitted twice. [vo] null: none is open, the last stays.
     */
    private fun followVideoOutput(vo: String?) {
        // A route's own switch, done or under way, tells the host itself ([applyGpuVoTarget]).
        if (vo == null || appliedGpuVo != null || gpuVoTarget() != null) return
        val gl = drawsWithGl(vo)
        if (gl == ownGlVo) return
        ownGlVo = gl
        log.i(TAG) { "Video output by mpv's own vo: $vo" }
        refreshPictureOutput()
        gpuVoActive = gl
        host?.onGpuVo(gl)
        // An OSD Surface already here comes to the plane, or goes from the GL vo; the video output isn't rebuilt for it.
        if (attachedVideo != null) syncSurfaces()
    }

    /**
     * Runs [rebuild], a Surface hand-off or `vo` switch (each makes mpv rebuild the video chain and re-create the
     * decoder inside it), with the video track deselected when [GpuVoPolicy.needsParkedRebuild] says so: Tensor's
     * BigOcean AV1 service dies when the next decoder starts while the last one is still shutting down, and mpv then
     * falls back to copying or software decoding, which the plane can't show. Deselecting closes the
     * decoder before the rebuild; selecting the track again afterwards creates the next one on the finished output.
     */
    private fun parkingVideoForRebuild(p: MpvPlayer, rebuild: () -> Unit) {
        val park = GpuVoPolicy.needsParkedRebuild(p.getString("current-tracks/video/codec"), p.getString("hwdec"), MediaCodecQuery.bigOceanAv1)
        val vid = if (park) p.getString("vid")?.toLongOrNull() else null
        if (vid == null) return rebuild()
        log.i(TAG) { "Video track $vid parked across the output rebuild (BigOcean AV1)" }
        p.setProperty("vid", "no")
        try {
            rebuild()
        } finally {
            p.setProperty("vid", vid.toString())
        }
    }

    /**
     * Moves the render options between mpv's defaults and the cheap tier as the session enters or leaves a GL vo
     * ([GpuVoPolicy.needsCheapRenderTier]). Only options still at their mpv default and not set by a line of the user's
     * mpv.conf are replaced ([cheapRenderReplacements]), so a deliberate setting wins, and only those are restored.
     */
    private fun applyRenderTier(p: MpvPlayer, glVoActive: Boolean) {
        val wanted = GpuVoPolicy.needsCheapRenderTier(glVoActive, GlCapabilities.textureNorm16)
        if (wanted == cheapRenderTierActive) return
        cheapRenderTierActive = wanted
        if (wanted) {
            val replaced = cheapRenderReplacements(
                GpuVoPolicy.CHEAP_RENDER_OPTIONS,
                userConfig::appWrites,
                p::getString,
                GpuVoPolicy::isDefaultRenderOption,
            )
            for ((option, current) in replaced) {
                cheapRenderRestore[option] = current
                p.setProperty(option, GpuVoPolicy.CHEAP_RENDER_OPTIONS.getValue(option))
            }
            log.i(TAG) { "Cheap render tier (no GL_EXT_texture_norm16): ${cheapRenderRestore.keys.joinToString(",")}" }
        } else {
            for ((option, value) in cheapRenderRestore) p.setProperty(option, value)
            cheapRenderRestore.clear()
        }
    }

    /**
     * Per-file decode routing inside `on_preloaded`: the demuxer has opened the file, no decoder exists yet, and mpv
     * waits for the answer. Streams hardware cannot serve decode in software from the start, on the GL vo; Dolby
     * Vision P5 without a decoder that converts it decodes in software on gpu-next, which reshapes it. A file whose
     * `hwdec` is `no` (hardware decoding off) goes to the GL vo too, since the plane takes MediaCodec buffers only, and
     * so does one whose container turns the picture ([MpvState.VideoTrack.turned]), which the plane can't. Returns the
     * file's video track; null without one.
     */
    private fun applyDecodeRouting(p: MpvPlayer): MpvState.VideoTrack? {
        val tracks = MpvState.videoTracks(p.getString("track-list"))
        val vid = p.getString("vid")
        val pendingVid = if (vid == null || vid == "auto") p.getString("pending-vid") else null
        val id = GpuVoPolicy.pendingVideoTrackId(vid, pendingVid, tracks.map { it.id })
        val track = tracks.firstOrNull { it.id == id }
        val softwareChosen = requestedHwdec == PlaybackOptions.SOFTWARE
        applyDvRouting(p, track?.doviProfile, softwareChosen)
        val needs = GpuVoPolicy.needsSoftwareDecode(
            codec = track?.codec,
            codecProfile = track?.codecProfile,
            hardwareHigh10 = MediaCodecQuery.hardwareAvcHigh10,
            hardwareHevcMain10 = MediaCodecQuery.hardwareHevcMain10,
            hardwareAv1 = MediaCodecQuery.hardwareAv1,
        )
        val route = when {
            softwareChosen -> "software decode on the GL vo (hwdec=no)"
            needs -> "software decode on the GL vo"
            track?.turned == true -> "hwdec on the GL vo (turned ${track.rotation} degrees)"
            else -> "hwdec"
        }
        log.i(TAG) { "Decode routing: track=$id codec=${track?.codec} profile=${track?.codecProfile} -> $route" }
        holdHwdec(p, GpuVoPolicy.REASON_CODEC_SW_DECODE, needs)
        setGpuVoRequirement(GpuVoPolicy.REASON_CODEC_SW_DECODE, needs)
        setGpuVoRequirement(GpuVoPolicy.REASON_HWDEC_OFF, softwareChosen)
        setGpuVoRequirement(REASON_ROTATION, track?.turned == true)
        decoderContentFps = track?.fps
        val mime = MediaCodecQuery.mimeTypeForCodec(track?.codec)
        val width = track?.width
        val height = track?.height
        decoderMaxFps = if (mime != null && width != null && height != null) MediaCodecQuery.maxDecoderFrameRate(mime, width, height) else null
        applyOperatingRate(p)
        applyFramedrop(p)
        return track
    }

    /**
     * Tells the file's MediaCodec decoder the rate to be ready for ([DecoderOperatingRate]): before it opens, and again
     * on the running decoder when the speed changes. A software decoder ignores it. A test run's or a mpv.conf line's
     * own value wins.
     */
    private fun applyOperatingRate(p: MpvPlayer) {
        if ("hwdec-mediacodec-operating-rate" in extraOptions) return
        val speed = audio.accepted.rate
        val rate = DecoderOperatingRate.of(decoderContentFps, speed, decoderMaxFps)
        p.setAppProperty("hwdec-mediacodec-operating-rate", rate.toString())
        log.i(TAG) { "Decoder operating rate $rate (fps=$decoderContentFps speed=$speed max=${decoderMaxFps ?: "unknown"})" }
    }

    /**
     * `framedrop` for the file's decode path. On the plane the vo shows a late frame at the next vsync, so its `vo` part
     * does nothing there; `decoder` lets the MediaCodec decoder shed a frame no later frame references when mpv measures
     * itself behind, the only way a hardware decoder makes up time. Software decoding on the GL vo
     * keeps mpv's `vo`: its renderer can be what's slow, and dropping in a software decoder mistimes frames. A test
     * run's or a mpv.conf line's own value wins.
     */
    private fun applyFramedrop(p: MpvPlayer) {
        if ("framedrop" in extraOptions) return
        p.setAppProperty("framedrop", if (hwdecHoldReasons.isEmpty() && requestedHwdec != PlaybackOptions.SOFTWARE) "decoder+vo" else "vo")
    }

    /**
     * Writes the file's Dolby Vision decoder options before its decoder opens, and moves P5 that no decoder converts
     * (or that decodes in software, [softwareChosen]) to software decode on gpu-next. Both answers come from what the
     * bundled FFmpeg will actually open ([GpuVoPolicy.nativeDvDecoder]), whether the display takes a DV signal and
     * whether Dolby Vision may go out as such ([AndroidEngineOptions.dolbyVisionOutput]).
     */
    private fun applyDvRouting(p: MpvPlayer, doviProfile: Int?, softwareChosen: Boolean) {
        pendingDoviProfile = doviProfile
        val candidates = MediaCodecQuery.dvDecoderCandidates
        val p5Decoder = GpuVoPolicy.nativeDvDecoder(candidates, 5)
        val routing = dvRouting()
        val displayDv = routing.displaySupportsDv
        val options = GpuVoPolicy.dvDecoderOptions(routing.conversionMode, displayDv, doviProfile, nativeP5Decoder = p5Decoder != null)
        val own = decoderOptions(Build.VERSION.SDK_INT, options)
        val written = if (mergesDecoderConfig) userConfig.decoderOptions(own) else own
        p.setProperty(MpvUserConfig.DECODER_OPTIONS, written)
        val reshape = GpuVoPolicy.needsDvReshaping(
            doviProfile,
            routing.conversionMode,
            nativeP5Decoder = p5Decoder != null,
            softwareDecode = softwareChosen,
        )
        val decoder = GpuVoPolicy.nativeDvDecoder(candidates, doviProfile)
        dolbyVisionDecoder = opensDvDecoder(doviProfile, written, candidates)
        refreshPictureOutput()
        if (doviProfile != null) {
            log.i(TAG) {
                "DV routing: profile=$doviProfile decoder=${decoder ?: "none"} displayDv=$displayDv " +
                    "dolby_vision=${if (options.dolbyVision) 1 else 0} dv_p7_mode=${options.p7Mode} " +
                    "path=${if (reshape) "software decode + gpu-next reshaping" else "video plane"} " +
                    "(DV decoders: ${candidates.joinToString { "${it.name} ${it.mime}" }.ifEmpty { "none" }})"
            }
        }
        holdHwdec(p, GpuVoPolicy.REASON_DV_RESHAPE, reshape)
        setGpuVoRequirement(GpuVoPolicy.REASON_DV_RESHAPE, reshape)
        setP5NeedsPlane(doviProfile == 5 && dolbyVisionDecoder && !softwareChosen)
    }

    /** The hardware decoder dropped this file's HDR colour aspects: software decode on the GL vo for the rest of it. */
    private fun onHardwareDroppedHdr() {
        val p = player ?: return
        log.w(TAG) { "Hardware decoder dropped the HDR colour aspects (video-params went SDR); software decode on the GL vo for this file" }
        holdHwdec(p, GpuVoPolicy.REASON_HDR_ASPECTS, true)
        setGpuVoRequirement(GpuVoPolicy.REASON_HDR_ASPECTS, true)
    }

    /**
     * HDR frames leave the plane for the GL vo, where mpv tone-maps them to SDR, when the display doesn't take their
     * format or HDR output is off below API 35, and come back when neither holds ([GpuVoPolicy.needsToneMapping]).
     * Decided on the output's transfer (`video-params`), so a file whose first frame hasn't come keeps the route the
     * last one had.
     */
    private fun applyToneMapRoute() {
        val gamma = synchronized(stateLock) { lifecycle.transfer } ?: return
        val needed = GpuVoPolicy.needsToneMapping(
            gamma,
            DisplayHdr.hdrTypes(appContext),
            dolbyVisionDecoder,
            hdrOutput = !surfaceHints.sdr,
            options.hdrToSdr.mpv,
            Build.VERSION.SDK_INT,
        )
        setGpuVoRequirement(GpuVoPolicy.REASON_TONE_MAP, needed)
    }

    /**
     * The GL vo's surface for the session, decided by its first file (an EGL surface's colorspace is fixed when the GL
     * vo creates it, up front for software decoding or at a fallback off the plane): a BT.2020 PQ surface with a
     * 10-bit or half-float config ([EglHdrCaps]) and a PQ target ([MpvLoad.hdrSurfaceOptions]), so PQ and HLG video
     * stays HDR on the GL vo, where the server says a direct-played file is PQ or HLG ([LoadRequest.server]; a
     * transcode's transfer is unknown, as the server may tone-map it), HDR output is on and the display takes HDR.
     * Otherwise the surface stays sRGB and mpv tone-maps HDR on it. The plane carries HDR in the decoder's dataspace and
     * ignores all this. A PQ target renders a later SDR file right, so the decision stays.
     */
    private fun decideHdrSurface(p: MpvPlayer, request: LoadRequest) {
        if (hdrSurfaceDecided) return
        hdrSurfaceDecided = true
        val transfer = request.server?.takeIf { !it.transcode }?.colorTransfer?.trim()?.lowercase()
        val hdrDisplay = displayHdr().let { DynamicRange.HDR10 in it || DynamicRange.HLG in it }
        val surfaceOptions = MpvLoad.hdrSurfaceOptions(transfer, displayTakesHdr = hdrDisplay, hdrOutput = !surfaceHints.sdr)
        if (surfaceOptions.isEmpty()) return
        val format = EglHdrCaps.pqOutputFormat
        if (format == null) {
            log.i(TAG) { "HDR GL surface unavailable: transfer=$transfer, no 10-bit or half-float EGL config" }
            return
        }
        try {
            p.setAppProperty("egl-output-format", format)
            for ((name, value) in surfaceOptions) p.setAppProperty(name, value)
            log.i(TAG) { "HDR GL surface: BT.2020 PQ, $format, for transfer=$transfer" }
        } catch (e: MpvException) {
            // The GL vo keeps its sRGB surface and tone-maps, as without the surface.
            log.w(TAG, e) { "HDR GL surface not applied" }
        }
    }

    /** Looks at the file that just loaded every [STALL_SAMPLE_MS] until it ends ([checkDecodeStall]). */
    private fun watchDecodeStall() {
        stallClock.reset()
        stallRetried = false
        if (stallTick != null || player == null) return
        stallTick = statsClock.scheduleWithFixedDelay({ queueStallCheck() }, STALL_SAMPLE_MS, STALL_SAMPLE_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopDecodeStallWatch() {
        stallTick?.cancel(false)
        stallTick = null
        stallClock.reset()
    }

    /** A [statsClock] tick: queues a stall check unless one still waits; a released engine's tick stops itself. */
    private fun queueStallCheck() {
        if (!stallCheckQueued.compareAndSet(false, true)) return
        val queued = submit("decode stall check") {
            stallCheckQueued.set(false)
            if (stallTick != null) {
                checkDecodeStall()
                samplePressure()
            }
        }
        if (!queued) stallTick?.cancel(false)
    }

    /**
     * One look at the current file ([GpuVoPolicy.DecodeSample]), acted on per [GpuVoPolicy.decodeStall]: a stuck
     * decoder that may be hardware moves the file to software decode on the GL vo, reloaded at the current position, or
     * is replaced by a new one, once, where software is too slow for the file and the source can seek; a software one
     * fails the file. A decoder that never answers, at the open, after a seek or mid-file, ends in playback or the
     * player's error, never in a frozen picture or an endless open.
     */
    private fun checkDecodeStall() {
        val p = player ?: return
        // mpv is paused on the placeholder: nobody sees a picture, and the limit starts once its host has a Surface.
        if (host != null && !onRealSurface()) {
            stallClock.reset()
            return
        }
        // A frame since the last look: nothing is stuck, and the cache's whole state needn't be read to tell.
        val position = shownPosition
        if (position != stallPosition) {
            stallPosition = position
            stallClock.reset()
            return
        }
        val cache = MpvState.videoCache(p.getString("demuxer-cache-state"))
        // Unavailable until playback is initialized, when the first frame is due as well.
        val restartPending = p.getFlag("seeking") ?: true
        val pausedForCache = p.getFlag("paused-for-cache") == true
        val videoWaiting = GpuVoPolicy.videoWaiting(cache?.seconds, demuxerIdle = p.getFlag("demuxer-cache-idle") == true)
        // mpv's own: the state of a live stream that ended says it buffers.
        val eof = p.getFlag("eof-reached") == true
        val sample = synchronized(stateLock) {
            val state = lifecycle.state
            if (state.error != null) return
            GpuVoPolicy.DecodeSample(
                position = state.positionSeconds,
                restarts = state.playbackRestarts,
                videoReaderPts = cache?.readerPts,
                restartPending = restartPending,
                paused = state.paused || lifecycle.held,
                pausedForCache = pausedForCache,
                videoWaiting = videoWaiting,
                eof = eof,
            )
        }
        val unchanged = stallClock.unchangedSeconds(sample, System.nanoTime())
        val hwdec = p.getString("hwdec")
        val decision = GpuVoPolicy.decodeStall(
            sample, unchanged, hardwareAllowed = hwdec != "no",
            // The last frame's size and the one the file named: an adaptive stream's changes, and either may be the larger.
            softwareKeepsUp = listOf("video-params/w" to "video-params/h", "current-tracks/video/demux-w" to "current-tracks/video/demux-h")
                .all { (w, h) -> GpuVoPolicy.softwareKeepsUp(p.getInt(w), p.getInt(h), Process.is64Bit()) },
            retried = stallRetried,
            seekable = p.getFlag("seekable") == true && p.getFlag("partially-seekable") == false,
        )
        if (decision == GpuVoPolicy.DecodeStall.NONE) return
        val stall = String.format(
            Locale.ROOT,
            "no frame and no video packet taken for %.1f s at %.3f s (%s, %.1f s of video ahead, hwdec=%s)",
            unchanged, sample.position, if (sample.restartPending) "waiting for the first frame" else "playing", cache?.seconds, hwdec,
        )
        if (decision == GpuVoPolicy.DecodeStall.SOFTWARE) {
            log.w(TAG) { "Decode stalled: $stall; software decode on the GL vo for this file, reloaded at the current position" }
            holdHwdec(p, GpuVoPolicy.REASON_HW_DECODE_FAILURE, true)
            // The reload: an exact seek to the current position, which repeats a seek still waiting for its frame.
            p.command("seek", "0", "relative+exact")
            setGpuVoRequirement(GpuVoPolicy.REASON_SW_DECODE, true)
            stallClock.reset()
        } else if (decision == GpuVoPolicy.DecodeStall.RETRY) {
            log.w(TAG) { "Decode stalled: $stall; too large for software decode, a new decoder at the current position" }
            stallRetried = true
            // Deselecting the track closes the decoder and drops its packets, which the seek reads again; a seek alone
            // leaves a decoder that takes no input as it is.
            p.getInt("current-tracks/video/id")?.let { vid ->
                p.setProperty("vid", "no")
                p.setProperty("vid", vid.toString())
            }
            p.command("seek", "0", "relative+exact")
            stallClock.reset()
        } else {
            stopDecodeStallWatch()
            val error = EngineError("Video decoding stalled: no frame for ${unchanged.toInt()} s", kind = EngineErrorKind.DECODE)
            log.w(TAG) { "Decode stalled: $stall; playback failed: $error" }
            publish { fail(error) }
        }
    }

    /**
     * An automatic `hwdec` mpv holds now (mpv.conf, a profile, input.conf, a script) becomes the engine's list
     * ([remapHwdec]); read again here, so a value written since the change stays.
     */
    private fun remapAutomaticHwdec(p: MpvPlayer) {
        val remap = remapHwdec(p.getString("hwdec") ?: return, held = hwdecHoldReasons.isNotEmpty()) ?: return
        remap.parked?.let { parkedHwdec = it }
        p.setProperty("hwdec", remap.hwdec)
    }

    /** Adds or drops a per-file reason to hold `hwdec` at `no`; parks the session's value on the first. */
    private fun holdHwdec(p: MpvPlayer, reason: String, hold: Boolean) {
        val changed = if (hold) hwdecHoldReasons.add(reason) else hwdecHoldReasons.remove(reason)
        if (!changed) return
        applyFramedrop(p)
        if (hold && parkedHwdec == null) {
            parkedHwdec = androidHwdec(p.getString("hwdec") ?: requestedHwdec ?: PlaybackOptions.SOFTWARE)
            p.setProperty("hwdec", "no")
        } else if (!hold && hwdecHoldReasons.isEmpty()) {
            parkedHwdec?.let { p.setProperty("hwdec", it) }
            parkedHwdec = null
        }
    }

    // State

    /**
     * Applies [change] to the lifecycle (which may also update the engine's own inputs to it), follows a live stream's
     * end ([onLiveEnd]), places the frame-rate vote it calls for and tells the listener what is due
     * ([MpvLifecycle.publishable]), under stateLock.
     */
    private inline fun publish(change: MpvLifecycle.() -> Unit) {
        synchronized(stateLock) {
            val wasTall = lifecycle.state.video?.tall == true
            val wasOutput = lifecycle.state.outputDynamicRange
            lifecycle.change()
            lifecycle.takeLiveEnd()?.let(::onLiveEnd)
            val state = lifecycle.state
            val tall = state.video?.tall == true
            if (tall != wasTall) host?.onVideoTall(tall)
            if (transparentLetterbox && state.outputDynamicRange != wasOutput) submit("letterbox fill") { applyLetterboxFill() }
            frameRateVote.onState(state)
            lifecycle.publishable()?.let(::tell)
        }
    }

    /** Hands [state] to the listener, under stateLock; a listener that throws is logged. */
    private fun tell(state: EngineState) {
        val current = listener ?: return
        try {
            current.onState(state)
        } catch (e: Exception) {
            log.e(TAG, e) { "The app's engine listener threw" }
        }
    }

    /**
     * Where the picture goes, read again when the vo, the file's decoder or the HDR output change (executor), and
     * what the display gets from it ([EngineState.outputDynamicRange]). The display's HDR formats are read here too:
     * at every file (its decoder routing) and every vo switch.
     */
    private fun refreshPictureOutput() {
        val output = PictureOutput(
            videoPlane = onVideoPlane,
            displayHdr = displayHdr(),
            dolbyVisionDecoder = dolbyVisionDecoder,
            sdrHeadroom = surfaceHints.sdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM,
        )
        publish {
            pictureOutput = output
            outputRange(androidOutputRange())
        }
    }

    /** [EngineState.outputDynamicRange] from the frames' transfer, [targetParams] and [pictureOutput]. Under stateLock. */
    private fun androidOutputRange() = pictureOutput?.let {
        MpvState.androidOutputRange(lifecycle.transfer, targetParams, it.videoPlane, it.displayHdr, it.dolbyVisionDecoder, it.sdrHeadroom)
    }

    /**
     * mpv's callbacks reach the engine in mpv's order through [loadEntries], each file event with the load its playlist
     * entry belongs to: one whose entry's `loadfile` hasn't returned yet waits for it, and what follows waits behind.
     */
    private val callbacks = object : MpvPlayer.Listener {
        override fun onPropertyChange(change: PropertyChange) {
            if (change.name == "estimated-vf-fps" && !rateMoved(change.finite())) return
            loadEntries.deliverInOrder { onProperty(change) }
        }

        /** The number, 0 while there is none ([MpvLifecycle.double] takes one that isn't finite for none). */
        private fun PropertyChange.finite(): Double = (this as? PropertyChange.Double)?.value?.takeIf { it.isFinite() } ?: 0.0

        /** `estimated-vf-fps` as last handed on, 0 while there is none; mpv's delivery thread only. */
        private var handedRate = 0.0

        /**
         * mpv measures the rate anew at every frame, and it moves in its last digits. What the lifecycle makes of it (the
         * presented rate's factor, the nearest standard rate) goes by far more than [RATE_NOISE]: a rate that near one of
         * its bounds stays on the side it was on.
         */
        private fun rateMoved(rate: Double): Boolean {
            if (rate > 0 && abs(rate - handedRate) <= handedRate * RATE_NOISE) return false
            handedRate = rate
            return true
        }

        private fun onProperty(change: PropertyChange) {
            when (change.name) {
                "video-target-params" -> publish {
                    targetParams = change.string()
                    outputRange(androidOutputRange())
                }
                "current-vo" -> {
                    log.i(TAG) { "current-vo=${change.string()}" }
                    // Read again there: a switch may have come since.
                    submit("video output") { followVideoOutput(player?.getString("current-vo")) }
                }
                "hwdec" -> if (change.string()?.let(::androidHwdec) != change.string()) {
                    submit("hwdec remap") { player?.let(::remapAutomaticHwdec) }
                }
                "vo-format-rejected" -> if (change.flag() == true) {
                    submit("rejected format route") { setGpuVoRequirement(GpuVoPolicy.REASON_FORMAT_REJECTED, true) }
                }
                "video-out-params" -> {
                    // Between files, with no output, the last picture keeps its shape.
                    val picture = MpvState.shownPicture(change.string())
                    if (picture != null && picture != shownPicture) {
                        shownPicture = picture
                        host?.onPicture(picture)
                        submit("letterbox fill") { applyLetterboxFill() }
                    }
                }
                "osd-dimensions" -> {
                    // The picture moves within the subtitle plane (a rotation, a new file): lifted subtitles follow.
                    val frame = MpvState.subtitleFrame(change.string())
                    submit("subtitle frame") {
                        if (frame != subtitleFrame) {
                            subtitleFrame = frame
                            applySubtitlePosition()
                        }
                    }
                }
                "current-tracks/sub/codec" -> {
                    val codec = change.string()
                    submit("subtitle codec") {
                        if (codec != subtitleCodec) {
                            subtitleCodec = codec
                            applySubtitlePosition()
                        }
                    }
                }
                else -> onLifecycleProperty(change)
            }
        }

        /**
         * The position, at every frame, or what was read ahead: neither moves the video's shape, its output or its frame
         * rate vote, which [publish] follows, so nothing but the lifecycle takes it.
         */
        private fun onProgress(change: PropertyChange) = synchronized(stateLock) {
            if (change.name == "time-pos") shownPosition = change.finite()
            when (change) {
                is PropertyChange.Double -> lifecycle.double(change.name, change.value)
                is PropertyChange.Str -> lifecycle.text(change.name, change.value)
                is PropertyChange.None -> lifecycle.unavailable(change.name)
                else -> error("mpv's ${change.name} came in a format the lifecycle doesn't observe it in: $change")
            }
            lifecycle.publishable()?.let(::tell)
            Unit
        }

        /** One of [MpvLifecycle]'s properties, and the routes `video-params` and `hwdec-current` decide. */
        private fun onLifecycleProperty(change: PropertyChange) {
            if (change.name == "time-pos" || change.name == "demuxer-cache-state") return onProgress(change)
            var droppedHdr = false
            publish {
                val hwdec = state.hwdec
                when (change) {
                    is PropertyChange.Double -> double(change.name, change.value)
                    is PropertyChange.Flag -> flag(change.name, change.value)
                    is PropertyChange.Str -> text(change.name, change.value)
                    is PropertyChange.None -> unavailable(change.name)
                    else -> error("mpv's ${change.name} came in a format the lifecycle doesn't observe it in: $change")
                }
                if (change.name == "video-params") {
                    val gamma = transfer
                    if (GpuVoPolicy.isHdrTransfer(gamma)) {
                        hdrTransferSeen = true
                    } else {
                        droppedHdr = GpuVoPolicy.hardwareDroppedHdr(hdrTransferSeen, gamma, hwdec)
                    }
                    outputRange(androidOutputRange())
                }
            }
            when (change.name) {
                "video-params" -> {
                    if (droppedHdr) submit("HDR aspects route") { onHardwareDroppedHdr() }
                    val aspect = MpvState.displayAspect(change.string())
                    submit("ambient lighting aspect") { ambientLighting.onVideoParams(aspect) }
                    MpvState.shownPicture(change.string())?.let { picture ->
                        submit("picture turn and crop") {
                            if (picture.sideways != pictureSideways || picture.crop != pictureCrop) {
                                pictureSideways = picture.sideways
                                pictureCrop = picture.crop
                                applyVideoLayout()
                            }
                        }
                    }
                    submit("tone-map route") { applyToneMapRoute() }
                }
                "hwdec-current" -> {
                    val value = change.string()
                    log.i(TAG) { "hwdec-current=$value" }
                    if (GpuVoPolicy.needsSoftwareRender(value)) {
                        val dvReshape = GpuVoPolicy.softwareDecodeNeedsDvReshaping(pendingDoviProfile, dvRouting().conversionMode, value)
                        submit("software render route") {
                            // mpv settled on software: its hardware decoders failed or none takes the codec. Held
                            // before the vo switch, so the GL vo's rebuilt chain doesn't probe MediaCodec again.
                            if (value == "no") player?.let { holdHwdec(it, GpuVoPolicy.REASON_HW_DECODE_FAILURE, true) }
                            setGpuVoRequirement(GpuVoPolicy.REASON_SW_DECODE, true)
                            if (dvReshape) setGpuVoRequirement(GpuVoPolicy.REASON_DV_RESHAPE, true)
                            setP5NeedsPlane(false)
                        }
                    }
                }
            }
        }

        /**
         * The playlist entry of the last `start-file` delivered: the file a hook that follows it is for (mpv hands its
         * client hooks in order with its events). Only the deliveries use it, one at a time.
         */
        private var startedEntry: Long? = null

        override fun onEvent(event: MpvEvent) {
            // A new file forgets the last one's rate, and hears of its own whatever it is.
            if (event is MpvEvent.StartFile) handedRate = 0.0
            when (event) {
                is MpvEvent.StartFile -> loadEntries.deliver(event.sourceId) { load -> onStartFile(event.sourceId, load) }
                is MpvEvent.FileLoaded -> loadEntries.deliver(event.sourceId) { load -> onFileLoaded(load) }
                is MpvEvent.PlaybackRestart -> loadEntries.deliver(event.sourceId) { load -> onPlaybackRestart(load) }
                is MpvEvent.EndFile -> loadEntries.deliver(event.sourceId) { load -> onEndFile(event, load) }
                is MpvEvent.LogMessage -> loadEntries.deliverInOrder { onLogMessage(event) }
            }
        }

        /*
         * mpv's file events count for [load], the load their playlist entry belongs to, and only while that load is
         * current: one of a replaced file delivered after the next load went out is not that load's. What mpv itself
         * does per file (its video route, the decode stall watch) follows every file.
         */

        private fun onStartFile(entry: Long?, load: Long?) {
            startedEntry = entry
            publish { if (startFileOf(load)) hdrTransferSeen = false }
            // All of these are per file; give the plane and hardware decoding back to the next one.
            submit("per-file video route reset") {
                player?.let {
                    holdHwdec(it, GpuVoPolicy.REASON_HW_DECODE_FAILURE, false)
                    holdHwdec(it, GpuVoPolicy.REASON_HDR_ASPECTS, false)
                }
                setGpuVoRequirement(GpuVoPolicy.REASON_FORMAT_REJECTED, false)
                setGpuVoRequirement(GpuVoPolicy.REASON_SW_DECODE, false)
                setGpuVoRequirement(GpuVoPolicy.REASON_HDR_ASPECTS, false)
            }
        }

        private fun onFileLoaded(load: Long?) {
            var opened: Long? = null
            var kept = emptyList<MpvLifecycle.KeptEvents>()
            publish {
                kept = takeKept()
                if (fileLoadedOf(load)) {
                    opened = load
                    // A newer load's demuxer and subtitles stay; a refusal of it comes back to this file ([keepPlayingFile]).
                    submit("file open") {
                        if (synchronized(stateLock) { lifecycle.state.loadId == load && lifecycle.isFileLoaded }) onLoadFileOpen()
                    }
                }
            }
            tellKept(kept)
            opened?.let { id -> event("file opened") { it.onFileOpened(id) } }
            submit("decode stall watch") { watchDecodeStall() }
        }

        private fun onPlaybackRestart(load: Long?) {
            var first = false
            var kept = emptyList<MpvLifecycle.KeptEvents>()
            publish {
                kept = takeKept()
                first = playbackRestartOf(load)
            }
            tellKept(kept)
            if (first) event("playing") { it.onPlaying() }
        }

        private fun onEndFile(event: MpvEvent.EndFile, load: Long?) {
            decoderHolds.onFileEnded(load, redirect = event.reason == EndFileReason.Redirect)
            submit("decode stall watch end") { stopDecodeStallWatch() }
            // mpv-android names every reason client.h has; one it doesn't name is an mpv newer than it.
            val reason = event.reason
            if (reason == null) {
                log.w(TAG) { "end-file with a reason mpv-android doesn't name: $event" }
            } else {
                publish { endFileOf(load, reason.id, event.error?.code ?: 0, event.errorMessage ?: "playback error") }
            }
        }

        /**
         * mpv's own lines into the engine's log, redacted there ([AndroidEngineOptions.log]: mpv names the URL it
         * failed to open, and stream URLs carry credentials). The lifecycle takes the line as it is, for the HTTP status
         * and the error it names (mpv-build's library hands them over before the end-file they explain); it keeps
         * nothing of it in a published error unredacted.
         */
        private fun onLogMessage(message: MpvEvent.LogMessage) {
            val level = when (message.level) {
                LogLevel.Fatal, LogLevel.Error -> EngineLogger.Level.ERROR
                LogLevel.Warn -> EngineLogger.Level.WARN
                LogLevel.Info -> EngineLogger.Level.INFO
                else -> EngineLogger.Level.DEBUG
            }
            log.log(level, "mpv", null) { "[${message.prefix}] ${message.text}" }
            publish {
                logLine(
                    message.text,
                    error = level == EngineLogger.Level.ERROR,
                    prefix = message.prefix,
                    warning = level == EngineLogger.Level.WARN || level == EngineLogger.Level.ERROR,
                )
            }
        }

        /**
         * mpv waits on [name] until [MpvPlayer.continueHook]. At `on_preloaded` the file's decode is routed, and a
         * decoder hold armed for the load the file belongs to ([holdDecoder], [startedEntry]) keeps the hook waiting
         * while the display switches (the hold is taken first, so an arm never outlives its file whatever the routing
         * does).
         */
        override fun onHook(player: MpvPlayer, name: String, id: Long) = loadEntries.deliverInOrder { hook(player, name, id) }

        private fun hook(player: MpvPlayer, name: String, id: Long) {
            // The start-file before it was delivered, with its entry's load known.
            val load = if (name == "on_preloaded") loadEntries.loadOf(startedEntry) else null
            val queued = submit("hook $name") {
                val hold = if (name == "on_preloaded") decoderHolds.take(load) else null
                var held = false
                try {
                    val track = if (name == "on_preloaded") applyDecodeRouting(player) else null
                    if (hold != null && track != null) {
                        hold.answer(VideoInfo(width = track.width ?: 0, height = track.height ?: 0, codec = track.codec, fps = track.fps, dynamicRange = DynamicRange.SDR))
                        continueAfterRelease(player, id, hold, track)
                        held = true
                    }
                } finally {
                    if (!held) {
                        hold?.let {
                            it.answer(null)
                            decoderHolds.finish(it)
                        }
                        continueOnPlane(player, id)
                    }
                }
            }
            if (!queued) player.continueHook(id)
        }
    }

    // Last in the class body: the executor thread starts using this object once it is queued.
    init {
        submit("initialization") { initialize() }
        live.add(this)
        appContext.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    private fun PropertyChange.flag(): Boolean? = (this as? PropertyChange.Flag)?.value

    private fun PropertyChange.string(): String? = (this as? PropertyChange.Str)?.value
}
