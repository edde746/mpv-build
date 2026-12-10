package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle

/**
 * Which load each of mpv's playlist entries (`playlist_entry_id`) belongs to, so that an event mpv delivers late never
 * counts for a newer load: mpv's listener thread and the engine's executor differ, and a replaced file's start-file,
 * file-loaded or hook can reach the engine after the next load went out.
 *
 * A load's `loadfile` creates one entry and returns its id ([issued]). The entries its file's playlist adds (a redirect
 * to a playlist's files) are created after it and before the next load's: mpv numbers entries in creation order, so an
 * entry belongs to the newest load whose own entry is not above it ([loadOf]).
 *
 * While a `loadfile` runs, its entry is unknown and mpv may already deliver that entry's events: an entry above every
 * known one is then either the new load's or a playlist file of the one before. Such an event waits, without blocking
 * mpv's delivery thread, until the `loadfile` returns, and everything delivered after it waits behind it ([deliver],
 * [deliverInOrder]): the engine sees mpv's callbacks in mpv's order, each with the load its entry belongs to. A refused
 * `loadfile` creates no entry, so what waited goes to the load it belongs to under the entries known. Thread-safe;
 * the deliveries never run at the same time. [failed] reports a delivery that threw: the next ones still run.
 */
internal class LoadEntries(private val failed: (Exception) -> Unit) {
    private class Delivery(val entry: Long?, val attributed: Boolean, val action: (Long?) -> Unit)

    private val lock = Any()

    /** Load ids and the entries their `loadfile` created, oldest first; the last [KEPT]. Under [lock]. */
    private val loads = ArrayDeque<Pair<Long, Long>>()

    /** `loadfile`s under way. Under [lock]. */
    private var issuing = 0

    /** Deliveries waiting for an entry, and those behind them, in mpv's order. Under [lock]. */
    private val waiting = ArrayDeque<Delivery>()

    /** A thread is running the [waiting] deliveries. Under [lock]. */
    private var draining = false

    /** A `loadfile` goes to mpv now; [issued] must follow, whatever it does. */
    fun issuing() {
        synchronized(lock) { issuing++ }
    }

    /**
     * Load [loadId]'s `loadfile` returned [entry]; null when mpv refused it (no entry). Runs the deliveries that waited
     * for it, on the calling thread.
     */
    fun issued(loadId: Long, entry: Long?) {
        synchronized(lock) {
            issuing--
            if (entry != null) {
                loads.addLast(loadId to entry)
                if (loads.size > KEPT) loads.removeFirst()
            }
            if (draining || waiting.isEmpty()) return
            draining = true
        }
        drain()
    }

    /** Runs [action] with the load [entry] belongs to ([loadOf]): now, or once that is known and in mpv's order. */
    fun deliver(entry: Long?, action: (load: Long?) -> Unit) = enqueue(Delivery(entry, attributed = true, action))

    /** Runs [action] now, or after the deliveries waiting before it. */
    fun deliverInOrder(action: () -> Unit) = enqueue(Delivery(null, attributed = false) { action() })

    /**
     * The load [entry] belongs to under the entries known now; null for no entry, or one from before every load this
     * remembers. Exact for an entry a delivery got (one that was known), and for every entry once no `loadfile` runs.
     */
    fun loadOf(entry: Long?): Long? = synchronized(lock) { ownerOf(entry) }

    private fun enqueue(delivery: Delivery) {
        val load = synchronized(lock) {
            if (draining || waiting.isNotEmpty() || !known(delivery)) {
                waiting.addLast(delivery)
                return
            }
            ownerOf(delivery.entry)
        }
        run(delivery, load)
    }

    /** Runs the [waiting] deliveries whose entries are known, in order; the caller set [draining]. */
    private fun drain() {
        while (true) {
            val (delivery, load) = synchronized(lock) {
                val next = waiting.firstOrNull()?.takeIf { known(it) }
                if (next == null) {
                    draining = false
                    return
                }
                waiting.removeFirst()
                next to ownerOf(next.entry)
            }
            run(delivery, load)
        }
    }

    private fun run(delivery: Delivery, load: Long?) {
        try {
            delivery.action(load)
        } catch (e: Exception) {
            failed(e)
        }
    }

    /** Whether [delivery]'s load is known: no entry, no `loadfile` under way, or an entry not above the newest known. */
    private fun known(delivery: Delivery): Boolean {
        val entry = delivery.entry
        if (!delivery.attributed || entry == null || issuing == 0) return true
        val newest = loads.lastOrNull()?.second ?: return false
        return entry <= newest
    }

    private fun ownerOf(entry: Long?): Long? {
        if (entry == null) return null
        return loads.lastOrNull { it.second <= entry }?.first
    }

    private companion object {
        /** How many loads back an entry is still told apart: far more than mpv ever has events queued for. */
        const val KEPT = 16
    }
}

/** mpv's `start-file` of a file of [load] ([LoadEntries.loadOf]): the file starts only when [load] is the current load. */
internal fun MpvLifecycle.startFileOf(load: Long?): Boolean {
    if (load != state.loadId) return false
    startFile()
    return true
}

/** mpv's `file-loaded` of a file of [load]: true when it is the current load's file ([MpvLifecycle.fileLoaded]). */
internal fun MpvLifecycle.fileLoadedOf(load: Long?): Boolean = load == state.loadId && fileLoaded()

/** mpv's `playback-restart` of a file of [load]: true for the current load's file's first ([MpvLifecycle.playbackRestart]). */
internal fun MpvLifecycle.playbackRestartOf(load: Long?): Boolean = load == state.loadId && playbackRestart()

/** mpv's `end-file` of a file of [load]: ends the current load's file only ([MpvLifecycle.endFile]). */
internal fun MpvLifecycle.endFileOf(load: Long?, reason: Int, error: Int, message: String) {
    if (load == state.loadId) endFile(reason, error, message)
}