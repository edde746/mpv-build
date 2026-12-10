package dev.edde746.mpv.engine.jvm.video

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.jvm.MpvEngineOptions
import dev.edde746.mpv.engine.jvm.WaylandSession
import dev.edde746.mpv.engine.jvm.core.MpvCore
import java.awt.Component
import java.awt.Container
import java.awt.Window

/**
 * Where mpv's video goes on this OS. The engine drives it from its mpv thread; the UI side comes from
 * [Content] and [attach].
 *
 * Order: [attach] (UI, once the window shows) → `onReady` → [options] → mpv_initialize → [bind] → `onVideoReady` →
 * loadfile … [unbind] → [awaitUnbound] → mpv_terminate_destroy, which never runs while the host still uses the core.
 *
 * The hooks after [Content] let a host take part in the playback (an output that decides HDR itself, a host with its
 * own frame timing); each does nothing by default.
 */
internal interface VideoHost {
    /**
     * Hooks the host into [window] (UI thread). Returns false while the window's canvas does not exist yet, so the
     * caller retries; after returning true it calls [onReady] (any thread) once [options] can be read. Idempotent.
     */
    fun attach(window: Window, onReady: () -> Unit): Boolean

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
     */
    fun bind(core: MpvCore, onVideoReady: (error: String?) -> Unit)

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

    /** The Compose element standing for the video: transparent where the video shows through it. */
    @Composable
    fun Content(modifier: Modifier)

    /** mpv reports the source's `video-params` (its JSON; null while there is no video), on the mpv thread. */
    fun videoParams(json: String?) {}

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
        /**
         * The host of this OS: Windows' child window, Linux's video plane in a Wayland session (AWT on JetBrains
         * Runtime's WLToolkit); Linux without one gets a host whose every playback fails saying why
         * ([UnsupportedVideoHost.X11_SESSION]).
         */
        fun forCurrentOs(options: MpvEngineOptions): VideoHost {
            val os = System.getProperty("os.name")
            return when {
                os.startsWith("Windows") -> Win32VideoHost(options.windowClassName, options.log)
                os.startsWith("Linux") ->
                    if (WaylandSession.active) WaylandVideoHost(options.log) else UnsupportedVideoHost(UnsupportedVideoHost.X11_SESSION)
                else -> error("No desktop video host for $os (macOS uses the native Swift player)")
            }
        }
    }
}

/** A system the engine shows no video on: the app runs, but every playback fails with [reason]. */
internal class UnsupportedVideoHost(private val reason: String) : VideoHost {
    override fun attach(window: Window, onReady: () -> Unit): Boolean {
        onReady()
        return true
    }

    override fun options(): Map<String, String> = linkedMapOf("vo" to "null")

    override val hardwareDecoder = HardwareDecoder.LINUX

    override fun bind(core: MpvCore, onVideoReady: (error: String?) -> Unit) = onVideoReady(reason)

    override val carriesHdr = false

    override fun unbind(core: MpvCore) = Unit

    override fun awaitUnbound() = true

    override fun close() = true

    @Composable
    override fun Content(modifier: Modifier) = Box(modifier.drawBehind { drawRect(Color.Black) })

    companion object {
        /** The message an X11 session's playback fails with. */
        const val X11_SESSION = "Video needs a Wayland session. This looks like an X11 session; log in under Wayland, " +
            "or run X11 applications through XWayland instead."
    }
}

private fun Class<*>.isNamed(name: String) = generateSequence(this) { it.superclass }.any { it.name == name }

/** First component in [root]'s tree whose class (or a superclass) is [className]. */
internal fun findComponent(root: Component, className: String): Component? {
    if (root.javaClass.isNamed(className)) return root
    if (root is Container) for (child in root.components) findComponent(child, className)?.let { return it }
    return null
}
