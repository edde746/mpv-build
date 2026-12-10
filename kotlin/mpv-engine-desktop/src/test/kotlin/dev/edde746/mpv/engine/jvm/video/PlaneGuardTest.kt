package dev.edde746.mpv.engine.jvm.video

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineLogger
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaneGuardTest {
    private val signal = Semaphore(0)

    /** A loop with nothing of its own to do between jobs. */
    private fun idleLoop() = PlaneLoop(
        "plane-guard-test",
        // The failing job's error line is expected here.
        EngineLog(EngineLogger { _, _, _, _ -> }),
        turn = { -1 },
        wait = { timeout -> if (timeout < 0) signal.acquire() else signal.tryAcquire(timeout.toLong(), TimeUnit.MILLISECONDS); signal.drainPermits() },
        wake = { signal.release() },
    ).also { it.start() }

    /** A plane whose teardown returned is destroyed. */
    @Test
    fun aTeardownThatReturnedDestroysThePlane() {
        val guard = PlaneGuard(idleLoop())
        assertTrue(guard.destroy({}, 5_000))
    }

    /**
     * A teardown that throws (a cleanup call failing after mpv's render context went, or before any was made) leaves
     * the plane not destroyed, though its thread ended: what the teardown didn't reach is still alive.
     */
    @Test
    fun aTeardownThatThrowsLeavesThePlaneNotDestroyed() {
        val guard = PlaneGuard(idleLoop())
        assertFalse(guard.destroy({ error("eglDestroyContext failed") }, 5_000))
        assertFalse(guard.destroy({}, 5_000), "nor does asking again make it so")
    }

    /** A detach the loop refuses (its thread already stopping) is acknowledged as failed, never as done. */
    @Test
    fun aDetachTheLoopRefusesIsNoDetach() {
        val guard = PlaneGuard(idleLoop())
        guard.destroy({}, 5_000)
        val ran = AtomicBoolean()
        var acknowledged: Boolean? = null
        guard.acknowledged({ ran.set(true) }) { acknowledged = it }
        assertEquals(false, acknowledged)
        assertFalse(ran.get())
    }

    /** A detach that throws is acknowledged as failed. */
    @Test
    fun aDetachThatThrowsIsNoDetach() {
        val guard = PlaneGuard(idleLoop())
        val acknowledged = CompletableFuture<Boolean>()
        guard.acknowledged({ error("mpv_render_context_free failed") }) { acknowledged.complete(it) }
        assertEquals(false, acknowledged.get(5, TimeUnit.SECONDS))
        guard.destroy({}, 5_000)
    }

    /**
     * A present stuck in the driver while it holds the surface lock (eglSwapBuffers that never returns) doesn't hold up
     * destroy past its bound: destroy answers that the loop is still alive, and the teardown still runs if the driver
     * ever returns.
     */
    @Test
    fun aPresentStalledInsideTheSurfaceLockDoesNotHoldUpDestroyPastItsBound() {
        val signal = Semaphore(0)
        val stalled = CountDownLatch(1)
        val driverReturns = CountDownLatch(1)
        lateinit var guard: PlaneGuard
        val loop = PlaneLoop(
            "plane-guard-test",
            EngineLog(EngineLogger { _, _, _, _ -> }),
            turn = {
                guard.lock.withLock {
                    stalled.countDown()
                    driverReturns.await()
                }
                -1
            },
            wait = { timeout -> if (timeout < 0) signal.acquire() else signal.tryAcquire(timeout.toLong(), TimeUnit.MILLISECONDS); signal.drainPermits() },
            wake = { signal.release() },
        )
        guard = PlaneGuard(loop)
        loop.start()
        assertTrue(stalled.await(5, TimeUnit.SECONDS))

        val tornDown = AtomicBoolean()
        val started = System.nanoTime()
        assertFalse(guard.destroy({ tornDown.set(true) }, 200), "the loop is still in the stalled present")
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(tookMs < 2_000, "destroy took $tookMs ms")
        assertTrue(guard.destroyed)
        assertFalse(tornDown.get(), "nothing is freed under the stalled present")

        driverReturns.countDown()
        assertTrue(loop.shutdownAndJoin(5_000), "the loop ends once the driver returns")
        assertTrue(tornDown.get(), "and its teardown ran")
    }
}
