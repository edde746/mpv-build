package dev.edde746.mpv.engine.android

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ContentValues
import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.edde746.mpv.MediaCodecQuery
import dev.edde746.mpv.engine.ANDROID_LOUDNESS_NORMALIZATION_FILTER
import dev.edde746.mpv.engine.AudioChannels
import dev.edde746.mpv.engine.AudioState
import dev.edde746.mpv.engine.DeinterlaceMode
import dev.edde746.mpv.engine.Downmix
import dev.edde746.mpv.engine.EngineError
import dev.edde746.mpv.engine.EngineErrorKind
import dev.edde746.mpv.engine.EngineState
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MpvLoad
import dev.edde746.mpv.engine.MpvUserConfig
import dev.edde746.mpv.engine.PlaybackOptions
import dev.edde746.mpv.engine.PlayerEngineListener
import dev.edde746.mpv.engine.ServerStream
import dev.edde746.mpv.engine.SubtitleStyle
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoInfo
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The engine against real libmpv on a device (an instrumented test): the PlayerEngine v2
 * controls must come back from mpv as state, clamped to their ranges, a file the server refuses must fail with its
 * HTTP status (on each of two engines open at once too), a load on an mpv that didn't start must fail with the reason,
 * one with a file option mpv refuses must fail with it and keep the file playing, a Surface destroyed after the release
 * must be let go of without waiting for mpv's termination, loudness normalization must filter every channel of a 5.1
 * track with passthrough out of its way, a speed other than 1 must decode a track that passthrough sends undecoded,
 * and the channel limit must shape decoded audio only. A load must start the next file without the last one's tracks
 * or length, a display hold must not report a failed file as buffering, and a load's values must hold on the files mpv
 * opens from its playlist. MPEG-2 must decode in hardware where the device has a decoder for it, heavy AV1 must keep up
 * in hardware and stay in hardware across Surface hand-offs, and a live stream with late segments must play without
 * stalling, one whose server closes the connection must play on, and a video its container turns must play on the GL
 * output. TLS verifies against the app's roots, the subtitles get the bundled fonts, a `content://` document plays,
 * the demuxer cache follows the device's memory, and the options and the user's mpv.conf reach mpv, whose malformed
 * lines leave the file playing.
 * Plays the sample without a host view (on the placeholder surface, or on a test Surface) and without audio
 * output. The `mediaUrl` instrumentation argument overrides the sample URL; the server also serves the `/matrix/`
 * files and the live stream below. The default URL is the device's own port 8765: forward it to the server on the
 * computer first (`adb reverse tcp:8765 tcp:8765`, docs/kotlin.md).
 */
class MpvPlayerEngineDeviceTest {
    private lateinit var engine: MpvPlayerEngine
    private lateinit var url: String
    private val latest = AtomicReference(EngineState())
    private val firstError = AtomicReference<EngineError?>()
    private val lock = Object()

    /** What the engine's terminate event runs, set by a test. */
    private val onTerminate = AtomicReference<(() -> Unit)?>()

    /** Where the engine's reports also go, set by a test. */
    private val reports = AtomicReference<MutableList<EngineState>?>()

    /** The load ids the engine's file-opened events named, its first-frame events, and the audio states it applied. */
    private val opened = CopyOnWriteArrayList<Long>()
    private val playing = AtomicInteger()
    private val audioStates = CopyOnWriteArrayList<AudioState>()

    @Before
    fun start() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        url = InstrumentationRegistry.getArguments().getString("mediaUrl") ?: "http://127.0.0.1:8765/sample.mkv"
        engine = MpvPlayerEngine(
            instrumentation.targetContext,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                events = object : MpvEngineEvents {
                    override fun onTerminate() {
                        onTerminate.get()?.invoke()
                    }

                    override fun onFileOpened(loadId: Long) {
                        opened += loadId
                    }

                    override fun onPlaying() {
                        playing.incrementAndGet()
                    }

                    override fun onAudioState(state: AudioState) {
                        audioStates += state
                    }
                }
            },
        )
        engine.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                state.error?.let { firstError.compareAndSet(null, it) }
                reports.get()?.add(state)
                latest.set(state)
                synchronized(lock) { lock.notifyAll() }
            }
        })
        engine.load(LoadRequest(url = url, options = OPTIONS))
        await("the file to load") { it.loaded && it.positionSeconds > 0.5 }
    }

    @After
    fun stop() {
        onTerminate.set(null)
        engine.release()
    }

    /**
     * A plain consumer's engine verifies TLS against the roots the app trusts (mpv-build's OpenSSL reads no Android
     * store), and draws text subtitles in the fonts the AAR bundles (libass has no system font provider here).
     */
    @Test
    fun theDefaultsVerifyTlsAgainstTheAppsRootsAndBundleTheSubtitleFonts() {
        val read = engine.properties(listOf("tls-verify", "tls-ca-file", "sub-fonts-dir", "sub-font", "sub-fallback-font"), timeoutMs = 10_000)
        assertEquals("yes", read["tls-verify"], "mpv's options: $read")
        val roots = File(assertNotNull(read["tls-ca-file"], "mpv's options: $read"))
        assertTrue(roots.readText().contains("-----BEGIN CERTIFICATE-----"), "the roots file $roots")
        val fonts = File(assertNotNull(read["sub-fonts-dir"], "mpv's options: $read"))
        val files = fonts.listFiles().orEmpty().filter { it.isFile && it.length() > 0 }.map { it.name }
        assertTrue("go-noto-current-regular.ttf" in files && "go-noto-kurrent-hangul.ttf" in files, "the fonts directory holds $files")
        assertEquals(AndroidSubtitleFonts.BUNDLED_FAMILY, read["sub-font"])
        assertEquals(AndroidSubtitleFonts.BUNDLED_FAMILY, read["sub-fallback-font"])
    }

    /** The fonts directory and font a mpv.conf sets stay when the app's style picks another font. */
    @Test
    fun theFontsTheUsersMpvConfSetsOutlastTheStylesFont() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fonts = File(context.cacheDir, "conf fonts").apply { mkdirs() }.path
        val configured = MpvPlayerEngine(
            context,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                userConfig = MpvUserConfig.of("sub-fonts-dir=\"$fonts\"\nsub-font=\"Conf Sans\"")
            },
        )
        try {
            configured.setSubtitleStyle(SubtitleStyle.DEFAULT.copy(font = "Roboto"))
            val read = configured.properties(listOf("sub-fonts-dir", "sub-font"), timeoutMs = 10_000)
            assertEquals(fonts, read["sub-fonts-dir"], "$read")
            assertEquals("Conf Sans", read["sub-font"], "$read")
        } finally {
            configured.release()
        }
    }

    /** The events name the file mpv opened by its load, and report the audio state the engine applied. */
    @Test
    fun theEventsTellTheFileOpenedAndTheAudioStateApplied() {
        val id = engine.load(LoadRequest(url = url, options = OPTIONS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (id !in opened && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(2, opened.size, "a file opened per load: $opened")
        assertEquals(id, opened.last(), "opened: $opened")
        engine.setAudioNormalization(true)
        engine.setSpeed(1.5)
        // The executor is serial: once this read returns, both changes have run.
        engine.properties(emptyList(), timeoutMs = 10_000)
        assertEquals(AudioState(normalization = true, rate = 1.5), audioStates.last(), "the states reported: $audioStates")
    }

    /**
     * A load's `onLoadfile` comes before its `onFileOpened`, which runs on the engine's delivery lane (never its
     * executor), so it may read properties there: the read returns the file's values instead of waiting on itself.
     */
    @Test
    fun onFileOpenedFollowsOnLoadfileOnTheLaneAndMayReadProperties() {
        val told = CopyOnWriteArrayList<String>()
        val reads = CopyOnWriteArrayList<Map<String, String?>>()
        lateinit var own: MpvPlayerEngine
        own = MpvPlayerEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                events = object : MpvEngineEvents {
                    override fun onLoadfile() {
                        told += "loadfile on ${Thread.currentThread().name}"
                    }

                    override fun onFileOpened(loadId: Long) {
                        told += "opened on ${Thread.currentThread().name}"
                        reads += own.properties(listOf("file-format", "duration"), timeoutMs = 5_000)
                    }
                }
            },
        )
        try {
            own.load(LoadRequest(url = url, options = OPTIONS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (reads.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(2, told.size, "the events told: $told")
            assertTrue(told[0].startsWith("loadfile on mpv-engine-") && !told[0].contains("events"), "first: $told")
            assertTrue(told[1].startsWith("opened on mpv-engine-events-"), "then: $told")
            val read = reads.single()
            assertNotNull(read["file-format"], "the read in onFileOpened: $read")
            assertTrue((read["duration"]?.toDoubleOrNull() ?: 0.0) > 0.0, "the read in onFileOpened: $read")
        } finally {
            own.release()
        }
    }

    @Test
    fun controlsComeBackAsStateWithinTheirRanges() {
        engine.setSpeed(1.5)
        engine.setSubtitleDelay(0.25)
        engine.setAudioDelay(-0.1)
        engine.setVolume(200.0)
        engine.setMuted(true)
        val s = await("the controls to apply") { it.speed == 1.5 && it.muted && it.volume == 130.0 }
        assertEquals(0.25, s.subtitleDelaySeconds, 1e-9)
        assertEquals(-0.1, s.audioDelaySeconds, 1e-9)

        engine.setSpeed(0.0)
        engine.setVolume(-5.0)
        engine.setMuted(false)
        await("the lower bounds") { it.speed == 0.01 && it.volume == 0.0 && !it.muted }
    }

    @Test
    fun mediaInfoDescribesTheSample() {
        val s = await("video and audio info") { it.video != null && it.audio != null && it.hwdec != null }
        val video = assertNotNull(s.video)
        assertEquals(1920 to 1080, video.width to video.height)
        assertEquals("hevc", video.codec)
        val audio = assertNotNull(s.audio)
        assertEquals("aac", audio.codec)
        assertEquals(2, audio.channels)
        assertEquals(48_000, audio.sampleRate)
        val subtitle = s.tracks.single { it.kind == TrackKind.SUBTITLE }
        assertEquals("ass", subtitle.codec)
        assertEquals(2, s.tracks.single { it.kind == TrackKind.AUDIO }.channels)
    }

    /**
     * A file the server answers 404 for fails with that status from the first error the engine publishes: mpv's log
     * line naming it ("HTTP error 404 Not Found") reaches the engine before the end-file it explains. The app decides
     * on the first error whether a link expired, and words the failure by the status.
     */
    @Test
    fun aFileTheServerRefusesFailsWithItsStatusAtOnce() {
        engine.load(LoadRequest(url = "$url.missing", options = OPTIONS))
        val error = awaitError(firstError)
        assertEquals(404, error.httpStatus, "the first error: $error")
        assertTrue(error.message.isNotBlank(), "the first error: $error")
    }

    /**
     * A load starts the next file over from its first report: without the last file's tracks, position or length,
     * which mpv reports for the next file as it opens it.
     */
    @Test
    fun aLoadStartsTheNextFileWithoutTheLastOnesTracksOrLength() {
        await("the sample's tracks and length") { it.tracks.isNotEmpty() && it.durationSeconds > 0 }
        val after = CopyOnWriteArrayList<EngineState>()
        reports.set(after)
        engine.load(LoadRequest(url = "$url.missing", options = OPTIONS))
        awaitError(firstError)
        val first = after.first { !it.loaded }
        assertEquals(emptyList(), first.tracks, "the load's first report: $first")
        assertEquals(0.0 to 0.0, first.positionSeconds to first.durationSeconds, "the load's first report: $first")
    }

    /**
     * The output's hold while the display switches mode reports buffering only for a file that plays: never over a
     * failure, which the player shows (and a watch-together room must not wait for).
     */
    @Test
    fun aDisplayHoldOverAFailedFileIsNoBuffering() {
        engine.load(LoadRequest(url = "$url.missing", options = OPTIONS))
        awaitError(firstError)
        engine.holdForDisplay(true)
        // The executor is serial: once this read returns, the hold has run.
        engine.properties(emptyList(), timeoutMs = 10_000)
        val s = engine.currentState
        assertNotNull(s.error, "the failure stays: $s")
        assertFalse(s.buffering, "held over a failure: $s")
    }

    /**
     * A subtitle added in the same breath as a load whose demuxer is named waits for that load's file and opens beside
     * it, as one added later does: mpv opens both with the named demuxer for as long as it is set.
     */
    @Test
    fun aSubtitleAddedWithALoadOfANamedDemuxerOpensBesideIt() {
        val subtitle = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "beside.srt")
        subtitle.writeText("1\n00:00:00,000 --> 00:00:02,000\nHello\n")
        try {
            val id = engine.load(LoadRequest(url = url.substringBeforeLast('/') + "/matrix/h264-sdr.m3u8", options = OPTIONS, demuxerFormat = "hls"))
            engine.addSubtitle(subtitle.path, "with the load", "en")
            fun EngineState.has(title: String) = loadId == id && tracks.any { it.kind == TrackKind.SUBTITLE && it.title == title }
            await("the subtitle added with the load") { it.has("with the load") }
            engine.addSubtitle(subtitle.path, "later", "en")
            await("the subtitle added later") { it.has("later") }
        } finally {
            subtitle.delete()
        }
    }

    /**
     * A load's values hold on the files mpv opens from its playlist, as an HLS open that fails falls back to the
     * playlist's entries: here a playlist naming the sample, which starts where the load asked. mpv drops a file's
     * per-file options on those files, which would start at the beginning.
     */
    @Test
    fun aFileAPlaylistOpensStartsWhereTheLoadAsked() {
        val playlist = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "start.m3u")
        playlist.writeText("#EXTM3U\n$url\n")
        try {
            val after = CopyOnWriteArrayList<EngineState>()
            reports.set(after)
            engine.load(LoadRequest(url = playlist.absolutePath, options = OPTIONS, startSeconds = 20.0))
            // The load's own reports start at its first, which no longer has the sample loaded.
            fun playing() = after.dropWhile { it.loaded }.firstOrNull { it.loaded && it.positionSeconds > 0 }
            await("the playlist's file to play") { playing() != null }
            val first = assertNotNull(playing())
            assertTrue(first.positionSeconds >= 19.0, "the playlist's file's first position: $first")
        } finally {
            playlist.delete()
        }
    }

    /**
     * Two engines open at once (the next player starting while the last one's mpv still terminates, which can take
     * seconds) each fail with their own file's status. FFmpeg has one log callback per process: libmpv sends each line
     * to the mpv whose thread logged it (mpv-build's patch 0209). Before, every line went to the first mpv alive, and
     * once it was gone to none, so the engine started beside it never got a status.
     */
    @Test
    fun twoEnginesOpenAtOnceEachFailWithTheirOwnStatus() {
        val beside = MpvPlayerEngine(InstrumentationRegistry.getInstrumentation().targetContext, AndroidEngineOptions { extraOptions = mapOf("ao" to "null") })
        val besideError = AtomicReference<EngineError?>()
        beside.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                state.error?.let { besideError.compareAndSet(null, it) }
                synchronized(lock) { lock.notifyAll() }
            }
        })
        try {
            val options = OPTIONS
            beside.load(LoadRequest(url = "$url.missing", options = options))
            val second = awaitError(besideError)
            engine.load(LoadRequest(url = "$url.missing", options = options))
            val first = awaitError(firstError)
            assertEquals(404 to 404, first.httpStatus to second.httpStatus, "the errors: $first (first engine), $second (second engine)")
        } finally {
            beside.release()
        }
    }

    /**
     * An engine made with passthrough has the route's formats in `audio-spdif` before its first load: mpv opens the
     * file's audio with them, instead of reopening it for a list that came after the open.
     */
    @Test
    fun passthroughFromTheStartListsTheRoutesFormatsBeforeTheFirstLoad() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fresh = MpvPlayerEngine(context, AndroidEngineOptions { extraOptions = mapOf("ao" to "null"); audioPassthrough = true })
        try {
            // The executor is serial: this read runs after the engine's start and before any load.
            val read = fresh.properties(listOf("audio-spdif"), timeoutMs = 10_000)
            assertEquals(supportedPassthroughCodecs(context).joinToString(","), read["audio-spdif"], "mpv's audio-spdif: $read")
        } finally {
            fresh.release()
        }
    }

    /**
     * An mpv that doesn't start (here an option it refuses; on a device, EGL or mpv's own start failing) fails every
     * load with that reason: the player shows the error instead of buffering for good.
     */
    @Test
    fun aLoadOnAnMpvThatDidNotStartFailsWithTheReason() {
        val broken = MpvPlayerEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AndroidEngineOptions { extraOptions = mapOf("ao" to "null", "no-such-option" to "yes") },
        )
        try {
            broken.load(LoadRequest(url = url, options = OPTIONS))
            // The executor is serial: once this read returns, the load has run.
            broken.properties(emptyList(), timeoutMs = 10_000)
            val s = broken.currentState
            val error = assertNotNull(s.error, "the state after the load: $s")
            assertTrue(error.message.startsWith("mpv initialization failed"), "the error: $error")
            assertTrue(!s.buffering, "the state after the load: $s")
        } finally {
            broken.release()
        }
    }

    /**
     * A decoder hold armed for a load that fails before mpv opens its file (an mpv that didn't start, a document that
     * doesn't open, a file option mpv refuses) is answered with nothing at once, and the next load's hold is its own.
     */
    @Test
    fun aDecoderHoldIsAnsweredWhenItsLoadFailsBeforeMpvOpensTheFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val broken = MpvPlayerEngine(context, AndroidEngineOptions { extraOptions = mapOf("ao" to "null", "no-such-option" to "yes") })
        try {
            assertNull(heldVideo(broken, LoadRequest(url = url, options = OPTIONS)), "an mpv that didn't start")
        } finally {
            broken.release()
        }
        val missing = "content://${context.packageName}.missing/${Int.MAX_VALUE}"
        assertNull(heldVideo(engine, LoadRequest(url = missing, options = OPTIONS)), "a document that doesn't open")
        assertNull(heldVideo(engine, LoadRequest(url = url, options = OPTIONS.copy(demuxerMaxBytes = -1))), "a file option mpv refuses")

        val hold = engine.holdDecoder()
        engine.load(LoadRequest(url = url, options = OPTIONS))
        val video = try {
            runBlocking { withTimeout(20_000) { hold.video() } }
        } finally {
            hold.release()
        }
        assertEquals(1920 to 1080, video?.width to video?.height, "the next load's own hold")
    }

    /**
     * An Automatic cache whose size mpv refuses (a negative one, where the device's memory sets no budget of its own)
     * fails only its own load: the next load's budget isn't narrowed to it, so that file plays.
     */
    @Test
    fun aRefusedCacheSizeFailsOnlyItsOwnLoad() {
        engine.load(LoadRequest(url = url, options = OPTIONS.copy(demuxerMaxBytes = -1)))
        // The executor is serial: once this read returns, the load has run.
        engine.properties(emptyList(), timeoutMs = 10_000)
        val id = engine.load(LoadRequest(url = url, options = OPTIONS))
        // The refused load's error stays until this load's first report; a refused load would keep the old file's id.
        await("the next load to play", failOnError = false) { it.loadId == id && it.loaded && it.positionSeconds > 0.5 }
    }

    /**
     * A file option mpv refuses (here a negative demuxer cache, as a broken cache setting would give) refuses that
     * load: it fails with mpv's reason at once, then the file playing is current again, with its id, frame and tracks.
     */
    @Test
    fun aFileOptionMpvRefusesFailsTheLoadAndKeepsTheFilePlaying() {
        val own = MpvPlayerEngine(InstrumentationRegistry.getInstrumentation().targetContext, AndroidEngineOptions { extraOptions = mapOf("ao" to "null") })
        val ownLatest = AtomicReference(EngineState())
        val ownError = AtomicReference<EngineError?>()
        own.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                state.error?.let { ownError.compareAndSet(null, it) }
                ownLatest.set(state)
                synchronized(lock) { lock.notifyAll() }
            }
        })
        try {
            // A cache the app sizes: the engine's own budget never replaces it.
            val options = PlaybackOptions.of(hardwareDecoding = true, cacheMegabytes = 64, decoder = HardwareDecoder.ANDROID)
            own.load(LoadRequest(url = url, options = options))
            // Playing: its first frame shown. A slow hardware decoder reports the tracks seconds before that, and a
            // refusal then takes the file back still opening.
            val playing = await("the sample playing", ownLatest) { it.loaded && it.tracks.isNotEmpty() }
            val refused = own.load(LoadRequest(url = "$url.next", options = options.copy(demuxerMaxBytes = -1)))
            val error = awaitError(ownError)
            assertTrue(error.message.isNotBlank(), "the first error: $error")
            // The refusal's error comes first; the playing file is current again after it.
            val s = await("the playing file back", ownLatest, failOnError = false) { it.loadId == playing.loadId }
            assertTrue(refused != s.loadId && s.loaded && s.error == null, "the state after the refusal: $s")
            assertEquals(playing.tracks, s.tracks, "the playing file's tracks: $s")
        } finally {
            own.release()
        }
    }

    /**
     * A video in a folder the user picked is a `content://` document, which mpv can't open by its URI: it plays through
     * a descriptor. A document that doesn't open fails the load as an open failure.
     */
    @Test
    fun aContentDocumentPlaysThroughADescriptor() {
        assumeTrue("MediaStore downloads need API 29", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "mpv-engine-content-${System.nanoTime()}.mkv")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val document = assertNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values), "a downloads entry")
        try {
            assertNotNull(resolver.openOutputStream(document)).use { out -> URL(url).openStream().use { it.copyTo(out) } }
            resolver.update(document, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            val id = engine.load(LoadRequest(url = document.toString(), options = OPTIONS))
            val s = await("the document to play") { it.loadId == id && it.loaded && it.positionSeconds > 1.0 }
            assertEquals(1920 to 1080, s.video?.width to s.video?.height, "the document's video")

            val missing = "${MediaStore.Downloads.EXTERNAL_CONTENT_URI}/${Int.MAX_VALUE}"
            engine.load(LoadRequest(url = missing, options = OPTIONS))
            val error = awaitError(firstError)
            assertEquals(EngineErrorKind.OPEN, error.kind, "a document that doesn't open: $error")
        } finally {
            resolver.delete(document, null, null)
        }
    }

    /**
     * A file that opens while the next load waits on its document (a provider that takes a while) is told opened once,
     * and plays: once the provider fails the document, the file mpv went on playing is current again and has opened;
     * once the document opens, only its load is told opened.
     */
    @Test
    fun aFileThatOpensWhileTheNextLoadWaitsOnItsDocumentIsToldOnce() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val document = File(context.cacheDir, "slow-${System.nanoTime()}.mkv")
        try {
            URL(url).openStream().use { input -> document.outputStream().use { input.copyTo(it) } }
            opened.clear()
            playing.set(0)
            val file = engine.load(LoadRequest(url = url, options = OPTIONS))
            engine.load(LoadRequest(url = SlowDocumentProvider.uri("missing"), options = OPTIONS))
            awaitError(firstError)
            await("the file to play on", failOnError = false) { it.loadId == file && it.loaded && it.positionSeconds > 0.5 }
            settleEvents { file in opened && playing.get() > 0 }
            assertEquals(listOf(file), opened, "the file mpv played on, once")
            assertEquals(1, playing.get(), "its first frame, once")

            opened.clear()
            val replaced = engine.load(LoadRequest(url = url, options = OPTIONS))
            val next = engine.load(LoadRequest(url = SlowDocumentProvider.uri(document.name), options = OPTIONS))
            await("the document to play", failOnError = false) { it.loadId == next && it.loaded && it.positionSeconds > 0.5 }
            settleEvents { next in opened }
            assertEquals(listOf(next), opened, "the document's load only, not $replaced")
        } finally {
            document.delete()
        }
    }

    /** Waits up to 5 s for the event lane to have told what [told] looks for, then a second more for anything extra. */
    private fun settleEvents(told: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!told() && System.nanoTime() < deadline) Thread.sleep(10)
        Thread.sleep(1_000)
    }

    /**
     * A load waiting for its host's Surface, replaced by a next load that a failing document refuses once the Surface
     * comes, comes back and goes to mpv then: it plays.
     */
    @Test
    fun aLoadWaitingForItsSurfaceComesBackWhenTheNextLoadIsRefused() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val own = MpvPlayerEngine(instrumentation.targetContext, AndroidEngineOptions { extraOptions = mapOf("ao" to "null") })
        val states = AtomicReference(EngineState())
        own.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                states.set(state)
                synchronized(lock) { lock.notifyAll() }
            }
        })
        val consumer = HandlerThread("test-surface").apply { start() }
        val reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 3)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(consumer.looper))
        var view: MpvVideoView? = null
        try {
            // A bound host that has no Surface yet: both loads wait for it, the second replacing the first.
            instrumentation.runOnMainSync { view = MpvVideoView(instrumentation.targetContext).apply { setEngine(own) } }
            val first = own.load(LoadRequest(url = url, options = OPTIONS))
            own.load(LoadRequest(url = SlowDocumentProvider.uri("missing"), options = OPTIONS))
            // The executor runs calls in order: once this read returns, mpv has started and both loads wait.
            own.properties(emptyList(), timeoutMs = 10_000)
            assertFalse(states.get().loaded, "nothing opens before the Surface: ${states.get()}")
            own.attachSurface(reader.surface)
            await("the first load to play", states, failOnError = false) { it.loadId == first && it.loaded && it.positionSeconds > 0.5 }
        } finally {
            instrumentation.runOnMainSync { view?.setEngine(null) }
            own.release()
            reader.close()
            consumer.quitSafely()
        }
    }

    /**
     * While the app leaves the demuxer cache to the engine it is the device memory's ([DemuxerBudget.forDeviceMemory],
     * the file's own on a device with the memory for it); critical memory pressure gives the back cache up and holds
     * read-ahead to its floor, at once on the playing file.
     */
    @Test
    fun theDemuxerCacheFollowsTheDeviceMemoryAndNarrowsUnderMemoryPressure() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val steady = DemuxerBudget.forDeviceMemory(memory.totalMem) ?: DemuxerBudget(OPTIONS.demuxerMaxBytes, OPTIONS.demuxerMaxBackBytes)
        val cache = listOf("demuxer-max-bytes", "demuxer-max-back-bytes")
        assertEquals(listOf(steady.aheadBytes.toString(), steady.backBytes.toString()), engine.properties(cache).let { p -> cache.map { p[it] } })

        MpvPlayerEngine.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        val trimmed = engine.properties(cache, timeoutMs = 10_000)
        assertEquals("0", trimmed["demuxer-max-back-bytes"], "after the trim ($trimmed)")
        val ahead = assertNotNull(trimmed["demuxer-max-bytes"]?.toLong(), "after the trim ($trimmed)")
        assertTrue(ahead in 32L * 1024 * 1024..steady.aheadBytes, "read-ahead after the trim: $ahead")
        await("playback to go on") { it.positionSeconds > 2.0 }
    }

    /**
     * The options reach mpv as the session starts, and with each file: the most volume as `volume-max` with the volume
     * within it, the log level, the subtitle margins, and the deinterlacing mode (film's inverse telecine for a file,
     * plain deinterlacing for a live stream). A direct play reconnects, times out after 60 s and reads through a stream
     * ring sized for its bitrate within the device's cap; a file of no server keeps mpv's ring.
     */
    @Test
    fun theOptionsAndTheServersStreamReachMpv() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configured = MpvPlayerEngine(
            context,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                volumeMax = 150.0
                logLevel = "v"
            },
        )
        try {
            configured.setSubtitleStyle(SubtitleStyle.DEFAULT.copy(useMargins = true))
            configured.setVolume(120.0)
            val options = PlaybackOptions.of(hardwareDecoding = true, cacheMegabytes = null, decoder = HardwareDecoder.ANDROID, deinterlace = DeinterlaceMode.FILM)
            val server = ServerStream(transcode = false, container = "mkv", bitrateKbps = 80_000)
            configured.load(LoadRequest(url = url, options = options, server = server))
            val names = listOf("volume-max", "volume", "sub-use-margins", "deinterlace", "network-timeout", "stream-lavf-o", "stream-buffer-size")
            // The executor is serial: once this read returns, the session started and the load set its options.
            val p = configured.properties(names, timeoutMs = 10_000)
            assertEquals(150.0, p["volume-max"]?.toDouble(), "volume-max ($p)")
            assertEquals(120.0, p["volume"]?.toDouble(), "volume ($p)")
            assertEquals("yes", p["sub-use-margins"], "sub-use-margins ($p)")
            assertEquals("ivtc", p["deinterlace"], "deinterlace ($p)")
            assertEquals(20.0, p["network-timeout"]?.toDouble(), "network-timeout ($p)")
            assertTrue(p["stream-lavf-o"].orEmpty().contains("reconnect_streamed=1"), "stream-lavf-o ($p)")
            val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            val ring = MpvLoad.streamBufferBytes("mkv", 80_000, DemuxerBudget.streamRingCapBytes(memory.totalMem))
            assertEquals(ring.toString(), p["stream-buffer-size"], "stream-buffer-size ($p)")

            configured.setVolume(400.0)
            assertEquals(150.0, configured.properties(listOf("volume"), timeoutMs = 10_000)["volume"]?.toDouble(), "the volume above volume-max")

            configured.load(LoadRequest(url = URI(url).resolve(LATE_LIVE_PATH).toString(), options = options, liveStartIndex = -1, live = true))
            val live = configured.properties(listOf("deinterlace", "stream-lavf-o", "stream-buffer-size"), timeoutMs = 10_000)
            assertEquals("auto", live["deinterlace"], "a live stream's deinterlace ($live)")
            assertEquals(MpvLoad.DEFAULT_STREAM_BUFFER_BYTES.toString(), live["stream-buffer-size"], "a file of no server ($live)")
            assertEquals("", live["stream-lavf-o"], "a file of no server ($live)")
        } finally {
            configured.release()
        }
    }

    /**
     * The channel limit shapes decoded audio: on a 5.1 TrueHD track with the route taking TrueHD undecoded, the 5.1
     * limit keeps the track going out undecoded; the stereo limit decodes it to 2 channels with the center boosted
     * (`center_mix_level`) and the fold normalized; back at the original, the fold options reset and the track goes
     * out undecoded again.
     */
    @Test
    fun theStereoLimitDecodesWithItsFoldAndTheSurroundLimitKeepsPassthrough() {
        engine.setAudioPassthrough(listOf("truehd"))
        engine.load(LoadRequest(url = URI(url).resolve(SURROUND_PATH).toString(), options = OPTIONS))
        await("the 5.1 file to go out undecoded") { it.loaded && it.positionSeconds > 0.5 && it.audioPassthrough }

        engine.setAudioChannels(AudioChannels.SURROUND_51, Downmix(centerBoostDb = 6, normalize = true))
        val surround = engine.properties(listOf("audio-channels", "audio-spdif", "audio-swresample-o"))
        assertEquals(mapOf("audio-channels" to "stereo,5.1", "audio-spdif" to "truehd", "audio-swresample-o" to ""), surround, "5.1 limit")
        await("the 5.1 limit to keep passthrough") { it.audioPassthrough }

        engine.setAudioChannels(AudioChannels.STEREO, Downmix(centerBoostDb = 6, normalize = true))
        val stereo = awaitDecodedOutput("stereo limit", listOf("audio-channels", "audio-spdif", "audio-swresample-o", "audio-normalize-downmix"))
        assertEquals("stereo", stereo["audio-channels"], "stereo limit ($stereo)")
        assertEquals("", stereo["audio-spdif"], "stereo limit ($stereo)")
        assertEquals("center_mix_level=1.4125", stereo["audio-swresample-o"], "stereo limit ($stereo)")
        assertEquals("yes", stereo["audio-normalize-downmix"], "stereo limit ($stereo)")
        assertEquals("2", stereo["audio-out-params/channel-count"], "stereo limit ($stereo)")

        engine.setAudioChannels(AudioChannels.ORIGINAL, Downmix(centerBoostDb = 6, normalize = true))
        await("the track to go out undecoded at the original") { it.audioPassthrough }
        val original = engine.properties(listOf("audio-channels", "audio-spdif", "audio-swresample-o", "audio-normalize-downmix"))
        assertEquals(
            mapOf("audio-channels" to "auto-safe", "audio-spdif" to "truehd", "audio-swresample-o" to "", "audio-normalize-downmix" to "no"),
            original,
            "original",
        )
    }

    /**
     * The user's mpv.conf as mpv reads a config file: a flag, an inline comment, repeated shader lines, which hold the
     * session on the GL vo as the app's shaders do, and profiles applied only while their `profile-cond` holds.
     */
    @Test
    fun theUsersMpvConfIsReadAsMpvReadsAConfigFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val spaced = File(context.cacheDir, "conf shader.hook").path
        val plain = File(context.cacheDir, "conf-shader.glsl").path
        val conf = listOf(
            "deband=no",
            "deband-iterations=4 # strong",
            "no-sub-visibility",
            "glsl-shader=\"$spaced\"",
            "glsl-shader=$plain",
            "",
            "[Video]",
            "profile-cond=get(\"video-format\", \"\") ~= \"\"",
            "profile-restore=copy",
            "deband=yes",
            "",
            "[Never]",
            "profile-cond=false",
            "deband-grain=7",
        ).joinToString("\n")
        val configured = MpvPlayerEngine(
            context,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                userConfig = MpvUserConfig.of(conf)
            },
        )
        // The GL vo the shaders need draws into a Surface an EGL window takes, in whichever format it picks.
        val consumer = HandlerThread("test-surface").apply { start() }
        val reader = ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 3)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(consumer.looper))
        try {
            configured.attachSurface(reader.surface)
            configured.load(LoadRequest(url = url, options = OPTIONS))
            val names = listOf("deband", "deband-iterations", "sub-visibility", "deband-grain", "glsl-shaders", "current-vo")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var p = configured.properties(names, timeoutMs = 10_000)
            while (p["deband"] != "yes" || p["current-vo"] == null) {
                if (System.nanoTime() > deadline) fail("the profile its condition holds for never applied: $p")
                Thread.sleep(100)
                p = configured.properties(names, timeoutMs = 10_000)
            }
            assertEquals("4", p["deband-iterations"], "$p")
            assertEquals("no", p["sub-visibility"], "$p")
            assertTrue(p["deband-grain"]?.toDouble() != 7.0, "the profile whose condition doesn't hold ($p)")
            assertEquals("$spaced:$plain", p["glsl-shaders"], "$p")
            assertTrue(p["current-vo"] != "mediacodec", "the shaders' GL vo ($p)")
        } finally {
            configured.release()
            reader.close()
            consumer.quitSafely()
        }
    }

    /**
     * Malformed lines of the user's mpv.conf are mpv's to refuse and log as it reads the file, and the file plays. The
     * decoder options, which the engine writes with the config's own, are then the engine's alone; a well-formed line
     * still goes with them. The volume stays within the app's top, which mpv kept.
     */
    @Test
    fun malformedLinesOfTheUsersMpvConfLeaveTheFilePlaying() {
        val malformed = listOf(
            "vd-lavc-o=nonsense",
            "volume-max=5000",
            "cache=nonsense",
            "hwdec=nonsense",
            "audio-device=nonsense",
            "include=/nonexistent/mpv.conf",
        ).joinToString("\n")
        val played = playWithConf(malformed)
        val refused = assertNotNull(played["vd-lavc-o"])
        assertTrue("ndk_codec=0" in refused && "nonsense" !in refused, "the decoder options: $refused")
        assertEquals(150.0, played["volume"]?.toDouble(), "the volume asked above the top: $played")
        val merged = assertNotNull(playWithConf("vd-lavc-o=threads=2")["vd-lavc-o"])
        assertTrue("ndk_codec=0" in merged && "threads=2" in merged, "the decoder options: $merged")
    }

    /**
     * Plays the sample on an engine with [conf] as the user's mpv.conf and a top of 150, then asks for a volume of 200;
     * mpv's `vd-lavc-o` and `volume` after that.
     */
    private fun playWithConf(conf: String): Map<String, String?> {
        val states = AtomicReference(EngineState())
        val configured = MpvPlayerEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AndroidEngineOptions {
                extraOptions = mapOf("ao" to "null")
                userConfig = MpvUserConfig.of(conf)
                volumeMax = 150.0
            },
        )
        configured.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                states.set(state)
                synchronized(lock) { lock.notifyAll() }
            }
        })
        try {
            configured.load(LoadRequest(url = url, options = OPTIONS))
            await("the file to play with the mpv.conf $conf", states) { it.loaded && it.positionSeconds > 0.5 }
            configured.setVolume(200.0)
            // The executor is serial: this read comes after the volume.
            return configured.properties(listOf("vd-lavc-o", "volume"), timeoutMs = 10_000)
        } finally {
            configured.release()
        }
    }

    /**
     * Leaving the player releases the engine, then destroys its Surfaces on the main thread. The termination after the
     * release can take seconds (a decoder draining at the end of a paused file); held here, the Surface's destruction
     * still returns at once, and nothing reaches that Surface afterwards.
     */
    @Test
    fun aSurfaceDestroyedAfterTheReleaseIsLetGoWithoutWaitingForTheTermination() {
        val consumer = HandlerThread("test-surface").apply { start() }
        val reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 3)
        val frames = AtomicInteger()
        val firstFrames = CountDownLatch(5)
        reader.setOnImageAvailableListener({
            it.acquireLatestImage()?.close()
            frames.incrementAndGet()
            firstFrames.countDown()
        }, Handler(consumer.looper))
        val terminating = CountDownLatch(1)
        val terminate = CountDownLatch(1)
        try {
            engine.attachSurface(reader.surface)
            assertTrue(firstFrames.await(10, TimeUnit.SECONDS), "only ${frames.get()} frames reached the test Surface")
            onTerminate.set {
                terminating.countDown()
                terminate.await(10, TimeUnit.SECONDS)
            }
            engine.release()
            val start = System.nanoTime()
            engine.detachSurface()
            val heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue(heldMs < 1_000, "surfaceDestroyed held its thread ${heldMs}ms")
            assertTrue(terminating.await(5, TimeUnit.SECONDS), "the termination never started")
            Thread.sleep(100)
            val left = frames.get()
            Thread.sleep(1_000)
            assertEquals(left, frames.get(), "frames reached the Surface after it was let go")
        } finally {
            terminate.countDown()
            reader.close()
            consumer.quitSafely()
        }
    }

    /**
     * Normalization is [ANDROID_LOUDNESS_NORMALIZATION_FILTER] in mpv's `af`, and passthrough waits for it: a filter
     * can't process a bitstream. On a 5.1 TrueHD track, with the route taking TrueHD undecoded, the audio is decoded
     * and filtered on all 6 channels while normalization is on; turned off during the playback, `af` is empty and the
     * track goes out undecoded again; on again, it is decoded and filtered again. The audio output stays open
     * throughout.
     */
    @Test
    fun normalizationFiltersEveryChannelWithPassthroughOutOfItsWay() {
        engine.setAudioNormalization(true)
        engine.setAudioPassthrough(listOf("truehd"))
        val options = OPTIONS
        engine.load(LoadRequest(url = URI(url).resolve(SURROUND_PATH).toString(), options = options))
        await("the 5.1 file to play") { it.loaded && it.positionSeconds > 0.5 && it.audio?.channels == 6 }
        assertFilteredOnEveryChannel("normalization on at the start")

        engine.setAudioNormalization(false)
        await("the track to go out undecoded") { it.audioPassthrough }
        val off = engine.properties(listOf("af", "audio-spdif"))
        assertEquals(mapOf("af" to "", "audio-spdif" to "truehd"), off, "normalization off")

        engine.setAudioNormalization(true)
        await("the track to be decoded again") { !it.audioPassthrough }
        assertFilteredOnEveryChannel("normalization on again")
    }

    /**
     * mpv can't change the tempo of a bitstream, so passthrough waits for the speed to be 1. On a 5.1 TrueHD track,
     * with the route taking TrueHD undecoded, the track goes out undecoded at 1×; at 1.5× `audio-spdif` is empty and
     * the audio output plays decoded PCM; back at 1× the track goes out undecoded again.
     */
    @Test
    fun aSpeedOtherThanOneDecodesWithPassthroughOutOfItsWay() {
        engine.setAudioPassthrough(listOf("truehd"))
        val options = OPTIONS
        engine.load(LoadRequest(url = URI(url).resolve(SURROUND_PATH).toString(), options = options))
        await("the 5.1 file to go out undecoded") { it.loaded && it.positionSeconds > 0.5 && it.audioPassthrough }

        engine.setSpeed(1.5)
        await("the speed of 1.5") { it.speed == 1.5 }
        val faster = awaitDecodedOutput("at 1.5×", listOf("audio-spdif"))
        assertEquals("", faster["audio-spdif"], "at 1.5×: audio-spdif ($faster)")

        engine.setSpeed(1.0)
        await("the track to go out undecoded again at 1×") { it.speed == 1.0 && it.audioPassthrough }
        assertEquals(mapOf("audio-spdif" to "truehd"), engine.properties(listOf("audio-spdif")), "back at 1×")
    }

    /** MPEG-2 (broadcast HD, a DVD remux) decodes in hardware on a device with an MPEG-2 decoder. */
    @Test
    fun mpeg2DecodesInHardware() {
        assumeTrue("no hardware MPEG-2 decoder", MediaCodecQuery.findHardwareDecoder("video/mpeg2") != null)
        load(MPEG2_PATH)
        val s = await("MPEG-2 to play") { it.loaded && it.positionSeconds > 1.0 && it.hwdec != null }
        assertEquals("mediacodec", s.hwdec, "hwdec-current")
    }

    /**
     * About 30 Mb/s of AV1 film grain at 1080p24 keeps up on a hardware AV1 decoder: over 15 s of playback mpv drops
     * or shows late at most one frame in twenty. Tensor's decoder, given no operating rate, ran it at 5-8 fps. Only on
     * a decoder whose input buffers take the file's largest frames ([assumeHardwareAv1TakesTheGrainFile]).
     */
    @Test
    fun heavyAv1KeepsUpInHardware() {
        assumeHardwareAv1TakesTheGrainFile()
        load(AV1_GRAIN_PATH)
        await("the AV1 file to play in hardware", timeoutSeconds = 30) { it.loaded && it.positionSeconds > 2.0 && it.hwdec == "mediacodec" }
        val before = dropped()
        val start = latest.get().positionSeconds
        await("15 s of playback", timeoutSeconds = 40) { it.positionSeconds > start + 15.0 }
        val lost = dropped() - before
        Log.i(TAG, "heavy AV1: $lost frames dropped or late in 15 s (${engine.properties(DROP_COUNTERS)})")
        assertTrue(lost <= 15.0 * 24 / 20, "$lost of 360 frames dropped or late")
    }

    /**
     * Hardware AV1 survives the video Surface coming and going (Home and back, a lock): each hand-off rebuilds the video
     * output, and the file goes on decoding in hardware. On a Pixel's BigOcean decoder an unparked rebuild killed the
     * codec service and left software decoding (or a green line). Only on a decoder whose input buffers take the file's
     * largest frames ([assumeHardwareAv1TakesTheGrainFile]).
     */
    @Test
    fun hardwareAv1SurvivesSurfaceHandOffs() {
        assumeHardwareAv1TakesTheGrainFile()
        val consumer = HandlerThread("test-surface").apply { start() }
        val reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 3)
        val frames = AtomicInteger()
        reader.setOnImageAvailableListener({
            it.acquireLatestImage()?.close()
            frames.incrementAndGet()
        }, Handler(consumer.looper))
        try {
            load(AV1_GRAIN_PATH)
            await("the AV1 file to play in hardware", timeoutSeconds = 30) { it.loaded && it.positionSeconds > 1.0 && it.hwdec == "mediacodec" }
            repeat(HAND_OFFS) { round ->
                engine.attachSurface(reader.surface)
                val shown = frames.get()
                val at = latest.get().positionSeconds
                await("hand-off ${round + 1}: playing on the test Surface", timeoutSeconds = 15) { it.positionSeconds > at + 1.0 && frames.get() > shown }
                engine.detachSurface()
                Thread.sleep(500)
            }
            engine.attachSurface(reader.surface)
            val at = latest.get().positionSeconds
            val s = await("playback after $HAND_OFFS hand-offs", timeoutSeconds = 15) { it.positionSeconds > at + 2.0 }
            assertEquals("mediacodec", s.hwdec, "hwdec-current after $HAND_OFFS hand-offs")
        } finally {
            engine.detachSurface()
            reader.close()
            consumer.quitSafely()
        }
    }

    /**
     * A live stream whose origin answers every third 2-s segment 3 s late, opened at its newest segment: as a live file
     * ([LoadRequest.live]) it starts with seconds buffered and plays 40 s without a stall. The same stream opened as a
     * plain file is logged for comparison.
     */
    @Test
    fun aLiveStreamWithLateSegmentsPlaysWithoutStalling() {
        val live = URI(url).resolve(LATE_LIVE_PATH).toString()
        Log.i(TAG, "late live, opened as a plain file: ${stalls(live, asLive = false)} stalls in 40 s")
        val stalls = stalls(live, asLive = true)
        Log.i(TAG, "late live, opened as live: $stalls stalls in 40 s")
        assertEquals(0, stalls, "stalls in 40 s of the live stream")
    }

    /**
     * A raw MPEG-TS live stream whose server closes the connection every two seconds plays on, each time from the new
     * connection and under the same load: the player buffers meanwhile and sees neither an end nor mpv's pause there.
     */
    @Test
    fun aLiveStreamItsServerClosesIsLoadedAgain() {
        val stream = URI(url).resolve(LIVE_SEGMENT_PATH).toURL().readBytes()
        val requests = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) {
                        server.accept().use { client ->
                            val request = client.getInputStream().bufferedReader()
                            while (!request.readLine().isNullOrEmpty()) Unit
                            requests.incrementAndGet()
                            client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray() + stream)
                        }
                    }
                } catch (e: IOException) {
                    // The test is over: the socket closed.
                }
            }
            val seen = CopyOnWriteArrayList<EngineState>()
            val id = engine.load(LoadRequest(url = "http://127.0.0.1:${server.localPort}/live.ts", options = OPTIONS, live = true))
            reports.set(seen)
            repeat(4) { n ->
                await("play ${n + 1}") { it.loadId == id && !it.buffering && it.positionSeconds > 1 }
                await("the reload after play ${n + 1}") { it.loadId == id && it.buffering && it.loaded }
            }
            await("play 5") { it.loadId == id && !it.buffering && it.positionSeconds > 1 }
            reports.set(null)
            Log.i(TAG, "live reload: ${requests.get()} connections, vo ${engine.properties(listOf("current-vo", "hwdec-current"))}")
            assertTrue(seen.all { it.loadId == id }, "one load")
            assertFalse(seen.any { it.eof }, "an end showed")
            assertFalse(seen.any { it.paused }, "mpv paused at an end")
            assertEquals(5, requests.get())
            engine.stop()
            Thread.sleep(3_000)
            assertEquals(5, requests.get(), "stopped")
        }
    }

    /**
     * A video its container turns (a phone's upright clip) shows upright: on the GL vo from its first frame, still
     * decoded in hardware, where the video plane would show it as it is coded. The next video is back on the plane.
     */
    @Test
    fun aTurnedVideoPlaysOnTheGlOutputAndTheNextOneOnThePlane() {
        val turned = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "turned.mp4")
        try {
            turn(URI(url).resolve(H264_PATH).toString(), turned)
            val outputs = { engine.properties(listOf("current-vo", "hwdec-current")) }
            val id = engine.load(LoadRequest(url = turned.absolutePath, options = OPTIONS))
            val s = await("the turned video") { it.loadId == id && it.loaded && it.video != null && it.positionSeconds > 0.5 }
            Log.i(TAG, "turned: ${s.video} ${outputs()}")
            assertEquals(90, s.video?.rotation)
            assertEquals("gpu", outputs()["current-vo"])
            assertTrue(outputs()["hwdec-current"].orEmpty().startsWith("mediacodec"), "${outputs()}")

            load(H264_PATH)
            await("the next video") { it.loadId != id && it.loaded && it.positionSeconds > 0.5 }
            assertEquals("mediacodec", outputs()["current-vo"])
        } finally {
            turned.delete()
        }
    }

    /** Remuxes [source]'s video into an MP4 at [target] whose display matrix turns it by 90 degrees. */
    private fun turn(source: String, target: File) {
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            extractor.selectTrack(track)
            muxer.setOrientationHint(90)
            val out = muxer.addTrack(extractor.getTrackFormat(track))
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(4 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, size, extractor.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(out, buffer, info)
                extractor.advance()
            }
            muxer.stop()
        } finally {
            muxer.release()
            extractor.release()
        }
    }

    /** How often [live] stalls (a buffering report while it plays) in 40 s after its first frame. */
    private fun stalls(live: String, asLive: Boolean): Int {
        val seen = CopyOnWriteArrayList<EngineState>()
        reports.set(seen)
        val options = OPTIONS
        engine.load(LoadRequest(url = live, options = options, liveStartIndex = -1, live = asLive))
        val first = await("the live stream to play", timeoutSeconds = 30) { it.loaded && !it.buffering && it.positionSeconds > 0 }
        val start = seen.indexOfFirst { it === first }.coerceAtLeast(0)
        Thread.sleep(40_000)
        reports.set(null)
        return seen.drop(start).zipWithNext().count { (a, b) -> !a.buffering && b.buffering }
    }

    private fun load(path: String) {
        engine.load(LoadRequest(url = URI(url).resolve(path).toString(), options = OPTIONS))
    }

    /** Frames mpv dropped or showed late so far ([DROP_COUNTERS], summed). */
    private fun dropped(): Double = engine.properties(DROP_COUNTERS).values.sumOf { it?.toDoubleOrNull() ?: 0.0 }

    /** `af` holds the chain, `audio-spdif` is empty and the audio output plays decoded PCM on 6 channels. */
    private fun assertFilteredOnEveryChannel(what: String) {
        val p = awaitDecodedOutput(what, listOf("af", "audio-spdif"))
        assertEquals(ANDROID_LOUDNESS_NORMALIZATION_FILTER, p["af"], "$what: af")
        assertEquals("", p["audio-spdif"], "$what: audio-spdif")
        assertEquals("6", p["audio-out-params/channel-count"], "$what: the audio output's channels ($p)")
    }

    /** Waits for the audio output to play decoded PCM; then [names] and the output's format and channels, as read. */
    private fun awaitDecodedOutput(what: String, names: List<String>): Map<String, String?> {
        val read = names + listOf("audio-out-params/format", "audio-out-params/channel-count")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        var p = engine.properties(read)
        // The output reopens for the decoded audio; until then mpv reports none (or the bitstream's).
        while (p["audio-out-params/channel-count"] == null || p["audio-out-params/format"]?.startsWith("spdif") != false) {
            if (System.nanoTime() > deadline) fail("$what: timed out waiting for a decoded audio output; last properties $p")
            Thread.sleep(100)
            p = engine.properties(read)
        }
        return p
    }

    /** Arms a decoder hold on [target], makes [request] and waits for the hold's answer. */
    private fun heldVideo(target: MpvPlayerEngine, request: LoadRequest): VideoInfo? {
        val hold = target.holdDecoder()
        target.load(request)
        return try {
            runBlocking { withTimeout(10_000) { hold.video() } }
        } finally {
            hold.release()
        }
    }

    private fun awaitError(error: AtomicReference<EngineError?>): EngineError {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        synchronized(lock) {
            while (true) {
                error.get()?.let { return it }
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) fail("Timed out waiting for the error; last state ${latest.get()}")
                lock.wait(left)
            }
        }
    }

    /**
     * Skips a test of [AV1_GRAIN_PATH] without a hardware AV1 decoder, or on one whose input buffers are smaller than the
     * file's largest frame ([AV1_GRAIN_LARGEST_FRAME]): its frames run to 5 MB, past what AV1's level 4.0 allows a
     * 1080p frame, and FFmpeg drops a frame its input buffer can't hold and flushes the decoder, so such a decoder (the
     * Amlogic S905X4's, 2 MB) shows the file in pieces between keyframes. The buffer is the size the decoder takes when
     * configured as FFmpeg configures it: `max-input-size` at three quarters of a byte per pixel, or its own if larger.
     */
    private fun assumeHardwareAv1TakesTheGrainFile() {
        val decoder = MediaCodecQuery.findHardwareDecoder(AV1_MIME)
        assumeTrue("no hardware AV1 decoder", decoder != null)
        val codec = MediaCodec.createByCodecName(decoder!!.name)
        val capacity = try {
            val format = MediaFormat.createVideoFormat(AV1_MIME, 1920, 1080).apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1920 * 1080 * 3 / 4) }
            codec.configure(format, null, null, 0)
            codec.inputFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } finally {
            codec.release()
        }
        Log.i(TAG, "${decoder.name}: $capacity-byte input buffers for 1080p AV1")
        assumeTrue(
            "${decoder.name}'s $capacity-byte input buffers can't hold the grain file's $AV1_GRAIN_LARGEST_FRAME-byte frames",
            capacity >= AV1_GRAIN_LARGEST_FRAME,
        )
    }

    /** Waits for [states] (the test engine's by default) to meet [predicate]; an error on the way fails unless [failOnError] is off. */
    private fun await(
        what: String,
        states: AtomicReference<EngineState> = latest,
        timeoutSeconds: Long = 20,
        failOnError: Boolean = true,
        predicate: (EngineState) -> Boolean,
    ): EngineState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        synchronized(lock) {
            while (true) {
                val s = states.get()
                if (predicate(s)) return s
                if (failOnError) s.error?.let { fail("Playback error while waiting for $what: $it") }
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) fail("Timed out waiting for $what; last state $s")
                lock.wait(left)
            }
        }
    }

    private companion object {
        const val TAG = "MpvPlayerEngineDeviceTest"

        /** Dolby TrueHD 5.1 (h264 video, 20 s). */
        const val SURROUND_PATH = "/matrix/truehd.mkv"

        /** MPEG-2 Main 1080p24 (20 s) and AV1 at about 30 Mb/s of film grain (1080p24, 30 s). */
        const val MPEG2_PATH = "/matrix/mpeg2.mkv"
        const val AV1_GRAIN_PATH = "/matrix/av1-grain.mkv"

        /** [AV1_GRAIN_PATH]'s largest frame, in bytes; 15 of its frames are over 2 MiB. */
        const val AV1_GRAIN_LARGEST_FRAME = 4_965_460
        const val AV1_MIME = "video/av01"

        /** H.264 1080p SDR, and two seconds of it as a live channel's MPEG-TS segment. */
        const val H264_PATH = "/matrix/h264-sdr.mkv"
        const val LIVE_SEGMENT_PATH = "/matrix/h264-sdr.live/0.ts"

        /** A live HLS (h264's 2-s segments, 12 s of them listed) whose every third segment comes 3 s late. */
        const val LATE_LIVE_PATH = "/matrix/h264-sdr.live.m3u8?late=3"

        /** mpv's counts of frames dropped (by the vo, by the decoder) and shown late. */
        val DROP_COUNTERS = listOf("frame-drop-count", "decoder-frame-drop-count", "vo-delayed-frame-count")

        /** How many times the Surface comes and goes in [hardwareAv1SurvivesSurfaceHandOffs]. */
        const val HAND_OFFS = 5

        /** A file's options with hardware decoding on and the engine's own cache. */
        val OPTIONS = PlaybackOptions.of(hardwareDecoding = true, cacheMegabytes = null, decoder = HardwareDecoder.ANDROID)
    }
}
