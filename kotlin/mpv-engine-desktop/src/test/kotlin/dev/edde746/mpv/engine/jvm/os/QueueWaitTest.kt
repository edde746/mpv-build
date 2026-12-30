package dev.edde746.mpv.engine.jvm.os

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineLogger
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

class QueueWaitTest {
    private val fds = mutableListOf<Int>()

    /**
     * A [QueueWait] waits on a Wayland connection, which only Linux has; Windows' C runtime has neither the `poll` it
     * waits with nor the `socketpair` that stands in for the connection here (the video there is [Win32]'s).
     */
    @BeforeTest
    fun unixOnly() = assumeFalse("Wayland's event queue and libc's poll and socketpair exist only on Unix", System.getProperty("os.name").startsWith("Windows"))

    /** A connected AF_UNIX stream pair, as a Wayland connection's socket is. */
    private fun socketPair(): Pair<Int, Int> = Arena.ofConfined().use { a ->
        val pair = a.allocate(8)
        val rc = linker.defaultLookup().fn("socketpair", I32, I32, I32, I32, PTR).call(AF_UNIX, SOCK_STREAM, 0, pair) as Int
        check(rc == 0) { "socketpair failed" }
        val ends = pair.get(ValueLayout.JAVA_INT, 0) to pair.get(ValueLayout.JAVA_INT, 4)
        fds += ends.first
        fds += ends.second
        ends
    }

    @AfterTest
    fun closeAll() = fds.forEach(Posix::close)

    /** libwayland's side of a queue: a read on a closed socket and every dispatch after it fail, as a dead connection does. */
    private class FakeQueue(override val fd: Int, private val eventsQueued: Boolean = false) : EventQueue {
        var calls = 0
        var error = 0

        override fun prepareRead(): Int {
            calls++
            return if (eventsQueued) -1 else 0
        }

        override fun readEvents(): Int {
            calls++
            error = EPIPE
            return -1
        }

        override fun cancelRead() {
            calls++
        }

        override fun dispatchPending(): Int {
            calls++
            return if (eventsQueued || error != 0) -1 else 0
        }

        override fun flush(): Int {
            calls++
            return 0
        }

        override fun error(): Int = error
    }

    /** A live connection whose [events] another thread read: libwayland lets nobody wait before they are dispatched. */
    private class ReadByAnotherThread(override val fd: Int, private val events: ArrayDeque<() -> Unit>) : EventQueue {
        override fun prepareRead(): Int = if (events.isEmpty()) 0 else -1

        override fun readEvents(): Int = 0

        override fun cancelRead() = Unit

        override fun dispatchPending(): Int {
            val count = events.size
            repeat(count) { events.removeFirst()() }
            return count
        }

        var requested = 0
        var sent = 0

        override fun flush(): Int {
            sent = requested
            return 0
        }

        override fun error(): Int = 0
    }

    /** The video plane presents its next frame once the last one's callback is dispatched, whoever read it. */
    @Test(timeout = 10_000)
    fun `events another thread read end the wait and their requests go out with the next one`() {
        val events = ArrayDeque<() -> Unit>()
        val queue = ReadByAnotherThread(socketPair().first, events)
        val wait = QueueWait(queue, socketPair().first, "test", QUIET)
        events += { queue.requested++ }

        wait.await(-1)
        assertEquals(1, queue.requested)
        wait.await(1)
        assertEquals(1, queue.sent)
        assertFalse(wait.lost)
    }

    @Test(timeout = 10_000)
    fun `a wake-up beside events another thread read is kept for the next wait which takes it`() {
        val events = ArrayDeque<() -> Unit>()
        val (wake, waker) = socketPair()
        val wait = QueueWait(ReadByAnotherThread(socketPair().first, events), wake, "test", QUIET)
        events += {}
        Posix.signal(waker)

        wait.await(-1)
        assertEquals(Posix.POLLIN, Posix.poll(intArrayOf(wake), 0)[0])
        wait.await(-1)
        assertEquals(0, Posix.poll(intArrayOf(wake), 0)[0])
    }

    @Test(timeout = 10_000)
    fun `a connection whose peer closed is reported and the wait returns without touching it again`() {
        val (connection, compositor) = socketPair()
        val (wake, _) = socketPair()
        Posix.close(compositor)
        fds.remove(compositor)
        val queue = FakeQueue(connection)
        val wait = QueueWait(queue, wake, "test", QUIET)

        wait.await(-1)
        assertTrue(wait.lost)
        val calls = queue.calls
        wait.await(50)
        assertEquals(calls, queue.calls)
    }

    @Test(timeout = 10_000)
    fun `a dead connection with events still queued ends the wait instead of spinning`() {
        val (connection, _) = socketPair()
        val (wake, _) = socketPair()
        val wait = QueueWait(FakeQueue(connection, eventsQueued = true), wake, "test", QUIET)

        wait.await(-1)
        assertTrue(wait.lost)
    }

    private companion object {
        const val AF_UNIX = 1
        const val SOCK_STREAM = 1
        const val EPIPE = 32

        /** The dead connection's error line is expected here. */
        val QUIET = EngineLog(EngineLogger { _, _, _, _ -> })
    }
}
