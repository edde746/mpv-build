package dev.edde746.mpv.engine.jvm.video

/**
 * The size of the video plane's EGL surface, which the next frame is drawn at. A driver may take the buffer for that
 * frame as soon as the surface is made current and keep it until a frame is presented, whatever size the window is
 * given meanwhile (Mesa does, on a GPU and in software): the frame then goes out in a buffer of the old size, and a
 * paused film has no later one to put it right. So the window is resized only while no such buffer can exist, right
 * after a present, and otherwise a new surface takes the old one's place.
 */
internal class SurfaceSize(
    /** Opens a surface of this size, current on the calling thread, in the place of the last one. */
    private val open: (width: Int, height: Int) -> Unit,
    /** Resizes the open surface's window, for the buffers the driver takes from then on. */
    private val resize: (width: Int, height: Int) -> Unit,
) {
    var width = 0
        private set
    var height = 0
        private set

    /** The driver may hold a buffer for the next frame already. */
    private var holdsBuffer = true

    /** The next frame is drawn at [width] × [height]. */
    fun set(width: Int, height: Int) {
        if (width != this.width || height != this.height) {
            if (holdsBuffer) open(width, height) else resize(width, height)
            this.width = width
            this.height = height
        }
        holdsBuffer = true
    }

    /** The frame drawn was presented, and its buffer with it. */
    fun presented() {
        holdsBuffer = false
    }
}
