package dev.edde746.mpv.engine.android

/**
 * The `sub-add` commands of the current load. mpv takes one only while a file is open, and opens the subtitle with the
 * demuxer that file asked for by name, so one that comes earlier waits until the load's own file is open and its demuxer
 * let go of ([opened]). [send] hands mpv a command. Confined to the engine's executor.
 */
internal class LoadSubtitles(private val send: (List<String>) -> Unit) {
    private var open = false
    private val waiting = ArrayList<List<String>>()

    fun add(command: List<String>) {
        if (open) send(command) else waiting += command
    }

    /** A load replaces the current one: returns the subtitles that waited for its file, for [refused] to give back. */
    fun replaced(): List<List<String>> {
        open = false
        return waiting.toList().also { waiting.clear() }
    }

    /** The current load's file goes to mpv again: later subtitles wait for it. */
    fun reopening() {
        open = false
    }

    /** mpv refused the load: the one it replaced is current again, with the subtitles that [replaced] returned. */
    fun refused(outgoing: List<List<String>>) {
        open = false
        waiting.clear()
        waiting += outgoing
    }

    /** The current load's file is open and its demuxer let go of. */
    fun opened() {
        open = true
        val due = waiting.toList()
        waiting.clear()
        due.forEach(send)
    }
}
