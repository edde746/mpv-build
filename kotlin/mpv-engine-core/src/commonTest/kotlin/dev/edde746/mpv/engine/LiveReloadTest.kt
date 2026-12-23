package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A live stream's end as [MpvLifecycle] has the engine answer it. The engine here is the test: it takes each
 * [LiveEnd], and a reload it sends plays mpv's part (the replaced file's end, then the stream's new file).
 */
class LiveReloadTest {
    private val mpv = MpvLifecycle()

    @Test
    fun aLiveStreamThatEndsBuffersUntilItsReloadShowsAFrame() {
        play()
        mpv.double("volume", 40.0)
        mpv.double("time-pos", 30.0)
        mpv.flag("eof-reached", true)
        assertBuffers("ended")
        assertEquals(30.0, mpv.state.positionSeconds, "the last frame stays up")
        val reload = takeReload()
        assertNull(mpv.takeLiveEnd(), "once per end")

        assertTrue(mpv.reload(reload))
        mpv.endFile(STOP, 0, "")
        assertBuffers("mpv lets go of the old file")
        mpv.startFile()
        assertBuffers("the new one opens")
        mpv.fileLoaded()
        mpv.playbackRestart()
        with(mpv.state) {
            assertTrue(loaded)
            assertFalse(buffering)
            assertFalse(eof)
            assertEquals(LOAD, loadId)
            assertEquals(40.0, volume)
        }
    }

    /** mpv idles after an open that failed: no event ends the wait but the next reload's. */
    @Test
    fun aReloadThatFailsToOpenIsTriedAgainWithoutShowingItsError() {
        play()
        mpv.flag("eof-reached", true)
        send(takeReload())
        mpv.logLine("http: HTTP error 404 Not Found", error = true)
        mpv.endFile(ERROR, LOADING_FAILED, "loading failed")
        assertBuffers("failed")
        assertEquals(2, takeReload().attempt)
        // Values mpv read of the files that are gone.
        mpv.flag("eof-reached", false)
        mpv.unavailable("eof-reached")
        assertBuffers("still waiting")
    }

    @Test
    fun triesAreOneToFiveSecondsApartAndTheSeventhFailureIsTheLoads() {
        play()
        mpv.flag("eof-reached", true)
        val delays = List(6) {
            val reload = takeReload()
            send(reload)
            mpv.logLine("http: HTTP error 404 Not Found", error = true)
            mpv.endFile(ERROR, LOADING_FAILED, "loading failed")
            reload.delayMs
        }
        assertEquals(listOf(1_000L, 2_000, 3_000, 4_000, 5_000, 5_000), delays)
        assertNull(mpv.takeLiveEnd())
        with(mpv.state) {
            assertEquals(EngineError("http: HTTP error 404 Not Found", 404, EngineErrorKind.OPEN), error)
            assertFalse(buffering)
            assertFalse(loaded)
        }
    }

    /** A server that lets every reload have a moment of the stream and closes: the broadcast is over. */
    @Test
    fun reloadsThatHardlyPlayEndAsTheStreamsEndAndMpvIsPausedThere() {
        play()
        repeat(6) {
            mpv.flag("eof-reached", true)
            send(takeReload())
            show()
            mpv.double("time-pos", 0.0)
            mpv.double("time-pos", 0.9)
        }
        mpv.flag("eof-reached", true)
        assertEquals(LiveEnd.Pause, mpv.takeLiveEnd())
        with(mpv.state) {
            assertTrue(eof)
            assertTrue(loaded)
            assertFalse(buffering)
            assertNull(error)
        }
    }

    @Test
    fun aReloadThatPlayedStartsTheCountAgain() {
        play()
        repeat(20) {
            mpv.flag("eof-reached", true)
            val reload = takeReload()
            assertEquals(1, reload.attempt)
            send(reload)
            show()
            // Timestamps as the server's stream has them.
            mpv.double("time-pos", 5_000.0)
            mpv.double("time-pos", 5_001.0)
        }
    }

    @Test
    fun aStopEndsTheReloadsDueAndUnderWay() {
        play()
        mpv.flag("eof-reached", true)
        val due = takeReload()
        mpv.stop()
        assertStopped()
        assertFalse(mpv.reload(due), "stopped while it waited")

        play()
        mpv.flag("eof-reached", true)
        mpv.reload(takeReload())
        mpv.stop()
        assertStopped()
        // mpv had started on the reload, and it fails before mpv takes the stop.
        mpv.startFile()
        mpv.endFile(ERROR, LOADING_FAILED, "loading failed")
        assertNull(mpv.takeLiveEnd())
    }

    /** mpv's own pause at a file's end stays for every load the engine didn't take as live, and would open a reload paused. */
    @Test
    fun onlyALoadTakenAsLiveGoesUnpausedAtItsEnd() {
        mpv.load(LOAD)
        assertEquals(mapOf("keep-open-pause" to "yes"), mpv.fileProperties, "an engine that never says live")
        mpv.load(LOAD + 1, live = true)
        assertEquals(mapOf("keep-open-pause" to "no"), mpv.fileProperties)
        mpv.load(LOAD + 2, live = false)
        assertEquals(mapOf("keep-open-pause" to "yes"), mpv.fileProperties)
        mpv.keepOutgoing()
        assertEquals(mapOf("keep-open-pause" to "no"), mpv.fileProperties, "the live stream is current again")
    }

    @Test
    fun anotherLoadEndsTheReloadAndARefusedOneBringsItBack() {
        play()
        mpv.flag("eof-reached", true)
        val due = takeReload()
        mpv.load(LOAD + 1, live = true)
        assertNull(mpv.takeLiveEnd())
        assertFalse(mpv.reload(due), "the new load's file isn't this stream")
        mpv.fail(EngineError("loadfile: refused"))
        mpv.keepOutgoing()
        assertBuffers("the stream is current again")
        assertEquals(due, mpv.takeLiveEnd())
        assertTrue(mpv.reload(due))

        mpv.load(LOAD + 1, live = false)
        mpv.startFile()
        show()
        mpv.flag("eof-reached", true)
        assertNull(mpv.takeLiveEnd(), "the next file's own end")
        assertTrue(mpv.state.eof)
    }

    /** A failure loading the stream again doesn't mend (no audio device, a decoder that hangs) isn't held back. */
    @Test
    fun aFailureOfTheEnginesOwnEndsTheReload() {
        play()
        mpv.flag("eof-reached", true)
        val due = takeReload()
        val failure = EngineError("no audio device", kind = EngineErrorKind.AUDIO_OUTPUT)
        mpv.fail(failure)
        assertEquals(failure, mpv.state.error)
        assertFalse(mpv.state.buffering)
        assertFalse(mpv.reload(due))
    }

    @Test
    fun aSeekBackIntoTheCachePlaysOnAndTheNextEndIsReloaded() {
        play()
        mpv.flag("eof-reached", true)
        val due = takeReload()
        mpv.flag("eof-reached", false)
        assertFalse(mpv.reload(due))
        assertFalse(mpv.state.buffering)
        mpv.flag("eof-reached", true)
        assertEquals(1, takeReload().attempt)
    }

    /** With `keep-open=no` in the user's mpv.conf the file goes at its end: one end, however often mpv says so. */
    @Test
    fun anEndMpvReportsTwiceIsOneReload() {
        play()
        mpv.flag("eof-reached", true)
        mpv.endFile(EOF, 0, "")
        assertBuffers("ended")
        assertEquals(1, takeReload().attempt)
        assertNull(mpv.takeLiveEnd())
    }

    @Test
    fun thePlaylistsNextFileNeedsNoReload() {
        play()
        mpv.endFile(EOF, 0, "")
        val due = takeReload()
        mpv.startFile()
        show()
        assertFalse(mpv.reload(due))
        assertFalse(mpv.state.buffering)
    }

    @Test
    fun anHlsStreamAFileWithALengthAndAnOpenThatNeverPlayedEndAsTheyDo() {
        play(format = "hls")
        mpv.flag("eof-reached", true)
        assertEquals(LiveEnd.Pause, mpv.takeLiveEnd())
        assertTrue(mpv.state.eof)

        play()
        mpv.double("file-size", 1e6)
        mpv.flag("eof-reached", true)
        assertEquals(LiveEnd.Pause, mpv.takeLiveEnd())
        assertTrue(mpv.state.eof)

        mpv.load(LOAD, live = true)
        mpv.startFile()
        mpv.endFile(ERROR, LOADING_FAILED, "loading failed")
        assertNull(mpv.takeLiveEnd())
        assertEquals(EngineErrorKind.OPEN, mpv.state.error?.kind)

        play(live = false)
        mpv.flag("eof-reached", true)
        assertNull(mpv.takeLiveEnd(), "mpv pauses it itself")
        assertTrue(mpv.state.eof)
    }

    private fun play(format: String = "mpegts", live: Boolean = true) {
        mpv.load(LOAD, live)
        mpv.startFile()
        mpv.text("file-format", format)
        show()
        assertFalse(mpv.state.buffering)
    }

    /** The started file opens and shows its first frame. */
    private fun show() {
        mpv.fileLoaded()
        mpv.flag("eof-reached", false)
        mpv.playbackRestart()
    }

    private fun takeReload(): LiveEnd.Reload = assertIs<LiveEnd.Reload>(mpv.takeLiveEnd())

    /** The engine sends [reload], and mpv starts its file. */
    private fun send(reload: LiveEnd.Reload) {
        assertTrue(mpv.reload(reload))
        mpv.startFile()
        mpv.text("file-format", "mpegts")
    }

    private fun assertBuffers(why: String) = with(mpv.state) {
        assertTrue(buffering, why)
        assertTrue(loaded, why)
        assertFalse(eof, why)
        assertNull(error, why)
    }

    private fun assertStopped() = with(mpv.state) {
        assertFalse(buffering)
        assertFalse(eof)
        assertNull(error)
        assertNull(mpv.takeLiveEnd())
    }

    private companion object {
        const val LOAD = 1L
        const val EOF = 0
        const val STOP = 2
        const val ERROR = 4
        const val LOADING_FAILED = -13
    }
}
