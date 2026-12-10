package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle
import dev.edde746.mpv.engine.VideoInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * mpv's file events and hooks count for the load their playlist entry belongs to: a replaced file's start-file, hook
 * or file-loaded that reaches the engine after the next load went out (mpv's listener thread and the engine's executor
 * differ) neither starts nor opens that load's file nor takes its decoder hold, and a new load's events that come
 * before its `loadfile` returns wait for it, however long it takes. Each test runs the engine's calls in its order:
 * the load on the executor, the callbacks as the listener delivers them.
 */
class LoadEntriesTest {
    private val failures = mutableListOf<Exception>()
    private val entries = LoadEntries { failures += it }
    private val lifecycle = MpvLifecycle()
    private val holds = DecoderHoldGate()
    private val answers = mutableListOf<VideoInfo?>()

    /** What the deliveries did, in the order they ran: `started 2`, `opened 2`, `held 2`, `line`. */
    private val ran = mutableListOf<String>()

    @AfterTest
    fun noDeliveryFailed() {
        assertTrue(failures.isEmpty(), "$failures")
    }

    /** The engine's load [id]: the lifecycle's load, then the loadfile that creates [entry]. */
    private fun load(id: Long, entry: Long) {
        issue(id)
        entries.issued(id, entry)
    }

    /** Load [id] up to its loadfile, which hasn't returned. */
    private fun issue(id: Long) {
        lifecycle.load(id)
        entries.issuing()
    }

    /** The output arms a hold right before load [id]. */
    private fun arm(id: Long) {
        holds.arm(id) { answers += it }
        holds.onLoad(id)
    }

    private fun start(entry: Long) = entries.deliver(entry) { load -> if (lifecycle.startFileOf(load)) ran += "started $load" }

    private fun hook(entry: Long) = entries.deliverInOrder {
        val load = entries.loadOf(entry)
        if (holds.take(load) != null) ran += "held $load"
    }

    private fun fileLoaded(entry: Long) = entries.deliver(entry) { load -> if (lifecycle.fileLoadedOf(load)) ran += "opened $load" }

    private fun logLine() = entries.deliverInOrder { ran += "line" }

    @Test
    fun aReplacedFilesLateStartIsNotTheNewLoads() {
        load(1, entry = 5)
        arm(2)
        load(2, entry = 6)

        // File 5's start, hook and file-loaded, all after load 2 went out.
        start(5)
        hook(5)
        fileLoaded(5)
        assertEquals(emptyList(), ran)
        assertEquals(2, lifecycle.state.loadId)

        start(6)
        hook(6)
        fileLoaded(6)
        assertEquals(listOf("started 2", "held 2", "opened 2"), ran)
    }

    @Test
    fun aReplacedFilesLateHookNeverTakesTheNewLoadsHold() {
        load(1, entry = 5)
        start(5)
        arm(2)
        load(2, entry = 6)

        hook(5)
        fileLoaded(5)
        assertTrue(answers.isEmpty(), "load 2's hold is still armed")

        start(6)
        hook(6)
        fileLoaded(6)
        assertEquals(listOf("started 1", "started 2", "held 2", "opened 2"), ran)
    }

    @Test
    fun aReplacedFilesLateFileLoadedIsNotTheNewLoadsOpening() {
        load(1, entry = 5)
        start(5)
        arm(2)
        load(2, entry = 6)
        hook(5)

        fileLoaded(5)
        start(6)
        hook(6)
        fileLoaded(6)
        assertEquals(listOf("started 1", "started 2", "held 2", "opened 2"), ran)
    }

    /**
     * mpv delivers load 2's start, hook and file-loaded (and a log line) before its loadfile returns, which takes as
     * long as it takes: they wait, and run in their order as load 2's once it returned.
     */
    @Test
    fun aNewLoadsEventsBeforeItsLoadfileReturnedWaitForIt() {
        load(1, entry = 100)
        start(100)
        arm(2)
        issue(2)

        start(101)
        hook(101)
        logLine()
        fileLoaded(101)
        // Nothing of entry 101 or behind it ran, however long the loadfile takes; the replaced file's are not held up.
        assertEquals(listOf("started 1"), ran)

        entries.issued(2, 101)
        assertEquals(listOf("started 1", "started 2", "held 2", "line", "opened 2"), ran)
        assertEquals(2, lifecycle.state.loadId)
    }

    /** A replaced file's events go on at once while the next loadfile runs: entries it knows wait for nothing. */
    @Test
    fun aKnownEntrysEventsDontWaitForARunningLoadfile() {
        load(1, entry = 100)
        issue(2)
        start(100)
        fileLoaded(100)
        logLine()
        assertEquals(listOf("line"), ran)
        entries.issued(2, 101)
    }

    /**
     * A refused loadfile creates no entry: what waited for it is the playing load's (a file its playlist opened
     * meanwhile), never the refused load's.
     */
    @Test
    fun whatWaitedForARefusedLoadfileIsNeverThatLoads() {
        load(1, entry = 100)
        arm(2)
        issue(2)

        start(101)
        hook(101)
        fileLoaded(101)
        assertEquals(emptyList(), ran)

        // The engine's order: the refusal makes the playing file current again, then the loadfile counts as returned.
        lifecycle.keepOutgoing()
        entries.issued(2, null)
        holds.onLoadRefused(2)
        assertEquals(listOf("started 1", "opened 1"), ran)
        assertEquals(listOf<VideoInfo?>(null), answers, "the refused load's hold")
    }

    @Test
    fun aDeliveryThatThrowsLeavesTheOthersRunning() {
        load(1, entry = 100)
        issue(2)
        entries.deliver(101) { error("boom") }
        logLine()
        entries.issued(2, 101)
        assertEquals(listOf("line"), ran)
        assertEquals(1, failures.size)
        failures.clear()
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
        assertNotNull(entries.loadOf(9))
    }
}
