package dev.edde746.mpv.engine.jvm

/** How [MpvPlayerEngine.release] ended, as [MpvPlayerEngine.awaitReleased] answers. */
public enum class ReleaseOutcome {
    /**
     * Not finished yet: [MpvPlayerEngine.release] wasn't called, or its teardown is still running (mpv's own can wait
     * on the network). Wait again, or keep the window as for [ABANDONED].
     */
    PENDING,

    /** mpv's core is destroyed and the video output let go of the window: the app may dispose the window. */
    RELEASED,

    /**
     * The teardown gave up on a native call that never returned (a video driver's, typically): the video output, and
     * mpv's core unless it was already destroyed, are left alive, and may still draw into the window. Never dispose
     * the window: hide it and keep it, or leak it deliberately, and log it.
     */
    ABANDONED,
}
