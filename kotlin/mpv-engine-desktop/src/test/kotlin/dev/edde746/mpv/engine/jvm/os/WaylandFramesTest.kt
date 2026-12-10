package dev.edde746.mpv.engine.jvm.os

import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WaylandFramesTest {
    /**
     * libwayland's side of a surface's frame callbacks: each request makes a callback whose `done` reaches its handler
     * until it is destroyed (as `Wl.forget` drops a destroyed proxy's handler); [destroyed] counts each one's destroys.
     */
    private class Compositor {
        private var next = 0x1000L
        val handlers = linkedMapOf<Long, (MemorySegment) -> Unit>()
        val made = mutableListOf<Long>()
        val destroyed = mutableMapOf<Long, Int>()
        var now = 0L

        fun frame(onDone: (MemorySegment) -> Unit): MemorySegment {
            val callback = MemorySegment.ofAddress(next)
            next += 0x10
            made += callback.address()
            handlers[callback.address()] = onDone
            return callback
        }

        fun destroy(callback: MemorySegment) {
            handlers.remove(callback.address())
            destroyed.merge(callback.address(), 1, Int::plus)
        }

        /** The compositor shows the frame: `done` for every callback still attached, as one commit's frame events. */
        fun present() = handlers.entries.toList().forEach { (address, handler) -> handler(MemorySegment.ofAddress(address)) }

        /** Every callback ever made is destroyed, each once: nothing is left attached to the queue. */
        fun assertNoneLeft() {
            assertEquals(made.associateWith { 1 }, destroyed, "each callback destroyed exactly once")
            assertTrue(handlers.isEmpty(), "no callback still attached: ${handlers.keys}")
        }
    }

    private val compositor = Compositor()
    private val frames = WaylandFrames(compositor::frame, compositor::destroy) { compositor.now * 1_000_000 }

    private fun present() = frames.request { frames.done(it) }

    /**
     * The video plane presents out of turn when its HDR state changes (a file's playback restart, every loop of a
     * looping file), while the last frame's callback may still be pending: that callback is destroyed as the new frame
     * replaces it, and the next frame waits on the new one alone.
     */
    @Test
    fun `a frame presented while the last is unanswered destroys the last one's callback`() {
        val first = present()
        val second = present()

        assertEquals(1, compositor.destroyed[first.address()], "the replaced callback is destroyed")
        assertEquals(second.address(), frames.pending.address())
        compositor.present()
        assertEquals(MemorySegment.NULL, frames.pending, "the new frame's answer frees the surface for the next")
        compositor.assertNoneLeft()
    }

    /** A playback's life on the plane: frames, an HDR switch mid-frame, an occluded spell, teardown with one in flight. */
    @Test
    fun `no callback outlives the surface whatever the compositor answers`() {
        repeat(3) {
            present()
            compositor.present()
        }
        present()
        present() // HDR: out of turn
        compositor.present()
        present()
        compositor.now += WaylandFrames.TIMEOUT_MS // occluded: never answered
        assertEquals(0, frames.watch())
        present()
        frames.release() // the plane goes with a frame in flight

        compositor.assertNoneLeft()
        assertEquals(MemorySegment.NULL, frames.pending)
    }

    /**
     * Compose's layer renders on the UI thread while the event thread may already be in the old callback's handler: the
     * old callback, destroyed as the new one replaced it, must not be destroyed again, nor end the new one's wait.
     */
    @Test
    fun `an answer to a callback already replaced changes nothing`() {
        val old = present()
        val new = present()

        assertFalse(frames.done(old))
        assertEquals(new.address(), frames.pending.address())
        assertTrue(frames.done(new))
        compositor.assertNoneLeft()
    }

    @Test
    fun `an unanswered callback is given up on after half a second, then after a second once five went unanswered`() {
        present()
        compositor.now += 100
        assertEquals(400, frames.watch(), "ms left before the callback is overdue")
        compositor.now += 400
        assertEquals(0, frames.watch(), "overdue: given up on")
        assertEquals(-1, frames.watch(), "none pending")
        assertEquals(1, frames.misses)

        repeat(WaylandFrames.MAX_MISSES - 1) {
            present()
            compositor.now += WaylandFrames.TIMEOUT_MS
            assertEquals(0, frames.watch())
        }
        present()
        compositor.now += WaylandFrames.TIMEOUT_MS
        assertEquals((WaylandFrames.STALLED_TIMEOUT_MS - WaylandFrames.TIMEOUT_MS).toInt(), frames.watch(), "five missed: a second")

        compositor.present()
        assertEquals(0, frames.misses, "an answer: the compositor draws the surface again")
        compositor.assertNoneLeft()
    }

    @Test
    fun `release with nothing pending destroys nothing`() {
        present()
        compositor.present()
        frames.release()
        frames.release()

        compositor.assertNoneLeft()
    }
}
