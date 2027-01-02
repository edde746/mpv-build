package dev.edde746.mpv.engine.jvm.video

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineLogger
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PlaneLoopTest {
    private val signal = Semaphore(0)
    private val loops = mutableListOf<PlaneLoop>()

    private fun loop(turn: () -> Int = { -1 }) = PlaneLoop(
        "plane-test",
        // The failing job's error line is expected here.
        EngineLog(EngineLogger { _, _, _, _ -> }),
        turn = turn,
        wait = { timeout -> if (timeout < 0) signal.acquire() else signal.tryAcquire(timeout.toLong(), TimeUnit.MILLISECONDS); signal.drainPermits() },
        wake = { signal.release() },
    ).also { loops += it; it.start() }

    @AfterTest
    fun stop() {
        loops.forEach { it.shutdownAndJoin(1000) }
    }

    @Test
    fun aJobRunsOnTheLoopsOwnThread() {
        val loop = loop()
        val ran = CountDownLatch(1)
        var jobThread: Thread? = null
        var onLoop = false
        assertTrue(loop.post { jobThread = Thread.currentThread(); onLoop = loop.isLoopThread; ran.countDown() })
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), jobThread)
        assertTrue(onLoop)
    }

    @Test
    fun aJobThatFailsLeavesTheLoopRunningTheNext() {
        val loop = loop()
        val ran = CountDownLatch(1)
        loop.post { error("render failed") }
        loop.post { ran.countDown() }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun jobsRunInTheOrderTheyWerePosted() {
        val loop = loop()
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val done = CountDownLatch(3)
        for (i in 0 until 3) loop.post { order += i; done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(0, 1, 2), order)
    }

    @Test
    fun shutdownRunsWhatWasQueuedAndRefusesAnythingAfter() {
        val loop = loop()
        val gate = CountDownLatch(1)
        var secondRan = false
        loop.post { gate.await() }
        loop.post { secondRan = true }
        Thread { Thread.sleep(50); gate.countDown() }.start()
        assertTrue(loop.shutdownAndJoin(5000))
        assertTrue(secondRan)
        assertFalse(loop.post {})
    }

    /** The job and the stop both come after the loop found its queue empty, and before it looks whether to stop. */
    @Test
    fun shutdownRunsAJobQueuedAsTheLoopFoundNone() {
        val foundNone = CountDownLatch(1)
        val stopped = CountDownLatch(2)
        val jobs = object : ConcurrentLinkedQueue<() -> Unit>() {
            override fun poll(): (() -> Unit)? = super.poll() ?: null.also {
                foundNone.countDown()
                stopped.await(5, TimeUnit.SECONDS)
            }
        }
        // The post wakes the loop, then the shutdown does, once it is asked for.
        val loop = PlaneLoop("plane-test", EngineLog(EngineLogger { _, _, _, _ -> }), turn = { -1 }, wait = {}, wake = stopped::countDown, jobs = jobs)
        loop.start()
        assertTrue(foundNone.await(5, TimeUnit.SECONDS))
        var ran = false
        assertTrue(loop.post { ran = true })
        assertTrue(loop.shutdownAndJoin(5000))
        assertTrue(ran)
    }

    @Test
    fun aJobThatNeverReturnsIsAbandonedNotJoined() {
        val loop = loop()
        val stuck = CountDownLatch(1)
        val entered = CountDownLatch(1)
        loop.post { entered.countDown(); stuck.await() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        assertFalse(loop.shutdownAndJoin(200))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000)
        stuck.countDown()
    }

    @Test
    fun thePlanesTurnRunsBetweenJobsAndItsTimeoutBoundsTheWait() {
        val turns = CountDownLatch(3)
        loop(turn = { turns.countDown(); 10 })
        assertTrue(turns.await(5, TimeUnit.SECONDS))
    }
}
