package dev.edde746.mpv.engine.jvm.video

import java.util.concurrent.locks.ReentrantLock

/**
 * A video plane's surface [lock] and its teardown. Every request that changes the plane surface's committed state holds
 * [lock] and checks [destroyed] under it. The plane's thread holds it across eglSwapBuffers, which a driver can stall
 * without bound, so [destroy] never takes it: it marks the plane destroyed and stops [loop] within a bound, and the
 * loop's last job takes [lock] itself once it runs, when no present can be inside it.
 *
 * A teardown step counts as done only on its own acknowledgement, given once it returned ([acknowledged], [destroy]):
 * never for a job the loop refused, one that threw, or a loop that ended some other way.
 */
internal class PlaneGuard(private val loop: PlaneLoop) {
    val lock = ReentrantLock()

    /** Set once [destroy] began. A holder of [lock] that saw it false finishes before the loop's last job runs. */
    @Volatile var destroyed = false
        private set

    /** [destroy]'s last job returned. */
    @Volatile private var cleanedUp = false

    /**
     * Runs [job] on the loop, then [done] with true once it returned; with false when it threw (then rethrown, for the
     * loop to log) or when the loop refused it (shutting down). [done] runs on the loop, or here when refused.
     */
    fun acknowledged(job: () -> Unit, done: (succeeded: Boolean) -> Unit) {
        val posted = loop.post {
            var succeeded = false
            try {
                job()
                succeeded = true
            } finally {
                done(succeeded)
            }
        }
        if (!posted) done(false)
    }

    /**
     * Marks the plane destroyed, queues [last] (the loop's teardown) and waits at most [timeoutMs] for the loop to end.
     * True only once [last] returned within that: false when the loop is still in a job (stuck in a driver call), when
     * [last] threw or never ran; then nothing the loop may have left may be freed.
     */
    fun destroy(last: () -> Unit, timeoutMs: Long): Boolean {
        destroyed = true
        acknowledged(last) { cleanedUp = it || cleanedUp }
        return loop.shutdownAndJoin(timeoutMs) && cleanedUp
    }
}
