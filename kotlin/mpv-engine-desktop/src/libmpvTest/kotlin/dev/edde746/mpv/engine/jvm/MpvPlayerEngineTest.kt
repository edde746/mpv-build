package dev.edde746.mpv.engine.jvm

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope
import dev.edde746.mpv.engine.AudioChannels
import dev.edde746.mpv.engine.Downmix
import dev.edde746.mpv.engine.EngineError
import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineState
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.LOUDNESS_NORMALIZATION_FILTER
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.MpvUserConfig
import dev.edde746.mpv.engine.PlaybackOptions
import dev.edde746.mpv.engine.PlayerEngineListener
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.video.VideoHost
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The desktop engine on this machine's libmpv, without a window (`vo=null`) and, but for the passthrough playback on
 * this machine's own output, without audio output (`ao=null`).
 */
class MpvPlayerEngineTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val engine = MpvPlayerEngine(WINDOWLESS, WindowlessHost())

    @AfterTest
    fun stop() {
        engine.release()
        engine.awaitReleased(10.seconds)
        server.stop(0)
    }

    /**
     * A file the server refuses fails with its status from the first error the engine publishes, even when the
     * engine's thread is busy as the refusal comes in (here a listener callback on the stats read the test asks for).
     * mpv buffers the log line naming the status ("HTTP error 404 Not Found") apart from its events and hands out the
     * end-file it explains first. The app decides on the first error whether a link expired.
     */
    @Test
    fun aRefusedFileFailsWithItsStatusWhileTheEngineIsBusy() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server.createContext("/") { exchange ->
            asked.countDown()
            answer.await(10, TimeUnit.SECONDS)
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        val firstError = AtomicReference<EngineError?>()
        val failed = CountDownLatch(1)
        engine.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                if (state.stats != null && answer.count > 0) {
                    // The server answers while this callback holds the engine's thread.
                    answer.countDown()
                    Thread.sleep(1_000)
                }
                state.error?.let { if (firstError.compareAndSet(null, it)) failed.countDown() }
            }
        })
        engine.startWithoutWindow()
        val url = "http://127.0.0.1:${server.address.port}/missing.mkv"
        engine.load(LoadRequest(url = url, options = OPTIONS))
        assertTrue(asked.await(10, TimeUnit.SECONDS), "mpv never asked for the file")
        engine.setStatsWanted(true)
        assertTrue(failed.await(10, TimeUnit.SECONDS), "no error; last state ${engine.currentState}")
        assertEquals(404, firstError.get()?.httpStatus, "the first error: ${firstError.get()}")
    }

    /**
     * A load without headers, after one with some, sends none of its own: an empty item in mpv's list would end the
     * request before the password of the link, which the server then never gets.
     */
    @Test
    fun aLinksPasswordArrivesWithALoadWithoutHeaders() {
        val requests = CopyOnWriteArrayList<Pair<String?, String?>>()
        server.createContext("/") { exchange ->
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            requests += exchange.requestHeaders.getFirst("X-Player") to authorization
            if (authorization == null) exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"media\"")
            exchange.sendResponseHeaders(if (authorization == null) 401 else 404, -1)
            exchange.close()
        }
        server.start()
        val reports = Reports()
        engine.setListener(reports)
        engine.startWithoutWindow()
        val link = "http://user:secret@127.0.0.1:${server.address.port}/file.mkv"
        val first = engine.load(LoadRequest(url = link, options = OPTIONS, headers = mapOf("X-Player" to "one")))
        reports.await("the first load's error") { it.loadId == first && it.error != null }
        assertEquals("one", requests.last().first)

        val second = engine.load(LoadRequest(url = link, options = OPTIONS))
        val failed = reports.await("the second load's error") { it.loadId == second && it.error != null }
        assertEquals(null to "Basic dXNlcjpzZWNyZXQ=", requests.last(), "$requests")
        assertEquals(404, failed.error?.httpStatus)
    }

    /**
     * An HTTPS stream whose certificate no authority the engine trusts signed never gets the request: the engine
     * checks certificates (`tls-verify`), here against mpv's own roots, which hold no test authority.
     */
    @Test
    fun anHttpsServerNoTrustedAuthorityVouchesForNeverGetsTheRequest() {
        val certificates = TestCertificates(Files.createTempDirectory("tls"))
        assertFalse(httpsRequestArrives(engine, certificates.server("localhost", "dns:localhost")))
    }

    /**
     * Under an authority the engine trusts (the roots the app passes, [MpvEngineOptions.tlsCaFile]) an HTTPS stream
     * gets the request, but only when its certificate names the stream's host.
     */
    @Test
    fun anHttpsServerUnderATrustedAuthorityGetsTheRequestForItsOwnNameOnly() {
        val certificates = TestCertificates(Files.createTempDirectory("tls"))
        val options = WINDOWLESS.toBuilder().apply { tlsCaFile = certificates.authority }.build()
        val trusting = MpvPlayerEngine(options, WindowlessHost())
        try {
            assertTrue(httpsRequestArrives(trusting, certificates.server("localhost", "dns:localhost")), "its own name")
            assertFalse(httpsRequestArrives(trusting, certificates.server("other", "dns:other.test")), "another name")
        } finally {
            trusting.release()
            trusting.awaitReleased(10.seconds)
        }
    }

    /** Whether an HTTPS server on [tls] at `localhost` gets [engine]'s request for a file, which it refuses (404). */
    private fun httpsRequestArrives(engine: MpvPlayerEngine, tls: SSLContext): Boolean {
        val https = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        https.httpsConfigurator = HttpsConfigurator(tls)
        val asked = AtomicBoolean()
        https.createContext("/") { exchange ->
            asked.set(true)
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        https.start()
        try {
            val reports = Reports()
            engine.setListener(reports)
            engine.startWithoutWindow()
            val url = "https://localhost:${https.address.port}/file.mkv"
            val id = engine.load(LoadRequest(url = url, options = OPTIONS))
            reports.await("the load's error") { it.loadId == id && it.error != null }
            return asked.get()
        } finally {
            https.stop(0)
        }
    }

    /**
     * mpv echoes a load's headers whole into its log: the `http-header-fields` write (`Set property: …`, level `v`), and
     * the HTTP layer's trace of the request (FFmpeg's or curl's, a header a line) and of the response (`Set-Cookie`).
     * At mpv's most verbose level, no credential reaches the app's log, the engine's mpv log file or the published
     * error, while the server gets every one. The values are made to have no key's shape: only the header rule can
     * catch them.
     */
    @Test
    fun noCredentialHeaderReachesTheLogAtMpvsMostVerboseLevel() {
        val secrets = listOf("pw4digest", "ck4cookie", "tk4plex", "dv4emby", "tk4emby", "tk4query", "ck4server")
        val received = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.requestHeaders.forEach { (name, values) -> values.forEach { received += "$name: $it" } }
            exchange.responseHeaders.add("Set-Cookie", "pref=ck4server; Path=/")
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        val lines = CopyOnWriteArrayList<String>()
        val mpvLog = Files.createTempFile("mpv", ".log")
        val options = WINDOWLESS.toBuilder().apply {
            log = EngineLog({ _, _, message, error -> lines += message + error?.stackTraceToString().orEmpty() })
            logLevel = "trace"
            logFile = mpvLog
        }.build()
        val verbose = MpvPlayerEngine(options, WindowlessHost())
        try {
            val reports = Reports()
            verbose.setListener(reports)
            verbose.startWithoutWindow()
            val headers = mapOf(
                "Authorization" to "Digest username=\"u\", realm=\"media\", response=\"pw4digest\"",
                "Cookie" to "pref=ck4cookie",
                "X-Plex-Token" to "tk4plex",
                "X-Emby-Authorization" to "MediaBrowser Device=\"dv4emby\", Token=\"tk4emby\"",
            )
            val url = "http://127.0.0.1:${server.address.port}/file.mkv?X-Plex-Token=tk4query"
            val id = verbose.load(LoadRequest(url = url, options = OPTIONS, headers = headers))
            val failed = reports.await("the load's error") { it.loadId == id && it.error != null }
            for ((name, value) in headers) {
                assertTrue(received.any { it.equals("$name: $value", ignoreCase = true) }, "the server got $name: $received")
            }
            assertTrue(lines.any { "http-header-fields" in it && "Cookie: …" in it }, "mpv's echo of the headers")
            assertTrue(lines.any { it.endsWith("] Cookie: …") }, "the request's trace")

            val leaked = lines.filter { line -> secrets.any { it in line } }
            assertEquals(emptyList(), leaked, "lines that kept a credential")
            assertFalse(secrets.any { it in failed.error!!.message }, "the error: ${failed.error}")
        } finally {
            verbose.release()
            verbose.awaitReleased(10.seconds)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ("http-header-fields" !in Files.readString(mpvLog) && System.nanoTime() < deadline) Thread.sleep(50)
        val file = Files.readString(mpvLog)
        assertTrue("http-header-fields" in file, "mpv's log file has the echo")
        assertEquals(emptyList(), file.lines().filter { line -> secrets.any { it in line } }, "log file lines that kept a credential")
    }

    /**
     * A load starts the file's own values over (its tracks, position and length) and keeps what mpv's decoder and
     * outputs reported, here the audio, until mpv reports the next file's: mpv sends a property only when it differs
     * from what it sent last, so a next episode's identical value wouldn't come again.
     */
    @Test
    fun aLoadStartsTheFilesOwnValuesOverAndKeepsWhatTheDecoderReported() {
        val file = silentAc3()
        try {
            val reports = CopyOnWriteArrayList<EngineState>()
            val playing = CountDownLatch(1)
            val failed = CountDownLatch(1)
            engine.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    reports += state
                    if (state.loaded && state.audio != null && state.tracks.isNotEmpty()) playing.countDown()
                    if (state.error != null) failed.countDown()
                }
            })
            engine.startWithoutWindow()
            engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            assertTrue(playing.await(20, TimeUnit.SECONDS), "never played: ${engine.currentState}")
            val before = reports.size
            engine.load(LoadRequest(url = "$file.missing", options = OPTIONS))
            assertTrue(failed.await(20, TimeUnit.SECONDS), "no error; last state ${engine.currentState}")
            val first = reports.drop(before).first { !it.loaded }
            assertEquals(emptyList(), first.tracks, "the load's first report: $first")
            assertNotNull(first.audio, "the load's first report: $first")
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /**
     * A replaced file's start-file and file-loaded that the engine reads after the next load went out are not that
     * load's: the subtitle added for the next load goes to its own file, never to the replaced one. The engine's thread
     * is held (a callback it runs) from just after the first file's loadfile until the next load and its subtitle are
     * queued behind it, so mpv has the first file's events waiting by then.
     */
    @Test
    fun aReplacedFilesLateFileEventsNeverTakeTheNextLoadsSubtitle() {
        val file = silentAc3()
        val subtitle = Files.createTempFile("late", ".srt")
        try {
            Files.writeString(subtitle, "1\n00:00:00,000 --> 00:00:02,000\nHello\n")
            val reports = Reports()
            engine.setListener(reports)
            engine.startWithoutWindow()
            // The core and its video output are up: the load goes straight to mpv.
            assertNotNull(engine.properties(listOf("pause"))["pause"], "a core is running")
            val held = CountDownLatch(1)
            val free = CountDownLatch(1)
            val first = engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            // Runs on the engine's thread right after the load's loadfile, as no file is loaded yet.
            engine.screenshot {
                held.countDown()
                free.await(20, TimeUnit.SECONDS)
            }
            assertTrue(held.await(20, TimeUnit.SECONDS), "the engine's thread never ran the callback")
            Thread.sleep(1_500)
            val next = engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            engine.addSubtitle(subtitle.toString(), "late", "en")
            free.countDown()
            reports.await("the next load's file") { it.loadId == next && it.loaded }
            // mpv's own view of the file playing, once it is the next load's (the second entry) and has played a
            // while: its tracks, the subtitle among them.
            val names = listOf("playlist/0/id", "playlist-playing-pos", "time-pos", "track-list/count", "track-list/1/title")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var mpv = engine.properties(names)
            while ((mpv["playlist/0/id"] != "2" || mpv["playlist-playing-pos"] != "0" || (mpv["time-pos"]?.toDouble() ?: 0.0) < 0.3) && System.nanoTime() < deadline) {
                Thread.sleep(50)
                mpv = engine.properties(names)
            }
            assertEquals("2", mpv["playlist/0/id"], "the next load's file never played: $mpv")
            assertEquals("2", mpv["track-list/count"], "the next load's file has its audio and the subtitle: $mpv")
            assertEquals("late", mpv["track-list/1/title"], "$mpv")
            assertTrue(next > first)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(subtitle)
        }
    }

    /**
     * A replaced file's position, length and end that the engine reads after the next load went out are not that
     * load's: no state of the next load carries them. The engine's thread is held (its listener) from the first file's
     * first frame until that file played to its end (kept open there) and the next load is queued behind it, so mpv has
     * the first file's changed position, length and end to report as the engine reads on.
     */
    @Test
    fun aReplacedFilesLatePositionLengthAndEndNeverReachTheNextLoad() {
        val first = silentAc3()
        val second = silentAc3(frames = 450)
        try {
            val reached = CountDownLatch(1)
            val free = CountDownLatch(1)
            val firstId = AtomicReference<Long>()
            val states = CopyOnWriteArrayList<EngineState>()
            engine.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    states += state
                    if (state.loaded && state.loadId == firstId.get() && reached.count > 0) {
                        reached.countDown()
                        free.await(20, TimeUnit.SECONDS)
                    }
                }
            })
            engine.startWithoutWindow()
            // The core and its video output are up: the load goes straight to mpv.
            assertNotNull(engine.properties(listOf("pause"))["pause"], "a core is running")
            firstId.set(engine.load(LoadRequest(url = first.toString(), options = OPTIONS)))
            assertTrue(reached.await(20, TimeUnit.SECONDS), "the first file never played: ${engine.currentState}")
            // The first file plays its 4.8 s to the end meanwhile.
            Thread.sleep(6_000)
            val next = engine.load(LoadRequest(url = second.toString(), options = OPTIONS))
            free.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (states.none { it.loadId == next && it.loaded && it.durationSeconds > 10 } && System.nanoTime() < deadline) Thread.sleep(50)
            val nexts = states.filter { it.loadId == next }
            assertTrue(nexts.any { it.loaded && it.durationSeconds > 10 }, "the next file never played: ${engine.currentState}")
            assertEquals(
                emptyList(),
                nexts.filter { it.eof || it.positionSeconds > 4 || it.durationSeconds in 4.0..5.5 },
                "the next load's states with the first file's end, position or length",
            )
        } finally {
            Files.deleteIfExists(first)
            Files.deleteIfExists(second)
        }
    }

    /**
     * The display matching's hold while the display switches mode reports buffering only for a file that plays: never
     * over a failure, which the player shows (and a watch-together room must not wait for).
     */
    @Test
    fun aDisplayHoldOverAFailedFileIsNoBuffering() {
        val failed = CountDownLatch(1)
        engine.setListener(object : PlayerEngineListener {
            override fun onState(state: EngineState) {
                if (state.error != null) failed.countDown()
            }
        })
        engine.startWithoutWindow()
        val missing = Files.createTempDirectory("missing").resolve("missing.mkv")
        engine.load(LoadRequest(url = missing.toString(), options = OPTIONS))
        assertTrue(failed.await(20, TimeUnit.SECONDS), "no error; last state ${engine.currentState}")
        engine.holdForDisplay(true)
        // The mpv thread runs calls in order: once this read returns, the hold has run.
        engine.properties(emptyList())
        val s = engine.currentState
        assertNotNull(s.error, "the failure stays: $s")
        assertFalse(s.buffering, "held over a failure: $s")
    }

    /**
     * A file value mpv refuses (here a negative demuxer cache, as a broken setting would give) refuses the load: it
     * fails with mpv's reason, nothing opens, and the file playing is current again, with its id, frame and tracks.
     */
    @Test
    fun aFileValueMpvRefusesFailsTheLoadAndKeepsTheFilePlaying() {
        val file = silentAc3()
        try {
            val reports = CopyOnWriteArrayList<EngineState>()
            val playing = CountDownLatch(1)
            val failed = CountDownLatch(1)
            engine.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    reports += state
                    if (state.loaded && state.tracks.isNotEmpty()) playing.countDown()
                    if (state.error != null) failed.countDown()
                }
            })
            engine.startWithoutWindow()
            val first = engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            assertTrue(playing.await(20, TimeUnit.SECONDS), "never played: ${engine.currentState}")
            val tracks = engine.currentState.tracks
            val second = engine.load(LoadRequest(url = "$file.next", options = OPTIONS.copy(demuxerMaxBytes = -1)))
            assertTrue(failed.await(20, TimeUnit.SECONDS), "no error; last state ${engine.currentState}")
            // The mpv thread runs calls in order: once this read returns, anything the load set off has run.
            engine.properties(emptyList())
            val failure = reports.first { it.error != null }
            assertEquals(second, failure.loadId, "the refused load's failure: $failure")
            val s = engine.currentState
            assertEquals(first, s.loadId, "the state after the refusal: $s")
            assertTrue(s.loaded, "the playing file's frame: $s")
            assertEquals(tracks, s.tracks, "the playing file's tracks: $s")
            assertEquals(null, s.error)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /**
     * A load waiting for the video output, replaced by a next one mpv refuses, comes back: it goes to mpv once the
     * output is ready and plays, with the subtitle added while it waited.
     */
    @Test
    fun aWaitingLoadComesBackWithItsSubtitleWhenTheNextLoadIsRefused() {
        val file = silentAc3()
        val subtitle = Files.createTempFile("mpv-engine-", ".srt")
        try {
            Files.writeString(subtitle, "1\n00:00:00,000 --> 00:00:04,000\nHello\n")
            val playing = CountDownLatch(1)
            engine.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    if (state.loaded && state.tracks.any { it.kind == TrackKind.SUBTITLE && it.external }) playing.countDown()
                }
            })
            // No core yet: both wait for the video output, the second replacing the first.
            val first = engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            engine.addSubtitle(subtitle.toString(), "Hello", "en")
            engine.load(LoadRequest(url = "$file.next", options = OPTIONS.copy(demuxerMaxBytes = -1)))
            engine.startWithoutWindow()
            assertTrue(playing.await(20, TimeUnit.SECONDS), "never played with its subtitle: ${engine.currentState}")
            assertEquals(first, engine.currentState.loadId)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(subtitle)
        }
    }

    /**
     * The Passthrough setting in mpv's options: on, `audio-spdif` names every format mpv wraps for a receiver, from the
     * core's start when set before it, and goes back to mpv's default while the audio must be decoded (normalized,
     * mixed down to stereo, played at another speed than 1) and returns after; a 5.1 mix only shapes decoded audio and
     * leaves it. Off, mpv's default. `audio-exclusive` stays off throughout: it would open decoded audio exclusively too,
     * around the system's mixer.
     */
    @Test
    fun passthroughSetsMpvsOptionsAndStepsAsideWhileTheAudioMustBeDecoded() {
        val on = mapOf("audio-spdif" to "ac3,eac3,dts,dts-hd,truehd", "audio-exclusive" to "no")
        val off = mapOf("audio-spdif" to "", "audio-exclusive" to "no")
        fun options() = engine.properties(listOf("audio-spdif", "audio-exclusive"))
        engine.setAudioPassthrough(true)
        engine.startWithoutWindow()
        assertEquals(on, options(), "set before the core")
        engine.setAudioNormalization(true)
        assertEquals(off, options(), "normalized")
        engine.setAudioNormalization(false)
        assertEquals(on, options(), "normalized no more")
        engine.setAudioChannels(AudioChannels.STEREO)
        assertEquals(off, options(), "mixed down to stereo")
        engine.setAudioChannels(AudioChannels.SURROUND_51)
        assertEquals(on, options(), "mixed down to 5.1")
        engine.setSpeed(1.5)
        assertEquals(off, options(), "at 1.5×")
        engine.setSpeed(1.0)
        assertEquals(on, options(), "at 1×")
        engine.setAudioPassthrough(false)
        assertEquals(off, options(), "the setting off")
        engine.setAudioNormalization(true)
        engine.setAudioPassthrough(true)
        assertEquals(off, options(), "turned on while normalized")
        engine.setAudioNormalization(false)
        assertEquals(on, options(), "then normalized no more")
    }

    /** Passthrough offers what the output takes undecoded, asked again for an output picked while it plays. */
    @Test
    fun passthroughFollowsTheFormatsOfTheOutput() {
        val formats = mapOf("auto" to listOf("ac3", "eac3"), "pipewire/hdmi" to listOf("ac3", "eac3", "dts", "truehd"))
        val output = MpvPlayerEngine(WINDOWLESS.toBuilder().apply { passthroughCodecs = { formats[it].orEmpty() } }.build(), WindowlessHost())
        try {
            fun spdif() = output.properties(listOf("audio-spdif"))["audio-spdif"]
            output.setAudioPassthrough(true)
            output.startWithoutWindow()
            assertEquals("ac3,eac3", spdif(), "the system's output")
            output.setAudioDevice("pipewire/hdmi")
            assertEquals("ac3,eac3,dts,truehd", spdif(), "a receiver picked")
            output.setAudioDevice("pipewire/headphones")
            assertEquals("", spdif(), "an output that takes none")
        } finally {
            output.release()
            output.awaitReleased(10.seconds)
        }
    }

    /**
     * The channel limit's fold and the loudness filter in mpv's properties: the stereo limit sets swresample's center
     * mix level for the center boost and the fold's normalization, the 5.1 limit no center boost, the original resets
     * both; normalization is the loudnorm chain in `af`, off an empty `af`.
     */
    @Test
    fun theChannelLimitFoldAndTheLoudnessFilterLandInMpvsProperties() {
        val names = listOf("audio-channels", "audio-swresample-o", "audio-normalize-downmix", "af")
        engine.startWithoutWindow()
        engine.setAudioChannels(AudioChannels.STEREO, Downmix(centerBoostDb = 9, normalize = true))
        engine.setAudioNormalization(true)
        val stereo = engine.properties(names)
        println("stereo limit, normalized: $stereo")
        assertEquals("stereo", stereo["audio-channels"])
        assertEquals("center_mix_level=1.9953", stereo["audio-swresample-o"])
        assertEquals("yes", stereo["audio-normalize-downmix"])
        assertEquals(LOUDNESS_NORMALIZATION_FILTER, stereo["af"])
        engine.setAudioChannels(AudioChannels.SURROUND_51, Downmix(centerBoostDb = 9, normalize = false))
        engine.setAudioNormalization(false)
        val surround = engine.properties(names)
        println("5.1 limit: $surround")
        assertEquals(mapOf("audio-channels" to "stereo,5.1", "audio-swresample-o" to "", "audio-normalize-downmix" to "no", "af" to ""), surround)
        engine.setAudioChannels(AudioChannels.ORIGINAL, Downmix())
        assertEquals("auto-safe", engine.properties(names)["audio-channels"])
    }

    /**
     * With the setting on, a Dolby Digital track plays on this machine's own audio output, whatever that takes: mpv
     * opens the output with the bitstream where it takes one, and decodes where it refuses it (no receiver), so the
     * playback goes on either way. The track is silent, the decoded audio muted; the output and its format are printed.
     */
    @Test
    fun aDolbyTrackPlaysOnThisMachinesOutputWithPassthroughOn() {
        val file = silentAc3()
        val output = MpvPlayerEngine(MpvEngineOptions { extraOptions = mapOf("vo" to "null", "mute" to "yes") }, WindowlessHost())
        try {
            val error = AtomicReference<EngineError?>()
            val played = CountDownLatch(1)
            output.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    state.error?.let(error::set)
                    if (state.error != null || state.positionSeconds >= 2.5) played.countDown()
                }
            })
            output.setAudioPassthrough(true)
            output.startWithoutWindow()
            output.load(LoadRequest(url = file.toString(), options = OPTIONS))
            val reached = played.await(20, TimeUnit.SECONDS)
            val audio = output.properties(listOf("current-ao", "audio-out-params/format", "audio-spdif", "audio-exclusive"))
            println("passthrough on this machine's output: $audio, position ${output.currentState.positionSeconds} s")
            assertTrue(reached && error.get() == null, "no 2.5 s played within 20 s: error ${error.get()}, $audio, state ${output.currentState}")
            assertNotNull(audio["audio-out-params/format"], "the audio output never opened: $audio")
        } finally {
            output.release()
            output.awaitReleased(10.seconds)
            Files.deleteIfExists(file)
        }
    }

    /** A silent AC-3 file, [frames] frames of 1536 samples at 48 kHz: 4.8 s by default. */
    private fun silentAc3(frames: Int = 150): Path {
        val frame = SILENT_AC3_FRAME.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val file = Files.createTempFile("silent", ".ac3")
        Files.write(file, ByteArray(frame.size * frames) { frame[it % frame.size] })
        return file
    }

    /**
     * mpv that couldn't start fails the load waiting for it and every later one (a retry, the next stream), each of
     * which would otherwise wait for an mpv that never comes.
     */
    @Test
    fun mpvThatCouldNotStartFailsEveryLoad() = assertEveryLoadFails(WindowlessHost(failure = "no display"))

    /** A video output that couldn't start fails the load waiting for it and every later one. */
    @Test
    fun aVideoOutputThatCouldNotStartFailsEveryLoad() = assertEveryLoadFails(WindowlessHost(bindError = "no GL context"))

    /** A video output that stops working during a playback (a frame it can't render) fails it and every later load. */
    @Test
    fun aVideoOutputFailingDuringPlaybackFailsItAndEveryLaterLoad() {
        val file = silentAc3()
        val host = WindowlessHost()
        val failing = MpvPlayerEngine(WINDOWLESS, host)
        try {
            val reports = Reports()
            failing.setListener(reports)
            failing.startWithoutWindow()
            val first = failing.load(LoadRequest(url = file.toString(), options = OPTIONS))
            reports.await("the file loaded") { it.loadId == first && it.loaded }
            checkNotNull(host.onVideoReady)("framebuffer incomplete")
            reports.await("the playing file's error") { it.loadId == first && it.error != null }
            val next = failing.load(LoadRequest(url = file.toString(), options = OPTIONS))
            reports.await("the next load's error") { it.loadId == next && it.error != null }
        } finally {
            failing.release()
            failing.awaitReleased(10.seconds)
            Files.deleteIfExists(file)
        }
    }

    /**
     * What fails on the engine's thread as it hands out mpv's events (here the listener, as the file loads) is logged
     * and the thread goes on: else the playback, and every later call, would stop with it.
     */
    @Test
    fun aListenerFailingOnAnEventLeavesTheEngineRunning() {
        val file = silentAc3()
        try {
            val thrown = CountDownLatch(1)
            engine.setListener(object : PlayerEngineListener {
                override fun onState(state: EngineState) {
                    if (state.loaded && thrown.count > 0) {
                        thrown.countDown()
                        error("the listener failed")
                    }
                }
            })
            engine.startWithoutWindow()
            engine.load(LoadRequest(url = file.toString(), options = OPTIONS))
            assertTrue(thrown.await(20, TimeUnit.SECONDS), "never loaded: ${engine.currentState}")
            assertEquals(file.toString(), engine.properties(listOf("path"))["path"], "the engine's thread stopped")
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /**
     * An HLS stream opened by its demuxer's name, as its address and type don't tell FFmpeg's probe what it is, takes
     * external subtitles: one added before its file opened and one after.
     */
    @Test
    fun aStreamOpenedByItsDemuxersNameTakesExternalSubtitles() {
        val audio = silentAc3()
        val subtitle = Files.createTempFile("external", ".srt")
        fun serve(path: String, type: String, body: ByteArray) = server.createContext(path) { exchange ->
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:5\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:4.8,\naudio.ac3\n#EXT-X-ENDLIST\n"
        // The playlist's connection stays open while the segment is asked for on another.
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        serve("/play", "application/octet-stream", playlist.encodeToByteArray())
        serve("/audio.ac3", "audio/ac3", Files.readAllBytes(audio))
        server.start()
        try {
            Files.writeString(subtitle, "1\n00:00:00,000 --> 00:00:02,000\nHello\n")
            val reports = Reports()
            engine.setListener(reports)
            engine.startWithoutWindow()
            val url = "http://127.0.0.1:${server.address.port}/play"
            val id = engine.load(LoadRequest(url = url, options = OPTIONS, demuxerFormat = "hls"))
            engine.addSubtitle(subtitle.toString(), "before", "en")
            fun EngineState.has(title: String) = loadId == id && tracks.any { it.kind == TrackKind.SUBTITLE && it.title == title }
            reports.await("the subtitle added before the file opened") { it.has("before") }
            assertEquals("hls", engine.properties(listOf("file-format"))["file-format"])
            engine.addSubtitle(subtitle.toString(), "after", "en")
            reports.await("the subtitle added after it") { it.has("after") }
        } finally {
            Files.deleteIfExists(audio)
            Files.deleteIfExists(subtitle)
        }
    }

    /**
     * An HLS stream's subtitle line shows once after a seek back to before it, which reads the line again. mpv tells a
     * text line it decoded before by its byte position, which an HLS demuxer's packets don't carry, so each pass over
     * the line added a copy (mpv-build's mpv carries the fix).
     */
    @Test
    fun anHlsSubtitleLineShowsOnceAfterASeekBackOverIt() {
        val dir = Files.createTempDirectory("hls")
        val audio = silentAc3()
        try {
            Files.copy(audio, dir.resolve("audio.ac3"))
            Files.writeString(dir.resolve("subs.vtt"), "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello\n")
            for ((name, segment) in listOf("audio" to "audio.ac3", "subs" to "subs.vtt")) {
                Files.writeString(
                    dir.resolve("$name.m3u8"),
                    "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:5\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:4.8,\n$segment\n#EXT-X-ENDLIST\n",
                )
            }
            val master = dir.resolve("master.m3u8")
            Files.writeString(
                master,
                "#EXTM3U\n" +
                    "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,AUTOSELECT=YES,URI=\"subs.m3u8\"\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"ac-3\",SUBTITLES=\"subs\"\naudio.m3u8\n",
            )
            val reports = Reports()
            engine.setListener(reports)
            engine.startWithoutWindow()
            val id = engine.load(LoadRequest(url = master.toString(), options = OPTIONS))
            val loaded = reports.await("the stream's subtitle track") { it.loadId == id && it.tracks.any { t -> t.kind == TrackKind.SUBTITLE } }
            engine.selectTrack(TrackKind.SUBTITLE, loaded.tracks.first { it.kind == TrackKind.SUBTITLE }.id)
            fun shown() = engine.properties(listOf("sub-text"))["sub-text"]
            reports.await("on the line") { it.loadId == id && it.positionSeconds in 1.6..2.8 }
            assertEquals("Hello", shown(), "the first pass")
            reports.await("past the line") { it.loadId == id && it.positionSeconds >= 3.3 }
            engine.seek(0.5, exact = true)
            reports.await("back on the line") { it.loadId == id && it.positionSeconds in 1.6..2.8 }
            assertEquals("Hello", shown(), "after the seek back")
        } finally {
            Files.deleteIfExists(audio)
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * A live stream over plain HTTP whose server closes every two seconds plays on: each close is buffering, at least a
     * second long, and never the file's end; the volume and the viewer's pause stay. A stop is the last request. The
     * server then closes at once, and the end comes after the sixth try.
     */
    @Test
    fun aLiveStreamItsServerClosesIsLoadedAgainUntilStoppedOrGivenUp() {
        val file = silentAc3(frames = 63)
        val requests = CopyOnWriteArrayList<Long>()
        val open = AtomicBoolean(true)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/live") { exchange ->
            requests += System.nanoTime()
            if (open.get()) {
                // No length: a body that ends when the server closes it.
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { Files.copy(file, it) }
            } else {
                exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            val states = CopyOnWriteArrayList<EngineState>()
            val reports = Reports()
            engine.setListener { state ->
                states += state
                reports.onState(state)
            }
            engine.setVolume(40.0)
            engine.startWithoutWindow()
            val request = LoadRequest(url = "http://127.0.0.1:${server.address.port}/live", options = OPTIONS, live = true)
            val id = engine.load(request)
            repeat(3) { n ->
                reports.await("play ${n + 1}") { it.loadId == id && it.loaded && !it.buffering && it.positionSeconds > 1 }
                reports.await("end ${n + 1}") { it.loadId == id && it.loaded && it.buffering }
            }
            reports.await("play 4") { it.loaded && !it.buffering }
            engine.setPaused(true)
            reports.await("the viewer's pause") { it.paused }
            assertFalse(states.any { it.eof || it.error != null }, "an end showed")
            assertFalse(states.dropLast(1).any { it.paused }, "mpv paused at an end")
            assertEquals(40.0, engine.currentState.volume)
            assertTrue(requests.zipWithNext().all { (a, b) -> b - a > TimeUnit.SECONDS.toNanos(1) }, "$requests")
            engine.setPaused(false)
            reports.await("the next end") { it.loaded && it.buffering }
            engine.stop()
            reports.await("the stop") { !it.buffering }
            val stopped = requests.size
            Thread.sleep(2_500)
            assertEquals(stopped, requests.size, "a stopped stream is let go")

            val second = engine.load(request)
            reports.await("play") { it.loadId == second && it.loaded && !it.buffering && it.positionSeconds > 1 }
            open.set(false)
            requests.clear()
            reports.await("the end's reload") { it.loadId == second && it.buffering }
            val error = reports.await("the error after six tries", 30) { it.loadId == second && it.error != null }.error
            assertEquals(404, error?.httpStatus)
            assertEquals(6, requests.size)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /**
     * The user's mpv.conf as mpv reads a config file: a flag, an inline comment, repeated shader lines (the app's
     * shaders go after them and leave them there), and profiles applied only while their `profile-cond` holds.
     */
    @Test
    fun theUsersMpvConfIsReadAsMpvReadsAConfigFile() {
        val file = silentAc3()
        val spaced = file.resolveSibling("conf shader.hook").toString()
        val plain = file.resolveSibling("conf-shader.glsl").toString()
        val app = file.resolveSibling("app-shader.glsl").toString()
        val conf = listOf(
            "deband=no",
            "deband-iterations=4 # strong",
            "no-sub-visibility",
            "glsl-shader=\"$spaced\"",
            "glsl-shader=$plain",
            "",
            "[Silent AC-3]",
            "profile-cond=get(\"audio-codec-name\") == \"ac3\"",
            "profile-restore=copy",
            "deband=yes",
            "",
            "[Never]",
            "profile-cond=false",
            "deband-grain=7",
        ).joinToString("\n")
        val configured = MpvPlayerEngine(WINDOWLESS.toBuilder().apply { userConfig = MpvUserConfig.of(conf) }.build(), WindowlessHost())
        try {
            val reports = Reports()
            configured.setListener(reports)
            configured.startWithoutWindow()
            val id = configured.load(LoadRequest(url = file.toString(), options = OPTIONS))
            fun value(name: String) = configured.properties(listOf(name))[name]
            reports.await("the profile its condition holds for applied") { it.loadId == id && value("deband") == "yes" }
            assertEquals("4", value("deband-iterations"))
            assertEquals("no", value("sub-visibility"))
            assertTrue(value("deband-grain")?.toDouble() != 7.0, "the profile whose condition doesn't hold: ${value("deband-grain")}")
            // The engine's thread takes the shaders before it reads the list.
            configured.setShaders(listOf(app))
            assertEquals(listOf(spaced, plain, app), shaders(value("glsl-shaders")))
            configured.setShaders(emptyList())
            assertEquals(listOf(spaced, plain), shaders(value("glsl-shaders")))
        } finally {
            configured.release()
            configured.awaitReleased(10.seconds)
            Files.deleteIfExists(file)
        }
    }

    /**
     * Malformed lines of the user's mpv.conf are mpv's to refuse as it reads the file, in the engine's log, and the
     * file plays.
     */
    @Test
    fun malformedLinesOfTheUsersMpvConfLeaveTheFilePlaying() {
        val file = silentAc3()
        val conf = listOf(
            "vd-lavc-o=nonsense",
            "volume-max=nonsense",
            "cache=nonsense",
            "hwdec=nonsense",
            "audio-device=nonsense",
            "include=/nonexistent/mpv.conf",
        ).joinToString("\n")
        val lines = CopyOnWriteArrayList<String>()
        val options = WINDOWLESS.toBuilder().apply {
            userConfig = MpvUserConfig.of(conf)
            log = EngineLog({ _, _, message, _ -> lines += message })
        }.build()
        val configured = MpvPlayerEngine(options, WindowlessHost())
        try {
            val reports = Reports()
            configured.setListener(reports)
            configured.startWithoutWindow()
            val id = configured.load(LoadRequest(url = file.toString(), options = OPTIONS))
            reports.await("the file to play") { it.loadId == id && it.loaded && it.positionSeconds > 0.5 }
            assertTrue(lines.any { "vd-lavc-o" in it }, "the log: $lines")
        } finally {
            configured.release()
            configured.awaitReleased(10.seconds)
            Files.deleteIfExists(file)
        }
    }

    /**
     * The filter, the channels and the passthrough the user's mpv.conf sets stay through the audio settings, the filter
     * also where a line adds it to the list; the speed is the player's.
     */
    @Test
    fun theUsersAudioLinesStayThroughTheAudioSettings() {
        for (filter in listOf("af=format=s16", "af-add=format=s16")) audioLinesStay("$filter\naudio-channels=mono\naudio-spdif=ac3")
    }

    private fun audioLinesStay(conf: String) {
        val names = listOf("af", "audio-channels", "audio-spdif")
        val configured = MpvPlayerEngine(WINDOWLESS.toBuilder().apply { userConfig = MpvUserConfig.of(conf) }.build(), WindowlessHost())
        try {
            configured.startWithoutWindow()
            val own = configured.properties(names)
            assertEquals("mono", own["audio-channels"])
            assertEquals("ac3", own["audio-spdif"])
            assertTrue(own["af"].orEmpty().startsWith("format"), "$own")
            configured.setAudioPassthrough(true)
            configured.setAudioPassthrough(false)
            assertEquals(own, configured.properties(names), "passthrough")
            configured.setAudioNormalization(true)
            configured.setAudioChannels(AudioChannels.STEREO, Downmix())
            configured.setSpeed(1.5)
            assertEquals(own, configured.properties(names), "set")
            assertEquals(1.5, configured.properties(listOf("speed"))["speed"]?.toDouble())
            configured.setAudioNormalization(false)
            configured.setAudioChannels(AudioChannels.ORIGINAL, Downmix())
            assertEquals(own, configured.properties(names), "reset")
        } finally {
            configured.release()
            configured.awaitReleased(10.seconds)
        }
    }

    /** mpv's `glsl-shaders` as its paths: the list's separator is `;` on Windows, `:` elsewhere. */
    private fun shaders(list: String?): List<String> =
        list.orEmpty().split(if (System.getProperty("os.name").startsWith("Windows")) ';' else ':').filter { it.isNotEmpty() }

    /** Two loads in turn on an engine with [host], each failing. */
    private fun assertEveryLoadFails(host: WindowlessHost) {
        val failing = MpvPlayerEngine(WINDOWLESS, host)
        try {
            val reports = Reports()
            failing.setListener(reports)
            failing.startWithoutWindow()
            for (n in 1..2) {
                val id = failing.load(LoadRequest(url = "/missing.mkv", options = OPTIONS))
                reports.await("load $n's error") { it.loadId == id && it.error != null }
            }
        } finally {
            failing.release()
            failing.awaitReleased(10.seconds)
        }
    }

    /** A test certificate authority and server certificates it signs, made with the JDK's keytool in [dir]. */
    private class TestCertificates(private val dir: Path) {
        private val store = dir.resolve("ca.p12")

        /** The authority's certificate as PEM: a `tls-ca-file`. */
        val authority: Path = dir.resolve("ca.pem")

        init {
            keytool("-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=Engine Test CA", "-ext", "bc:c", "-validity", "2", "-keystore", "$store")
            keytool("-exportcert", "-rfc", "-alias", "ca", "-keystore", "$store", "-file", "$authority")
        }

        /** A server's TLS context: its key and a certificate the authority signed for [san] (keytool's `san=` value). */
        fun server(name: String, san: String): SSLContext {
            val keys = dir.resolve("$name.p12")
            val request = dir.resolve("$name.csr")
            val certificate = dir.resolve("$name.pem")
            keytool("-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=$name", "-keystore", "$keys")
            keytool("-certreq", "-alias", "server", "-keystore", "$keys", "-file", "$request")
            keytool("-gencert", "-rfc", "-alias", "ca", "-keystore", "$store", "-infile", "$request", "-outfile", "$certificate", "-ext", "san=$san", "-validity", "2")
            keytool("-importcert", "-noprompt", "-alias", "ca", "-file", "$authority", "-keystore", "$keys")
            keytool("-importcert", "-alias", "server", "-file", "$certificate", "-keystore", "$keys")
            val serverKeys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(keys).use { load(it, PASSWORD.toCharArray()) } }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(serverKeys, PASSWORD.toCharArray()) }
            return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }

        private fun keytool(vararg args: String) {
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val process = ProcessBuilder(listOf(keytool, *args, "-storetype", "PKCS12", "-storepass", PASSWORD)).redirectErrorStream(true).start()
            val output = process.inputStream.readAllBytes().decodeToString()
            check(process.waitFor() == 0) { "keytool ${args.first()}: $output" }
        }

        private companion object {
            const val PASSWORD = "engine-test"
        }
    }

    /** The states an engine publishes, in order. */
    private class Reports : PlayerEngineListener {
        private val states = LinkedBlockingQueue<EngineState>()

        override fun onState(state: EngineState) {
            states += state
        }

        /** The first state from now on that [matches], within [seconds]. */
        fun await(what: String, seconds: Long = 20, matches: (EngineState) -> Boolean): EngineState {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (true) {
                val state = states.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: fail("$what: none within $seconds s")
                if (matches(state)) return state
            }
        }
    }

    /**
     * A release ends released only once mpv's core is destroyed: a video output that never lets go of the core leaves
     * the release abandoned (the core alive), never released, so the app keeps the window.
     */
    @Test
    fun aReleaseIsReleasedOnlyOnceTheVideoOutputLetGoOfTheCore() {
        val stuck = MpvPlayerEngine(WINDOWLESS, WindowlessHost(unbinds = false))
        stuck.startWithoutWindow()
        engine.startWithoutWindow()
        assertNotNull(stuck.properties(listOf("pause"))["pause"], "a core is running")
        assertNotNull(engine.properties(listOf("pause"))["pause"], "a core is running")
        assertEquals(ReleaseOutcome.PENDING, engine.awaitReleased(0.seconds), "before release")
        stuck.release()
        engine.release()
        assertEquals(ReleaseOutcome.ABANDONED, stuck.awaitReleased(10.seconds))
        assertEquals(ReleaseOutcome.RELEASED, engine.awaitReleased(10.seconds))
    }

    /**
     * `vo=null` needs no window: nothing to attach or let go of. [failure] fails mpv's start (the host's options),
     * [bindError] the video output as it binds; [onVideoReady] is the engine's, once bound. [unbinds] false: a host
     * that never lets go of the core (stuck in a driver call).
     */
    private class WindowlessHost(
        private val failure: String? = null,
        private val bindError: String? = null,
        private val unbinds: Boolean = true,
    ) : VideoHost {
        override val hardwareDecoder = HardwareDecoder.LINUX
        @Volatile var onVideoReady: ((String?) -> Unit)? = null

        override fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit) = onReady()

        override fun options(): Map<String, String> {
            failure?.let(::error)
            return emptyMap()
        }

        override fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit) {
            this.onVideoReady = onVideoReady
            onVideoReady(bindError)
        }

        override fun unbind(core: MpvCore) = Unit

        override fun awaitUnbound(): Boolean = unbinds

        override fun close() = true

        @Composable
        override fun Content(window: DirectCompositionWindowScope, modifier: Modifier) = Unit
    }

    private companion object {
        val WINDOWLESS = MpvEngineOptions { extraOptions = mapOf("vo" to "null", "ao" to "null") }

        /** A file's options with hardware decoding on and mpv's own cache. */
        val OPTIONS = PlaybackOptions.of(hardwareDecoding = true, cacheMegabytes = null, decoder = HardwareDecoder.LINUX)

        /** One AC-3 frame of stereo silence at 48 kHz and 32 kb/s (FFmpeg's encoder): every frame of a silent track. */
        const val SILENT_AC3_FRAME =
            "0b773f11004043e106f00108080821010104571f3e7cf9f3e7cf9f3e7cfbfe757cf9f3e7cf9f3e7cf8ff9d5f3e7cf9f3e7cf9f3e32fede" +
                "4c99200000f1e35ad680035ac3000000078f1ad6b4001ad6180000003c78d6b5a000d6b0c0000001e3c6b5ad0006b5860000000f1e35" +
                "ad680035ac3000000078f1ad6b4001ad60e48e"
    }
}
