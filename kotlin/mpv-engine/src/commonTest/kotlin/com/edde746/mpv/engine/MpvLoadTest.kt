package com.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class MpvLoadTest {
    private val options = PlaybackOptions(hwdec = "videotoolbox", demuxerMaxBytes = 150 * MIB, demuxerMaxBackBytes = 50 * MIB, cacheAutomatic = true)

    private fun request(
        title: String? = null,
        startSeconds: Double = 0.0,
        demuxerFormat: String? = null,
        liveStartIndex: Int? = null,
        live: Boolean = false,
    ) = LoadRequest(URL, options, title, emptyMap(), startSeconds, demuxerFormat, liveStartIndex, live)

    @Test
    fun aPlainFileClearsTheLastFilesProperties() {
        assertEquals(
            mapOf(
                "force-media-title" to "", "start" to "none", "demuxer-lavf-format" to "", "demuxer-lavf-o" to "",
                "cache-pause-initial" to "no", "cache-pause-wait" to "1", "demuxer-hysteresis-secs" to "0", "stream-buffer-size" to "131072",
            ),
            MpvLoad.fileProperties(request()),
        )
    }

    @Test
    fun aFileOpensWhereAskedUnderItsTitleWithItsDemuxer() {
        assertEquals(
            mapOf(
                "force-media-title" to "News, Live", "start" to "61.500", "demuxer-lavf-format" to "hls", "demuxer-lavf-o" to "",
                "cache-pause-initial" to "no", "cache-pause-wait" to "1", "demuxer-hysteresis-secs" to "0", "stream-buffer-size" to "131072",
            ),
            MpvLoad.fileProperties(request(title = "News, Live", startSeconds = 61.5, demuxerFormat = "hls")),
        )
    }

    /** A rewind in a live window reopens the stream at a segment counted from the playlist's end. */
    @Test
    fun aLiveRewindOpensAtItsSegment() {
        assertEquals("live_start_index=-30", MpvLoad.fileProperties(request(liveStartIndex = -30))["demuxer-lavf-o"])
    }

    /**
     * A live file goes on after a stall only with 6 s buffered, and starts so unless it joins its playlist three or more
     * segments before the end, the hold-back read at once; a first open (lavf's own join, or no HLS at all) and a join
     * closer to the end wait.
     */
    @Test
    fun aLiveFileStartsAtItsFirstFrameOnlyWhenItJoinsWithTheHoldBack() {
        fun buffering(liveStartIndex: Int?) = MpvLoad.fileProperties(request(liveStartIndex = liveStartIndex, live = true))
            .let { it["cache-pause-initial"] to it["cache-pause-wait"] }
        assertEquals("yes" to "6", buffering(null), "a first open")
        assertEquals("yes" to "6", buffering(-2), "two segments before the end")
        assertEquals("no" to "6", buffering(-3), "three segments before the end")
        assertEquals("no" to "6", buffering(-20), "a rewind")
    }

    /** A download read off the app's own storage refills its read-ahead in half-second batches; a stream keeps mpv's 0. */
    @Test
    fun aFileOnTheAppsOwnStorageReadsAheadInBatches() {
        val root = "/data/user/0/com.example.player/"
        fun hysteresis(url: String, uncachedRoot: String?) =
            MpvLoad.fileProperties(LoadRequest(url, options), uncachedRoot)["demuxer-hysteresis-secs"]
        assertEquals("0.5", hysteresis("/data/user/0/com.example.player/no_backup/downloads/a.mkv", root))
        assertEquals("0", hysteresis(URL, root), "a network stream: its read-ahead is the cache")
        assertEquals("0", hysteresis("/storage/1234-5678/Android/data/com.example.player/files/a.mkv", root), "a memory card")
        assertEquals("0", hysteresis("/data/user/0/com.example.player/no_backup/downloads/a.mkv", null), "an engine without one")
    }

    /** A QuickTime file over HTTP reads through a ring wide enough for audio kept seconds of bytes from its video. */
    @Test
    fun aQuickTimeStreamReadsThroughAWideRing() {
        fun ring(url: String, cap: Long = MpvLoad.QUICKTIME_STREAM_BUFFER_BYTES) =
            MpvLoad.fileProperties(LoadRequest(url, options), streamBufferCap = cap)["stream-buffer-size"]
        assertEquals("${64 * MIB}", ring("https://cdn.example/d/ABC/Movie.2019.2160p.WEB-DL.MP4?token=1#t"))
        assertEquals("${64 * MIB}", ring("http://host/clip.m4v"))
        assertEquals("${64 * MIB}", ring("http://host/clip.mov"))
        assertEquals("${32 * MIB}", ring("http://host/clip.mp4", cap = 32 * MIB), "a device with little memory")
        assertEquals("131072", ring(URL), "Matroska keeps its streams together")
        assertEquals("131072", ring("http://host/play?file=a.mp4"), "the path names the file, not its query")
        assertEquals("131072", ring("/data/user/0/com.example.player/no_backup/downloads/a.mp4"), "a file seeks without a request")
    }

    @Test
    fun headersAreOneListWithEscapedCommas() {
        val headers = mapOf("User-Agent" to "Player/1, like mpv", "X-Path" to "a\\b")
        assertEquals("""User-Agent: Player/1\, like mpv,X-Path: a\b""", MpvLoad.headerFields(headers))
    }

    @Test
    fun noHeadersClearTheLastFilesList() {
        assertEquals("", MpvLoad.headerFields(emptyMap()))
    }

    private companion object {
        const val URL = "http://host/a.mkv"
        const val MIB = 1024L * 1024
    }
}
