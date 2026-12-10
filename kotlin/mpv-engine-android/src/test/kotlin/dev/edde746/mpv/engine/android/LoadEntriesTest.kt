package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle
import dev.edde746.mpv.engine.VideoInfo
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * mpv's file events and hooks count for the load their playlist entry belongs to: a replaced file's start-file, hook
 * or file-loaded that reaches the engine after the next load went out (mpv's listener thread and the engine's executor
 * differ) neither starts nor opens that load's file nor takes its decoder hold, and a new load's events that come
 * before its `loadfile` returns wait for it, however long it takes. Every callback runs on the delivery lane, in mpv's
 * order, never on the executor. Each test runs the engine's calls in its order: the load (on the executor where the
 * thread matters), the callbacks as mpv's listener hands them over.
 */
class LoadEntriesTest {
    private val failures = Collections.synchronizedList(mutableListOf<Exception>())
    private val lane: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, LANE) }
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, EXECUTOR) }
    private val entries = LoadEntries(lane) { failures += it }
    private val lifecycle = MpvLifecycle()
    private val holds = DecoderHoldGate()
    private val answers = Collections.synchronizedList(mutableListOf<VideoInfo?>())

    /** What the callbacks did, in the order they ran: `started 2`, `opened 2`, `held 2`, `line`. */
    private val ran = Collections.synchronizedList(mutableListOf<String>())

    @AfterTest
    fun noDeliveryFailed() {
        lane.shutdownNow()
        executor.shutdownNow()
        assertTrue(failures.isEmpty(), "$failures")
    }

    /** Waits until the lane ran everything handed to it so far. */
    private fun settle() {
        lane.submit {}.get(5, TimeUnit.SECONDS)
    }

    /** The engine's load [id]: the lifecycle's load, then the loadfile that creates [entry]. */
    private fun load(id: Long, entry: Long) {
        issue(id)
        entries.issued(id, entry)
    }

    /** Load [id] up to its loadfile, which hasn't returned. */
    private fun issue(id: Long) {
        settle()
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

    private fun ran(): List<String> {
        settle()
        return ran.toList()
    }

    @Test
    fun aReplacedFilesLateStartIsNotTheNewLoads() {
        load(1, entry = 5)
        arm(2)
        load(2, entry = 6)

        // File 5's start, hook and file-loaded, all after load 2 went out.
        start(5)
        hook(5)
        fileLoaded(5)
        assertEquals(emptyList(), ran())
        assertEquals(2, lifecycle.state.loadId)

        start(6)
        hook(6)
        fileLoaded(6)
        assertEquals(listOf("started 2", "held 2", "opened 2"), ran())
    }

    @Test
    fun aReplacedFilesLateHookNeverTakesTheNewLoadsHold() {
        load(1, entry = 5)
        start(5)
        arm(2)
        load(2, entry = 6)

        hook(5)
        fileLoaded(5)
        settle()
        assertTrue(answers.isEmpty(), "load 2's hold is still armed")

        start(6)
        hook(6)
        fileLoaded(6)
        assertEquals(listOf("started 1", "started 2", "held 2", "opened 2"), ran())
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
        assertEquals(listOf("started 1", "started 2", "held 2", "opened 2"), ran())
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
        assertEquals(listOf("started 1"), ran())

        entries.issued(2, 101)
        assertEquals(listOf("started 1", "started 2", "held 2", "line", "opened 2"), ran())
        assertEquals(2, lifecycle.state.loadId)
    }

    /**
     * The engine's order for a load whose file's events came first: the loadfile returns, the load's state is set
     * and `onLoadfile` told on the executor, then the held start-file and file-loaded run on the lane: `onLoadfile`
     * before `onFileOpened`, each on its documented thread.
     */
    @Test
    fun aHeldFileLoadedOpensAfterOnLoadfileOnTheLane() {
        val told = Collections.synchronizedList(mutableListOf<String>())
        executor.submit {
            lifecycle.load(1)
            entries.issuing()
        }.get(5, TimeUnit.SECONDS)
        entries.deliver(100) { load -> if (lifecycle.startFileOf(load)) told += "started $load on ${Thread.currentThread().name}" }
        entries.deliver(100) { load -> if (lifecycle.fileLoadedOf(load)) told += "onFileOpened($load) on ${Thread.currentThread().name}" }
        settle()
        assertEquals(emptyList(), told.toList())

        executor.submit {
            told += "onLoadfile on ${Thread.currentThread().name}"
            entries.issued(1, 100)
        }.get(5, TimeUnit.SECONDS)
        settle()
        assertEquals(listOf("onLoadfile on $EXECUTOR", "started 1 on $LANE", "onFileOpened(1) on $LANE"), told.toList())
    }

    /**
     * A callback replayed once the loadfile returned may wait on the executor (as [MpvPlayerEngine.properties] does):
     * the replay runs on the lane, not on the executor that released it, so the wait ends.
     */
    @Test
    fun aReplayedCallbackMayWaitOnTheExecutor() {
        val read = Collections.synchronizedList(mutableListOf<String?>())
        executor.submit {
            lifecycle.load(1)
            entries.issuing()
        }.get(5, TimeUnit.SECONDS)
        entries.deliver(100) { read += executor.submit<String> { "position" }.get(5, TimeUnit.SECONDS) }
        executor.submit { entries.issued(1, 100) }.get(5, TimeUnit.SECONDS)
        settle()
        assertEquals(listOf<String?>("position"), read.toList())
    }

    /** A replaced file's events go on at once while the next loadfile runs: entries it knows wait for nothing. */
    @Test
    fun aKnownEntrysEventsDontWaitForARunningLoadfile() {
        load(1, entry = 100)
        issue(2)
        start(100)
        fileLoaded(100)
        logLine()
        assertEquals(listOf("line"), ran())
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
        assertEquals(emptyList(), ran())

        // The engine's order: the refusal makes the playing file current again, then the loadfile counts as returned.
        lifecycle.keepOutgoing()
        entries.issued(2, null)
        assertEquals(listOf("started 1", "opened 1"), ran())
        holds.onLoadRefused(2)
        assertEquals(listOf<VideoInfo?>(null), answers.toList(), "the refused load's hold")
    }

    @Test
    fun aDeliveryThatThrowsLeavesTheOthersRunning() {
        load(1, entry = 100)
        issue(2)
        entries.deliver(101) { error("boom") }
        logLine()
        entries.issued(2, 101)
        assertEquals(listOf("line"), ran())
        assertEquals(1, failures.size)
        failures.clear()
    }

    /** An [Error] a callback throws ends its drain, not the lane: the callbacks after it still run. */
    @Test
    fun aDeliveryThatThrowsAnErrorLeavesTheLaterOnesRunning() {
        load(1, entry = 100)
        entries.deliverInOrder { throw LinkageError("a callback's error") }
        logLine()
        start(100)
        // The drain the error ended queued the next one before it ended: past it, that one ran too.
        settle()
        assertEquals(listOf("line", "started 1"), ran())
    }

    /**
     * The engine's load as it issues it ([LoadEntries.issue]): the lifecycle's load, then the loadfile ([command]),
     * during which mpv already hands over the new file's events, then the engine taking the outcome ([settle]).
     */
    private fun <T> issued(id: Long, command: () -> Long?, settle: (Result<Long?>) -> T): T {
        settle()
        lifecycle.load(id)
        return entries.issue(id, command, settle)
    }

    /** mpv hands over [entry]'s start-file and file-loaded, as it may before its loadfile returned. */
    private fun opens(entry: Long) {
        start(entry)
        fileLoaded(entry)
    }

    /**
     * The accepted load's notification throws after the loadfile (an app's logger throwing a cancellation, which the
     * engine's log passes on): the file's held events still go on as its own, and the next load's arrive as usual.
     */
    @Test
    fun aThrowAfterAnAcceptedLoadfileStillReleasesItsEvents() {
        load(1, entry = 100)
        opens(100)
        assertFailsWith<CancellationException> {
            issued(2, { opens(101); 101L }) { throw CancellationException("the app's logger") }
        }
        assertEquals(listOf("started 1", "opened 1", "started 2", "opened 2"), ran())

        issued(3, { opens(102); 102L }) { it.getOrThrow() }
        assertEquals(listOf("started 1", "opened 1", "started 2", "opened 2", "started 3", "opened 3"), ran())
    }

    /**
     * A refused loadfile's recovery throws (its descriptor's cleanup or its report): what waited still goes on, with
     * no entry for the refused load, and the next load's events arrive as usual.
     */
    @Test
    fun aThrowInARefusedLoadfilesRecoveryStillReleasesWhatWaited() {
        load(1, entry = 100)
        assertFailsWith<IllegalStateException> {
            issued(2, { opens(101); throw IllegalArgumentException("mpv refused the loadfile") }) { outcome ->
                assertTrue(outcome.isFailure)
                lifecycle.keepOutgoing()
                throw IllegalStateException("the descriptor's cleanup")
            }
        }
        // A file of the playing load's playlist, not the refused load's.
        assertEquals(listOf("started 1", "opened 1"), ran())

        issued(3, { opens(102); 102L }) { it.getOrThrow() }
        assertEquals(listOf("started 1", "opened 1", "started 3", "opened 3"), ran())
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

    private companion object {
        const val LANE = "test-lane"
        const val EXECUTOR = "test-executor"
    }
}
