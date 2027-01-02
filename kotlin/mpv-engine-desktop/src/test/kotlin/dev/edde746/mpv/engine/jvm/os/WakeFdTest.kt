package dev.edde746.mpv.engine.jvm.os

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class WakeFdTest {
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Test
    fun aSignalAfterTheCloseWritesNothing() {
        val wake = WakeFd(7, write = { calls += "write $it" }, release = { calls += "close $it" })
        wake.signal()
        wake.close()
        wake.signal()
        assertEquals(listOf("write 7", "close 7"), calls)
    }

    @Test(timeout = 10_000)
    fun theCloseWaitsForASignalThatIsWriting() {
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val wake = WakeFd(
            7,
            write = {
                writing.countDown()
                finish.await()
                calls += "written"
            },
            release = { calls += "closed" },
        )
        val signaller = thread { wake.signal() }
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        val closer = thread { wake.close() }
        // Either it waits for the signal or, wrongly, has closed already.
        while (closer.state == Thread.State.RUNNABLE) Thread.onSpinWait()
        finish.countDown()
        signaller.join()
        closer.join()
        assertEquals(listOf("written", "closed"), calls)
    }
}
