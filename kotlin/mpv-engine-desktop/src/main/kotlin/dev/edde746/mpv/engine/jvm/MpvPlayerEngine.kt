package dev.edde746.mpv.engine.jvm

import dev.composedcomp.DirectCompositionWindowScope
import dev.edde746.mpv.engine.AudioChannels
import dev.edde746.mpv.engine.AudioState
import dev.edde746.mpv.engine.AudioStateReconciler
import dev.edde746.mpv.engine.Downmix
import dev.edde746.mpv.engine.EngineError
import dev.edde746.mpv.engine.EngineErrorKind
import dev.edde746.mpv.engine.EngineFeatures
import dev.edde746.mpv.engine.EngineLogger
import dev.edde746.mpv.engine.EngineState
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.LiveEnd
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MPV_STATS_INTERVAL_MS
import dev.edde746.mpv.engine.MpvAmbientLighting
import dev.edde746.mpv.engine.MpvLifecycle
import dev.edde746.mpv.engine.MpvLoad
import dev.edde746.mpv.engine.MpvLoadEntries
import dev.edde746.mpv.engine.MpvShaderList
import dev.edde746.mpv.engine.MpvState
import dev.edde746.mpv.engine.MpvUserConfig
import dev.edde746.mpv.engine.PictureCrop
import dev.edde746.mpv.engine.PlayerEngine
import dev.edde746.mpv.engine.PlayerEngineListener
import dev.edde746.mpv.engine.SubtitleFrame
import dev.edde746.mpv.engine.SubtitleStyle
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoLayout
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.internal.ffi.MpvFfi
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_end_file
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_log_message
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_start_file
import dev.edde746.mpv.engine.jvm.internal.ffi.mpv_event_property
import dev.edde746.mpv.engine.jvm.os.utf8
import dev.edde746.mpv.engine.jvm.video.VideoHost
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** SDR white in cd/m² (`hdr-reference-white`) where the app names none: BT.2408's, on every platform. */
internal const val MPV_SDR_WHITE: String = "203"

/**
 * [PlayerEngine] on libmpv for Windows and Linux.
 *
 * One `mpv` thread owns the handle: every call is queued to it and it alternates between running queued commands and
 * `mpv_wait_event` (woken by `mpv_wakeup`). Listener callbacks run on that thread. A call made after [release] never
 * runs: one that answers (a [screenshot], [setHdrOutput], [properties]) answers that it didn't happen. The core is
 * created once the platform video host is ready, which needs the window: put [MpvVideoSurface] in the UI. Calls made
 * before that (the first [load], [setPaused], track selection, speed/delay/volume/mute, the cache wait, the subtitle
 * style) are kept and applied then. Each file's lifecycle and the state mpv's properties make are the shared
 * [MpvLifecycle]'s, which the thread feeds mpv's events; while the playback info shows ([setStatsWanted]) the thread
 * also reads the info's stats. The engine's own settings (the cache wait, the subtitle style, the picture's layout, the
 * audio options and output) carry across files; [load] also brings the file's `hwdec` and demuxer cache
 * ([LoadRequest.options]). The user's mpv.conf ([MpvEngineOptions.userConfig]) wins over every one of the engine's
 * writes. The layout's properties follow the output's shape (`osd-dimensions`), so a stretch keeps filling a resized
 * window.
 *
 * [release] stops the thread and the file, lets the video host go, and runs `mpv_terminate_destroy` on a throwaway
 * thread holding nothing but the handle, since it can block on network teardown (stop the event loop, drop the video
 * host, terminate); that thread first waits for the host to let go of the core, and leaves the core alive when it never
 * may be destroyed. [awaitReleased] tells which happened ([ReleaseOutcome]), and so whether the window may go.
 *
 * The JVM must let the library call native code: an engine fails as it is made unless the JVM was started with
 * `--enable-native-access` for it (`ALL-UNNAMED` on the class path).
 */
public class MpvPlayerEngine internal constructor(
    private val options: MpvEngineOptions,
    internal val host: VideoHost,
) : PlayerEngine {
    public constructor(options: MpvEngineOptions = MpvEngineOptions.DEFAULT) : this(options, VideoHost.forCurrentOs(options))

    init {
        MpvNatives.requireNativeAccess()
    }

    /** The hardware decoder of this OS's video output, which a file's `hwdec` names while hardware decoding is on. */
    public val hardwareDecoder: HardwareDecoder get() = host.hardwareDecoder

    private val log = options.log
    private val commands = LinkedBlockingQueue<Command>()
    private val coreLock = Any()
    private val terminated = CountDownLatch(1)
    @Volatile private var releaseOutcome = ReleaseOutcome.PENDING

    @Volatile private var listener: PlayerEngineListener? = null
    @Volatile private var released = false

    /** The latest state ([MpvLifecycle.state]), readable from any thread. */
    @Volatile public var currentState: EngineState = EngineState()
        private set

    // mpv-thread state. [core] is also read under [coreLock] to wake the thread.
    private var core: MpvCore? = null
    private var stopped = false
    private var videoReady = false
    /** Why mpv or its video output can't work (no core, a video host that failed): each [load] fails with it. */
    private var videoFailure: EngineError? = null
    /** A load waiting for the video output ([onVideoReady]). */
    private var pendingLoad: Load? = null
    /** The file mpv took last, which a live reload sends again ([liveReload]). */
    private var sentRequest: LoadRequest? = null
    /** The reload of the live stream that ended, sent when [liveReloadNanos] comes ([runLiveReload]). */
    private var liveReload: LiveEnd.Reload? = null
    private var liveReloadNanos = 0L
    /** The viewer's pause: mpv's, but while the lifecycle holds for a display switch ([holdForDisplay]). */
    private var desiredPause = false
    private val pendingTracks = linkedMapOf<TrackKind, Long?>()
    /** Subtitles added before the current load's file loaded: `sub-add` takes only on a loaded file, so they wait for its own. */
    private val pendingSubtitles = mutableListOf<List<String>>()
    /**
     * Which load each of mpv's playlist entries belongs to: this thread sends each `loadfile` and reads mpv's events,
     * so an event's entry is always known, and a replaced file's events read after the next load went out count for
     * the replaced load, never the next one ([MpvLifecycle.startFileOf] and the others).
     */
    private val loadEntries = MpvLoadEntries()
    /** The entry of the last `start-file`: the file the `file-loaded` and `playback-restart` that follow it are of. */
    private var startedEntry: Long? = null
    /**
     * Player settings (speed, delays, the cache wait, the subtitle style and lift, volume, mute) set before the core
     * exists, applied as soon as it does.
     */
    private val startupSettings = linkedMapOf<String, String>()

    /** The user's mpv.conf without the host's own options: mpv reads it after the engine's; it wins over the engine's later writes. */
    private val userConfig = options.userConfig.reserving(host.reservedOptions, log)

    /**
     * The top of the volume, mpv's `volume-max`, which [setVolume] stays within: [MpvEngineOptions.volumeMax], or a
     * mpv.conf line's that mpv took, read from mpv once it read the config ([setUp]); mpv thread.
     */
    private var volumeMax = options.volumeMax

    /**
     * The latest subtitle style, the controls' lift and the shown subtitle's codec, which `sub-pos` combines in the
     * frame mpv places text subtitles in: the window while the style lets them use its margins (or the picture runs
     * past it), else the picture, from `osd-dimensions` ([osdDimensions]).
     */
    private var subtitleStyle = SubtitleStyle.DEFAULT
    private var controlsLift = 0.0
    private var subtitleCodec: String? = null
    private var osdDimensions: String? = null

    /** The picture's layout, the output's shape (`osd-dimensions`) and the layout's properties as last written. */
    private var videoLayout = VideoLayout.DEFAULT
    private var surfaceAspect: Double? = null
    private val appliedLayout = HashMap<String, String>()
    /**
     * mpv turns the current picture by a quarter, or shows a part of its coded frame: a stretch counts both
     * ([VideoLayout.properties]).
     */
    private var pictureSideways = false
    private var pictureCrop: PictureCrop? = null

    /** The audio output, applied as soon as the core exists; null for mpv's own choice. */
    private var audioDevice: String? = null

    /**
     * The audio options, the Passthrough setting and the speed, applied in an order that never hands a bitstream to
     * the filter, a fold or another speed (mpv thread); recorded before the core exists and applied as it starts.
     * Passthrough offers what the output mpv plays to takes undecoded ([MpvEngineOptions.passthroughCodecs]).
     */
    private val audio = AudioStateReconciler(
        normalizationFilter = options.normalizationFilter,
        // None where mpv.conf lists its own, which stay: the app's passthrough is then never in effect.
        codecs = {
            if (userConfig.appWrites("audio-spdif")) {
                options.passthroughCodecs(audioDevice ?: core?.getString("audio-device") ?: "auto").joinToString(",")
            } else {
                ""
            }
        },
        warn = { message, e -> log.w(TAG, e) { "mpv $message" } },
    ) { name, value ->
        // The speed is the player's own; the filter, the channels and passthrough yield to mpv.conf's.
        if (name != "speed" && !userConfig.appWrites(name)) return@AudioStateReconciler
        val rc = checkNotNull(core).setString(name, value)
        if (rc < 0) throw IllegalStateException("mpv $name=$value: ${MpvCore.errorString(rc)}")
        if (name != "speed") log.i(TAG) { "$name=${value.ifEmpty { "(none)" }}" }
    }

    private var defaultColorspaceHint: String? = null
    /** The user's shader files, in order, as `glsl-shaders` ([setShaders]); kept for later files. */
    private var shaders = emptyList<String>()
    /** Ambient lighting on the core, once there is one ([setAmbientLighting]; mpv thread). */
    private val ambientLighting = MpvAmbientLighting(
        set = { name, value -> core?.setString(name, value)?.also { logIfFailed(name, it) }?.let { it >= 0 } ?: false },
        command = ::coreCommand,
        log = log,
    )
    /** [shaders] in `glsl-shaders` on the core, after mpv.conf's (mpv thread). */
    private val shaderList = MpvShaderList(::coreCommand)

    /** [args] as a command on the core; false when there is none or mpv refuses it (logged). */
    private fun coreCommand(args: List<String>): Boolean =
        core?.command(*args.toTypedArray())?.also { logIfFailed(args.joinToString(" "), it) }?.let { it >= 0 } ?: false

    /** Each file's lifecycle and the state mpv's properties make; its hold is the display switch's ([holdForDisplay]). */
    private val lifecycle = MpvLifecycle(log)
    /** While true, a change keeps the state for the next publish ([takePendingBehindEndFile]). */
    private var holdingEmits = false
    /** The playback info shows ([setStatsWanted]): its stats are read when [nextStatsNanos] comes. */
    private var statsWanted = false
    private var nextStatsNanos = 0L
    /** When the audio output is reloaded: a device lost to `null`, a wake from sleep (mpv thread). */
    private val audioRecovery = if (options.audioRecovery) AudioRecovery() else null

    private val thread = Thread(::run, "mpv").apply { isDaemon = true; start() }

    /** Guards [detached]: an attach runs whole before [release] begins, or not at all. */
    private val attachLock = Any()
    /** [release] began: the host takes no window from then on. */
    private var detached = false

    /**
     * Called by [MpvVideoSurface] on the window's UI thread. Does nothing once [release] began, so the host never makes
     * native resources on a window whose engine is letting go of it.
     */
    internal fun attach(window: DirectCompositionWindowScope) {
        synchronized(attachLock) {
            if (detached) return
            host.attach(window) { post(block = ::onHostReady) }
        }
    }

    /** Starts mpv for a [host] that needs no window (the libmpv tests' `vo=null`); [attach] does it for the UI. */
    internal fun startWithoutWindow() {
        post(block = ::onHostReady)
    }

    override fun load(request: LoadRequest): Long {
        val id = lifecycle.nextLoadId()
        post {
            // What this load replaces, for a refusal to give back ([refuse]).
            val next = Load(request, replaced = pendingLoad, outgoingSubtitles = pendingSubtitles.toList())
            pendingSubtitles.clear()
            update {
                load(id, request.live)
                videoFailure?.let { fail(it) }
            }
            when {
                videoFailure != null -> {}
                videoReady -> startLoad(next)
                else -> pendingLoad = next
            }
        }
        return id
    }

    override fun stop() {
        post {
            update { stop() }
            core?.let { logIfFailed("stop", it.command("stop")) }
        }
    }

    override fun setPaused(paused: Boolean) {
        post {
            desiredPause = paused
            val c = core
            when {
                // Held for a display switch: the release applies the choice.
                lifecycle.held -> update { hold(paused) }
                c != null -> logIfFailed("pause", c.setFlag("pause", paused))
                // Shown at once: the core starts with it, and reports it then.
                else -> update { flag("pause", paused) }
            }
        }
    }

    /**
     * Holds playback while the display switches mode ([held]), so the picture doesn't go blank under the sound: the
     * display matching's call, from any thread. mpv pauses and the state reports buffering, with [EngineState.paused]
     * the viewer's own; a pause or play asked for meanwhile ([setPaused]) is what the release leaves.
     */
    public fun holdForDisplay(held: Boolean) {
        post {
            if (held == lifecycle.held) return@post
            core?.setFlag("pause", held || desiredPause)?.let { logIfFailed("pause", it) }
            update { if (held) hold(desiredPause) else endHold(desiredPause) }
        }
    }

    override fun seek(seconds: Double, exact: Boolean) {
        post {
            val c = core
            val pending = pendingLoad
            when {
                pending != null -> pendingLoad = pending.copy(request = pending.request.copy(startSeconds = seconds))
                c != null -> logIfFailed("seek", c.command("seek", num(seconds), if (exact) "absolute+exact" else "absolute+keyframes"))
            }
        }
    }

    /** Passthrough leaves before any speed but 1 and comes back after 1 ([AudioState.passesThrough]). */
    override fun setSpeed(speed: Double) {
        post {
            val request = audio.requestRate(speed)
            if (core != null) {
                reconcileAudio(request)
            } else {
                startupSettings["speed"] = num(speed)
                update { double("speed", speed) }
            }
        }
    }

    override fun setSubtitleDelay(seconds: Double) {
        setting("sub-delay", seconds)
        post { setAppProperty("secondary-sub-delay", num(seconds)) }
    }

    override fun setAudioDelay(seconds: Double): Unit = setting("audio-delay", seconds)

    override fun setSubtitleLift(fraction: Double) {
        if (!fraction.isFinite()) return
        post {
            controlsLift = fraction
            applySubtitlePlacement()
        }
    }

    override fun setSubtitleStyle(style: SubtitleStyle) {
        post {
            subtitleStyle = style
            for ((name, value) in style.properties()) setAppProperty(name, value)
            applySubtitlePlacement()
        }
    }

    /**
     * `sub-use-margins` and `sub-pos` for the latest style, layout and controls (mpv thread): text subtitles use the
     * window's margins while the style lets them or the picture runs past the window, and are placed by the picture
     * otherwise.
     */
    private fun applySubtitlePlacement() {
        val margins = subtitleStyle.useMargins || videoLayout.overflows
        setAppProperty("sub-use-margins", yesNo(margins))
        val frame = if (margins) SubtitleFrame.SCREEN else MpvState.subtitleFrame(osdDimensions)
        setAppProperty("sub-pos", num(subtitleStyle.position(controlsLift, frame, subtitleCodec)))
    }

    /**
     * An app write (mpv thread): set now, or kept for the core while there is none; skipped where a line of the user's
     * mpv.conf sets [name] ([MpvUserConfig.appWrites]). False when mpv refused it.
     */
    private fun setAppProperty(name: String, value: String): Boolean {
        if (!userConfig.appWrites(name)) return true
        val c = core
        if (c == null) {
            startupSettings[name] = value
            return true
        }
        val rc = c.setString(name, value)
        logIfFailed(name, rc)
        return rc >= 0
    }

    override fun setVideoLayout(layout: VideoLayout) {
        post {
            videoLayout = layout
            if (core != null) applyVideoLayout()
            applySubtitlePlacement()
        }
    }

    /** The layout's properties for the output's shape, each written when it changes (mpv thread). */
    private fun applyVideoLayout() {
        for ((name, value) in videoLayout.properties(surfaceAspect, pictureSideways, pictureCrop)) {
            if (appliedLayout[name] == value) continue
            if (setAppProperty(name, value)) appliedLayout[name] = value
        }
    }

    override fun setAudioNormalization(enabled: Boolean) {
        post { reconcileAudio(audio.requestNormalization(enabled)) }
    }

    override fun setShaders(paths: List<String>) {
        post {
            shaders = paths
            if (core != null) applyShaders()
        }
    }

    /** `glsl-shaders` with [shaders] ([MpvShaderList]) and ambient lighting's shader last (mpv thread). */
    private fun applyShaders() {
        shaderList.set(shaders)
        ambientLighting.afterShadersRebuilt()
    }

    override fun setAmbientLighting(shaderPath: String?) {
        post { ambientLighting.set(shaderPath) }
    }

    override fun setAudioChannels(channels: AudioChannels, downmix: Downmix) {
        post { reconcileAudio(audio.requestChannels(channels, downmix)) }
    }

    /** The output's passthrough formats follow it ([MpvEngineOptions.passthroughCodecs]), set before mpv opens it. */
    override fun setAudioDevice(name: String) {
        post {
            audioDevice = name
            val c = core ?: return@post
            if (audio.requested.passthrough) reconcileAudio(audio.requestPassthrough(true))
            logIfFailed("audio-device", c.setString("audio-device", name))
        }
    }

    /**
     * Passthrough: mpv offers the formats the output takes undecoded ([MpvEngineOptions.passthroughCodecs]) and decodes
     * the rest, and the audio an output refuses as it opens; of a refused DTS-HD track it tries the DTS core first. In
     * effect only while the audio is neither normalized, limited to stereo nor played at another speed than 1
     * ([AudioState.passesThrough]). Whether the playing audio goes out undecoded is [EngineState.audioPassthrough].
     */
    public fun setAudioPassthrough(enabled: Boolean) {
        post { reconcileAudio(audio.requestPassthrough(enabled)) }
    }

    /** Applies an audio [request] once the core exists (mpv thread); a write mpv refuses is rolled back and logged. */
    private fun reconcileAudio(request: AudioStateReconciler.Request) {
        if (core == null) return
        try {
            audio.reconcile(request)
        } catch (e: Exception) {
            log.w(TAG, e) { "mpv audio options refused" }
        }
    }

    override fun setStatsWanted(wanted: Boolean) {
        post {
            statsWanted = wanted
            if (wanted) {
                readStats()
            } else {
                update { stats(null) }
            }
        }
    }

    /** mpv refuses a volume above its top instead of clamping it: one set before mpv runs is clamped in [setUp]. */
    override fun setVolume(volume: Double): Unit = post {
        val c = core
        if (c != null) {
            logIfFailed("volume", c.setDouble("volume", volume.coerceIn(0.0, volumeMax)))
        } else {
            startupSettings["volume"] = num(volume.coerceAtLeast(0.0))
            update { double("volume", volume.coerceAtLeast(0.0)) }
        }
    }

    override fun setMuted(muted: Boolean) {
        post {
            val c = core
            if (c != null) {
                logIfFailed("mute", c.setFlag("mute", muted))
            } else {
                startupSettings["mute"] = yesNo(muted)
                update { flag("mute", muted) }
            }
        }
    }

    /**
     * The display's refresh rate after the app switched the display's mode (display matching), or null for mpv's own
     * reading (`display-fps-override`). mpv reads the rate again only when its window's monitor changes or its window
     * gets WM_DISPLAYCHANGE, which Windows sends to top-level windows only; mpv's window here is a child window.
     */
    public fun setDisplayFps(fps: Double?) {
        post { setAppProperty("display-fps-override", String.format(Locale.ROOT, "%.6f", fps ?: 0.0)) }
    }

    /**
     * Whether mpv may present HDR. Off, it keeps an SDR swapchain (`target-colorspace-hint=no`) and tone-maps HDR video
     * to SDR, even where the display's HDR is on; on, mpv's default (HDR passthrough where the display is in HDR mode).
     * A video output that decides HDR itself takes the choice instead. HDR asked of an output that can't carry it
     * ([EngineFeatures.hdrControl] false) is refused; otherwise mpv's write answers (before mpv starts, it is kept for
     * its start).
     */
    override fun setHdrOutput(enabled: Boolean, onResult: (applied: Boolean) -> Unit) {
        if (enabled && !host.carriesHdr) return onResult(false)
        if (host.setHdrOutput(enabled)) return onResult(true)
        post({ onResult(false) }) {
            val hint = if (enabled) defaultColorspaceHint ?: "auto" else "no"
            if (core == null && enabled) {
                startupSettings.remove("target-colorspace-hint")
                onResult(true)
            } else {
                // Through the app-write helper: a line of the user's mpv.conf keeps its value.
                onResult(setAppProperty("target-colorspace-hint", hint))
            }
        }
    }

    /**
     * Who tone-maps HDR shown as HDR on Linux's video plane: mpv, to the display's peak ([player]), or the compositor
     * (the default). Any thread. Windows' output always has mpv tone-map, so it changes nothing there.
     */
    public fun setHdrToneMapping(player: Boolean) {
        host.setToneMapping(player)
    }

    /** The video output's state for diagnostics, by name; empty for an output that reports none. Any thread. */
    public fun videoOutputStats(): Map<String, Any?> = host.stats()

    /**
     * Where SDR video's white sits in an HDR (PQ) output, in whole cd/m² (`hdr-reference-white`), or null for
     * 203. The desktop's own SDR white (Windows' SDR content brightness) shows SDR video as bright as the
     * controls over it and every other window.
     */
    public fun setSdrWhite(nits: Double?) {
        post { setAppProperty("hdr-reference-white", nits?.let { Math.round(it).toString() } ?: MPV_SDR_WHITE) }
    }

    /**
     * Sets a numeric player property, one of [MpvLifecycle.DOUBLES]. Once the core exists the observed property reports
     * the applied value; before that the value is kept for the new core and shown in the state right away.
     */
    private fun setting(property: String, value: Double) {
        post {
            val c = core
            if (c != null) {
                logIfFailed(property, c.setDouble(property, value))
            } else {
                startupSettings[property] = num(value)
                update { double(property, value) }
            }
        }
    }

    override fun selectTrack(kind: TrackKind, id: Long?) {
        post {
            val c = core
            if (c == null) pendingTracks[kind] = id else applyTrack(c, kind, id)
        }
    }

    override fun selectSecondSubtitle(id: Long?) {
        post { setAppProperty("secondary-sid", id?.toString() ?: "no") }
    }

    /** Saves to [MpvEngineOptions.screenshotDirectory]; false with no file playing, or after [release]. */
    override fun screenshot(onResult: (saved: Boolean) -> Unit) {
        post({ onResult(false) }) {
            val c = core
            val rc = if (c == null || !lifecycle.isFileLoaded) -1 else c.command("screenshot", "subtitles")
            if (c != null && lifecycle.isFileLoaded) logIfFailed("screenshot", rc)
            onResult(rc >= 0)
        }
    }

    override fun subtitleSeek(forward: Boolean) {
        post {
            val c = core
            if (c != null && lifecycle.isFileLoaded) logIfFailed("sub-seek", c.command("sub-seek", if (forward) "1" else "-1"))
        }
    }

    /** The outputs are listed (`audio-device-list`); the HDR switch where the video output can carry HDR. */
    override val features: EngineFeatures get() = EngineFeatures(hdrControl = host.carriesHdr, audioDevices = true)

    override fun addSubtitle(url: String, title: String?, lang: String?) {
        post {
            // "auto" adds without changing the selection; selectTrack picks it.
            val args = listOf("sub-add", url, "auto", title.orEmpty(), lang.orEmpty())
            val c = core
            if (c == null || !lifecycle.isFileLoaded) pendingSubtitles += args else logIfFailed("sub-add", c.command(*args.toTypedArray()))
        }
    }

    override fun setListener(listener: PlayerEngineListener?) {
        this.listener = listener
        if (listener != null) {
            post {
                lifecycle.republish()
                emit()
            }
        }
    }

    override fun release() {
        listener = null
        synchronized(attachLock) { detached = true }
        post(block = ::shutdown)
    }

    /**
     * Waits at most [timeout] for [release] to finish, and says how it ended: [ReleaseOutcome.PENDING] while it hasn't.
     * The video output holds the player's window until then, so an app disposes that window only on
     * [ReleaseOutcome.RELEASED]. On [ReleaseOutcome.ABANDONED] a native call never returned and the video output is
     * left on the window: the app keeps the window's native side alive as [ReleaseOutcome.ABANDONED] says for each
     * platform (on Wayland, displayable and showing: never hidden, nor disposed), and logs it.
     */
    public fun awaitReleased(timeout: Duration): ReleaseOutcome {
        terminated.await(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        return releaseOutcome
    }

    /** The system woke from sleep: the audio output is reloaded, twice ([AudioRecovery]). Any thread. */
    public fun onSystemResume() {
        post { audioRecovery?.requestResume() }
    }

    /**
     * Reads mpv properties as strings (null when unavailable), for diagnostics and test reports: all null without a
     * core, after [release], or past [timeout]. Blocks until the mpv thread answers; never call it from a listener
     * callback.
     */
    public fun properties(names: List<String>, timeout: Duration = 2.seconds): Map<String, String?> {
        val result = CompletableFuture<Map<String, String?>>()
        val none = names.associateWith { null }
        post({ result.complete(none) }) { result.complete(core?.let { c -> names.associateWith { c.getString(it) } } ?: none) }
        return try {
            result.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            none
        }
    }

    // ---- mpv thread ----------------------------------------------------------------------------------------------

    /** A queued [block], and what answers its caller instead when the thread ends before running it. */
    private class Command(val rejected: () -> Unit, val block: () -> Unit)

    private fun post(rejected: () -> Unit = {}, block: () -> Unit) {
        if (released) return rejected()
        val command = Command(rejected, block)
        commands.add(command)
        // The thread may have ended between the check and the add: then it is this call's to reject, unless the
        // thread's last drain took it.
        if (released && commands.remove(command)) return rejected()
        synchronized(coreLock) { core?.wakeup() }
    }

    private fun run() {
        while (!stopped) {
            val c = core
            if (c == null) {
                guarded("command", commands.take().block)
                continue
            }
            while (!stopped) guarded("command", (commands.poll() ?: break).block)
            if (stopped || core == null) continue
            guarded("event") {
                handleEvent(c.waitEvent(waitTimeoutSeconds()))
                if (statsWanted && System.nanoTime() >= nextStatsNanos) readStats()
                runAudioRecovery(c)
                runLiveReload()
            }
        }
        // What was queued behind the release never runs.
        while (true) guarded("command", (commands.poll() ?: break).rejected)
    }

    /**
     * The playback info's stats, read now and next in [STATS_INTERVAL_NANOS] (mpv thread). They are polled rather than
     * observed: mpv re-reads the bitrates and the late-frame count on every tick for an observer.
     */
    private fun readStats() {
        val c = core ?: return
        nextStatsNanos = System.nanoTime() + STATS_INTERVAL_NANOS
        val display = MpvState.DisplayMode(
            width = c.getDouble("display-width")?.toInt(),
            height = c.getDouble("display-height")?.toInt(),
            refreshRate = c.getDouble("display-fps"),
        )
        val reading = MpvState.stats(text = c::getString, number = c::getDouble, display = display)
        update { stats(reading) }
    }

    /** One turn of the mpv thread: what fails in it (a listener, a reply it can't read) is logged, and the thread goes on. */
    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            log.e(TAG, t) { "mpv $what failed" }
        }
    }

    private fun onHostReady() {
        if (stopped || core != null) return
        val c = try {
            MpvCore.create(baseOptions() + host.options() + options.extraOptions + ("pause" to yesNo(desiredPause || lifecycle.held)), ::setUp)
        } catch (t: Throwable) {
            log.e(TAG, t) { "mpv didn't start" }
            failVideo(log.redact(t.message ?: t.toString()))
            return
        }
        synchronized(coreLock) { core = c }
        for ((kind, id) in pendingTracks) applyTrack(c, kind, id)
        pendingTracks.clear()
        applyVideoLayout()
        if (shaders.isNotEmpty()) applyShaders()
        reconcileAudio(audio.requestAll())
        audioDevice?.let { logIfFailed("audio-device", c.setString("audio-device", it)) }
        host.bind(c, onMpvThread = { block -> post(block = block) }) { error -> post { onVideoReady(error) } }
    }

    /**
     * Readies a new core (mpv thread): its log file, the preferred audio output, the user's mpv.conf, the volume's top,
     * the settings made before it, and the properties ([OBSERVED]) and log lines this engine follows. An observation or
     * a log level mpv refuses throws, which fails the core.
     */
    private fun setUp(c: MpvCore) {
        options.logFile?.let { MpvLogFile.start(c, it, log) }
        defaultColorspaceHint = c.getString("target-colorspace-hint")
        // The preferred output where mpv lists it, unless the player already chose one.
        if (audioDevice == null) options.preferredAudioDevice?.takeIf { listed(it, c.getString("audio-device-list")) }?.let { audioDevice = it }
        // The volume's top before the user's mpv.conf, whose line mpv takes over it, and before the volume.
        logIfFailed("volume-max", c.setDouble("volume-max", options.volumeMax))
        // The user's mpv.conf after the engine's own options, read by mpv's own config parser; every later app write
        // yields to it (setAppProperty). Here, not before mpv_initialize, so its messages reach the log.
        for ((name, value) in userConfig.options) logIfFailed("mpv.conf $name", c.setOption(name, value))
        volumeMax = c.getDouble("volume-max") ?: options.volumeMax
        startupSettings["volume"]?.let { startupSettings["volume"] = num(it.toDouble().coerceAtMost(volumeMax)) }
        // As properties, so a value mpv rejects is logged like a live call instead of failing the core. Test and
        // diagnostic extraOptions win over them (a test's mute=yes stays muted).
        val pending = startupSettings.filterKeys { it !in options.extraOptions && userConfig.appWrites(it) }
        startupSettings.clear()
        for ((name, value) in pending) logIfFailed(name, c.setString(name, value))
        for ((i, p) in OBSERVED.withIndex()) c.observe(i.toLong(), p.first, p.second)
        c.requestLogMessages(options.logLevel)
    }

    /** The host's answer to [VideoHost.bind]: null once a file may load, else why video can't work, even after that. */
    private fun onVideoReady(error: String?) {
        if (stopped) return
        if (error != null) {
            failVideo("video output: $error", EngineErrorKind.DECODE)
            return
        }
        videoReady = true
        val load = pendingLoad
        pendingLoad = null
        load?.let(::startLoad)
    }

    /**
     * A load as this thread sends it ([startLoad]), with what a refusal of it gives back ([refuse]): the load it
     * replaced when mpv was never sent that one ([replaced]), and the subtitles that waited for the replaced load's file
     * ([outgoingSubtitles]).
     */
    private data class Load(val request: LoadRequest, val replaced: Load?, val outgoingSubtitles: List<List<String>>)

    /** Sends [load] to mpv; one mpv refuses never replaced the file playing ([refuse]). */
    private fun startLoad(load: Load) {
        send(load.request)?.let { refuse(load, it) }
    }

    /**
     * The file's values as properties ([MpvLoad]), then a plain loadfile: the files mpv opens from this one's playlist
     * keep them. A value ([MpvLoad.refusalFailsLoad]) or loadfile mpv refuses comes back as the error, and nothing
     * replaced the file playing; null once mpv took the file. A refused playback default is only logged.
     */
    private fun send(request: LoadRequest): EngineError? {
        val c = core ?: return null
        fun refusal(what: String, rc: Int) = EngineError("$what: ${MpvCore.errorString(rc)}", kind = MpvState.errorKind(rc))
        // The decoding and cache options are written only when they change: a `hwdec` write re-creates the playing
        // file's decoder. An extra option or a line of the user's mpv.conf of the same name wins.
        val decoding = MpvLoad.decodingOptions(request.options, request.live).filter { (name, value) -> name !in options.extraOptions && c.getString(name) != value }
        val fileValues = MpvLoad.fileProperties(request, cacheForced = userConfig["cache"] == "yes") + lifecycle.fileProperties
        for ((name, value) in userConfig.yielding(decoding + fileValues)) {
            val rc = c.setString(name, value)
            if (rc < 0 && MpvLoad.refusalFailsLoad(name)) return refusal(name, rc)
            logIfFailed(name, rc)
        }
        val headers = if (request.headers.isEmpty()) {
            c.command(*MpvLoad.CLEAR_HEADERS.toTypedArray())
        } else {
            c.setString("http-header-fields", MpvLoad.headerFields(request.headers))
        }
        if (headers < 0) return refusal("http-header-fields", headers)
        val (rc, entry) = c.loadfile(request.url, "replace")
        if (rc < 0) return refusal("loadfile", rc)
        sentRequest = request
        // The load sent is the latest ([load]); its file's events are told apart by the entry ([loadEntries]).
        val id = lifecycle.state.loadId
        if (entry != null) {
            loadEntries.issued(id, entry)
        } else {
            log.w(TAG) { "load $id: mpv's loadfile named no playlist entry; every file event of this load is ignored" }
        }
        return null
    }

    /** The live stream ended ([MpvLifecycle.takeLiveEnd]): its reload waits out its delay, or mpv pauses at the end. */
    private fun onLiveEnd(end: LiveEnd) {
        when (end) {
            is LiveEnd.Reload -> {
                liveReload = end
                liveReloadNanos = System.nanoTime() + end.delayMs * 1_000_000
            }
            LiveEnd.Pause -> core?.setFlag("pause", true)?.let { logIfFailed("pause", it) }
        }
    }

    /** Sends the live stream's file again once its reload's delay is over, unless something else came first. */
    private fun runLiveReload() {
        val due = liveReload ?: return
        if (System.nanoTime() < liveReloadNanos) return
        liveReload = null
        val request = sentRequest ?: return
        if (lifecycle.reload(due)) send(request)?.let { error -> update { fail(error) } }
    }

    /**
     * mpv refused [load] with [error]: the load fails with it, then the load it replaced is current again
     * ([MpvLifecycle.keepOutgoing]) with the subtitles that waited for its file, and what mpv reported of it meanwhile:
     * its first file-loaded that answered nothing then adds those subtitles now, as that file-loaded would have. A file
     * already open lets go of the refused load's demuxer ([releaseDemuxer]) in either case. A load current again that mpv
     * was never sent goes to mpv now: the video output is ready, as this load's send shows.
     */
    private fun refuse(load: Load, error: EngineError) {
        update { fail(error) }
        pendingSubtitles.clear()
        pendingSubtitles += load.outgoingSubtitles
        var opened = false
        update { opened = MpvLifecycle.KeptEvent.OPENED in keepOutgoing().events }
        if (lifecycle.isFileLoaded) releaseDemuxer()
        if (opened) addPendingSubtitles()
        load.replaced?.let(::startLoad)
    }

    /**
     * The current load's file is open: a demuxer it asked for by name ([LoadRequest.demuxerFormat]) is not for what mpv
     * opens beside it, as the hls one refuses a subtitle file. The next load, a live reload too, writes its own.
     */
    private fun releaseDemuxer() {
        if (userConfig.appWrites("demuxer-lavf-format")) core?.setString("demuxer-lavf-format", "")?.let { logIfFailed("demuxer-lavf-format", it) }
    }

    /** The subtitles added before the load's file opened ([addSubtitle]), now that it did. */
    private fun addPendingSubtitles() {
        val c = core ?: return
        for (args in pendingSubtitles) logIfFailed("sub-add", c.command(*args.toTypedArray()))
        pendingSubtitles.clear()
    }

    private fun applyTrack(c: MpvCore, kind: TrackKind, id: Long?) {
        val property = when (kind) {
            TrackKind.VIDEO -> "vid"
            TrackKind.AUDIO -> "aid"
            TrackKind.SUBTITLE -> "sid"
        }
        logIfFailed(property, c.setString(property, id?.toString() ?: "no"))
    }

    private fun handleEvent(ev: MemorySegment) {
        when (mpv_event.event_id(ev)) {
            MpvFfi.MPV_EVENT_PROPERTY_CHANGE() -> onProperty(mpv_event.reply_userdata(ev), mpv_event.data(ev))
            MpvFfi.MPV_EVENT_START_FILE() -> {
                startedEntry = mpv_event_start_file.playlist_entry_id(mpv_event.data(ev))
                update { startFileOf(loadEntries.loadOf(startedEntry)) }
            }
            MpvFfi.MPV_EVENT_FILE_LOADED() -> {
                var opened = false
                update { opened = fileLoadedOf(loadEntries.loadOf(startedEntry)) }
                audioRecovery?.setFileLoaded(true, nowMillis())
                // The load's demuxer and subtitles are its own file's: a replaced file's late file-loaded keeps them.
                if (opened) {
                    releaseDemuxer()
                    addPendingSubtitles()
                }
            }
            MpvFfi.MPV_EVENT_PLAYBACK_RESTART() -> {
                host.playbackRestarted()
                update { playbackRestartOf(loadEntries.loadOf(startedEntry)) }
            }
            MpvFfi.MPV_EVENT_END_FILE() -> {
                // Read before the next mpv_wait_event, which reuses the event's memory.
                val end = mpv_event.data(ev)
                val reason = mpv_event_end_file.reason(end)
                val code = mpv_event_end_file.error(end)
                val load = loadEntries.loadOf(mpv_event_end_file.playlist_entry_id(end))
                // The log lines that explain a failure wait behind its end-file: taken first, so the error goes out with them.
                val next = if (reason == MpvFfi.MPV_END_FILE_REASON_ERROR()) core?.let(::takePendingBehindEndFile) else null
                update { endFileOf(load, reason, code, MpvCore.errorString(code)) }
                audioRecovery?.setFileLoaded(false, nowMillis())
                next?.let(::handleEvent)
            }
            // mpv names the URL it failed to open ("Failed to open <url>."), and stream URLs carry API keys: the line
            // goes to the log redacted (EngineLog), to the lifecycle as it is (the HTTP status, the error it names).
            MpvFfi.MPV_EVENT_LOG_MESSAGE() -> {
                val m = mpv_event.data(ev)
                val text = mpv_event_log_message.text(m).utf8().orEmpty().trimEnd()
                val prefix = mpv_event_log_message.prefix(m).utf8().orEmpty()
                val level = mpv_event_log_message.log_level(m)
                update { logLine(text, error = level <= LOG_LEVEL_ERROR, prefix = prefix, warning = level <= LOG_LEVEL_WARN) }
                log.log(engineLevel(level), MPV_TAG, null) { "[$prefix] $text" }
            }
            MpvFfi.MPV_EVENT_SHUTDOWN() -> shutdown()
        }
    }

    /**
     * Takes what mpv has pending behind an error end-file, without blocking, up to the first event that starts or ends
     * a file, which comes back unhandled (null once nothing is pending); the state it changes goes out with the error,
     * not before it. mpv buffers a client's log lines apart from its events and hands out queued events and property
     * changes first (`mpv_wait_event`), so the lines explaining a failed open (FFmpeg's "HTTP error 404 Not Found"),
     * logged before the end-file was posted, still wait behind it when this thread was busy as the open failed (a
     * listener callback, a stats read). mpv-build's Android library takes them the same way.
     */
    private fun takePendingBehindEndFile(c: MpvCore): MemorySegment? {
        holdingEmits = true
        try {
            while (true) {
                val ev = c.waitEvent(0.0)
                when (mpv_event.event_id(ev)) {
                    MpvFfi.MPV_EVENT_NONE() -> return null
                    MpvFfi.MPV_EVENT_START_FILE(), MpvFfi.MPV_EVENT_FILE_LOADED(), MpvFfi.MPV_EVENT_PLAYBACK_RESTART(),
                    MpvFfi.MPV_EVENT_END_FILE(), MpvFfi.MPV_EVENT_SHUTDOWN() -> return ev
                    else -> handleEvent(ev)
                }
            }
        } finally {
            holdingEmits = false
        }
    }

    private fun onProperty(id: Long, p: MemorySegment) {
        val (name, _) = OBSERVED.getOrNull(id.toInt()) ?: return
        val data = mpv_event_property.data(p)
        val format = mpv_event_property.format(p)
        val string = if (format == MpvFfi.MPV_FORMAT_STRING() && data.address() != 0L) data.get(ValueLayout.ADDRESS, 0).utf8() else null
        when (name) {
            "current-ao" -> audioRecovery?.setOutput(string, nowMillis())
            "audio-device-list" -> {
                audioRecovery?.onDeviceListChanged(nowMillis())
                update { if (string != null) text(name, string) else unavailable(name) }
            }
            "osd-dimensions" -> {
                osdDimensions = string
                val aspect = MpvState.surfaceAspect(string)
                if (aspect != surfaceAspect) {
                    surfaceAspect = aspect
                    if (core != null) applyVideoLayout()
                }
                if (!subtitleStyle.useMargins && !videoLayout.overflows) applySubtitlePlacement()
            }
            "current-tracks/sub/codec" -> if (string != subtitleCodec) {
                subtitleCodec = string
                applySubtitlePlacement()
            }
            "vo-configured" -> if (format == MpvFfi.MPV_FORMAT_FLAG() && data.address() != 0L && data.get(ValueLayout.JAVA_INT, 0) == 0) host.videoGone()
            "video-target-params" -> update { outputRange(MpvState.outputRange(string)) }
            "video-params" -> {
                host.videoParams(string)
                ambientLighting.onVideoParams(MpvState.displayAspect(string))
                MpvState.shownPicture(string)?.takeIf { it.sideways != pictureSideways || it.crop != pictureCrop }?.let {
                    pictureSideways = it.sideways
                    pictureCrop = it.crop
                    if (core != null) applyVideoLayout()
                }
                update { if (string != null) text(name, string) else unavailable(name) }
            }
            else -> update {
                when {
                    format == MpvFfi.MPV_FORMAT_DOUBLE() && data.address() != 0L -> double(name, data.get(ValueLayout.JAVA_DOUBLE, 0))
                    format == MpvFfi.MPV_FORMAT_FLAG() && data.address() != 0L -> flag(name, data.get(ValueLayout.JAVA_INT, 0) != 0)
                    string != null -> text(name, string)
                    else -> unavailable(name)
                }
            }
        }
    }

    /** Applies [change] to the lifecycle (mpv thread), follows a live stream's end and publishes what is due ([emit]). */
    private inline fun update(change: MpvLifecycle.() -> Unit) {
        lifecycle.change()
        lifecycle.takeLiveEnd()?.let(::onLiveEnd)
        currentState = lifecycle.state
        emit()
    }

    /** Hands the listener what is due ([MpvLifecycle.publishable]), unless held behind an end-file ([holdingEmits]). */
    private fun emit() {
        if (holdingEmits) return
        lifecycle.publishable()?.let { listener?.onState(it) }
    }

    /** How long mpv_wait_event may block: until the next stats reading, audio or live reload is due, else until woken. */
    private fun waitTimeoutSeconds(): Double {
        val stats = if (statsWanted) (nextStatsNanos - System.nanoTime()).coerceAtLeast(0) / 1e9 else null
        val audio = audioRecovery?.nextDueAt()?.let { (it - nowMillis()).coerceAtLeast(0) / 1e3 }
        val live = if (liveReload != null) (liveReloadNanos - System.nanoTime()).coerceAtLeast(0) / 1e9 else null
        return listOfNotNull(stats, audio, live).minOrNull() ?: -1.0
    }

    /**
     * Reloads the audio output when [audioRecovery] says so (mpv thread); its give-up stops the file and fails it as
     * the audio output's ([EngineErrorKind.AUDIO_OUTPUT]).
     */
    private fun runAudioRecovery(c: MpvCore) {
        when (val action = audioRecovery?.next(nowMillis()) ?: return) {
            is AudioRecovery.Action.Reload -> {
                log.w(TAG) { "audio output: ao-reload (${action.reason}, attempt ${action.attempt})" }
                logIfFailed("ao-reload", c.command("ao-reload"))
            }
            AudioRecovery.Action.GiveUp -> {
                log.w(TAG) { "audio output: still none after ${AudioRecovery.NULL_BUDGET} reloads; stopping the file" }
                logIfFailed("stop", c.command("stop"))
                val message = "audio output failed: no audio device took the audio after ${AudioRecovery.NULL_BUDGET} reloads"
                update { fail(EngineError(message, kind = EngineErrorKind.AUDIO_OUTPUT)) }
            }
        }
    }

    private fun nowMillis() = System.nanoTime() / 1_000_000

    /** Fails the playback for good: with no mpv or no video output, this load and every later one ([videoFailure]). */
    private fun failVideo(message: String, kind: EngineErrorKind = EngineErrorKind.OTHER) {
        val error = EngineError(message, kind = kind)
        videoFailure = error
        pendingLoad = null
        update { fail(error) }
    }

    private fun logIfFailed(what: String, rc: Int) {
        if (rc < 0) log.w(TAG) { "mpv $what: ${MpvCore.errorString(rc)}" }
    }

    private fun shutdown() {
        if (stopped) return
        stopped = true
        released = true
        listener = null
        // mpv's own shutdown comes without a release: no attach after it either.
        synchronized(attachLock) { detached = true }
        val c = core
        synchronized(coreLock) { core = null }
        if (c == null) {
            val closed = host.close()
            host.released().whenComplete { clean, _ -> finishRelease(closed && clean == true) }
            return
        }
        // Nothing plays on while the host lets go, however long that takes (a Linux window that doesn't draw).
        logIfFailed("stop", c.command("stop"))
        host.unbind(c)
        val closed = host.close()
        Thread({
            var hostReleased: CompletableFuture<Boolean>? = null
            try {
                // Never under a render context still on the core: libmpv needs it freed first.
                if (host.awaitUnbound()) {
                    c.terminateDestroy()
                    hostReleased = host.released()
                }
            } finally {
                hostReleased?.whenComplete { clean, _ -> finishRelease(closed && clean == true) } ?: finishRelease(false)
            }
        }, "mpv-terminate").apply { isDaemon = true; start() }
    }

    /** Ends [release] ([awaitReleased]): [released], or abandoned with something native left alive on the window. */
    private fun finishRelease(released: Boolean) {
        if (!released) log.e(TAG) { "release: the video output was left alive in a native call; the window must outlive it" }
        releaseOutcome = if (released) ReleaseOutcome.RELEASED else ReleaseOutcome.ABANDONED
        terminated.countDown()
    }

    /**
     * The desktop's own startup options; [MpvCore.create] sets every engine's (`COMMON_MPV_OPTIONS`) before them. The
     * TLS roots file is written here on the first engine's start when the app passes none ([SystemRoots]).
     */
    private fun baseOptions(): Map<String, String> = linkedMapOf(
        // With no audio device that opens, mpv plays on as with ao=null; a device that played and went away is reloaded
        // ([AudioRecovery]).
        "audio-fallback-to-null" to "yes",
        // libass's caches in MiB, half of its default: with typeset subtitles that held 94 MB more on a Steam Deck and
        // drew no faster.
        "sub-bitmap-max-size" to "96",
        "screenshot-directory" to options.screenshotDirectory,
        "tls-ca-file" to (options.tlsCaFile ?: SystemRoots.pemFile).toString(),
    ).apply {
        options.shaderCache?.let { put("gpu-shader-cache-dir", Files.createDirectories(it).toString()) }
        options.subtitleFontsDirectory?.let { put("sub-fonts-dir", it.toString()) }
        options.subtitleFallbackFont?.let { put("sub-fallback-font", it) }
    }

    private companion object {
        const val TAG = "MpvPlayerEngine"
        /** The tag of mpv's own log lines. */
        const val MPV_TAG = "mpv"

        /** How often the stats are read while they are wanted. */
        const val STATS_INTERVAL_NANOS = MPV_STATS_INTERVAL_MS * 1_000_000

        /** client.h's `MPV_LOG_LEVEL_ERROR` and `MPV_LOG_LEVEL_WARN`: a line at one or below (more severe) is one. */
        const val LOG_LEVEL_ERROR = 20
        const val LOG_LEVEL_WARN = 30
        /** client.h's `MPV_LOG_LEVEL_INFO`. */
        const val LOG_LEVEL_INFO = 40

        /** An mpv log level's line at the engine log's level: `v` and finer at debug. */
        fun engineLevel(level: Int): EngineLogger.Level = when {
            level <= LOG_LEVEL_ERROR -> EngineLogger.Level.ERROR
            level <= LOG_LEVEL_WARN -> EngineLogger.Level.WARN
            level <= LOG_LEVEL_INFO -> EngineLogger.Level.INFO
            else -> EngineLogger.Level.DEBUG
        }

        /** Whether mpv's `audio-device-list` ([list], its JSON) names [device]. */
        fun listed(device: String, list: String?): Boolean =
            list != null && Json.parseToJsonElement(list).jsonArray.any { it.jsonObject["name"]?.jsonPrimitive?.content == device }

        /**
         * Observed properties, [MpvLifecycle]'s and the desktop's own; the index is the reply_userdata. Node properties
         * come as their JSON text (MPV_FORMAT_STRING), which [MpvState] reads. Read first by a started core: the
         * formats come from the bindings, whose class initializer loads libmpv, which an engine does only as it starts
         * ([MpvCore.create]), where a libmpv that doesn't load fails the playback.
         */
        val OBSERVED: List<Pair<String, Int>> by lazy {
            MpvLifecycle.DOUBLES.map { it to MpvFfi.MPV_FORMAT_DOUBLE() } +
                MpvLifecycle.FLAGS.map { it to MpvFfi.MPV_FORMAT_FLAG() } +
                (MpvLifecycle.TEXTS + MpvLifecycle.AUDIO_DEVICE_TEXTS).map { it to MpvFfi.MPV_FORMAT_STRING() } +
                listOf(
                    // The output's shape, which a stretched picture takes.
                    "osd-dimensions" to MpvFfi.MPV_FORMAT_STRING(),
                    // The subtitle shown: whether the style's own place applies to it (SubtitleStyle.position).
                    "current-tracks/sub/codec" to MpvFfi.MPV_FORMAT_STRING(),
                    // The colour space mpv renders to for the display: what the display gets (HDR or SDR).
                    "video-target-params" to MpvFfi.MPV_FORMAT_STRING(),
                    // mpv has a video output: false once nothing with a picture plays (VideoHost.videoGone).
                    "vo-configured" to MpvFfi.MPV_FORMAT_FLAG(),
                    // The audio output in use: `null` once mpv fell back from a device that failed (AudioRecovery).
                    "current-ao" to MpvFfi.MPV_FORMAT_STRING(),
                )
        }

        fun num(v: Double) = String.format(Locale.ROOT, "%.3f", v)
        fun yesNo(v: Boolean) = if (v) "yes" else "no"
    }
}
