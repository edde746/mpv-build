package dev.edde746.mpv.engine.android

import dev.edde746.mpv.engine.VideoInfo
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds one file's video decoder at mpv's `on_preloaded` hook (the demuxer has opened the file, no decoder exists yet)
 * while the display switches mode for it ([MpvPlayerEngine.holdDecoder]): Kodi's order, and the one Amazon and Android
 * document (finish the switch, then start playback). A decoder made before an HDMI mode switch can stay bound to the old
 * mode: a Fire TV Stick 4K's Dolby Vision decoder ran through a 59.94 → 23.976 Hz switch and the TV, still in Dolby
 * Vision mode, showed the picture green and purple.
 *
 * The output arms a hold with its own token before the load ([arm]); the load made next owns it ([onLoad]) and gives it
 * to mpv with its loadfile ([onLoadfile]). Only then may its file's `on_preloaded` take it ([take]), answer the arm with
 * the file's declared video and wait until that token is [release]d. An arm never outlives its load: a newer arm or a
 * newer load supersedes it, its load failing before mpv opened the file cancels it ([onLoadRefused]), its file ending
 * before the hook cancels it, a release before the hook cancels it, and [close] answers everything. Each arm is
 * answered exactly once. Any thread.
 */
internal class DecoderHoldGate {
    class Hold(val token: Long, private val onVideo: (VideoInfo?) -> Unit) {
        private val answered = AtomicBoolean(false)

        /** Completes once the output released the hold (or the engine closed). */
        val released = CompletableDeferred<Unit>()

        /** The load this arm belongs to; null until one is made. Under the gate's lock. */
        var loadId: Long? = null

        /** Its load's loadfile went to mpv: the next file mpv starts is this arm's. Under the gate's lock. */
        var opening = false

        /** mpv started a file after this arm's loadfile: the arm belongs to that file. Under the gate's lock. */
        var fileStarted = false

        /** Delivers the held file's declared video, or null when nothing is held. */
        fun answer(video: VideoInfo?) {
            if (answered.compareAndSet(false, true)) onVideo(video)
        }
    }

    private val lock = Any()
    private var armed: Hold? = null
    private var active: Hold? = null
    private var closed = false

    /** Arms a hold for the next load's file; one still armed is answered with nothing. */
    fun arm(token: Long, onVideo: (VideoInfo?) -> Unit) {
        val hold = Hold(token, onVideo)
        val unanswered = synchronized(lock) { if (closed) hold else armed.also { armed = hold } }
        unanswered?.answer(null)
    }

    /**
     * The engine took load [id]: an arm no load owns yet is now that load's; one an earlier load owns is answered with
     * nothing, as this load replaces that load's file.
     */
    fun onLoad(id: Long) {
        val superseded = synchronized(lock) {
            val hold = armed ?: return
            when (hold.loadId) {
                null -> {
                    hold.loadId = id
                    null
                }
                id -> null
                else -> hold.also { armed = null }
            }
        }
        superseded?.answer(null)
    }

    /** Load [id]'s loadfile goes to mpv now: its arm waits for the file mpv starts next. */
    fun onLoadfile(id: Long) {
        synchronized(lock) { armed?.takeIf { it.loadId == id }?.opening = true }
    }

    /** Load [id] failed before mpv took its file (a document that didn't open, an option or loadfile mpv refused). */
    fun onLoadRefused(id: Long) {
        val refused = synchronized(lock) { armed?.takeIf { it.loadId == id }?.also { armed = null } }
        refused?.answer(null)
    }

    /** mpv started a file: an arm whose loadfile went before it now belongs to it. */
    fun onFileStarted() {
        synchronized(lock) { armed?.takeIf { it.opening }?.fileStarted = true }
    }

    /**
     * mpv ended a file. An arm whose own file ended before its hook (a failed open) will never be taken; the previous
     * file ending as the armed open replaces it is not that file.
     */
    fun onFileEnded() {
        val cancelled = synchronized(lock) { armed?.takeIf { it.fileStarted }?.also { armed = null } }
        cancelled?.answer(null)
    }

    /** The armed hold whose loadfile went to mpv, now holding the hook; null when there is none. */
    fun take(): Hold? = synchronized(lock) {
        armed?.takeIf { it.opening }?.also {
            armed = null
            active = it
        }
    }

    /** The hook is going on: [hold] no longer holds it. */
    fun finish(hold: Hold) {
        synchronized(lock) { if (active === hold) active = null }
    }

    /** The output's release of [token]: lets its held decoder open, or cancels its arm. Other tokens' holds stay. */
    fun release(token: Long) {
        val (cancelled, held) = synchronized(lock) {
            val cancelled = armed?.takeIf { it.token == token }?.also { armed = null }
            cancelled to active?.takeIf { it.token == token }
        }
        cancelled?.answer(null)
        held?.released?.complete(Unit)
    }

    /** The engine is going away: answers the armed hold and lets the held decoder go. */
    fun close() {
        val (cancelled, held) = synchronized(lock) {
            closed = true
            (armed to active).also {
                armed = null
                active = null
            }
        }
        cancelled?.answer(null)
        held?.released?.complete(Unit)
    }
}
