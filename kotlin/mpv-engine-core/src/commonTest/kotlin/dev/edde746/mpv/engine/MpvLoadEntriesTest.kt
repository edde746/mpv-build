package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * mpv's file events count for the load their playlist entry belongs to: a replaced file's events the engine reads
 * after the next load went out neither start, open nor end that load's file. Each test runs the engine's calls in mpv's
 * order: the load and its `loadfile`, then the events as the engine reads them.
 */
class MpvLoadEntriesTest {
    private val entries = MpvLoadEntries()
    private val lifecycle = MpvLifecycle()

    private fun load(id: Long, entry: Long?) {
        lifecycle.load(id)
        if (entry != null) entries.issued(id, entry) else lifecycle.keepOutgoing()
    }

    private fun start(entry: Long) = lifecycle.startFileOf(entries.loadOf(entry))

    private fun fileLoaded(entry: Long) = lifecycle.fileLoadedOf(entries.loadOf(entry))

    private fun playbackRestart(entry: Long) = lifecycle.playbackRestartOf(entries.loadOf(entry))

    private fun endFile(entry: Long, reason: Int) = lifecycle.endFileOf(entries.loadOf(entry), reason, 0, "")

    @Test
    fun aReplacedFilesLateStartAndFileLoadedAreNotTheNextLoads() {
        load(1, entry = 5)
        load(2, entry = 6)

        // File 5's start-file, file-loaded and first frame, read after load 2's loadfile returned.
        assertFalse(start(5), "the replaced file started the next load's")
        assertFalse(fileLoaded(5), "the replaced file opened the next load's")
        assertFalse(lifecycle.isFileLoaded, "the next load's file counts as loaded: a sub-add would go to the replaced one")
        assertFalse(playbackRestart(5))
        endFile(5, END_FILE_REASON_STOP)
        assertEquals(2, lifecycle.state.loadId)
        assertFalse(lifecycle.state.loaded)

        assertTrue(start(6))
        assertTrue(fileLoaded(6), "the next load's own file opens it")
        assertTrue(playbackRestart(6), "its first frame")
        assertTrue(lifecycle.state.loaded)
    }

    @Test
    fun aPlaylistsFilesBelongToTheLoadThatOpenedIt() {
        load(1, entry = 5)
        assertTrue(start(5))
        endFile(5, END_FILE_REASON_REDIRECT)
        // The playlist's entries come after the load's own, before the next load's.
        assertTrue(start(7))
        assertTrue(fileLoaded(7))
        load(2, entry = 9)
        assertFalse(start(8), "the playlist's next file, read after load 2 went out")
        assertEquals(1, entries.loadOf(8))
        assertEquals(2, entries.loadOf(9))
    }

    @Test
    fun aRefusedLoadLeavesThePlayingFilesEventsItsOwn() {
        load(1, entry = 5)
        assertTrue(start(5))
        load(2, entry = null)
        assertEquals(1, lifecycle.state.loadId, "the playing file is current again")
        assertTrue(fileLoaded(5), "the playing file's file-loaded")
        assertEquals(5, entries.newest)
    }

    @Test
    fun anEntryFromBeforeEveryLoadBelongsToNone() {
        assertNull(entries.loadOf(3))
        load(1, entry = 5)
        assertNull(entries.loadOf(4))
        assertNull(entries.loadOf(null))
    }

    private companion object {
        /** client.h's `mpv_end_file_reason`. */
        const val END_FILE_REASON_STOP = 2
        const val END_FILE_REASON_REDIRECT = 5
    }
}
