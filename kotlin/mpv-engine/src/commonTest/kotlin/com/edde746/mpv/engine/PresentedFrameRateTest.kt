package com.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * The rate the player presents a video at ([com.edde746.mpv.engine.VideoInfo.fps]), which display matching and
 * the frame-rate vote follow: fields double the track's rate, the measured cadence is all that reveals a decoder that
 * deinterlaces by itself, and a track with no rate takes the standard rate its measured cadence stands for.
 */
class PresentedFrameRateTest {
    private val mpv = MpvLifecycle()

    /** A file whose video is up, its track declaring [demuxFps] (or none). */
    private fun shown(demuxFps: String?) {
        mpv.load(mpv.nextLoadId())
        mpv.startFile()
        val fps = demuxFps?.let { ""","demux-fps":$it""" }.orEmpty()
        mpv.text("track-list", """[{"id":1,"type":"video","selected":true,"codec":"h264"$fps}]""")
        mpv.text("video-params", """{"pixelformat":"yuv420p","w":1920,"h":1080,"gamma":"bt.1886"}""")
    }

    private val fps: Double? get() = mpv.state.video?.fps

    @Test
    fun interlacedLiveTvIsPresentedAtFieldRateWhileMpvDeinterlacesIt() {
        // bwdif's send_field turns 25i into 50p: a 25 Hz mode would drop every other frame.
        shown("25.0")
        assertEquals(25.0, fps)
        mpv.flag("deinterlace-active", true)
        assertEquals(50.0, fps)
        mpv.double("estimated-vf-fps", 50.1)
        assertEquals(50.0, fps)
    }

    @Test
    fun aDecoderThatDeinterlacesByItselfIsCaughtByTheMeasuredCadence() {
        // MediaCodec on Tegra or Amlogic emits 59.94 frames for 29.97i with no mpv filter to say so.
        shown("29.97003")
        mpv.double("estimated-vf-fps", 58.823529)
        assertEquals(59.94006, assertNotNull(fps), 1e-5)
        // Matroska's millisecond timestamps blur a field to 16 or 17 ms.
        mpv.double("estimated-vf-fps", 1000.0 / 16)
        assertEquals(59.94006, assertNotNull(fps), 1e-5)
    }

    @Test
    fun aTrackRateThatAlreadyCountsFieldsIsntDoubledAgain() {
        // A Matroska track whose DefaultDuration is a field's: mpv's deinterlacer presents the rate it declares.
        shown("50.0")
        mpv.flag("deinterlace-active", true)
        mpv.double("estimated-vf-fps", 50.0)
        assertEquals(50.0, fps)
    }

    @Test
    fun onlyADoubledCadenceCountsAsFields() {
        shown("23.976")
        for (cadence in listOf(29.97, 23.976, 11.988, 71.928)) {
            mpv.double("estimated-vf-fps", cadence)
            assertEquals(23.976, fps, "a cadence of $cadence: 3:2 pulldown, progressive, dropped or repeated frames")
        }
    }

    @Test
    fun aTrackWithNoRateTakesTheStandardRateItsCadenceStandsFor() {
        // A Matroska track with no DefaultDuration has no demux-fps.
        shown(null)
        assertNull(fps)
        mpv.double("estimated-vf-fps", 10 / 0.417)
        assertEquals(24000.0 / 1001, fps)
        mpv.double("estimated-vf-fps", 25.0)
        assertEquals(25.0, fps)
        mpv.double("estimated-vf-fps", 24.417)
        assertNull(fps, "variable-rate content matches no standard rate")
        mpv.unavailable("estimated-vf-fps")
        assertNull(fps)
    }

    @Test
    fun theCadenceMovingWithinItsBandChangesNothing() {
        shown("29.97003")
        mpv.double("estimated-vf-fps", 59.9)
        val video = mpv.state.video
        mpv.double("estimated-vf-fps", 60.1)
        assertSame(video, mpv.state.video, "the same video while the factor stays")
    }

    @Test
    fun aNewFileDoesntInheritTheLastFilesCadence() {
        shown("25.0")
        mpv.double("estimated-vf-fps", 50.0)
        assertEquals(50.0, fps)
        shown("25.0")
        assertEquals(25.0, fps)
    }
}
