package dev.edde746.mpv.engine.jvm.video

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * A video plane's surface [lock] and its teardown. Every request that changes the plane surface's committed state holds
 * [lock] and checks [destroyed] under it. The plane's thread holds it across eglSwapBuffers, which a driver can stall
 * without bound, so [destroy] never takes it: it marks the plane destroyed and stops [loop] within a bound, and the
 * loop's last job takes [lock] itself once it runs, when no present can be inside it. Nor does the UI thread wait on it
 * longer than a few milliseconds ([applyOrQueue]): a change it can't apply then waits for the loop.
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
     * A change of the surface's state from the UI thread: [apply] runs under [lock] at once when the lock is free within
     * [UI_LOCK_WAIT_MS]; otherwise (the plane's thread holding it, in a driver call that may stall) [value] waits in
     * [slot], replacing an older one, for the loop to apply ([applyQueued]) before its next frame. Either way the latest
     * value wins. Nothing once the plane is destroyed.
     */
    fun <T : Any> applyOrQueue(slot: AtomicReference<T?>, value: T, apply: (T) -> Unit) {
        if (destroyed) return
        if (lock.tryLock(UI_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            try {
                // A queued older value goes: this one is newer.
                slot.set(null)
                if (!destroyed) apply(value)
            } finally {
                lock.unlock()
            }
        } else {
            slot.set(value)
            loop.post {}
        }
    }

    /** On the plane's thread, under [lock]: applies what [applyOrQueue] left in [slot], if anything. */
    fun <T : Any> applyQueued(slot: AtomicReference<T?>, apply: (T) -> Unit) {
        check(lock.isHeldByCurrentThread) { "queued surface changes apply under the surface lock" }
        slot.getAndSet(null)?.let(apply)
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

    private companion object {
        /** How long the UI thread waits for the surface lock before it leaves its change to the loop. */
        const val UI_LOCK_WAIT_MS = 4L
    }
}