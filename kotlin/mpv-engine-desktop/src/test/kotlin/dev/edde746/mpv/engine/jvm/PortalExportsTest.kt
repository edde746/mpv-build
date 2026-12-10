package dev.edde746.mpv.engine.jvm

import java.awt.EventQueue
import java.lang.foreign.MemorySegment
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PortalExportsTest {
    /**
     * A compositor connection that records where each call ran; [answer] is the handle dispatch delivers for the n-th
     * export (null: nothing, and dispatch waits out its timeout unless an export ends).
     */
    private class FakeNative(private val answer: (Int) -> String?) : PortalExports.Native<String> {
        val calls: MutableList<Pair<String, Boolean>> = Collections.synchronizedList(mutableListOf())
        val destroyed: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val gone = mutableMapOf<String, () -> Unit>()
        private val woken = Semaphore(0)
        private val surface = 0x1000L
        @Volatile private var exports = 0
        @Volatile private var pending: ((String) -> Unit)? = null
        @Volatile var onDispatch: () -> Unit = {}
        @Volatile var afterHandle: () -> Unit = {}

        private fun record(what: String) {
            calls += what to EventQueue.isDispatchThread()
        }

        override fun available(deadline: Long) = true

        override fun surface(window: String): MemorySegment? {
            record("surface")
            return MemorySegment.ofAddress(surface)
        }

        override fun export(surface: MemorySegment, onHandle: (String) -> Unit): MemorySegment {
            record("export")
            pending = onHandle
            return MemorySegment.ofAddress(0x2000L + ++exports)
        }

        override fun destroy(export: MemorySegment) {
            destroyed += export.address()
            woken.release()
        }

        override fun dispatch(deadline: Long) {
            onDispatch()
            val handle = answer(exports)
            if (handle == null) {
                woken.tryAcquire(maxOf(0, millisLeft(deadline)), TimeUnit.MILLISECONDS)
            } else {
                pending?.invoke(handle)
                afterHandle()
            }
        }

        override fun watch(window: String, gone: () -> Unit) {
            record("watch")
            this.gone[window] = gone
        }
    }

    /**
     * Called off the event thread, the window's surface is looked up and exported on it (where AWT makes and destroys
     * the surface), once while it shows; its going ends the export, and the next call exports it anew, even where the
     * new surface took the old one's address.
     */
    @Test
    fun aWindowIsExportedOnTheEventThreadOnceWhileItShows() {
        val native = FakeNative { "handle-$it" }
        val exports = PortalExports(native, 1000)
        assertEquals("wayland:handle-1", exports.parent("window"))
        assertEquals("wayland:handle-1", exports.parent("window"), "the same export while the window shows")
        assertEquals(listOf("surface", "export", "watch", "surface"), native.calls.map { it.first })
        assertTrue(native.calls.all { it.second }, "every surface call on the event thread: ${native.calls}")

        native.gone.getValue("window")()
        assertEquals(listOf(0x2001L), native.destroyed, "the export ends as the window goes")
        assertEquals("wayland:handle-2", exports.parent("window"), "a new surface at the old address: a new export")
    }

    /** A compositor that never answers costs the caller a bounded wait, and never holds the event thread. */
    @Test
    fun aSilentCompositorCostsTheCallerABoundedWaitAndNeverTheEventThread() {
        val native = FakeNative { null }
        val exports = PortalExports(native, 600)
        val waiting = CompletableFuture<Unit>()
        native.onDispatch = { waiting.complete(Unit) }
        val started = System.nanoTime()
        val parent = CompletableFuture.supplyAsync { exports.parent("window") }
        waiting.get(5, TimeUnit.SECONDS)
        val edt = System.nanoTime()
        EventQueue.invokeAndWait {}
        assertTrue((System.nanoTime() - edt) / 1_000_000 < 300, "the event thread is free while the caller waits")
        assertNull(parent.get(5, TimeUnit.SECONDS))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000, "the wait is bounded")
    }

    /** A window that goes while its handle is awaited (disposed on the event thread) wakes the wait: null at once. */
    @Test
    fun aWindowGoingWhileItsHandleIsAwaitedAnswersNull() {
        val native = FakeNative { null }
        val exports = PortalExports(native, 10_000)
        native.onDispatch = { EventQueue.invokeAndWait { exports.end("window") } }
        val started = System.nanoTime()
        assertNull(exports.parent("window"))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000, "no wait for the full timeout")
        assertEquals(listOf(0x2001L), native.destroyed)
    }

    /**
     * An event thread held up (a long handler) costs a caller off it no more than its bound: null in time, and the
     * request, reached once the deadline passed, exports nothing.
     */
    @Test
    fun aHeldEventThreadCostsTheCallerItsBoundAndTheExpiredRequestNeverExports() {
        val native = FakeNative { "handle-$it" }
        val exports = PortalExports(native, 300)
        val held = CountDownLatch(1)
        val holding = CountDownLatch(1)
        EventQueue.invokeLater {
            holding.countDown()
            held.await(10, TimeUnit.SECONDS)
        }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val parent = CompletableFuture.supplyAsync { exports.parent("window") }
        assertNull(parent.get(5, TimeUnit.SECONDS))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000, "the wait is bounded")
        held.countDown()
        EventQueue.invokeAndWait {}
        assertEquals(emptyList(), native.calls.map { it.first }, "the expired request never looked up nor exported")
    }

    /** A window that goes after its handle arrived but before the caller read it answers null, never the stale handle. */
    @Test
    fun aWindowGoingAfterItsHandleArrivedAnswersNull() {
        val native = FakeNative { "handle-$it" }
        val exports = PortalExports(native, 2_000)
        native.afterHandle = { EventQueue.invokeAndWait { exports.end("window") } }
        assertNull(exports.parent("window"))
        assertEquals(listOf(0x2001L), native.destroyed)
    }
}
