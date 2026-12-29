package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One engine's mpv events and properties, in the orders mpv hands them out, as [MpvLifecycle] makes them state. */
class MpvLifecycleTest {
    private val mpv = MpvLifecycle()

    @Test
    fun aLoadIsANewFileWhoseStatesCarryItsId() {
        val first = mpv.nextLoadId()
        val second = mpv.nextLoadId()
        assertEquals(first + 1, second)
        mpv.load(first)
        assertEquals(first, mpv.state.loadId)
        assertTrue(mpv.state.buffering, "opening")
        assertFalse(mpv.state.loaded)
        mpv.startFile()
        mpv.text("track-list", TRACKS)
        mpv.double("time-pos", 12.0)
        assertEquals(first, mpv.state.loadId, "the load's file keeps its id")
    }

    @Test
    fun theFirstPlaybackRestartAfterTheFileStartedIsItsFirstFrame() {
        playing()
        assertTrue(mpv.state.loaded)
        assertFalse(mpv.state.buffering)
        assertEquals(1, mpv.state.playbackRestarts)
        assertFalse(mpv.playbackRestart(), "a seek's")
        assertEquals(2, mpv.state.playbackRestarts)
    }

    @Test
    fun aLoadDropsTheLastFilesChaptersTracksAndPosition() {
        playing()
        mpv.text("chapter-list", """[{"title":"Intro","time":0.0},{"title":"End Credits","time":1300.0}]""")
        mpv.double("duration", 1400.0)
        mpv.text("demuxer-cache-state", """{"cache-end":30.0,"eof":true,"seekable-ranges":[{"start":0.0,"end":29.0}]}""")
        mpv.stats(PlaybackStats(fileName = "e1.mkv"))
        assertEquals(2, mpv.state.chapters.size)

        mpv.load(2)
        with(mpv.state) {
            assertEquals(emptyList(), chapters, "no intro or credits of the last file on the next")
            assertEquals(emptyList(), tracks)
            assertEquals(0.0 to 0.0, positionSeconds to durationSeconds)
            assertNull(cacheEndSeconds)
            assertNull(stats)
            assertFalse(loaded)
            assertEquals(0, playbackRestarts)
        }
        mpv.startFile()
        mpv.double("duration", 1300.0)
        assertNull(mpv.state.cacheEndSeconds, "the last file's read doesn't come back with the next one's duration")
    }

    /**
     * What is read ahead ends where mpv's `cache-end` says, which counts as `time-pos` does (its `cache-duration` counts
     * from the demuxer's reader, ahead of the position), and at the file's end once the read reached it.
     */
    @Test
    fun whatIsReadAheadEndsAtTheCacheEndOrTheFilesEnd() {
        playing()
        mpv.double("time-pos", 3.0)
        mpv.text("demuxer-cache-state", """{"cache-end":12.5,"reader-pts":3.4,"cache-duration":9.1,"eof":false}""")
        assertEquals(12.5, mpv.state.cacheEndSeconds)
        mpv.text("demuxer-cache-state", """{"cache-end":19.96,"reader-pts":3.5,"cache-duration":16.46,"eof":true}""")
        assertEquals(19.96, mpv.state.cacheEndSeconds, "no duration yet")
        mpv.double("duration", 20.05)
        assertEquals(20.05, mpv.state.cacheEndSeconds, "read to the end: the file's end, not its last packet")
        mpv.text("demuxer-cache-state", """{"eof":true}""")
        assertEquals(20.05, mpv.state.cacheEndSeconds, "every packet taken at the end")
        mpv.text("demuxer-cache-state", """{"cache-end":4.0,"eof":false}""")
        assertEquals(4.0, mpv.state.cacheEndSeconds, "a seek elsewhere reads again from there")
    }

    @Test
    fun theBytesReadCountForTheirFileOnly() {
        playing()
        mpv.text("demuxer-cache-state", """{"cache-end":4.0,"raw-input-bytes":52000000}""")
        assertEquals(52_000_000L, mpv.state.inputBytes)
        mpv.load(2)
        assertNull(mpv.state.inputBytes, "the last file's bytes aren't the next one's")
    }

    @Test
    fun theReplacedFilesEventsSayNothingOfTheLoad() {
        playing()
        mpv.load(2)
        // mpv still plays the last file until it takes the loadfile: a seek's frame, then its end.
        assertFalse(mpv.playbackRestart())
        mpv.logLine("http: HTTP error 503 Service Unavailable", error = true)
        mpv.endFile(END_STOP, 0, "")
        mpv.endFile(END_ERROR, LOADING_FAILED, "loading failed")
        with(mpv.state) {
            assertFalse(loaded)
            assertEquals(0, playbackRestarts)
            assertNull(error, "the replaced file's end is no failure of this load")
            assertTrue(buffering, "still opening")
        }
        mpv.startFile()
        mpv.endFile(END_ERROR, LOADING_FAILED, "loading failed")
        assertEquals(EngineError("loading failed", null, EngineErrorKind.OPEN), mpv.state.error, "nothing the last file logged")
    }

    /** mpv's track list changes for the replaced file until the load's file starts: none of it is the load's. */
    @Test
    fun theReplacedFilesTrackListsAreNotTheLoadsTracks() {
        playing()
        mpv.load(2)
        mpv.text("track-list", TRACKS)
        mpv.text("track-list", """[{"id":1,"type":"audio","selected":true,"codec":"eac3"}]""")
        assertEquals(emptyList(), mpv.state.tracks)
        assertEquals(emptyList(), mpv.videoTracks)
        mpv.startFile()
        mpv.text("track-list", TRACKS)
        assertEquals(listOf(TrackKind.VIDEO, TrackKind.AUDIO), mpv.state.tracks.map { it.kind })
    }

    /**
     * The replaced file's position, length, end and the rest of its file properties, read after the next load went
     * out, never reach that load's state; the player's settings do, and the load's own file's come after its start.
     */
    @Test
    fun theReplacedFilesLatePropertiesAreNotTheLoads() {
        playing()
        mpv.double("time-pos", 30.0)
        mpv.double("duration", 600.0)
        mpv.load(2)
        mpv.double("time-pos", 42.0)
        mpv.double("duration", 600.0)
        mpv.flag("eof-reached", true)
        mpv.text("chapter-list", """[{"title":"One","time":0.0}]""")
        mpv.text("file-format", "mkv")
        mpv.double("file-size", 1_000_000.0)
        mpv.unavailable("time-pos")
        mpv.double("volume", 80.0)
        val pending = mpv.state
        assertEquals(2, pending.loadId)
        assertEquals(0.0, pending.positionSeconds, "the replaced file's position")
        assertEquals(0.0, pending.durationSeconds, "the replaced file's length")
        assertFalse(pending.eof, "the replaced file's end")
        assertEquals(emptyList(), pending.chapters)
        assertNull(pending.fileFormat)
        assertNull(pending.fileSizeBytes)
        assertEquals(80.0, pending.volume, "a setting carries over")

        mpv.startFile()
        mpv.double("duration", 90.0)
        mpv.double("time-pos", 1.5)
        assertEquals(1.5, mpv.state.positionSeconds)
        assertEquals(90.0, mpv.state.durationSeconds)
    }

    /**
     * mpv refused a value of the load or its loadfile: the load fails, then the file mpv plays on is current again with
     * its id, frame, position, length, tracks, chapters and seekability, and its track lists count again.
     */
    @Test
    fun aRefusedLoadFailsThenTheFileItWouldHaveReplacedIsCurrentAgain() {
        playing()
        mpv.double("time-pos", 188.0)
        mpv.double("duration", 439.968)
        mpv.flag("seekable", true)
        mpv.text("chapter-list", """[{"title":"Intro","time":0.0}]""")
        val before = mpv.state

        mpv.load(2)
        mpv.fail(EngineError("loadfile: invalid parameter"))
        assertEquals(2L, mpv.state.loadId)
        assertNotNull(mpv.state.error, "the load's own failure goes out first")
        mpv.keepOutgoing()
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertTrue(loaded)
            assertFalse(buffering)
            assertNull(error)
            assertEquals(188.0 to 439.968, positionSeconds to durationSeconds)
            assertTrue(seekable)
            assertEquals(before.tracks, tracks)
            assertEquals(before.chapters, chapters)
            assertEquals(1, playbackRestarts)
        }
        mpv.text("track-list", """[{"id":1,"type":"video","selected":true,"codec":"hevc"},{"id":2,"type":"audio","selected":true,"codec":"aac"}]""")
        assertEquals(2L, mpv.state.tracks.single { it.kind == TrackKind.AUDIO }.id, "the file's track lists count again")
        assertFalse(mpv.playbackRestart(), "the file's seeks go on counting")
        assertEquals(2, mpv.state.playbackRestarts)
    }

    /**
     * The playing file goes on while a load is out that mpv then refuses: what mpv said of it meanwhile (its position,
     * its end, a new track list) is its state again once it is current, not lost to the load's wait.
     */
    @Test
    fun aRefusedLoadKeepsWhatThePlayingFileReportedMeanwhile() {
        playing()
        mpv.double("time-pos", 188.0)
        mpv.double("duration", 439.968)

        mpv.load(2)
        mpv.double("time-pos", 189.5)
        mpv.text("track-list", """[{"id":1,"type":"video","selected":true,"codec":"hevc"},{"id":2,"type":"audio","selected":true,"codec":"aac"}]""")
        mpv.double("time-pos", 190.0)
        mpv.flag("eof-reached", true)
        assertEquals(0.0, mpv.state.positionSeconds, "nothing of it is the load's")
        assertFalse(mpv.state.eof)

        mpv.keepOutgoing()
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertEquals(190.0, positionSeconds, "its last position")
            assertEquals(439.968, durationSeconds)
            assertTrue(eof, "its end")
            assertEquals(2L, tracks.single { it.kind == TrackKind.AUDIO }.id, "its last track list")
        }
    }

    /** A paused file the viewer seeks while a load is out shows the new position once mpv refused the load. */
    @Test
    fun aPausedFileSeekedWhileALoadIsOutShowsTheSeekOnceTheLoadIsRefused() {
        playing()
        mpv.flag("pause", true)
        mpv.double("time-pos", 60.0)
        mpv.load(2)
        // The seek's report, the only one: the file is paused, so mpv reports nothing more.
        mpv.flag("seeking", true)
        mpv.double("time-pos", 300.0)
        mpv.flag("seeking", false)
        mpv.keepOutgoing()
        assertEquals(1L, mpv.state.loadId)
        assertEquals(300.0, mpv.state.positionSeconds)
        assertTrue(mpv.state.paused)
    }

    /** What the replaced file reported while a load was out is gone once the load's file starts. */
    @Test
    fun aStartedLoadDropsWhatTheReplacedFileReportedMeanwhile() {
        playing()
        mpv.load(2)
        mpv.double("time-pos", 42.0)
        mpv.flag("eof-reached", true)
        mpv.startFile()
        // A later load mpv refuses goes back to the started file, without the replaced one's values.
        mpv.double("time-pos", 3.0)
        mpv.load(3)
        mpv.keepOutgoing()
        assertEquals(2L, mpv.state.loadId)
        assertEquals(3.0, mpv.state.positionSeconds)
        assertFalse(mpv.state.eof)
    }

    /** A load mpv took is gone from under a later one mpv refuses: that one goes back to the taken load, still to start. */
    @Test
    fun aRefusedLoadAfterATakenOneGoesBackToTheTakenOne() {
        playing()
        mpv.load(2)
        mpv.load(3)
        mpv.fail(EngineError("hwdec: unsupported format"))
        mpv.keepOutgoing()
        assertEquals(2L, mpv.state.loadId)
        assertTrue(mpv.state.buffering, "still opening")
        mpv.text("track-list", TRACKS)
        assertEquals(emptyList(), mpv.state.tracks, "the first file's track list until load 2's file starts")
        mpv.startFile()
        mpv.text("track-list", TRACKS)
        assertEquals(2, mpv.state.tracks.size)
        assertEquals(2L, mpv.state.loadId)
    }

    /**
     * A load's file that mpv starts while a newer load is out is that file's start: once the newer load is refused,
     * the file has started (the refusal says so, the start having answered false), and its file-loaded and first frame
     * count.
     */
    @Test
    fun aStartWhileANewerLoadIsOutCountsOnceThatLoadIsRefused() {
        mpv.load(1)
        mpv.load(2)
        assertFalse(mpv.startFileOf(1), "load 2 is current")
        assertEquals(listOf("1 started"), mpv.keepOutgoing().told())
        assertEquals(1L, mpv.state.loadId)
        mpv.text("track-list", TRACKS)
        assertEquals(2, mpv.state.tracks.size, "load 1's file started")
        assertTrue(mpv.fileLoadedOf(1))
        assertTrue(mpv.playbackRestartOf(1), "its first frame")
        with(mpv.state) {
            assertTrue(loaded)
            assertFalse(buffering)
            assertEquals(1, playbackRestarts)
        }
    }

    /**
     * A load's file that starts and opens while a newer load is out has opened once that load is refused: the refusal
     * says so once, the file-loaded having answered false.
     */
    @Test
    fun aFileThatOpenedWhileANewerLoadIsOutHasOpenedOnceThatLoadIsRefused() {
        mpv.load(1)
        mpv.load(2)
        assertFalse(mpv.startFileOf(1))
        mpv.text("track-list", TRACKS)
        mpv.double("duration", 439.968)
        assertFalse(mpv.fileLoadedOf(1))
        assertEquals(listOf("1 started", "1 opened"), mpv.keepOutgoing().told())
        assertEquals(2, mpv.state.tracks.size)
        assertEquals(439.968, mpv.state.durationSeconds)
        assertTrue(mpv.playbackRestartOf(1), "its first frame, the one event left")
        assertTrue(mpv.state.loaded)

        // The same with its first frame up meanwhile too: it plays once the load is refused, without another event.
        mpv.load(3)
        mpv.load(4)
        assertFalse(mpv.startFileOf(3))
        assertFalse(mpv.fileLoadedOf(3))
        assertFalse(mpv.playbackRestartOf(3))
        assertEquals(listOf("3 started", "3 opened", "3 first frame"), mpv.keepOutgoing().told())
        with(mpv.state) {
            assertEquals(3L, loadId)
            assertTrue(loaded)
            assertEquals(1, playbackRestarts)
        }
    }

    /**
     * A file already playing when a load goes out that mpv refuses plays on as it was; a seek's frame meanwhile counts
     * as its seek, and an older load's events count for nothing.
     */
    @Test
    fun aPlayingFileIsAsItWasOnceTheLoadIsRefused() {
        playing()
        mpv.load(2)
        assertEquals(emptyList(), mpv.keepOutgoing().told(), "nothing happened to it")
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertTrue(loaded)
            assertEquals(1, playbackRestarts)
            assertEquals(2, tracks.size)
        }

        mpv.load(3)
        assertFalse(mpv.playbackRestartOf(1), "a seek's frame of the playing file")
        assertFalse(mpv.startFileOf(0), "no load of this lifecycle")
        assertEquals(emptyList(), mpv.keepOutgoing().told(), "a seek's frame is no first frame")
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertTrue(loaded)
            assertEquals(2, playbackRestarts)
            assertEquals(2, tracks.size, "no file started")
        }
    }

    /**
     * A playing file that fails while a load is out ends with its error once mpv refuses the load: the end was never
     * the load's.
     */
    @Test
    fun aPlayingFileThatFailedWhileALoadIsOutHasFailedOnceTheLoadIsRefused() {
        playing()
        mpv.load(2)
        mpv.endFileOf(1, END_ERROR, LOADING_FAILED, "loading failed")
        assertNull(mpv.state.error, "load 2 never sees it")
        assertTrue(mpv.state.buffering, "load 2 is still opening")
        assertEquals(emptyList(), mpv.keepOutgoing().told())
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertEquals(EngineError("loading failed", null, EngineErrorKind.OPEN), error)
            assertFalse(loaded)
        }
    }

    /**
     * A playing load whose playlist goes on to its next files while a load is out: once mpv refuses the load, the
     * refusal says each file's start, open and first frame, in mpv's order, none folded into another.
     */
    @Test
    fun aPlaylistThatWentOnWhileALoadIsOutIsToldFileByFileOnceTheLoadIsRefused() {
        playing()
        mpv.load(2)
        repeat(2) {
            assertFalse(mpv.startFileOf(1))
            assertFalse(mpv.fileLoadedOf(1))
            assertFalse(mpv.playbackRestartOf(1))
        }
        assertEquals(
            listOf("1 started", "1 opened", "1 first frame", "1 started", "1 opened", "1 first frame"),
            mpv.keepOutgoing().told(),
        )
        assertEquals(1L, mpv.state.loadId)
        assertTrue(mpv.state.loaded)

        // Two files that open without a frame yet: two opens.
        mpv.load(3)
        repeat(2) {
            assertFalse(mpv.startFileOf(1))
            assertFalse(mpv.fileLoadedOf(1))
        }
        assertEquals(listOf("1 started", "1 opened", "1 started", "1 opened"), mpv.keepOutgoing().told())
        assertFalse(mpv.state.loaded, "the last file's frame isn't up")
    }

    /**
     * A load given back by a refusal before its file started (one never sent, waiting for the video output) can be
     * refused in turn: that gives back the file it replaced. Once a file starts, there is nothing left to give back.
     */
    @Test
    fun aLoadGivenBackBeforeItsFileStartedCanBeRefusedInTurn() {
        playing()
        mpv.double("time-pos", 42.0)
        mpv.load(2)
        mpv.load(3)
        mpv.keepOutgoing()
        assertEquals(2L, mpv.state.loadId)
        assertTrue(mpv.state.buffering, "load 2 still to open")
        mpv.keepOutgoing()
        with(mpv.state) {
            assertEquals(1L, loadId)
            assertTrue(loaded)
            assertEquals(42.0, positionSeconds)
        }

        mpv.load(4)
        assertTrue(mpv.startFileOf(4))
        mpv.load(5)
        mpv.keepOutgoing()
        assertEquals(4L, mpv.state.loadId)
        assertFailsWith<IllegalStateException>("load 4's file started: nothing before it comes back") { mpv.keepOutgoing() }
    }

    /** The newer load's own start replaces the file: what the older load's file did meanwhile is gone for good. */
    @Test
    fun aStartedLoadDropsTheReplacedLoadsFileEvents() {
        mpv.load(1)
        mpv.load(2)
        assertFalse(mpv.startFileOf(1))
        assertFalse(mpv.fileLoadedOf(1))
        assertFalse(mpv.playbackRestartOf(1))
        assertTrue(mpv.startFileOf(2))
        with(mpv.state) {
            assertEquals(2L, loadId)
            assertFalse(loaded)
            assertTrue(buffering)
        }
        // A later load mpv refuses goes back to load 2's file, without load 1's events.
        mpv.load(3)
        assertEquals(emptyList(), mpv.keepOutgoing().told(), "load 2's file opens yet")
        assertEquals(2L, mpv.state.loadId)
        assertFalse(mpv.state.loaded)
        assertFalse(mpv.fileLoadedOf(1))
        assertTrue(mpv.fileLoadedOf(2))
        assertTrue(mpv.playbackRestartOf(2))
        assertEquals(1, mpv.state.playbackRestarts)
    }

    @Test
    fun aNewFileKeepsWhatTheOutputsReportAndThePlayersSettings() {
        playing()
        mpv.text("video-params", VIDEO_PARAMS)
        mpv.text("audio-params", AUDIO_PARAMS)
        mpv.text("hwdec-current", "mediacodec")
        mpv.flag("seekable", true)
        mpv.text("audio-out-params/format", "spdif-eac3")
        mpv.outputRange(DynamicRange.HDR10)
        mpv.double("speed", 1.5)
        mpv.double("volume", 80.0)
        mpv.flag("mute", true)
        val before = mpv.state

        mpv.load(2)
        mpv.startFile()
        with(mpv.state) {
            // mpv sends a property only when it differs from what it sent last: the next episode's identical video
            // params may never come again.
            assertEquals(before.video, video)
            assertEquals(AudioInfo("aac", 2, 48000), audio)
            assertEquals("mediacodec", hwdec)
            assertTrue(seekable)
            assertTrue(audioPassthrough)
            assertEquals(DynamicRange.HDR10, outputDynamicRange)
            assertEquals(Triple(1.5, 80.0, true), Triple(speed, volume, muted))
        }
        assertNotNull(before.video)
    }

    @Test
    fun theTrackListIsReadOnceForTheTracksTheVideoAndTheAudio() {
        mpv.load(1)
        mpv.startFile()
        mpv.text("video-params", VIDEO_PARAMS)
        mpv.text("audio-params", AUDIO_PARAMS)
        assertNull(mpv.state.video?.codec, "no track list yet")
        mpv.text("track-list", TRACKS)
        assertEquals(listOf(TrackKind.VIDEO, TrackKind.AUDIO), mpv.state.tracks.map { it.kind })
        assertEquals("hevc", mpv.state.video?.codec)
        assertEquals(DynamicRange.HDR10, mpv.state.video?.dynamicRange)
        assertEquals("aac", mpv.state.audio?.codec)
        assertEquals("pq", mpv.transfer)
        assertEquals(listOf(1L), mpv.videoTracks.map { it.id })
    }

    @Test
    fun aMalformedNodeChangesNothing() {
        playing()
        val tracks = mpv.state.tracks
        mpv.text("track-list", """[{"id":1""")
        assertEquals(tracks, mpv.state.tracks, "not read as no tracks")
        mpv.text("track-list", """{"id":1}""")
        assertEquals(tracks, mpv.state.tracks, "an object where mpv prints a list")
        mpv.unavailable("track-list")
        assertEquals(emptyList(), mpv.state.tracks, "unavailable: none")
    }

    @Test
    fun aPropertyTheLifecycleDoesntMapOrInAnotherFormatFails() {
        assertFailsWith<IllegalArgumentException> { mpv.text("current-vo", "gpu") }
        assertFailsWith<IllegalArgumentException> { mpv.double("track-list", 1.0) }
        assertFailsWith<IllegalArgumentException> { mpv.unavailable("dwidth") }
    }

    @Test
    fun anErrorEndNamesTheFailureByTheLogAndMpvsCode() {
        mpv.load(1)
        mpv.startFile()
        mpv.logLine("http: HTTP error 404 Not Found", error = false)
        mpv.logLine("Failed to open https://cdn.example/dl/0123456789abcdef0123456789abcdef/a.mkv?token=s3cr3t.", error = true)
        mpv.endFile(END_ERROR, LOADING_FAILED, "loading failed")
        val error = assertNotNull(mpv.state.error)
        assertEquals(404 to EngineErrorKind.OPEN, error.httpStatus to error.kind)
        assertFalse("s3cr3t" in error.message, error.message)
        assertTrue(error.message.startsWith("Failed to open"), error.message)
        assertFalse(mpv.state.buffering)
        assertFalse(mpv.state.loaded)
    }

    @Test
    fun aStatusLoggedAfterTheErrorEndGoesToThatError() {
        mpv.load(1)
        mpv.startFile()
        // mpv hands its client queued events before its log lines.
        mpv.endFile(END_ERROR, LOADING_FAILED, "loading failed")
        mpv.logLine("http: HTTP error 403 Forbidden", error = false)
        assertEquals(403, mpv.state.error?.httpStatus)
    }

    @Test
    fun aStreamMpvGaveUpOnFailsTheOpenBeforeItsFirstFrameOnly() {
        mpv.load(1)
        mpv.startFile()
        mpv.logLine("Could not open/initialize audio device -> no sound.", error = true, prefix = "ao")
        assertEquals(EngineErrorKind.AUDIO_OUTPUT, mpv.state.error?.kind)
        assertFalse(mpv.state.buffering)

        playing()
        mpv.logLine("Could not initialize video chain.", error = true, prefix = "cplayer")
        assertNull(mpv.state.error, "after the first frame mpv's own end-file says what failed")
    }

    @Test
    fun aTransportFaultLatchesForTheFileAndTheNextFileStartsWithout() {
        playing()
        mpv.logLine("hevc: Invalid NAL unit size", error = false, prefix = "ffmpeg/video")
        assertFalse(mpv.state.transportFault)
        mpv.logLine("https: Stream ends prematurely at 565588, should be 1155664", error = false, prefix = "ffmpeg")
        mpv.double("time-pos", 300.0)
        assertTrue(mpv.state.transportFault, "minutes later, still the file's")
        mpv.double("file-size", 12572719464.0)
        mpv.text("file-format", "matroska,webm")
        assertEquals(12572719464L to "matroska,webm", mpv.state.fileSizeBytes to mpv.state.fileFormat)

        mpv.load(2)
        assertFalse(mpv.state.transportFault)
        assertNull(mpv.state.fileSizeBytes)
        assertNull(mpv.state.fileFormat)
    }

    @Test
    fun aStatusAFileLoggedDoesntLabelTheFileItsPlaylistOpensNext() {
        mpv.load(1)
        mpv.startFile()
        mpv.logLine("http: HTTP error 502 Bad Gateway", error = false)
        // The HLS open failed: mpv falls back to the playlist's entries, which it opens as files of their own.
        mpv.endFile(END_REDIRECT, 0, "")
        assertTrue(mpv.state.buffering, "a redirect goes on to the entries")
        mpv.startFile()
        mpv.endFile(END_ERROR, UNKNOWN_FORMAT, "unrecognized file format")
        assertEquals(EngineError("unrecognized file format", null, EngineErrorKind.FORMAT), mpv.state.error)
    }

    /**
     * FFmpeg's HTTP error for the stream (here a reconnect's, after the connection closed early) stays in the state
     * through the file's end, which FFmpeg makes of the failed read; an external subtitle that failed to open logged
     * its own, which isn't the stream's. A new file starts without one.
     */
    @Test
    fun theStreamsHttpErrorStaysWithTheFileAndASubtitlesIsntIt() {
        mpv.load(1)
        mpv.startFile()
        mpv.playbackRestart()
        mpv.logLine("http: HTTP error 404 File not found", error = false)
        mpv.logLine("Failed to open https://subs.example/a.srt.", error = true)
        mpv.logLine("Can not open external file https://subs.example/a.srt.", error = true)
        assertNull(mpv.state.httpErrorStatus, "the subtitle's 404")
        mpv.logLine("http: Stream ends prematurely at 565588, should be 1155664", error = false)
        mpv.logLine("http: Will reconnect at 565588 in 0 second(s), error=Input/output error.", error = false)
        mpv.logLine("http: HTTP error 403 Link expired", error = false)
        mpv.logLine("http: HTTP error 404 File not found", error = false)
        mpv.logLine("Can not open external file https://subs.example/b.srt.", error = true)
        mpv.flag("eof-reached", true)
        assertEquals(403, mpv.state.httpErrorStatus, "the stream's, once the second subtitle's is taken back")
        assertTrue(mpv.state.eof)
        mpv.load(2)
        assertNull(mpv.state.httpErrorStatus)
    }

    /** An outage the stream came back from doesn't make the film's real end look like a cut one; one it didn't, does. */
    @Test
    fun aReconnectedStreamsHttpErrorIsOver() {
        playing()
        mpv.logLine("http: HTTP error 404 Not Found", error = false)
        mpv.logLine("http: Reconnected at 12360000.", error = false)
        mpv.endFile(END_EOF, 0, "")
        assertTrue(mpv.state.eof)
        assertNull(mpv.state.httpErrorStatus)

        playing()
        mpv.logLine("http: HTTP error 404 Not Found", error = false)
        mpv.endFile(END_EOF, 0, "")
        assertTrue(mpv.state.eof)
        assertEquals(404, mpv.state.httpErrorStatus, "given up")
    }

    @Test
    fun theEndKeepsTheFileLoaded() {
        playing()
        mpv.flag("eof-reached", true)
        assertTrue(mpv.state.eof)
        assertTrue(mpv.state.loaded)
        mpv.endFile(END_EOF, 0, "")
        assertTrue(mpv.state.loaded)
        assertFalse(mpv.state.buffering)
    }

    @Test
    fun aHoldBuffersWithTheViewersPauseButNeverOverAFailureOrTheEnd() {
        playing()
        mpv.flag("pause", false)
        mpv.hold(viewerPaused = false)
        mpv.flag("pause", true)
        assertTrue(mpv.state.buffering, "the display switches")
        assertFalse(mpv.state.paused, "mpv's pause is the hold's, not the viewer's")
        mpv.hold(viewerPaused = true)
        assertTrue(mpv.state.paused)
        mpv.endHold(paused = true)
        assertFalse(mpv.state.buffering)
        assertTrue(mpv.state.paused)

        mpv.hold(viewerPaused = false)
        mpv.flag("eof-reached", true)
        assertFalse(mpv.state.buffering, "at the end")
        mpv.flag("eof-reached", false)
        mpv.fail(EngineError("Video decoding stalled", kind = EngineErrorKind.DECODE))
        assertFalse(mpv.state.buffering, "with an error")
    }

    @Test
    fun aSeekInPlaceIsNoWaitButTheCacheRunningDryDuringItIs() {
        playing()
        mpv.seekInPlace()
        mpv.flag("seeking", true)
        assertFalse(mpv.state.buffering, "a speed change's seek to where it plays")
        mpv.flag("paused-for-cache", true)
        assertTrue(mpv.state.buffering, "the cache ran dry meanwhile")
        mpv.flag("paused-for-cache", false)
        assertFalse(mpv.playbackRestart())
        mpv.flag("seeking", false)
        assertFalse(mpv.state.buffering)

        mpv.flag("seeking", true)
        assertTrue(mpv.state.buffering, "the next seek moves playback")
    }

    @Test
    fun aSeekInPlaceMpvNeverReportedEndsAtItsRestart() {
        playing()
        mpv.seekInPlace()
        assertFalse(mpv.playbackRestart())
        mpv.flag("seeking", true)
        assertTrue(mpv.state.buffering, "a seek after it moves playback")
    }

    @Test
    fun anUnavailableOrEndlessValueIsNone() {
        playing()
        mpv.double("time-pos", 10.0)
        mpv.double("speed", 2.0)
        mpv.flag("mute", true)
        mpv.double("time-pos", Double.NaN)
        assertEquals(0.0, mpv.state.positionSeconds)
        mpv.double("duration", Double.POSITIVE_INFINITY)
        assertEquals(0.0, mpv.state.durationSeconds)
        // The player's settings: mpv always has one, so none keeps the last.
        mpv.unavailable("speed")
        mpv.unavailable("mute")
        assertEquals(2.0 to true, mpv.state.speed to mpv.state.muted)
        mpv.unavailable("seekable")
        assertFalse(mpv.state.seekable)
    }

    @Test
    fun aFloatOptionComesBackAsTheDecimalThatWasSet() {
        mpv.double("sub-delay", (-0.1f).toDouble())
        mpv.double("audio-delay", 0.25f.toDouble())
        mpv.double("volume", 133.3f.toDouble())
        assertEquals(Triple(-0.1, 0.25, 133.3), Triple(mpv.state.subtitleDelaySeconds, mpv.state.audioDelaySeconds, mpv.state.volume))
        mpv.double("speed", 1.1)
        assertEquals(1.1, mpv.state.speed)
    }

    @Test
    fun aStatsReadingWhileTheLoadWaitsForItsFileIsTheReplacedFiles() {
        playing()
        mpv.load(2)
        mpv.stats(PlaybackStats(fileName = "e1.mkv"))
        assertNull(mpv.state.stats)
        mpv.startFile()
        mpv.stats(PlaybackStats(fileName = "e2.mkv"))
        assertEquals("e2.mkv", mpv.state.stats?.fileName)
        mpv.stats(null)
        assertNull(mpv.state.stats)
    }

    @Test
    fun thePositionAloneGoesOutEveryQuarterSecondOfVideo() {
        playing()
        assertNotNull(mpv.publishable())
        assertNull(mpv.publishable(), "nothing new")
        mpv.double("time-pos", 0.2)
        assertNull(mpv.publishable())
        mpv.double("time-pos", 0.3)
        assertEquals(0.3, mpv.publishable()?.positionSeconds)
        mpv.double("time-pos", 0.4)
        mpv.text("chapter-list", """[{"title":"Intro","time":0.0}]""")
        assertEquals(0.4, mpv.publishable()?.positionSeconds, "anything else goes at once, with the position as it is")
        mpv.republish()
        assertNotNull(mpv.publishable(), "a new listener gets the state")
    }

    /** mpv sends its cache's state four times a second; while the file plays the listener hears of it once a second. */
    @Test
    fun whatIsReadAheadGoesOutEverySecondOfVideoWhileTheFilePlays() {
        playing()
        mpv.flag("pause", false)
        readTo(10.0)
        assertEquals(10.0, mpv.publishable()?.cacheEndSeconds, "a file's first at once")
        readTo(11.0)
        assertNull(mpv.publishable())
        assertEquals(11.0, mpv.state.cacheEndSeconds, "the state asked for is mpv's last")
        readTo(12.0)
        mpv.double("time-pos", 0.5)
        assertEquals(0.5 to 11.0, mpv.publishable()?.let { it.positionSeconds to it.cacheEndSeconds })
        mpv.double("time-pos", 1.0)
        assertEquals(1.0 to 12.0, mpv.publishable()?.let { it.positionSeconds to it.cacheEndSeconds })

        // The picture stands and mpv says nothing of it: the reports still come through.
        repeat(3) {
            readTo(12.0 + (it + 1) / 10.0)
            assertNull(mpv.publishable())
        }
        readTo(12.4)
        assertEquals(12.4, mpv.publishable()?.cacheEndSeconds)

        readTo(13.0)
        mpv.flag("pause", true)
        assertEquals(13.0, mpv.publishable()?.cacheEndSeconds, "with the pause")
        readTo(14.0)
        assertEquals(14.0, mpv.publishable()?.cacheEndSeconds, "at once while paused")
        mpv.flag("pause", false)
        mpv.publishable()
        readTo(15.0)
        mpv.flag("paused-for-cache", true)
        assertEquals(15.0, mpv.publishable()?.cacheEndSeconds)
        readTo(16.0)
        assertEquals(16.0, mpv.publishable()?.cacheEndSeconds, "at once while it waits")
    }

    /** The last file's cache, not read yet when the next one starts, is none of the next one's. */
    @Test
    fun aCacheNotReadYetGoesWithItsFile() {
        playing()
        mpv.flag("pause", false)
        readTo(10.0)
        readTo(11.0)
        mpv.load(2)
        assertNull(mpv.state.cacheEndSeconds)
    }

    @Test
    fun aVolumeOrSpeedMpvRepeatsGoesOutOnce() {
        playing()
        mpv.publishable()
        mpv.double("volume", 80.0)
        assertEquals(80.0, mpv.publishable()?.volume)
        mpv.double("volume", 80.0)
        assertNull(mpv.publishable())
        mpv.double("speed", 1.5)
        assertEquals(1.5, mpv.publishable()?.speed)
        mpv.double("speed", 1.5)
        assertNull(mpv.publishable())
    }

    @Test
    fun anEofEndIsTheEndWithoutTheFlagAndAStopOrQuitIsNeitherEndNorError() {
        playing()
        mpv.endFile(END_EOF, 0, "")
        assertTrue(mpv.state.eof)

        mpv.load(2)
        mpv.startFile()
        mpv.fileLoaded()
        mpv.playbackRestart()
        mpv.endFile(END_STOP, 0, "")
        assertNull(mpv.state.error)
        assertFalse(mpv.state.eof)
        mpv.load(3)
        mpv.startFile()
        mpv.endFile(END_QUIT, 0, "")
        assertNull(mpv.state.error)
        assertFalse(mpv.state.eof)
    }

    @Test
    fun aFileLoadedIsTheLoadsOwnOnlyOnceMpvStartedItsFile() {
        mpv.load(1)
        mpv.startFile()
        assertTrue(mpv.fileLoaded(), "the load's file")
        mpv.load(2)
        assertFalse(mpv.fileLoaded(), "the replaced file's, before mpv starts the load's")
        mpv.startFile()
        assertTrue(mpv.fileLoaded())
        assertEquals(2L, mpv.state.loadId)
    }

    @Test
    fun aLoadStoppedBeforeItsFileLoadedIsNoErrorWhateverItLogged() {
        mpv.load(1)
        mpv.startFile()
        mpv.logLine("Failed to recognize file format.", error = true)
        mpv.endFile(END_STOP, 0, "")
        assertNull(mpv.state.error)
        assertFalse(mpv.state.loaded)
        assertFalse(mpv.state.buffering, "nothing opens any more")
    }

    @Test
    fun aLoadStoppedBeforeItsFileLoadedWarnsWithTheLastErrorLine() {
        val warnings = mutableListOf<String>()
        val mpv = MpvLifecycle(EngineLog({ level, _, message, _ -> if (level == EngineLogger.Level.WARN) warnings += message }))
        mpv.load(1)
        mpv.startFile()
        mpv.text("track-list", TRACKS)
        mpv.fileLoaded()
        mpv.endFile(END_STOP, 0, "")
        assertEquals(emptyList(), warnings, "a loaded file's stop is no abandoned load")

        mpv.load(2)
        mpv.startFile()
        mpv.logLine("Connection reset by peer", error = true)
        mpv.endFile(END_STOP, 0, "")

        assertEquals(listOf("the load stopped before file-loaded; last error: Connection reset by peer"), warnings)
        assertNull(mpv.state.error, "the app stopped it: no failure")
    }

    /** mpv's lines name the URLs it opens: the error the app shows and every line logged are redacted. */
    @Test
    fun anErrorFromMpvsLogCarriesNoCredentials() {
        val lines = mutableListOf<String>()
        val mpv = MpvLifecycle(EngineLog({ _, _, message, _ -> lines += message }))
        mpv.load(1)
        mpv.startFile()
        mpv.logLine("Failed to open https://cdn.example/dl/0123456789abcdef0123456789abcdef/a.mkv?token=s3cr3t.", error = true, prefix = "cplayer")
        mpv.endFile(END_ERROR, LOADING_FAILED, "loading failed")

        val error = assertNotNull(mpv.state.error)
        assertFalse("s3cr3t" in error.message || "0123456789abcdef" in error.message, error.message)
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.none { "s3cr3t" in it || "0123456789abcdef" in it }, lines.toString())
    }

    /** What a refusal says the file current again did meanwhile, in order: `1 started`, `1 opened`, `1 first frame`. */
    private fun MpvLifecycle.KeptEvents.told() = events.map {
        when (it) {
            MpvLifecycle.KeptEvent.STARTED -> "$loadId started"
            MpvLifecycle.KeptEvent.OPENED -> "$loadId opened"
            MpvLifecycle.KeptEvent.FIRST_FRAME -> "$loadId first frame"
        }
    }

    /** A quality level that is gone from an HLS master is left out as the file opens, and the others play. */
    @Test
    fun anErrorOfAnHlsOpenIsOverAtTheFirstFrame() {
        for ((format, status) in listOf("hls" to null, "matroska,webm" to 404)) {
            mpv.load(1)
            mpv.startFile()
            mpv.logLine("http: HTTP error 404 Not Found", error = false)
            mpv.text("file-format", format)
            mpv.fileLoaded()
            assertEquals(404, mpv.state.httpErrorStatus, "nothing plays yet")
            mpv.playbackRestart()
            assertEquals(status, mpv.state.httpErrorStatus, format)
        }
    }

    /**
     * A segment that was skipped, or refused ahead of time and read when it was reached, isn't the stream failing: the
     * read goes on past it. mpv's report may lag behind the read, so the first after the error only says where it stood.
     */
    @Test
    fun anErrorAnHlsStreamReadsPastIsOver() {
        playing()
        mpv.text("file-format", "hls")
        read(video = 48.0, audio = 48.1)
        read(video = 54.0, audio = 54.1)
        mpv.logLine("http: HTTP error 503 Service Unavailable", error = false)
        read(video = 60.0, audio = 60.1)
        assertEquals(503, mpv.state.httpErrorStatus, "read before the error")
        read(video = 66.0, audio = 66.1)
        assertNull(mpv.state.httpErrorStatus)
    }

    /** Separate audio and video fail apart: one that reads on alone isn't the stream going on. */
    @Test
    fun anErrorOfOneStreamStaysWhileOnlyTheOtherReadsOn() {
        playing()
        mpv.text("file-format", "hls")
        mpv.logLine("http: HTTP error 403 Forbidden", error = false)
        read(video = 60.0, audio = 60.1)
        read(video = 60.0, audio = 66.1)
        read(video = 60.0, audio = 72.1)
        assertEquals(403, mpv.state.httpErrorStatus)
    }

    /**
     * Every segment after an expired link's last good one is refused: the end is the stream failing. As the last
     * frames play, mpv's `cache-end` goes from the end of the audio to that of the video, with nothing read.
     */
    @Test
    fun anExpiredHlsLinksErrorStaysToTheEnd() {
        playing()
        mpv.text("file-format", "hls")
        mpv.double("duration", 60.0)
        mpv.logLine("http: HTTP error 503 Service Unavailable", error = false)
        read(video = 18.0, audio = 17.98)
        repeat(3) { mpv.logLine("http: HTTP error 403 Forbidden", error = false) }
        read(video = 24.0, audio = 23.98, eof = true)
        read(video = 24.0, eof = true)
        mpv.flag("eof-reached", true)
        assertEquals(403, mpv.state.httpErrorStatus, "the read's end isn't more of the file")
    }

    /** mpv's `demuxer-cache-state` with the last timestamps read of the [video] and the [audio], where it has them. */
    private fun read(video: Double? = null, audio: Double? = null, eof: Boolean = false) {
        val streams = listOfNotNull(video?.let { "video" to it }, audio?.let { "audio" to it })
        val perStream = streams.joinToString { (type, end) -> """{"type":"$type","cache-duration":1.0,"cache-end":$end}""" }
        mpv.text("demuxer-cache-state", """{"cache-end":${streams.minOf { it.second }},"eof":$eof,"ts-per-stream":[$perStream]}""")
    }

    /** mpv measured the playing file's rate before the load and may not say it again. */
    @Test
    fun aRefusedLoadKeepsThePlayingFilesMeasuredRate() {
        measured(25.0)
        mpv.load(2)
        // Makes the video anew, without the rate: the load has none yet.
        mpv.text("video-params", VIDEO_PARAMS)
        mpv.keepOutgoing()
        assertEquals(25.0, mpv.state.video?.fps)
        mpv.text("track-list", RATELESS_TRACKS)
        assertEquals(25.0, mpv.state.video?.fps)
    }

    @Test
    fun aRateMeasuredOrGoneWhileARefusedLoadWasOutIsThePlayingFiles() {
        measured(25.0)
        mpv.load(2)
        mpv.double("estimated-vf-fps", 50.0)
        mpv.keepOutgoing()
        assertEquals(50.0, mpv.state.video?.fps)
        mpv.load(3)
        mpv.unavailable("estimated-vf-fps")
        mpv.keepOutgoing()
        assertNull(mpv.state.video?.fps)
    }

    @Test
    fun aFileThatStartedWhileARefusedLoadWasOutHasItsMeasuredRate() {
        mpv.load(1)
        mpv.load(2)
        assertFalse(mpv.startFileOf(1))
        mpv.text("track-list", RATELESS_TRACKS)
        mpv.text("video-params", VIDEO_PARAMS)
        mpv.double("estimated-vf-fps", 25.0)
        mpv.keepOutgoing()
        assertEquals(25.0, mpv.state.video?.fps)
    }

    /** A playing file whose rate only mpv's measuring tells. */
    private fun measured(rate: Double) {
        mpv.load(1)
        mpv.startFile()
        mpv.text("track-list", RATELESS_TRACKS)
        mpv.text("video-params", VIDEO_PARAMS)
        mpv.fileLoaded()
        mpv.playbackRestart()
        mpv.double("estimated-vf-fps", rate)
        assertEquals(rate, mpv.state.video?.fps)
    }

    @Test
    fun aNewListenerAndTheEndGetTheCacheAsItIs() {
        playing()
        mpv.flag("pause", false)
        readTo(10.0)
        mpv.publishable()
        readTo(11.0)
        mpv.republish()
        assertEquals(11.0, mpv.publishable()?.cacheEndSeconds)
        mpv.flag("eof-reached", true)
        mpv.publishable()
        readTo(12.0)
        assertEquals(12.0, mpv.publishable()?.cacheEndSeconds, "no more frames come to read it at")
    }

    private fun readTo(end: Double) = mpv.text("demuxer-cache-state", """{"cache-end":$end,"eof":false}""")

    /** A file loaded and playing: its first frame is up. */
    private fun playing() {
        mpv.load(1)
        mpv.startFile()
        mpv.text("track-list", TRACKS)
        mpv.fileLoaded()
        assertTrue(mpv.playbackRestart())
    }

    private companion object {
        const val END_EOF = 0
        const val END_STOP = 2
        const val END_QUIT = 3
        const val END_ERROR = 4
        const val END_REDIRECT = 5
        const val LOADING_FAILED = -13
        const val UNKNOWN_FORMAT = -17

        const val TRACKS =
            """[{"id":1,"type":"video","selected":true,"codec":"hevc"},{"id":1,"type":"audio","selected":true,"codec":"aac"}]"""
        const val RATELESS_TRACKS = """[{"id":1,"type":"video","selected":true,"codec":"h264"}]"""
        const val VIDEO_PARAMS = """{"pixelformat":"yuv420p10","w":3840,"h":2160,"gamma":"pq"}"""
        const val AUDIO_PARAMS = """{"format":"floatp","samplerate":48000,"channel-count":2}"""
    }
}
