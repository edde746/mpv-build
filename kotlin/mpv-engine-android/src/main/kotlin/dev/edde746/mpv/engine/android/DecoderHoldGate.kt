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
 * The output arms a hold with its own token before the load ([arm]), and the load made next owns it ([onLoad]). mpv's
 * file events and hooks reach the gate with the load their playlist entry belongs to ([LoadEntries]): only a hook of a
 * file of that load takes the hold ([take]), answers the arm with the file's declared video and waits until that token
 * is [release]d. An arm never outlives its load: a newer arm or a newer load supersedes it, its load failing before
 * mpv took the file cancels it ([onLoadRefused]), its load's file ending before the hook cancels it ([onFileEnded]), a
 * release before the hook cancels it, and [close] answers everything. Each arm is answered exactly once. Any thread.
 */
internal class DecoderHoldGate {
    class Hold(val token: Long, private val onVideo: (VideoInfo?) -> Unit) {
        private val answered = AtomicBoolean(false)

        /** Completes once the output released the hold (or the engine closed). */
        val released = CompletableDeferred<Unit>()

        /** The load this arm belongs to; null until one is made. Under the gate's lock. */
        var loadId: Long? = null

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

    /** Load [id] failed before mpv took its file (a document that didn't open, an option or loadfile mpv refused). */
    fun onLoadRefused(id: Long) {
        val refused = synchronized(lock) { armed?.takeIf { it.loadId == id }?.also { armed = null } }
        refused?.answer(null)
    }

    /**
     * mpv ended a file of load [loadId] (null: of no load the engine knows). The arm of that load will never be taken:
     * its file failed before the hook, or a stop ended it. A [redirect] goes on to the files the playlist names, which
     * are the same load's.
     */
    fun onFileEnded(loadId: Long?, redirect: Boolean) {
        if (loadId == null || redirect) return
        val cancelled = synchronized(lock) { armed?.takeIf { it.loadId == loadId }?.also { armed = null } }
        cancelled?.answer(null)
    }

    /** The hold armed for load [loadId], now holding a file's hook; null when there is none (or no load). */
    fun take(loadId: Long?): Hold? = synchronized(lock) {
        if (loadId == null) return null
        armed?.takeIf { it.loadId == loadId }?.also {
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
