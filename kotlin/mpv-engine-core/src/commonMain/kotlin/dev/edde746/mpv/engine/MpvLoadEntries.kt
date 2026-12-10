package dev.edde746.mpv.engine

/**
 * Which load each of mpv's playlist entries (`playlist_entry_id`) belongs to, so that an event of a replaced file the
 * engine reads after the next load went out never counts for that load ([MpvLifecycle.startFileOf] and the others).
 *
 * A load's `loadfile` creates one entry and returns its id ([issued]). The entries its file's playlist adds (a redirect
 * to a playlist's files) are created after it and before the next load's: mpv numbers entries in creation order, so an
 * entry belongs to the newest load whose own entry is not above it ([loadOf]).
 *
 * Exact once every `loadfile` sent returned: an engine that reads mpv's events on the thread that sends its
 * `loadfile`s always is; one that reads them on another holds an entry above [newest] until its `loadfile` returns.
 * Not thread-safe.
 */
public class MpvLoadEntries {
    /** Load ids and the entries their `loadfile` created, oldest first; the last [KEPT]. */
    private val loads = ArrayDeque<Pair<Long, Long>>()

    /** The entry the newest load's `loadfile` created; null before any. */
    public val newest: Long? get() = loads.lastOrNull()?.second

    /** Load [loadId]'s `loadfile` created [entry]. A refused `loadfile` creates none, and changes nothing here. */
    public fun issued(loadId: Long, entry: Long) {
        loads.addLast(loadId to entry)
        if (loads.size > KEPT) loads.removeFirst()
    }

    /** The load [entry] belongs to; null for no entry, or one from before every load this remembers. */
    public fun loadOf(entry: Long?): Long? {
        if (entry == null) return null
        return loads.lastOrNull { it.second <= entry }?.first
    }

    private companion object {
        /** How many loads back an entry is still told apart: far more than mpv ever has events queued for. */
        const val KEPT = 16
    }
}
