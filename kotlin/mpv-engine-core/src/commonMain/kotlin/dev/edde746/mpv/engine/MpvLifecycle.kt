package dev.edde746.mpv.engine

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * One engine's mpv as [EngineState], one rule for Android, desktop and Apple: each file's lifecycle (a load, then mpv's
 * `start-file`, `file-loaded`, `playback-restart` and `end-file`), what a new file starts over, and the properties every
 * engine observes ([DOUBLES], [FLAGS], [TEXTS]; [AUDIO_DEVICE_TEXTS] where the player picks the output) with the field
 * each one sets ([MpvState]'s rules). The engine keeps mpv's handle and its events, its surfaces and its audio route:
 * it hands each event, observed value and log line here, from one thread at a time (its mpv thread, or under its state
 * lock), with what only the platform knows ([hold], [outputRange], [audioRendering], [stats], [fail]), and publishes
 * [state] when [publishable] says so. Its lines go to [log], redacted.
 *
 * A new file (a load, and mpv's `start-file`) starts over what is the file's own: its position and length, what is
 * read ahead, its tracks and chapters, its end, its error, its first frame and the playback info's reading. What mpv's
 * outputs and decoder report (the video, the audio, the hardware decoder, whether the file seeks, passthrough, the
 * output's dynamic range) and the player's settings stay until mpv reports others: mpv sends an observed property only
 * when it differs from what it sent last, as of when the engine reads its events, so a spell without a value between
 * two files can go unseen, and a value the next file repeats doesn't come again.
 */
@OptIn(ExperimentalAtomicApi::class)
public class MpvLifecycle(private val log: EngineLog = EngineLog()) {
    /**
     * The engine's state as mpv's events and properties and the platform made it, up to the last. While a file plays,
     * its position and its cache come many times a second and mostly for nobody ([publishable]), so they are kept as
     * mpv sent them ([position], [unreadCache]) and only become a state here.
     */
    public val state: EngineState
        get() {
            readCache()
            return placed()
        }

    /** [state] but for [position] and [unreadCache]. */
    private var settled: EngineState = EngineState()

    /** `time-pos` as last reported. */
    private var position = 0.0

    /** The last `demuxer-cache-state`, while it waits to be read ([cacheWaits]). */
    private var unreadCache: String? = null

    /** The [position] at which `demuxer-cache-state` was last read, and how many came since. */
    private var cacheReadAt = 0.0
    private var cachesSince = 0

    /** mpv loaded the current file (`file-loaded`): commands on the file's tracks, `sub-add` among them, take. */
    public var isFileLoaded: Boolean = false
        private set

    /** The transfer of `video-params` (`pq`, `hlg`, `bt.1886`…) as last reported; null before the output is configured. */
    public var transfer: String? = null
        private set

    /** The current file's video tracks with their Dolby Vision configuration record, per file like its tracks. */
    public var videoTracks: List<MpvState.VideoTrack> = emptyList()
        private set

    /** The platform holds playback ([hold]). */
    public val held: Boolean get() = heldPaused != null

    private val loadIds = AtomicLong(0L)

    /** A load went out and its file hasn't ended. */
    private var open = false

    /** A load went out and mpv hasn't started its file: mpv's events until then are the replaced file's. */
    private var startFilePending = false

    /** The current file's first `playback-restart` came: [EngineState.loaded]. */
    private var frameShown = false
    private var pausedForCache = false
    private var seeking = false

    /** The seek under way only drops what the output holds ([seekInPlace]): no wait. */
    private var seekingInPlace = false

    /** mpv's `pause`, and while the platform holds playback ([hold]) the viewer's own pause. */
    private var mpvPaused = false
    private var heldPaused: Boolean? = null

    /**
     * What the current file's log said of a failure: FFmpeg's last HTTP status for the stream ([EngineState.httpErrorStatus]),
     * the one before it (back in place once an external file's open turns out to have logged the last), and mpv's last
     * error line, redacted.
     */
    private var httpStatus: Int? = null
    private var earlierHttpStatus: Int? = null
    private var errorLine: String? = null

    /** [httpStatus] was logged while the file opened. */
    private var statusOfOpen = false

    /** Each type's last timestamp read ([MpvState.readEnds]) in mpv's first report of it after [httpStatus] was logged. */
    private var readAtStatus: Map<String, Double> = emptyMap()

    /** The node properties [EngineState.tracks], [EngineState.video] and [EngineState.audio] come from, read once per change. */
    private var trackList: JsonArray? = null
    private var videoParams: JsonObject? = null
    private var audioParams: JsonObject? = null

    /** The current file's last `demuxer-cache-state`, which [EngineState.cacheEndSeconds] reads with the duration. */
    private var cacheState: JsonObject? = null

    /**
     * What the presented rate of [EngineState.video] comes from ([MpvState.presentedRateFactor]): `container-fps`,
     * `estimated-vf-fps`, `deinterlace-active` and `ivtc-active` as last reported, and the factor they make, which
     * changes the video only when it changes (the estimate moves at every frame).
     */
    private var containerFps: Double? = null
    private var estimatedFps: Double? = null
    private var deinterlaceActive = false
    private var ivtcActive = false
    private var rateFactor = 1.0

    /** The state the engine's listener got last ([publishable]). */
    private var published: EngineState? = null

    /**
     * The file the last load replaces, as it was then ([load]): what [keepOutgoing] makes current again. A load whose
     * file hasn't started keeps the one it replaced ([Outgoing.previous]), so a refusal that gives it back leaves it
     * refusable in turn; a file that starts ends the chain. Each snapshot keeps what mpv reported of its own load while
     * that load wasn't current ([Outgoing.reports]), wherever it sits in the chain.
     */
    private var outgoing: Outgoing? = null

    /** The current load's reloads as a live stream ([LoadRequest.live]); null for any other, and once it was stopped. */
    private var live: LiveReload? = null

    /** What the engine has yet to do about the live file's end ([takeLiveEnd]). */
    private var liveEnd: LiveEnd? = null

    /** A new load's id, from any thread: [PlayerEngine.load] returns it, [load] starts it. */
    public fun nextLoadId(): Long = loadIds.addAndFetch(1L)

    /**
     * The load [id] ([nextLoadId]) went out: a new file, and every state from now on is that load's. Until mpv starts
     * its file ([startFile]) the track lists mpv reports are the replaced file's, and the load's tracks stay empty.
     */
    public fun load(id: Long): Unit = load(id, live = false)

    /**
     * [load], of a [live] file ([LoadRequest.live]) or not. A live stream that ends after it played, whether mpv read
     * its end or failed on it, isn't the load's end: the state goes on buffering, and the engine loads the stream again
     * ([takeLiveEnd]). The file opens with [fileProperties].
     */
    public fun load(id: Long, live: Boolean) {
        outgoing = Outgoing(
            state, open, startFilePending, frameShown, isFileLoaded, httpStatus, earlierHttpStatus, errorLine, videoTracks, cacheState,
            estimatedFps, this.live, outgoing,
        )
        open = true
        startFilePending = true
        this.live = if (live) LiveReload() else null
        liveEnd = null
        newFile(state.copy(loadId = id))
    }

    /**
     * The current load's own values as mpv's properties, set with [MpvLoad.fileProperties] before each `loadfile`: mpv
     * pauses a file at its end (`keep-open-pause`), which would carry into a live stream loaded again there, so not one
     * the engine reloads ([load] with `live`), whose last end the engine pauses at ([LiveEnd.Pause]). An engine that
     * never loads a file as live needs none of them: `yes` is mpv's own.
     */
    public val fileProperties: Map<String, String>
        get() = mapOf("keep-open-pause" to if (live != null) "no" else "yes")

    /**
     * The app stops the file (mpv's `stop`), which the engine tells before it sends the command: a reload of its live
     * stream, due or under way, goes, and no later end of it is reloaded.
     */
    public fun stop() {
        if (live?.reloading == true) open = false
        live = null
        liveEnd = null
        set(state)
    }

    /**
     * What the engine does now that the current load's live file ended, once per end; null when nothing is due. The
     * engine asks after every event and property it hands in here.
     */
    public fun takeLiveEnd(): LiveEnd? = liveEnd.also { liveEnd = null }

    /**
     * The delay of [reload] passed ([LiveEnd.Reload.delayMs]). True when the reload is still due: the engine then sends
     * the load's file again under the same load id, as [LoadRequest] opened it. False once a stop, another load or a
     * seek back into what is still cached came first.
     */
    public fun reload(reload: LiveEnd.Reload): Boolean = live?.send(reload) == true

    /**
     * mpv refused the last load ([load]) before it replaced the file: a value of the file or its `loadfile`, which the
     * engine reported as the load's error ([fail]) first. mpv plays on the file it had, so that file is current again
     * as the load found it: its load id, position and length, read-ahead, tracks and chapters, its first frame and
     * end, and its track lists count again. What mpv reported of that load's files while the load was out then
     * applies, in the order it came: the last value of each of its file properties ([FILE_PROPERTIES]: position,
     * length, end, read-ahead, chapters, tracks, format, size, measured rate), so a seek or an end meanwhile shows, and its own
     * start-file, file-loaded, playback-restart and end-file ([startFileOf] and the others), so a file that started,
     * opened, showed its first frame or ended meanwhile has, with its end's error. Everything else of the file is as
     * the load found it: its seekability, the HTTP status and error lines its log gave, its stats. The player's
     * settings and what the outputs report stay as mpv last said.
     *
     * The file events applied here answered false when mpv reported them; each that answers true now is returned, in
     * mpv's order ([KeptEvents]), for the engine to do what it does on a true answer, once per event.
     */
    public fun keepOutgoing(): KeptEvents {
        val before = checkNotNull(outgoing) { "no load to take back" }
        outgoing = before.previous
        open = before.open
        startFilePending = before.startFilePending
        frameShown = before.frameShown
        isFileLoaded = before.isFileLoaded
        httpStatus = before.httpStatus
        earlierHttpStatus = before.earlierHttpStatus
        errorLine = before.errorLine
        statusOfOpen = false
        readAtStatus = emptyMap()
        videoTracks = before.videoTracks
        cacheState = before.cacheState
        estimatedFps = before.estimatedFps
        live = before.live
        liveEnd = live?.due
        val file = before.state
        set(
            state.copy(
                loadId = file.loadId,
                positionSeconds = file.positionSeconds,
                durationSeconds = file.durationSeconds,
                cacheEndSeconds = file.cacheEndSeconds,
                cacheStartSeconds = file.cacheStartSeconds,
                inputBytes = file.inputBytes,
                tracks = file.tracks,
                chapters = file.chapters,
                eof = file.eof,
                error = file.error,
                playbackRestarts = file.playbackRestarts,
                stats = file.stats,
                httpErrorStatus = file.httpErrorStatus,
                transportFault = file.transportFault,
                fileSizeBytes = file.fileSizeBytes,
                fileFormat = file.fileFormat,
            ).withMedia(),
        )
        // What mpv said of the load's files while it wasn't current, in order.
        val kept = ArrayList<KeptEvent>()
        for (event in before.reports) {
            when (event) {
                is Held.Property -> change(event.name, event.format, event.value)
                Held.Start -> {
                    startFile()
                    kept += KeptEvent.STARTED
                }
                Held.Loaded -> if (fileLoaded()) kept += KeptEvent.OPENED
                Held.Restart -> if (playbackRestart()) kept += KeptEvent.FIRST_FRAME
                is Held.End -> endFile(event.reason, event.error, event.message)
            }
        }
        return KeptEvents(state.loadId, kept)
    }

    /**
     * What [keepOutgoing] applied of the events mpv reported of the file current again while the load was out: [events]
     * holds one entry per event that answered true there, as [startFileOf], [fileLoadedOf] or [playbackRestartOf] would
     * have had the file been current, in mpv's order. A load whose playlist went on meanwhile has one per file: started,
     * opened, first frame, then the next file's. They answered false when mpv reported them, so the engine does now,
     * once per entry, what it does on a true answer: an app's file-opened ([KeptEvent.OPENED]) and first-frame
     * ([KeptEvent.FIRST_FRAME]) events.
     */
    public class KeptEvents internal constructor(
        /** The load current again ([EngineState.loadId]), which every one of [events] is of. */
        public val loadId: Long,
        /** The events, in mpv's order; empty when nothing of the file answered true. */
        public val events: List<KeptEvent>,
    )

    /** One of [KeptEvents.events]: what a held file event of the load current again answered true as. */
    public enum class KeptEvent {
        /** A file of the load started ([startFileOf]). */
        STARTED,

        /** A file of the load opened ([fileLoadedOf]): an app's file-opened event. */
        OPENED,

        /** A file of the load showed its first frame ([playbackRestartOf]): an app's first-frame event. */
        FIRST_FRAME,
    }

    /** mpv's `start-file`: the load's file starts, or a file its playlist names after a redirect. */
    public fun startFile() {
        open = true
        startFilePending = false
        outgoing = null
        live?.started()
        liveEnd = null
        newFile(state)
    }

    /**
     * mpv's `file-loaded`; true when it is the current load's file ([EngineState.loadId]). One while a load waits for
     * its file to start is the replaced file's.
     */
    public fun fileLoaded(): Boolean {
        isFileLoaded = true
        return !startFilePending
    }

    /**
     * mpv's `playback-restart`: a frame is up after the file's start or a seek; true for the file's first. One while a
     * load waits for its file to start is the replaced file's (a seek's), which says nothing of the new one.
     */
    public fun playbackRestart(): Boolean {
        if (startFilePending) return false
        frameShown = true
        live?.shown()
        // A seek in place mpv ran too fast to report `seeking` for ends here.
        if (!seeking) seekingInPlace = false
        if (statusOfOpen && playsPastErrors()) forgetStatus()
        set(state.copy(playbackRestarts = state.playbackRestarts + 1, httpErrorStatus = httpStatus))
        return state.playbackRestarts == 1
    }

    /**
     * mpv's `end-file` with its `reason` and `error` as client.h has them (`mpv_end_file_reason`, `mpv_error`), and
     * [message], mpv's text for [error]. An end while a load waits for its file to start is the replaced file's, and a
     * redirect goes on to the files it names (a playlist's entries), which mpv starts next: neither ends the load's
     * file. An error ends it as [EngineError]: the line the log named the failure with (else [message]), the HTTP
     * status FFmpeg logged and mpv's [error] as the kind ([MpvState.errorKind]); the file's end keeps it loaded. A stop
     * before `file-loaded` (a newer load, a stop, a release) is the app's own doing, not an error, but an open that
     * failed and was then abandoned ends just so: it logs a warning with the last error line. A live stream's end or
     * error is reloaded instead ([takeLiveEnd]) until its tries are spent.
     */
    public fun endFile(reason: Int, error: Int, message: String) {
        // Until a sent reload's own file starts, an end is the file's it replaces.
        if (startFilePending || reason == END_FILE_REASON_REDIRECT || live?.sent == true) return
        val abandoned = open && !isFileLoaded
        val ended = reason == END_FILE_REASON_EOF || reason == END_FILE_REASON_ERROR
        if (ended && reloads(if (reason == END_FILE_REASON_ERROR) "failed: ${errorLine ?: message}" else "ended")) {
            isFileLoaded = false
            set(state)
            return
        }
        live?.over()
        liveEnd = null
        open = false
        isFileLoaded = false
        when (reason) {
            END_FILE_REASON_ERROR -> {
                frameShown = false
                val failure = EngineError(errorLine ?: message, httpStatus, MpvState.errorKind(error))
                log.w(TAG) { "playback failed: $failure" }
                set(state.copy(error = failure))
            }
            END_FILE_REASON_EOF -> set(state.copy(eof = true))
            else -> {
                if (reason == END_FILE_REASON_STOP && abandoned) {
                    log.w(TAG) { "the load stopped before file-loaded" + errorLine?.let { "; last error: $it" }.orEmpty() }
                }
                set(state)
            }
        }
    }

    /*
     * mpv's file events of a file of `load`, the load its playlist entry belongs to ([MpvLoadEntries.loadOf]): they
     * count only while that load is current, so a replaced file's event the engine reads after the next load went out
     * neither starts, opens nor ends that load's file. One of the load that load replaces, while it waits for its
     * file, is held for a refusal ([keepOutgoing]), which makes that load current again.
     */

    /** mpv's `start-file` of a file of [load]: the file starts ([startFile]) only when [load] is the current load. */
    public fun startFileOf(load: Long?): Boolean {
        if (load != state.loadId) return hold(load, Held.Start)
        startFile()
        return true
    }

    /** mpv's `file-loaded` of a file of [load]: true when it is the current load's file ([fileLoaded]). */
    public fun fileLoadedOf(load: Long?): Boolean = if (load == state.loadId) fileLoaded() else hold(load, Held.Loaded)

    /** mpv's `playback-restart` of a file of [load]: true for the current load's file's first ([playbackRestart]). */
    public fun playbackRestartOf(load: Long?): Boolean =
        if (load == state.loadId) playbackRestart() else hold(load, Held.Restart)

    /** mpv's `end-file` of a file of [load]: ends the current load's file only ([endFile]). */
    public fun endFileOf(load: Long?, reason: Int, error: Int, message: String) {
        if (load == state.loadId) endFile(reason, error, message) else hold(load, Held.End(reason, error, message))
    }

    /** Holds [event] of a file of [load] with that load's snapshot in the chain ([Outgoing.reports]), if any; false. */
    private fun hold(load: Long?, event: Held): Boolean {
        if (load == null) return false
        var snapshot = outgoing
        while (snapshot != null && snapshot.state.loadId != load) snapshot = snapshot.previous
        snapshot?.reports?.add(event)
        return false
    }

    /**
     * One of mpv's log lines, as mpv wrote it (URLs and all); [error] for an error or fatal one, [warning] for one at
     * warning level or worse (the engines ask mpv for those), [prefix] mpv's module prefix ("ffmpeg", "af", "cplayer";
     * empty from an engine that doesn't pass it). FFmpeg's HTTP status in it ("HTTP error 404 Not Found") and the last
     * error line, redacted ([EngineLog.redact]), name the current file's failure: mpv logs them before the end-file they explain,
     * and hands its client queued events first, so a status that comes after the file's error goes to that error. The
     * status is the stream's
     * ([EngineState.httpErrorStatus]) unless mpv then fails to open an external file (a subtitle's `sub-add`: "Can not
     * open external file <url>."), whose open logged it; FFmpeg reaching the stream again ("Reconnected at 565588.",
     * mpv-build's FFmpeg patch 0084) takes it back, as that end isn't the stream failing any more. So does a file of
     * segments that plays past the error ([playsPastErrors]): its first frame takes back one from its opening (a
     * quality level that is gone), and any is taken back once more of the video and of the audio was read than when it was
     * logged (a segment that was skipped, or asked for ahead of time and again when it was reached). A dead link reads
     * nothing more of either, or of one, and logs its status again for each segment. A transport fault
     * ([OpenFailureLog.isTransportFault]) latches [EngineState.transportFault] for the file. Before the file's first
     * frame, a line mpv gives a stream up on ([OpenFailureLog.cause]) fails the file: mpv plays on with the other stream
     * and never ends it.
     */
    public fun logLine(text: String, error: Boolean, prefix: String = "", warning: Boolean = true) {
        MpvState.httpStatus(text)?.let { status ->
            readCache() // What was read before the failure is none of what [readOn] counts from it.
            earlierHttpStatus = httpStatus
            httpStatus = status
            statusOfOpen = !isFileLoaded
            readAtStatus = emptyMap()
            val failure = state.error
            set(state.copy(httpErrorStatus = status, error = if (failure != null && failure.httpStatus == null) failure.copy(httpStatus = status) else failure))
        }
        if (text.startsWith(EXTERNAL_FILE_FAILED)) {
            httpStatus = earlierHttpStatus
            earlierHttpStatus = null
            set(state.copy(httpErrorStatus = httpStatus))
        }
        if (state.error == null && text.contains(RECONNECTED)) {
            forgetStatus()
            set(state.copy(httpErrorStatus = null))
        }
        if (error && text.isNotBlank()) errorLine = log.redact(text)
        if (!state.transportFault && OpenFailureLog.isTransportFault(warning, prefix, text)) set(state.copy(transportFault = true))
        if (open && !startFilePending && !frameShown && state.error == null) {
            when (OpenFailureLog.cause(error, prefix, text)) {
                OpenFailureCause.AUDIO_OUTPUT -> openFailed(text, EngineErrorKind.AUDIO_OUTPUT)
                OpenFailureCause.STREAM_INIT -> openFailed(text, EngineErrorKind.DECODE)
                null -> {}
            }
        }
    }

    /** FFmpeg goes on after a request that failed, with another playlist or segment. */
    private fun playsPastErrors(): Boolean = state.error == null && state.fileFormat in SEGMENTED_FORMATS

    /**
     * mpv read up to [cache]: where all it has of the file's video and audio goes past where they stood after
     * [httpStatus] was logged, the stream went on ([logLine]).
     */
    private fun readOn(cache: JsonObject) {
        if (httpStatus == null || !playsPastErrors()) return
        val ends = MpvState.readEnds(cache)
        if (ends.isEmpty()) return
        if (ends.all { (type, end) -> end > (readAtStatus[type] ?: end) }) forgetStatus() else readAtStatus = ends + readAtStatus
    }

    private fun forgetStatus() {
        httpStatus = null
        earlierHttpStatus = null
    }

    private fun openFailed(line: String, kind: EngineErrorKind) {
        val failure = EngineError(log.redact(line.trim()), httpStatus, kind)
        log.w(TAG) { "the open failed on mpv's log: $failure" }
        fail(failure)
    }

    /** The file ended or failed ([how]): true when it is a live stream that is reloaded ([LiveReload.ended]). */
    private fun reloads(how: String): Boolean {
        val stream = live ?: return false
        if (stream.due != null) return true
        val reload = stream.ended(state.fileFormat, state.fileSizeBytes, frameShown) ?: return false
        liveEnd = reload
        log.w(TAG) { "the live stream $how; reload ${reload.attempt} of ${LiveReload.MAX_TRIES} in ${reload.delayMs} ms" }
        return true
    }

    /** mpv reports [name], one of [DOUBLES], as [value]; a value that isn't finite is none ([unavailable]). */
    public fun double(name: String, value: Double): Unit = change(name, Format.DOUBLE, value.takeIf { it.isFinite() })

    /** mpv reports [name], one of [FLAGS], as [value]. */
    public fun flag(name: String, value: Boolean): Unit = change(name, Format.FLAG, value)

    /** mpv reports [name], one of [TEXTS] or [AUDIO_DEVICE_TEXTS], as [value]: a node property as its JSON. */
    public fun text(name: String, value: String): Unit = change(name, Format.TEXT, value)

    /** mpv reports [name] unavailable (`MPV_FORMAT_NONE`): no file, or none of it yet. */
    public fun unavailable(name: String): Unit = change(name, requireNotNull(FORMATS[name]) { "mpv's $name isn't a property the lifecycle maps" }, null)

    /**
     * The platform holds playback (mpv paused while the display switches mode, Apple's start gate): the state reports
     * buffering ([MpvState.buffering]) and [viewerPaused], the pause the viewer asked for, as [EngineState.paused];
     * called again as the viewer pauses or plays meanwhile.
     */
    public fun hold(viewerPaused: Boolean) {
        heldPaused = viewerPaused
        set(state)
    }

    /**
     * The engine seeks to where it plays to drop what its output holds (a speed change on an audio output that keeps
     * seconds of audio at the old speed): the picture stays where it is, so mpv's `seeking` for it reports no
     * buffering ([MpvState.buffering]), until the seek ends. A wait for the cache meanwhile still does.
     */
    public fun seekInPlace() {
        seekingInPlace = true
        set(state)
    }

    /** The hold ended with mpv's `pause` set to [paused]: reported at once, and mpv's own report confirms it. */
    public fun endHold(paused: Boolean) {
        heldPaused = null
        mpvPaused = paused
        set(state)
    }

    /** What the display gets ([EngineState.outputDynamicRange]), as the platform's video output says. */
    public fun outputRange(range: DynamicRange?): Unit = set(state.copy(outputDynamicRange = range))

    /** How the system renders the audio ([EngineState.audioRendering]), as the platform says. */
    public fun audioRendering(rendering: AudioRendering?) {
        if (rendering != state.audioRendering) set(state.copy(audioRendering = rendering))
    }

    /**
     * A stats reading ([PlayerEngine.setStatsWanted]); null as they're no longer wanted.
     * One while a load waits for its file to start is of the replaced file, and goes.
     */
    public fun stats(reading: PlaybackStats?) {
        if (reading != null && startFilePending) return
        set(state.copy(stats = reading))
    }

    /**
     * The file fails for a reason of the engine's own: mpv didn't start, refused the loadfile, a vo or decoder failed.
     * Loading a live stream again mends none of these: its reloads end.
     */
    public fun fail(error: EngineError) {
        live = null
        liveEnd = null
        set(state.copy(error = error))
    }

    /**
     * [state] when it is due to go to the engine's listener, then the one published; null when it isn't. mpv reports
     * `time-pos` at every frame (24 a second for a film, twice that at 2x), and a player's controls and media session
     * need a few a second: a change of the position alone goes once it is [POSITION_STEP] seconds of video from the one
     * published, anything else at once.
     */
    public fun publishable(): EngineState? {
        val last = published
        if (last == null || !cacheWaits()) readCache()
        if (last != null && settled === last && abs(position - last.positionSeconds) < POSITION_STEP) return null
        val next = placed()
        if (next == last) return null
        if (last != null && abs(next.positionSeconds - last.positionSeconds) < POSITION_STEP &&
            next.copy(positionSeconds = last.positionSeconds) == last
        ) {
            return null
        }
        published = next
        return next
    }

    /** The engine's listener changed: [publishable] gives it the state as it is. */
    public fun republish() {
        published = null
    }

    /** [settled] at [position]. */
    private fun placed(): EngineState {
        if (settled.positionSeconds != position) settled = settled.copy(positionSeconds = position)
        return settled
    }

    /**
     * Whether `demuxer-cache-state` may wait: its node is some sixty values, mpv sends it four times a second, and while
     * the file plays nobody needs what it says at once. It is read each [CACHE_STEP] seconds of video then, or every
     * [CACHES_READ_FROM]th where the video stands still, and at once while the file opens, waits, seeks or is paused, once
     * it ended or failed or waits for its reload, or once a request failed ([readOn]).
     */
    private fun cacheWaits(): Boolean = cacheState != null && frameShown && !mpvPaused && heldPaused == null && !pausedForCache && !seeking &&
        open && !settled.eof && settled.error == null && live?.reloading != true && httpStatus == null && cachesSince < CACHES_READ_FROM && abs(position - cacheReadAt) < CACHE_STEP

    private fun readCache() {
        val cache = unreadCache ?: return
        unreadCache = null
        setCache(cache)
    }

    private fun setCache(value: String?) {
        cacheReadAt = position
        cachesSince = 0
        val s = placed()
        set(
            node<JsonObject>("demuxer-cache-state", value) { cache ->
                cacheState = cache
                cache?.let(::readOn)
                s.copy(
                    httpErrorStatus = httpStatus,
                    cacheStartSeconds = cache?.let { MpvState.cacheStart(it, s.positionSeconds) },
                    cacheEndSeconds = cache?.let { MpvState.cacheEnd(it, s.durationSeconds) },
                    inputBytes = cache?.let { MpvState.inputBytes(it) },
                )
            },
        )
    }

    private fun change(name: String, format: Format, value: Any?) {
        require(FORMATS[name] == format) { "mpv's $name isn't observed as $format" }
        // Until the load's file starts, mpv's file properties are the file mpv plays: the newest load in the chain
        // whose file started ([Outgoing.started]). They are held with that load's snapshot for a refusal, which makes
        // it current again; the load's own come after its start-file, which [load] waits for.
        if (startFilePending && name in FILE_PROPERTIES) {
            var snapshot = outgoing
            while (snapshot != null && !snapshot.started) snapshot = snapshot.previous
            val reports = snapshot?.reports ?: return
            // Within what came since the last held file event, only its last value counts.
            val since = reports.indexOfLast { it !is Held.Property } + 1
            for (i in reports.lastIndex downTo since) {
                if ((reports[i] as Held.Property).name == name) reports.removeAt(i)
            }
            reports += Held.Property(name, format, value)
            return
        }
        when (name) {
            "time-pos" -> {
                position = value as Double? ?: 0.0
                if (value != null && frameShown) live?.played(position)
                return
            }
            "demuxer-cache-state" -> {
                unreadCache = null
                if (value != null && cacheWaits()) {
                    unreadCache = value as String
                    cachesSince++
                } else {
                    setCache(value as String?)
                }
                return
            }
        }
        val s = state
        set(
            when (name) {
                "duration" -> (value as Double? ?: 0.0).let { duration ->
                    s.copy(durationSeconds = duration, cacheEndSeconds = cacheState?.let { MpvState.cacheEnd(it, duration) })
                }
                // The player's settings: mpv always has a value, and none would keep the last.
                "speed" -> (value as Double?)?.let { s.copy(speed = it) } ?: s
                "sub-delay" -> (value as Double?)?.let { s.copy(subtitleDelaySeconds = floatDecimal(it)) } ?: s
                "audio-delay" -> (value as Double?)?.let { s.copy(audioDelaySeconds = floatDecimal(it)) } ?: s
                "volume" -> (value as Double?)?.let { s.copy(volume = floatDecimal(it)) } ?: s
                "mute" -> (value as Boolean?)?.let { s.copy(muted = it) } ?: s
                "pause" -> s.also { mpvPaused = value as Boolean? ?: false }
                "paused-for-cache" -> s.also { pausedForCache = value as Boolean? ?: false }
                "seeking" -> s.also {
                    seeking = value as Boolean? ?: false
                    if (!seeking) seekingInPlace = false
                }
                "eof-reached" -> s.copy(eof = reachedEnd(value as Boolean? ?: false))
                "seekable" -> s.copy(seekable = value as Boolean? ?: false)
                "container-fps" -> s.also { containerFps = (value as Double?)?.takeIf { it > 0 } }.withMedia()
                "estimated-vf-fps" -> s.also { estimatedFps = value as Double? }.withRateFactor()
                "deinterlace-active" -> s.also { deinterlaceActive = value as Boolean? ?: false }.withRateFactor()
                "ivtc-active" -> s.also { ivtcActive = value as Boolean? ?: false }.withRateFactor()
                "hwdec-current" -> s.copy(hwdec = value as String?)
                "file-format" -> s.copy(fileFormat = value as String?)
                "file-size" -> s.copy(fileSizeBytes = (value as Double?)?.toLong()?.takeIf { it > 0 })
                "audio-out-params/format" -> s.copy(audioPassthrough = MpvState.audioPassthrough(value as String?))
                "audio-device" -> s.copy(audioDevice = value as String? ?: "auto")
                "track-list" -> node<JsonArray>(name, value) { list ->
                    trackList = list
                    videoTracks = list?.let { MpvState.videoTracks(it) }.orEmpty()
                    s.copy(tracks = list?.let { MpvState.tracks(it) }.orEmpty()).withMedia()
                }
                "video-params" -> node<JsonObject>(name, value) { params ->
                    videoParams = params
                    transfer = params?.let { MpvState.transfer(it) }
                    s.withMedia()
                }
                "audio-params" -> node<JsonObject>(name, value) { params ->
                    audioParams = params
                    s.withMedia()
                }
                "chapter-list" -> node<JsonArray>(name, value) { list -> s.copy(chapters = list?.let { MpvState.chapters(it) }.orEmpty()) }
                "audio-device-list" -> node<JsonArray>(name, value) { list ->
                    s.copy(audioDevices = list?.let { MpvState.audioDevices(it) }.orEmpty())
                }
                else -> error("mpv's $name has no mapping")
            },
        )
    }

    /**
     * mpv's `eof-reached` ([reached]) as [EngineState.eof]. A live stream that is reloaded for it hasn't ended, and one
     * that plays on from its cache (a seek back) needs no reload any more.
     */
    private fun reachedEnd(reached: Boolean): Boolean {
        val stream = live ?: return reached
        if (!reached) {
            // Of a file that ended by its end-file (a reload that didn't open) it is only the last value mpv had.
            if (isFileLoaded && stream.playsOn()) liveEnd = null
            return false
        }
        if (stream.sent || reloads("ended")) return false
        liveEnd = LiveEnd.Pause
        return true
    }

    /**
     * [read] of node property [name]'s JSON [text] (null while unavailable). Text that isn't the node mpv prints, which
     * would be a bug of ours (a property observed in another format), is logged and changes nothing.
     */
    private inline fun <reified T : JsonElement> node(name: String, text: Any?, read: (T?) -> EngineState): EngineState {
        if (text == null) return read(null)
        val node = MpvState.parse(text as String) as? T
        if (node == null) {
            log.e(TAG) { "mpv's $name isn't the node mpv prints; the last one stays" }
            return state
        }
        return read(node)
    }

    private fun EngineState.withMedia(): EngineState {
        rateFactor = MpvState.presentedRateFactor(containerFps ?: selectedTrackFps(), estimatedFps, deinterlaceActive, ivtcActive)
        return copy(
            video = videoParams?.let { MpvState.videoInfo(it, trackList, containerFps, rateFactor, estimatedFps) },
            audio = audioParams?.let { MpvState.audioInfo(it, trackList) },
        )
    }

    /**
     * The video again when the presented rate's factor changed, or the rate rests on mpv's measured one alone (no
     * container or track rate: [MpvState.standardRate]) and that names another; the same state otherwise.
     */
    private fun EngineState.withRateFactor(): EngineState {
        val sourceFps = containerFps ?: selectedTrackFps()
        val factor = MpvState.presentedRateFactor(sourceFps, estimatedFps, deinterlaceActive, ivtcActive)
        val measuredOnly = sourceFps == null && video != null && video.fps != MpvState.standardRate(estimatedFps)
        return if (factor == rateFactor && !measuredOnly) this else withMedia()
    }

    private fun selectedTrackFps(): Double? = videoTracks.firstOrNull { it.selected }?.fps

    private fun newFile(from: EngineState) {
        frameShown = false
        isFileLoaded = false
        httpStatus = null
        earlierHttpStatus = null
        errorLine = null
        statusOfOpen = false
        readAtStatus = emptyMap()
        videoTracks = emptyList()
        cacheState = null
        unreadCache = null
        // The last file's cadence says nothing of this one's, and the next frames report it anew.
        estimatedFps = null
        seekingInPlace = false
        set(
            from.copy(
                positionSeconds = 0.0,
                durationSeconds = 0.0,
                cacheEndSeconds = null,
                cacheStartSeconds = null,
                inputBytes = null,
                tracks = emptyList(),
                chapters = emptyList(),
                eof = false,
                error = null,
                playbackRestarts = 0,
                stats = null,
                httpErrorStatus = null,
                transportFault = false,
                fileSizeBytes = null,
                fileFormat = null,
            ),
        )
    }

    /** [next] with what the lifecycle and the platform's hold decide: the pause reported, [EngineState.loaded], [EngineState.buffering]. */
    private fun set(next: EngineState) {
        val reloading = live?.reloading == true
        val paused = heldPaused ?: mpvPaused
        val loaded = frameShown || reloading
        val buffering = MpvState.buffering(
            open = open,
            failed = next.error != null,
            eof = next.eof,
            firstFrameShown = frameShown && !reloading,
            held = heldPaused != null,
            pausedForCache = pausedForCache,
            seeking = seeking && !seekingInPlace,
        )
        val same = next.paused == paused && next.loaded == loaded && next.buffering == buffering
        settled = if (same) next else next.copy(paused = paused, loaded = loaded, buffering = buffering)
        position = settled.positionSeconds
    }

    private enum class Format { DOUBLE, FLAG, TEXT }

    /** A file as a load found it, with what the lifecycle knew of it ([keepOutgoing]). */
    private class Outgoing(
        val state: EngineState,
        val open: Boolean,
        val startFilePending: Boolean,
        val frameShown: Boolean,
        val isFileLoaded: Boolean,
        val httpStatus: Int?,
        val earlierHttpStatus: Int?,
        val errorLine: String?,
        val videoTracks: List<MpvState.VideoTrack>,
        val cacheState: JsonObject?,
        val estimatedFps: Double?,
        val live: LiveReload?,
        /** What this file's load replaced, while that load's file hasn't started ([outgoing]). */
        val previous: Outgoing?,
    ) {
        /**
         * What mpv reported of this load's files while it wasn't current, in the order it came: its start-file,
         * file-loaded, playback-restart and end-file, and its file properties while it was the file mpv played (the
         * last value of each between two of its file events).
         */
        val reports = ArrayList<Held>()

        /** mpv started a file of this load: before it was replaced, or since ([reports]). */
        val started: Boolean get() = !startFilePending || Held.Start in reports
    }

    public companion object {
        /**
         * The properties every engine observes as doubles (`MPV_FORMAT_DOUBLE`), each read by [double]; the frame rates
         * make the presented one ([MpvState.presentedRateFactor]).
         */
        public val DOUBLES: List<String> = listOf(
            "time-pos", "duration", "speed", "sub-delay", "audio-delay", "volume", "file-size", "container-fps", "estimated-vf-fps",
        )

        /**
         * The properties every engine observes as flags (`MPV_FORMAT_FLAG`), each read by [flag]; `ivtc-active` is
         * mpv-build's (inverse telecine), unavailable in an mpv without it.
         */
        public val FLAGS: List<String> = listOf(
            "pause", "paused-for-cache", "seeking", "eof-reached", "mute", "seekable", "deinterlace-active", "ivtc-active",
        )

        /**
         * The properties every engine observes as text (`MPV_FORMAT_STRING`), each read by [text]: the node properties
         * among them as mpv's JSON of the node ([MpvState]).
         */
        public val TEXTS: List<String> = listOf(
            "track-list", "video-params", "audio-params", "chapter-list", "demuxer-cache-state", "hwdec-current",
            // The format the audio output was opened with: a bitstream one while passthrough is in effect.
            "audio-out-params/format",
            // The stream's shape, which tells an early end of a sized file from a stream cut short.
            "file-format",
        )

        /**
         * The outputs mpv can play to and the one it plays to ([EngineState.audioDevices], [EngineState.audioDevice]), as
         * text: observed by the engines whose player picks the output (the desktop, macOS).
         */
        public val AUDIO_DEVICE_TEXTS: List<String> = listOf("audio-device-list", "audio-device")

        /** How far the position moves, in seconds of video, before a change of it alone goes out ([publishable]). */
        public const val POSITION_STEP: Double = 0.25

        /** How far the position moves, in seconds of video, between two reads of the cache while the file plays ([cacheWaits]). */
        private const val CACHE_STEP = 1.0

        /** How many reports of the cache one is read of while the position stands: a second's. */
        private const val CACHES_READ_FROM = 4

        private const val TAG = "MpvLifecycle"

        // client.h's mpv_end_file_reason values.
        private const val END_FILE_REASON_EOF = 0
        private const val END_FILE_REASON_STOP = 2
        private const val END_FILE_REASON_ERROR = 4
        private const val END_FILE_REASON_REDIRECT = 5

        /** How mpv's log line starts when an external file (a subtitle's `sub-add`) failed to open. */
        private const val EXTERNAL_FILE_FAILED = "Can not open external file"

        /** What FFmpeg's HTTP client logs once a lost stream answers again, followed by the offset. */
        private const val RECONNECTED = "Reconnected at "

        private val FORMATS: Map<String, Format> = DOUBLES.associateWith { Format.DOUBLE } + FLAGS.associateWith { Format.FLAG } +
            (TEXTS + AUDIO_DEVICE_TEXTS).associateWith { Format.TEXT }

        /** What mpv reported of a load's files while it wasn't current ([Outgoing.reports]). */
        private sealed interface Held {
            class Property(val name: String, val format: Format, val value: Any?) : Held
            object Start : Held
            object Loaded : Held
            object Restart : Held
            class End(val reason: Int, val error: Int, val message: String) : Held
        }

        /**
         * The properties of the file mpv plays, which a new file starts afresh ([newFile]): while a load waits for its
         * file to start, mpv's are the replaced file's, and change the load's state in nothing (a refusal applies them
         * to that file, current again). The player's settings (speed, volume, the delays, pause, the audio output) and
         * what the decoders and outputs report carry over.
         */
        private val FILE_PROPERTIES: Set<String> = setOf(
            "time-pos", "duration", "eof-reached", "demuxer-cache-state", "chapter-list", "track-list", "file-format", "file-size",
            "estimated-vf-fps",
        )

        /** lavf's demuxers of streams in segments, by `file-format`. */
        private val SEGMENTED_FORMATS = setOf("hls", "dash")

        /**
         * The decimal mpv's float option stands for: it keeps `sub-delay`, `audio-delay` and `volume` as floats, so -0.1
         * comes back as -0.10000000149011612. The fewest significant digits that are the same float, so a value that was
         * set comes back equal.
         */
        private fun floatDecimal(value: Double): Double {
            val float = value.toFloat()
            if (float == 0f) return 0.0
            val magnitude = floor(log10(abs(value))).toInt()
            for (digits in 1..9) {
                val exponent = digits - 1 - magnitude
                val rounded = if (exponent >= 0) round(value * 10.0.pow(exponent)) / 10.0.pow(exponent) else round(value / 10.0.pow(-exponent)) * 10.0.pow(-exponent)
                if (rounded.toFloat() == float) return rounded
            }
            return value
        }
    }
}
