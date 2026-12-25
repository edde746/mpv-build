package dev.edde746.mpv.engine.jvm.video

import java.util.concurrent.atomic.AtomicBoolean

/**
 * When the video plane presents: mpv has a new frame, or a present is owed ([owe]: a new size, shown again, a colour
 * change) and mpv gave the plane a frame before, so it has one to render again, paused or not. Never an empty buffer as
 * the first present: a compositor may ignore the frame callback of that commit forever.
 *
 * Nothing is presented while [holds]: from a change of the source until the plane decided its colours for it, and while
 * mpv switches to them. mpv's render call takes a frame it has queued whether or not it announced it, so even a redraw
 * could show a new file's first frame in the last one's colours. The plane takes the frames unshown meanwhile, and the
 * present owed then shows the latest one. On the plane's thread, but for [source] and [owe].
 */
internal class FrameGate {
    @Volatile private var sourceKnown = true
    /** The source changed since the plane last decided its colours for a known one. */
    @Volatile private var undecided = false
    private val owed = AtomicBoolean(false)
    private var hasFrame = false

    /** mpv's output colour is being switched on the mpv thread. */
    var switching = false

    val holds: Boolean get() = undecided || switching

    /** The source changed (any thread, before the plane is asked to [decide]); [known] once its colours are. */
    fun source(known: Boolean) {
        sourceKnown = known
        undecided = true
    }

    /** Whether the plane may decide its colours now: the source is known. It reads the source after this. */
    fun decide(): Boolean {
        undecided = false
        if (sourceKnown) return true
        undecided = true
        return false
    }

    /** A present is owed (any thread), kept while the gate [holds]. */
    fun owe(): Unit = owed.set(true)

    /** Whether to present now; [frameReady]: mpv announced a new frame. */
    fun presents(frameReady: Boolean): Boolean = !holds && (frameReady || (owed.get() && hasFrame))

    /** A present begins, which pays what is owed. */
    fun presenting(): Unit = owed.set(false)

    /** mpv gave the plane a frame, shown or only taken. */
    fun gotFrame() {
        hasFrame = true
    }

    /** The frames so far are gone: mpv's render context, or its video output. */
    fun noFrame() {
        hasFrame = false
    }
}
