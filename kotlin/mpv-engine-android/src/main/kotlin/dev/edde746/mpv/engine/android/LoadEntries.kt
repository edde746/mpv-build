package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLoadEntries
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Which load each of mpv's playlist entries belongs to ([MpvLoadEntries]), for mpv's callbacks: mpv's listener thread
 * and the engine's executor differ, and a replaced file's start-file, file-loaded or hook can reach the engine after
 * the next load went out.
 *
 * Every callback runs on [lane], one at a time and in mpv's order ([deliver], [deliverInOrder]), whether it waited or
 * not: an app's callbacks never run at once, and never on the engine's executor, so one may wait on the executor.
 * While a `loadfile` runs, its entry is unknown and mpv may already deliver that entry's events: an entry
 * above every known one is then either the new load's or a playlist file of the one before. Such a callback waits,
 * without blocking mpv's delivery thread or the executor, until [issued], and everything after it waits behind it. A
 * refused `loadfile` creates no entry, so what waited goes to the load it belongs to under the entries known.
 * Thread-safe. [failed] reports a callback that threw: the next ones still run.
 */
internal class LoadEntries(private val lane: Executor, private val failed: (Exception) -> Unit) {
    private class Delivery(val entry: Long?, val attributed: Boolean, val action: (Long?) -> Unit)

    private val lock = Any()

    /** Load ids and the entries their `loadfile` created. Under [lock]. */
    private val loads = MpvLoadEntries()

    /** `loadfile`s under way. Under [lock]. */
    private var issuing = 0

    /** Callbacks not run yet, in mpv's order. Under [lock]. */
    private val waiting = ArrayDeque<Delivery>()

    /** [drain] as [lane] takes it: a callback comes at every frame. */
    private val drain = Runnable { drain() }

    /** A [drain] is queued on [lane] or running there. Under [lock]. */
    private var draining = false

    /**
     * Sends load [loadId]'s `loadfile` ([command], which returns the entry it created) and runs [settle] with its
     * outcome: the entry, or the exception mpv refused it with. The engine takes the outcome there (the load's own
     * state and its `onLoadfile`, or the playing file current again), and only then does what waited for the entry go
     * on ([issued]): exactly once, however [command] or [settle] end, with no entry when [command] threw.
     */
    fun <T> issue(loadId: Long, command: () -> Long?, settle: (Result<Long?>) -> T): T {
        issuing()
        var entry: Long? = null
        try {
            val outcome = try {
                Result.success(command())
            } catch (e: Exception) {
                Result.failure(e)
            }
            entry = outcome.getOrNull()
            return settle(outcome)
        } finally {
            issued(loadId, entry)
        }
    }

    /** A `loadfile` goes to mpv now; [issued] must follow, whatever it does ([issue] pairs them). */
    fun issuing() {
        synchronized(lock) { issuing++ }
    }

    /**
     * Load [loadId]'s `loadfile` returned [entry]; null when mpv refused it (no entry). Call it once the engine took
     * the outcome (the load's own state set, or the playing file current again): what waited for it goes on, on [lane].
     */
    fun issued(loadId: Long, entry: Long?) {
        val due = synchronized(lock) {
            issuing--
            if (entry != null) loads.issued(loadId, entry)
            drainDue()
        }
        if (due) lane.execute(drain)
    }

    /** Runs [action] on [lane] with the load [entry] belongs to ([loadOf]), once that is known, in mpv's order. */
    fun deliver(entry: Long?, action: (load: Long?) -> Unit) = enqueue(Delivery(entry, attributed = true, action))

    /** Runs [action] on [lane] after the callbacks before it. */
    fun deliverInOrder(action: () -> Unit) = enqueue(Delivery(null, attributed = false) { action() })

    /**
     * The load [entry] belongs to under the entries known now; null for no entry, or one from before every load this
     * remembers. Exact for an entry a delivery got (one that was known), and for every entry once no `loadfile` runs.
     */
    fun loadOf(entry: Long?): Long? = synchronized(lock) { loads.loadOf(entry) }

    private fun enqueue(delivery: Delivery) {
        val due = synchronized(lock) {
            waiting.addLast(delivery)
            drainDue()
        }
        if (due) lane.execute(drain)
    }

    /** Whether a [drain] is due: none queued or running, and the first callback can run; marks it queued. Under [lock]. */
    private fun drainDue(): Boolean {
        if (draining || waiting.firstOrNull()?.let { known(it) } != true) return false
        draining = true
        return true
    }

    /**
     * Runs the callbacks whose loads are known, in order, on [lane]. An [Error] a callback throws ends this drain and
     * goes on up (the lane's thread is replaced); the callbacks after it still run, in a new drain.
     */
    private fun drain() {
        var finished = false
        try {
            while (true) {
                val (delivery, load) = synchronized(lock) {
                    val next = waiting.firstOrNull()?.takeIf { known(it) }
                    if (next == null) {
                        draining = false
                        finished = true
                        return
                    }
                    waiting.removeFirst()
                    next to loads.loadOf(next.entry)
                }
                try {
                    delivery.action(load)
                } catch (e: Exception) {
                    failed(e)
                }
            }
        } finally {
            if (!finished) {
                val due = synchronized(lock) {
                    draining = false
                    drainDue()
                }
                if (due) lane.execute(drain)
            }
        }
    }

    /** Whether [delivery]'s load is known: no entry, no `loadfile` under way, or an entry not above the newest known. */
    private fun known(delivery: Delivery): Boolean {
        val entry = delivery.entry
        if (!delivery.attributed || entry == null || issuing == 0) return true
        val newest = loads.newest ?: return false
        return entry <= newest
    }
}

/**
 * One engine's delivery lane ([LoadEntries]): one daemon thread at a time, named [name], running callbacks in the order
 * they are queued. The thread ends after 10 s with nothing queued, and a new one of the same name takes over.
 */
internal fun deliveryLane(name: String): Executor =
    ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, name).apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }
