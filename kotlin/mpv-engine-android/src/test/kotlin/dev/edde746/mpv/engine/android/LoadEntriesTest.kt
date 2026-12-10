package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle
import dev.edde746.mpv.engine.VideoInfo
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * mpv's file events and hooks count for the load their playlist entry belongs to: a replaced file's start-file, hook
 * or file-loaded that reaches the engine after the next load went out (mpv's listener thread and the engine's executor
 * differ) neither starts nor opens that load's file nor takes its decoder hold. Each test runs the engine's calls in
 * its order: the load on the executor, the events as the listener delivers them.
 */
class LoadEntriesTest {
    private val entries = LoadEntries()
    private val lifecycle = MpvLifecycle()
    private val holds = DecoderHoldGate()
    private val answers = mutableListOf<VideoInfo?>()

    /** The engine's load [id]: the lifecycle's load, then the loadfile that creates [entry]. */
    private fun load(id: Long, entry: Long) {
        lifecycle.load(id)
        entries.issuing()
        entries.issued(id, entry)
    }

    /** The output arms a hold right before load [id]. */
    private fun armedLoad(id: Long, entry: Long) {
        holds.arm(id) { answers += it }
        holds.onLoad(id)
        load(id, entry)
    }

    private fun start(entry: Long) = lifecycle.startFileOf(entries.loadOf(entry))

    private fun hook(entry: Long) = holds.take(entries.loadOf(entry))

    private fun fileLoaded(entry: Long): Long? = entries.loadOf(entry).takeIf { lifecycle.fileLoadedOf(it) }

    @Test
    fun aReplacedFilesLateStartIsNotTheNewLoads() {
        load(1, entry = 5)
        armedLoad(2, entry = 6)

        // File 5's start, hook and file-loaded, all after load 2 went out.
        assertFalse(start(5))
        assertNull(hook(5))
        assertNull(fileLoaded(5), "the replaced file opened")
        assertEquals(2, lifecycle.state.loadId)

        assertTrue(start(6))
        assertNotNull(hook(6), "load 2's hold")
        assertEquals(2, fileLoaded(6))
    }

    @Test
    fun aReplacedFilesLateHookNeverTakesTheNewLoadsHold() {
        load(1, entry = 5)
        assertTrue(start(5))
        armedLoad(2, entry = 6)

        assertNull(hook(5))
        assertTrue(answers.isEmpty(), "load 2's hold is still armed")
        assertNull(fileLoaded(5))

        assertTrue(start(6))
        assertNotNull(hook(6))
        assertEquals(2, fileLoaded(6))
    }

    @Test
    fun aReplacedFilesLateFileLoadedIsNotTheNewLoadsOpening() {
        load(1, entry = 5)
        assertTrue(start(5))
        armedLoad(2, entry = 6)
        assertNull(hook(5))

        assertNull(fileLoaded(5), "the replaced file opened")
        // The new load's file is still to start: its own file-loaded is what opens it.
        assertTrue(start(6))
        assertNotNull(hook(6))
        assertEquals(2, fileLoaded(6))
    }

    @Test
    fun aStartDeliveredWhileItsLoadfileRunsWaitsForItsEntry() {
        load(1, entry = 5)
        lifecycle.load(2)
        entries.issuing()
        // mpv delivers entry 6's start before its loadfile returned.
        val owner = CompletableFuture.supplyAsync { entries.loadOf(6) }
        Thread.sleep(100)
        assertFalse(owner.isDone)
        entries.issued(2, 6)
        assertEquals(2, owner.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun aRefusedLoadfileLeavesTheEntriesAsTheyWere() {
        load(1, entry = 5)
        entries.issuing()
        entries.issued(2, null)
        assertEquals(1, entries.loadOf(5))
        // A file the playing load's playlist opens next.
        assertEquals(1, entries.loadOf(7))
    }

    @Test
    fun theFilesALoadsPlaylistOpensAreThatLoads() {
        load(1, entry = 5)
        load(2, entry = 9)
        // Load 1's playlist added 6 to 8 before load 2's loadfile; load 2's playlist adds 10 on.
        assertEquals(1, entries.loadOf(7))
        assertEquals(2, entries.loadOf(10))
        assertNull(entries.loadOf(4), "a file from before every load")
        assertNull(entries.loadOf(null))
    }
}
