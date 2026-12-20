package dev.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoPlanePresentsTest {
    @Test
    fun aNewFrameFromMpvPresents() {
        assertTrue(presents(frameReady = true, forced = false, rendered = false))
        assertTrue(presents(frameReady = true, forced = false, rendered = true))
    }

    /** A compositor may never call back for an empty first buffer: a size or colour change waits for mpv's first frame. */
    @Test
    fun anOwedPresentBeforeMpvsFirstFrameWaits() {
        assertFalse(presents(frameReady = false, forced = true, rendered = false))
    }

    /** Hidden and shown again while paused, mpv sends no new frame: the plane renders its last one again. */
    @Test
    fun aPlaneShownAgainWhilePausedRedisplaysItsLastFrame() {
        assertTrue(presents(frameReady = false, forced = true, rendered = true))
    }

    @Test
    fun nothingNewAndNothingOwedPresentsNothing() {
        assertFalse(presents(frameReady = false, forced = false, rendered = true))
    }
}
