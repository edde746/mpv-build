package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.MpvLifecycle

/**
 * Which load each of mpv's playlist entries (`playlist_entry_id`) belongs to, so that an event mpv delivers late never
 * counts for a newer load: mpv's listener thread and the engine's executor differ, and a replaced file's start-file,
 * file-loaded or hook can reach the engine after the next load went out.
 *
 * A load's `loadfile` creates one entry and returns its id ([issued]). The entries its file's playlist adds (a redirect
 * to a playlist's files) are created after it and before the next load's: mpv numbers entries in creation order, so an
 * entry belongs to the newest load whose own entry is not above it ([loadOf]). While a `loadfile` runs, its entry is
 * unknown and mpv may already deliver that entry's start-file, so [loadOf] waits until it returns (at most [waitMillis]).
 * Thread-safe.
 */
internal class LoadEntries(private val waitMillis: Long = WAIT_MILLIS) {
    private val lock = Object()

    /** Load ids and the entries their `loadfile` created, oldest first; the last [KEPT]. Under [lock]. */
    private val loads = ArrayDeque<Pair<Long, Long>>()

    /** `loadfile`s under way. Under [lock]. */
    private var issuing = 0

    /** A `loadfile` goes to mpv now; [issued] must follow, whatever it does. */
    fun issuing() {
        synchronized(lock) { issuing++ }
    }

    /** Load [loadId]'s `loadfile` returned [entry]; null when mpv refused it (no entry). */
    fun issued(loadId: Long, entry: Long?) {
        synchronized(lock) {
            issuing--
            if (entry != null) {
                loads.addLast(loadId to entry)
                if (loads.size > KEPT) loads.removeFirst()
            }
            lock.notifyAll()
        }
    }

    /** The load [entry] belongs to; null for no entry, or one from before every load this remembers. */
    fun loadOf(entry: Long?): Long? = synchronized(lock) {
        if (entry == null) return null
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        while (issuing > 0) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            lock.wait(left)
        }
        loads.lastOrNull { it.second <= entry }?.first
    }

    private companion object {
        /** How many loads back an entry is still told apart: far more than mpv ever has events queued for. */
        const val KEPT = 16

        /** A `loadfile` returns as soon as mpv's core ran it; this only bounds a core that hangs. */
        const val WAIT_MILLIS = 5_000L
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