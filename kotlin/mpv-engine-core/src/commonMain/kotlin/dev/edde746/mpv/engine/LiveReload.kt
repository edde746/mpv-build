package dev.edde746.mpv.engine

/** What an engine does about the end of a live file, once per end ([MpvLifecycle.takeLiveEnd]). */
public sealed interface LiveEnd {
    /**
     * The stream is loaded again: the engine waits [delayMs], asks [MpvLifecycle.reload] whether the reload is still
     * due, and then sends the load's file again under the same load id. Until its first frame the state buffers.
     */
    public class Reload internal constructor(
        /** Which try this is since the stream last played, from 1. */
        public val attempt: Int,
        public val delayMs: Long,
    ) : LiveEnd

    /**
     * The stream ended for good ([EngineState.eof]), and the engine pauses mpv (`pause=yes`). mpv pauses any other file
     * at its end itself; a live one it doesn't ([MpvLifecycle.fileProperties]), as a reload would then
     * open paused.
     */
    public data object Pause : LiveEnd
}

/**
 * When a load's live stream that ended is loaded again ([MpvLifecycle]). A live URL over plain HTTP, RTMP and the like
 * has no length and no place to go on from, so mpv takes every dropped connection for the file's end; loaded again it
 * plays on from what the server sends then.
 *
 * Reloaded: a stream that played, has no length and isn't HLS, whose playlist says itself when it ends and which lavf
 * keeps reading. Not an open that never showed a frame, which the app answers (another link, a transcode).
 *
 * Tries are [MIN_DELAY_MS] apart at first and [MAX_DELAY_MS] at most. A reload that played [PROGRESS_SECONDS] starts the
 * count again; after [MAX_TRIES] that didn't, the stream's last end or error stands.
 */
internal class LiveReload {
    private enum class Phase {
        /** The stream plays, or ended for good. */
        PLAYS,

        /** It ended, and [due]'s delay runs. */
        WAITS,

        /** The reload went to mpv, which hasn't started its file. */
        SENT,

        /** The reload's file started and has shown no frame. */
        OPENS,
    }

    private var phase = Phase.PLAYS

    /** Reloads since the stream last played [PROGRESS_SECONDS]. */
    private var tries = 0

    /** Where the file playing was first seen to play, in its seconds. */
    private var playedFrom: Double? = null

    /** The reload whose delay runs. */
    var due: LiveEnd.Reload? = null
        private set

    /** From the stream's end to its reload's first frame. */
    val reloading: Boolean get() = phase != Phase.PLAYS

    /** mpv has the reload and may still report the file it replaces. */
    val sent: Boolean get() = phase == Phase.SENT

    /**
     * The stream ended, or failed: the reload now due, or null when that end stands. [format] and [sizeBytes] are the
     * file's (`file-format`, `file-size`), [shown] whether it showed a frame.
     */
    fun ended(format: String?, sizeBytes: Long?, shown: Boolean): LiveEnd.Reload? {
        val stream = phase == Phase.OPENS || (shown && format != null)
        if (!stream || format == HLS || sizeBytes != null || tries == MAX_TRIES) {
            over()
            return null
        }
        tries++
        phase = Phase.WAITS
        return LiveEnd.Reload(tries, (tries * MIN_DELAY_MS).coerceAtMost(MAX_DELAY_MS)).also { due = it }
    }

    /** [reload]'s delay passed: true when it is still the one due, and goes to mpv now. */
    fun send(reload: LiveEnd.Reload): Boolean {
        if (reload !== due) return false
        due = null
        phase = Phase.SENT
        return true
    }

    /** mpv started a file: the reload's, or the next one of the stream's own playlist, which needs no reload. */
    fun started() {
        playedFrom = null
        if (phase == Phase.SENT) phase = Phase.OPENS else playsOn()
    }

    /** The file showed its first frame. */
    fun shown() {
        if (phase == Phase.OPENS) phase = Phase.PLAYS
    }

    /** The shown file plays at [position]. */
    fun played(position: Double) {
        if (phase != Phase.PLAYS || tries == 0) return
        val from = playedFrom ?: position.also { playedFrom = it }
        if (position - from >= PROGRESS_SECONDS) tries = 0
    }

    /** What ended plays on by itself: the reload due, if one is, goes, and wasn't a try. */
    fun playsOn(): Boolean {
        if (phase != Phase.WAITS) return false
        tries--
        over()
        return true
    }

    /** The stream ended for good. */
    fun over() {
        due = null
        phase = Phase.PLAYS
    }

    companion object {
        const val MAX_TRIES = 6
        const val MIN_DELAY_MS = 1_000L
        const val MAX_DELAY_MS = 5_000L
        const val PROGRESS_SECONDS = 1.0

        /** `file-format` of lavf's hls demuxer. */
        private const val HLS = "hls"
    }
}
