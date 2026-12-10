package com.edde746.mpv.engine.jvm.os

import java.lang.foreign.MemorySegment

/**
 * A surface's frame pacing: the one frame callback (`wl_surface.frame`) its latest presented frame asked for, until
 * the compositor answers it (`done`), and the watchdog for a compositor that doesn't (a minimized or occluded surface
 * gets no frame callbacks): a callback unanswered for 500 ms is given up on, and after five misses in a row, for
 * 1000 ms.
 *
 * Every callback [request] asks for is destroyed exactly once, by whichever comes first: its `done` ([done]), the next
 * [request] (a frame presented while the last is unanswered replaces its callback), the watchdog ([watch]) or [release].
 * A destroyed callback's events are dropped, by libwayland and by [Wl.forget]. A callback left undestroyed is a leak
 * libwayland names as its queue is destroyed ("queue destroyed while proxies still attached").
 *
 * Not thread-safe: its owner calls it on one thread, or under one lock that its `done` handler takes too.
 */
internal class WaylandFrames(
    /** Sends `wl_surface.frame`: a new callback whose `done` event calls the handler with it. */
    private val frame: (onDone: (callback: MemorySegment) -> Unit) -> MemorySegment,
    /** Destroys a callback ([Wl.forget]: `wl_callback` has no destructor request). */
    private val destroy: (callback: MemorySegment) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** The callback the latest frame asked for, until it is answered or given up on; NULL with none pending. */
    var pending: MemorySegment = MemorySegment.NULL
        private set

    private var sentNanos = 0L

    /** Callbacks given up on in a row ([watch]); an answer sets it back to 0. */
    var misses: Int = 0
        private set

    /**
     * The frame about to be committed asks for its callback, whose `done` event reaches [onDone] (which calls [done]).
     * A callback still pending is destroyed first: its frame is replaced, and it would otherwise never be.
     */
    fun request(onDone: (callback: MemorySegment) -> Unit): MemorySegment {
        if (pending.address() != 0L) destroy(pending)
        pending = MemorySegment.NULL
        val callback = frame(onDone)
        pending = callback
        sentNanos = nanoTime()
        return callback
    }

    /**
     * [callback]'s `done` event. True when it was the pending one, now destroyed: the next frame may go. False for one
     * already replaced, given up on or released (its handler ran as another thread destroyed it), which is left alone.
     */
    fun done(callback: MemorySegment): Boolean {
        if (pending.address() == 0L || callback.address() != pending.address()) return false
        destroy(callback)
        pending = MemorySegment.NULL
        misses = 0
        return true
    }

    /**
     * The watchdog: -1 with no callback pending; while one is, the ms until it is overdue; 0 when it was overdue, and
     * has been destroyed and counted as a miss, so the next frame may go without it.
     */
    fun watch(): Int {
        if (pending.address() == 0L) return -1
        val waited = (nanoTime() - sentNanos) / 1_000_000
        val limit = if (misses >= MAX_MISSES) STALLED_TIMEOUT_MS else TIMEOUT_MS
        if (waited < limit) return (limit - waited).toInt().coerceAtLeast(1)
        destroy(pending)
        pending = MemorySegment.NULL
        misses++
        return 0
    }

    /** The surface goes: a pending callback is destroyed. */
    fun release() {
        if (pending.address() != 0L) destroy(pending)
        pending = MemorySegment.NULL
    }

    companion object {
        /** How long a frame's callback may go unanswered before presenting goes on without it. */
        const val TIMEOUT_MS = 500L

        /** Misses in a row after which the compositor counts as not drawing the surface: [STALLED_TIMEOUT_MS] then. */
        const val MAX_MISSES = 5

        /** The watchdog's period while the compositor doesn't draw the surface: a frame at most once a second. */
        const val STALLED_TIMEOUT_MS = 1000L
    }
}
