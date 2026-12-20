package dev.edde746.mpv.engine.jvm.video

/**
 * When the Windows video host's child window may show and when it goes, against the video element's composition and
 * the engine's release ([Win32VideoHost]). Any thread; each call answers what its caller does next.
 *
 * - The element is transparent ([showable]) only once the child exists and was sized to the window ([created]), and
 *   never again once the child is going.
 * - mpv lets go of the child ([released]): with no element composed the child goes at once; with one, it stays (black)
 *   until the last element leaves composition ([disposed]). Either way it goes once.
 * - No child is made once mpv let go ([mayCreate]): a release that comes first cancels the creation.
 */
internal class ChildLife {
    private var ready = false
    private var composed = 0
    private var released = false
    private var gone = false

    /** The child may be made now; false once mpv let go of it ([released]). */
    @Synchronized
    fun mayCreate(): Boolean = !released

    /** The child exists, [fitted] to the window or not. True when the element may now turn transparent. */
    @Synchronized
    fun created(fitted: Boolean): Boolean {
        ready = fitted
        return showable()
    }

    /** The element may be transparent: the child is there, fitted, and not going. */
    @Synchronized
    fun showable(): Boolean = ready && !gone

    /** A video element entered composition. */
    @Synchronized
    fun composed() {
        composed++
    }

    /** A video element left composition. True when the child goes now. */
    @Synchronized
    fun disposed(): Boolean {
        composed--
        return released && composed == 0 && goOnce()
    }

    /** mpv let go of the child for good. True when the child goes now; false while an element still shows it. */
    @Synchronized
    fun released(): Boolean {
        released = true
        return composed == 0 && goOnce()
    }

    private fun goOnce(): Boolean {
        if (gone) return false
        gone = true
        return true
    }
}
