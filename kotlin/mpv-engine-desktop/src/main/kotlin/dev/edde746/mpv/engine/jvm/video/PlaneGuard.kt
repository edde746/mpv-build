package dev.edde746.mpv.engine.jvm.video

import java.util.concurrent.locks.ReentrantLock

/**
 * A video plane's surface [lock] and its teardown. Every request that changes the plane surface's committed state holds
 * [lock] and checks [destroyed] under it. The plane's thread holds it across eglSwapBuffers, which a driver can stall
 * without bound, so [destroy] never takes it: it marks the plane destroyed and stops [loop] within a bound, and the
 * loop's last job takes [lock] itself once it runs, when no present can be inside it.
 */
internal class PlaneGuard(private val loop: PlaneLoop) {
    val lock = ReentrantLock()

    /** Set once [destroy] began. A holder of [lock] that saw it false finishes before the loop's last job runs. */
    @Volatile var destroyed = false
        private set

    /**
     * Marks the plane destroyed, queues [last] (the loop's teardown) and waits at most [timeoutMs] for the loop to end.
     * False when it didn't (stuck in a driver call): then nothing the loop may still touch may be freed.
     */
    fun destroy(last: () -> Unit, timeoutMs: Long): Boolean {
        destroyed = true
        loop.post(last)
        return loop.shutdownAndJoin(timeoutMs)
    }
}
