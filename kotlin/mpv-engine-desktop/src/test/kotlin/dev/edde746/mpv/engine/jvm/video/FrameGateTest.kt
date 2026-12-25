package dev.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrameGateTest {
    private val gate = FrameGate()

    /** The plane shows a file whose colours are decided. */
    private fun showing() {
        gate.source(known = true)
        gate.decide()
        gate.presenting()
        gate.gotFrame()
    }

    @Test
    fun aNewFrameFromMpvPresents() {
        assertTrue(gate.presents(frameReady = true))
        showing()
        assertTrue(gate.presents(frameReady = true))
        assertFalse(gate.presents(frameReady = false), "nothing new and nothing owed")
    }

    /** A compositor may never call back for an empty first buffer: a size or colour change waits for mpv's first frame. */
    @Test
    fun anOwedPresentBeforeMpvsFirstFrameWaits() {
        gate.owe()
        assertFalse(gate.presents(frameReady = false))
    }

    /** Hidden and shown again while paused, mpv sends no new frame: the plane renders its last one again. */
    @Test
    fun aPlaneShownAgainWhilePausedRedisplaysItsLastFrame() {
        showing()
        gate.owe()
        assertTrue(gate.presents(frameReady = false))
    }

    /**
     * The next file on the same plane: a redraw (a new size) could show the first frame mpv queued but hasn't announced,
     * so nothing goes out before its colours are decided and mpv switched to them. Then the frame taken does, paused as
     * it may be, without a second one.
     */
    @Test
    fun theNextFilesFirstFrameWaitsForItsColours() {
        showing()
        gate.source(known = false)
        gate.owe()
        assertFalse(gate.presents(frameReady = false), "a redraw")
        assertFalse(gate.decide())
        assertFalse(gate.presents(frameReady = false), "a redraw after the plane saw the change")
        assertFalse(gate.presents(frameReady = true), "the first frame")
        gate.gotFrame()

        gate.source(known = true)
        assertFalse(gate.presents(frameReady = true), "known, not decided")
        assertTrue(gate.decide())
        gate.switching = true
        assertFalse(gate.presents(frameReady = true), "mpv switches its colours")
        gate.switching = false
        assertTrue(gate.presents(frameReady = false))
    }

    /** Without a video nothing redraws the picture that was taken off. */
    @Test
    fun aPictureTakenOffStaysOff() {
        showing()
        gate.source(known = false)
        gate.decide()
        gate.noFrame()
        gate.source(known = true)
        gate.decide()
        gate.owe()
        assertFalse(gate.presents(frameReady = false))
        assertTrue(gate.presents(frameReady = true), "the next video's first frame")
    }
}
