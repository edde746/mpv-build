package dev.edde746.mpv.engine.jvm.video

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.jvm.MpvEngineOptions
import dev.edde746.mpv.engine.jvm.core.MpvCore
import java.util.concurrent.CompletableFuture

/**
 * Where mpv's video goes on this OS. The engine drives it from its mpv thread; the UI side comes from
 * [Content] and [attach].
 *
 * Order: [attach] (UI thread) → `onReady` → [options] → mpv_initialize → [bind] → `onVideoReady` →
 * loadfile … [unbind] → [close] → [awaitUnbound] → mpv_terminate_destroy, which never runs while the host still uses
 * the core → [released]. Without a core: [close] → [released].
 *
 * The hooks after [Content] let a host take part in the playback (an output that decides HDR itself, a host with its
 * own frame timing); each does nothing by default.
 */
internal interface VideoHost {
    /**
     * Hooks the host into [window] (its UI thread), then calls [onReady] (any thread) once [options] can be read.
     * Idempotent.
     */
    fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit)

    /** mpv options the host needs before mpv_initialize (`vo`, `wid`, …). */
    fun options(): Map<String, String>

    /**
     * The options the host keeps for itself, each with why: the user's mpv.conf lines that set one are skipped
     * ([dev.edde746.mpv.engine.MpvUserConfig]).
     */
    val reservedOptions: Map<String, String> get() = emptyMap()

    /** The hardware decoder mpv can use on this host's video output; the engine applies each file's `hwdec`. */
    val hardwareDecoder: HardwareDecoder

    /**
     * Called on the mpv thread after mpv_initialize. Calls [onVideoReady] (any thread) with null once a file may be
     * loaded, or with the reason video cannot work; and with the reason once more should video stop working later,
     * while bound. The engine fails the playback, and every later load, with it.
     *
     * [onMpvThread] (any thread) queues a block for the mpv thread, where [core] takes properties and commands: the
     * thread that renders mpv's video must not call them, as mpv may answer only once it rendered (render.h, Threading).
     * A block queued once the core is going never runs.
     */
    fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit)

    /** Called on the mpv thread once its event loop has stopped: the host lets go of [core] ([awaitUnbound]). */
    fun unbind(core: MpvCore)

    /**
     * Blocks, off the mpv thread, until the host no longer touches the core [unbind] let go of. True once
     * mpv_terminate_destroy may run; false when it never may (the host's native resources still on the core, left
     * alive rather than freed out of order).
     */
    fun awaitUnbound(): Boolean

    /**
     * Frees UI-side resources; the host is unusable afterwards. False when some were left alive, still on the window
     * (a thread stuck in a native call): the window must then outlive them.
     */
    fun close(): Boolean

    /**
     * mpv let go of the video output for good (terminated, or never started), any thread; not after a teardown
     * abandoned. The answer completes, never blocking a caller, once nothing the host makes goes on the window any
     * more: true when nothing native is left on it, false when something is (the window must outlive it).
     */
    fun released(): CompletableFuture<Boolean> = CompletableFuture.completedFuture(true)

    /** The Compose element standing for the video in [window]: transparent where the video shows through it. */
    @Composable
    fun Content(window: DirectCompositionWindowScope, modifier: Modifier)

    /** mpv reports the source's `video-params` (its JSON; null while there is no video), on the mpv thread. */
    fun videoParams(json: String?) {}

    /** mpv closed its video output (stopped, or a file without a picture), on the mpv thread; not between two videos. */
    fun videoGone() {}

    /** A file started playing or a seek landed (mpv's playback-restart), on the mpv thread. */
    fun playbackRestarted() {}

    /**
     * Whether HDR may go out as HDR ([dev.edde746.mpv.engine.PlayerEngine.setHdrOutput]), any thread: true when the
     * host owns that decision and took it; false leaves it to the engine (mpv's `target-colorspace-hint`).
     */
    fun setHdrOutput(enabled: Boolean): Boolean = false

    /**
     * Whether the output can carry HDR at all: the engine refuses HDR otherwise ([dev.edde746.mpv.engine.EngineFeatures.hdrControl]
     * is false). mpv's own window on Windows can; an output that draws through an 8-bit image can't.
     */
    val carriesHdr: Boolean get() = true

    /** Who tone-maps HDR shown as HDR, where the host decides it: mpv, to the display's peak ([player]), or the display's compositor. */
    fun setToneMapping(player: Boolean) {}

    /** The host's state for diagnostics ([dev.edde746.mpv.engine.jvm.MpvPlayerEngine.videoOutputStats]), any thread. */
    fun stats(): Map<String, Any?> = emptyMap()

    companion object {
        /** The host of this OS: Windows' child window, Linux's video plane (Wayland). */
        fun forCurrentOs(options: MpvEngineOptions): VideoHost {
            val os = System.getProperty("os.name")
            return when {
                os.startsWith("Windows") -> Win32VideoHost(options.windowClassName, options.log)
                os.startsWith("Linux") -> WaylandVideoHost(options.log, tellsRefresh = options.userConfig.appWrites("display-fps-override"))
                else -> error("No desktop video host for $os (macOS uses the native Swift player)")
            }
        }
    }
}
