package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.AudioState
import dev.edde746.mpv.engine.MpvLifecycle

/**
 * Moments of an [MpvPlayerEngine]'s life an app may mark: performance marks, diagnostics, device tests. Every method
 * does nothing unless overridden. They are called on the thread the moment happens on (the caller's, the engine's
 * executor, or the engine's event lane: mpv's callbacks run there one at a time, in mpv's order, on a thread named
 * `mpv-engine-events-<n>` that may be replaced by a new one of the same name after idling, and is never the executor,
 * so a method told there may call [MpvPlayerEngine.properties]) and must return quickly; one that throws is logged and
 * the engine goes on.
 */
public interface MpvEngineEvents {
    /**
     * mpv was created and initialized, so libmpv and its FFmpeg libraries are in the process (a crash reporter may
     * refresh its list of loaded native libraries here); the engine's executor. A music player
     * ([androidAudioPlayer]) tells it too.
     */
    public fun onStarted() {}

    /** [MpvPlayerEngine.load] was entered; the caller's thread. */
    public fun onLoad() {}

    /** A file's `loadfile` was issued to mpv; the engine's executor. Before the load's [onFileOpened]. */
    public fun onLoadfile() {}

    /**
     * mpv opened a file of the load [loadId] ([MpvPlayerEngine.load]'s id) after its `file-loaded`: its tracks,
     * chapters and length are known. Each entry of a playlist the load opened tells it too. Called on the engine's
     * event lane (a thread named `mpv-engine-events-<n>`, one at a time with mpv's other callbacks, never mpv's own
     * delivery thread or the engine's executor), after the load's [onLoadfile] returned.
     */
    public fun onFileOpened(loadId: Long) {}

    /**
     * A load's first playback restart: its first frame. Called on the engine's event lane (a thread named
     * `mpv-engine-events-<n>`, one at a time with mpv's other callbacks, never mpv's own delivery thread or the
     * engine's executor).
     */
    public fun onPlaying() {}

    /**
     * The audio options the engine applied, after each change to them (passthrough, normalization, the channel limit
     * and its fold, the speed): the [state] mpv took as a whole, which is the one kept where mpv refused a write; the
     * engine's executor.
     */
    public fun onAudioState(state: AudioState) {}

    /** [MpvPlayerEngine.release] was called; the caller's thread. */
    public fun onReleased() {}

    /** A released engine starts terminating mpv, its host's Surfaces already let go; the engine's executor. */
    public fun onTerminate() {}
}

/**
 * Hands [tell] the app's events for what a refusal applied of the load current again ([MpvLifecycle.keepOutgoing]):
 * one [MpvEngineEvents.onFileOpened] per file that opened and one [MpvEngineEvents.onPlaying] per first frame, in mpv's
 * order. [tell] makes each call with its name (the engine logs one that throws).
 */
internal fun MpvLifecycle.KeptEvents.tellTo(tell: (name: String, call: (MpvEngineEvents) -> Unit) -> Unit) {
    for (event in events) {
        when (event) {
            MpvLifecycle.KeptEvent.STARTED -> {}
            MpvLifecycle.KeptEvent.OPENED -> tell("file opened") { it.onFileOpened(loadId) }
            MpvLifecycle.KeptEvent.FIRST_FRAME -> tell("playing") { it.onPlaying() }
        }
    }
}
