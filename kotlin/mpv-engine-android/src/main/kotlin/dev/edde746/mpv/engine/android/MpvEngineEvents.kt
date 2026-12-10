package dev.edde746.mpv.engine.android

/**
 * Moments of an [MpvPlayerEngine]'s life an app may mark: performance marks, diagnostics, device tests. Every method
 * does nothing unless overridden. They are called on the thread the moment happens on (the caller's, the engine's
 * executor or the library's delivery thread) and must return quickly; one that throws is logged and the engine goes on.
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

    /** A file's `loadfile` was issued to mpv; the engine's executor. */
    public fun onLoadfile() {}

    /** A load's first playback restart: its first frame; the delivery thread. */
    public fun onPlaying() {}

    /** [MpvPlayerEngine.release] was called; the caller's thread. */
    public fun onReleased() {}

    /** A released engine starts terminating mpv, its host's Surfaces already let go; the engine's executor. */
    public fun onTerminate() {}
}
