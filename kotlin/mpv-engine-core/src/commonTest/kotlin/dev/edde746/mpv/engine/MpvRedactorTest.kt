package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** All keys below are made up; they only have the shape of real ones. */
class MpvRedactorTest {
    private val accountToken = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
    private val uuidKey = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJwbGF5ZXIifQ.c2lnbmF0dXJlLW5vdC1yZWFs"

    @Test
    fun urlsKeepOnlyTheirOrigin() {
        assertEquals(
            "GET https://addon.example/… failed",
            MpvRedactor.DEFAULT.redact("GET https://addon.example/key=$accountToken|sort=size/stream/movie/tt0111161.json failed"),
        )
        assertEquals("see https://example.com/… and http://127.0.0.1:11470/…", MpvRedactor.DEFAULT.redact("see https://user:pass@example.com and http://127.0.0.1:11470/x?token=1"))
        assertEquals("(https://download.example.com/…)", MpvRedactor.DEFAULT.redact("(https://download.example.com/d/ABC/file.mkv#t=1)"))
        assertEquals("https://media.example and https://media.example/", MpvRedactor.DEFAULT.redact("https://media.example and https://media.example/"))
        assertEquals("magnet:…", MpvRedactor.DEFAULT.redact("magnet:?xt=example"))
    }

    /** Paths as mpv logs them (local files, quoted file names, its config and cache paths). */
    @Test
    fun homeDirectoriesLoseTheAccountName() {
        val named = listOf(
            "Deleted subtitles: /Users/jane/Movies/Player/subs" to "Deleted subtitles: ~/Movies/Player/subs",
            "Opening failed: '/Users/jane.doe/Downloads/a.mkv'" to "Opening failed: '~/Downloads/a.mkv'",
            "config at /home/jane/.config/mpv/mpv.conf" to "config at ~/.config/mpv/mpv.conf",
            "config at /var/home/jane/.config/mpv/mpv.conf" to "config at ~/.config/mpv/mpv.conf",
            "{\"path\":\"/home/jane\"}" to "{\"path\":\"~\"}",
            """reading C:\Users\Jane Doe\AppData\Roaming\mpv\mpv.conf""" to """reading ~\AppData\Roaming\mpv\mpv.conf""",
            "open c:/users/jane doe/Videos/a.mkv" to "open ~/Videos/a.mkv",
            """{"dir":"D:\\Users\\Jane\\Videos"}""" to """{"dir":"~\\Videos"}""",
            """loadfile C\:/Users/Jane/Videos/a.mkv""" to "loadfile ~/Videos/a.mkv",
        )
        for ((line, redacted) in named) assertEquals(redacted, MpvRedactor.DEFAULT.redact(line))

        val notHomes = listOf(
            "GET /api/v2/home/users/switch",
            "/Users/Shared/Player/cache",
            "/storage/emulated/0/Movies/Player/a.mkv",
        )
        for (line in notHomes) assertEquals(line, MpvRedactor.DEFAULT.redact(line))
    }

    /** mpv's and FFmpeg's log lines as the engines get them (mpv `stream.c`, `loadfile.c`; FFmpeg `hls.c`, `http.c`). */
    @Test
    fun mpvLogLinesKeepNoKey() {
        // A key with no recognisable shape: no key pattern knows it, only its place in the URL gives it away.
        val key = "fakeAccountKey42"
        val lines = listOf(
            "Failed to open https://addon.example/resolve/$key/0123456789abcdef0123456789abcdef01234567/null/0/Example.Film.mkv."
                to "Failed to open https://addon.example/….",
            "Can not open external file https://subs.example.com/sub.srt?apikey=$key."
                to "Can not open external file https://subs.example.com/….",
            "Error when loading first segment 'https://cdn.example.com/hls/$key/seg0.ts'"
                to "Error when loading first segment 'https://cdn.example.com/…'",
            "parse_playlist error Server returned 403 Forbidden (access denied) [https://cdn.example.com/$key/index.m3u8]"
                to "parse_playlist error Server returned 403 Forbidden (access denied) [https://cdn.example.com/…]",
            // File names in stream URLs keep their apostrophes, and the URL goes on after one.
            "Failed to open https://cdn.example.com/dl/Bob's.Example.Film.2001.mkv?k=$key."
                to "Failed to open https://cdn.example.com/….",
            "Opening 'https://cdn.example.com/Bob's.Example.Film/$key/seg0.ts' for reading"
                to "Opening 'https://cdn.example.com/…' for reading",
            "https: HTTP error 403 Forbidden" to "https: HTTP error 403 Forbidden",
        )
        for ((line, redacted) in lines) assertEquals(redacted, MpvRedactor.DEFAULT.redact(line))
    }

    @Test
    fun keyShapesAreRemovedFromFreeText() {
        assertEquals("account …, uuid …, jwt …", MpvRedactor.DEFAULT.redact("account $accountToken, uuid $uuidKey, jwt $jwt"))
        assertEquals("key=…|sort=size, apikey: …, \"token\":\"…\"", MpvRedactor.DEFAULT.redact("key=abc123|sort=size, apikey: s3cr3t, \"token\":\"xyz\""))
        assertEquals("Authorization: …", MpvRedactor.DEFAULT.redact("Authorization: Bearer abc.def-ghi"))
        assertEquals("auth Bearer …", MpvRedactor.DEFAULT.redact("auth Bearer abc.def-ghi"))
        assertEquals("hash …", MpvRedactor.DEFAULT.redact("hash 0123456789abcdef0123456789abcdef01234567"))
        assertEquals("token …", MpvRedactor.DEFAULT.redact("token Zx9Qm2Lp8Rt4Vw6Yb1Nc3Hd5Jf7Kg0Ms"))
    }

    /**
     * A credential header loses its whole value, whatever its scheme, in each form a line carries it: mpv's echoes of
     * `http-header-fields` (its property write, a per-file option, a loadfile's arguments, the command line), FFmpeg's
     * and curl's request and response traces, JSON, and a query parameter.
     */
    @Test
    fun credentialHeadersLoseTheirWholeValue() {
        val lines = listOf(
            "Cookie: sid=s3cretA; theme=dark" to "Cookie: …",
            "http: header='Set-Cookie: sid=s3cretB; Path=/; HttpOnly'" to "http: header='Set-Cookie: …'",
            "Authorization: Digest username=\"u\", realm=\"media\", nonce=\"s3cretC\", uri=\"/a.mkv\", response=\"s3cretD\""
                to "Authorization: …\"",
            "Proxy-Authorization: Negotiate s3cretE" to "Proxy-Authorization: …",
            "X-Plex-Token: s3cretF" to "X-Plex-Token: …",
            "x-mediabrowser-token: s3cretG" to "x-mediabrowser-token: …",
            "X-Api-Key: s3cretH\nnext line" to "X-Api-Key: …\nnext line",
            "GET /library/parts/1/file.mkv?X-Plex-Token=s3cretI&download=1 HTTP/1.1"
                to "GET /library/parts/1/file.mkv?X-Plex-Token=…&download=1 HTTP/1.1",
            "Failed to open https://plex.example:32400/library/parts/1/file.mkv?X-Plex-Token=s3cretJ."
                to "Failed to open https://plex.example:32400/….",
            """Set property: http-header-fields="User-Agent: Player/1,Referer: https://media.example/a,Authorization: Digest username=\"u\"\, response=\"s3cretK\",Cookie: sid=s3cretL,X-Plex-Token: s3cretM" -> 1"""
                to """Set property: http-header-fields="User-Agent: Player/1,Referer: https://media.example/…,Authorization: …,Cookie: …,X-Plex-Token: …" -> 1""",
            """Setting option 'http-header-fields' = 'X-Emby-Authorization: MediaBrowser Client="Player"\, Token="s3cretN",X-Device: Mac17\,9' (flags = 16)"""
                to """Setting option 'http-header-fields' = 'X-Emby-Authorization: …",X-Device: Mac17\,9' (flags = 16)""",
            """Run command: loadfile, flags=64, args=[url="https://media.example/a.mkv", flags="replace", index="-1", options="http-header-fields=Cookie: sid=s3cretO"]"""
                to """Run command: loadfile, flags=64, args=[url="https://media.example/…", flags="replace", index="-1", options="http-header-fields=Cookie: …"]""",
            "--http-header-fields=X-Api-Key: s3cretP,Accept: */*" to "--http-header-fields=X-Api-Key: …,Accept: */*",
            """{"Authorization":"Basic s3cretQ","Accept":"*/*"}""" to """{"Authorization":"…","Accept":"*/*"}""",
        )
        for ((line, redacted) in lines) assertEquals(redacted, MpvRedactor.DEFAULT.redact(line))

        val kept = listOf("User-Agent: Player/1.0 (Mac17,9)", "X-Device: Mac", "the cookie jar is empty", "Authorization failed")
        for (line in kept) assertEquals(line, MpvRedactor.DEFAULT.redact(line))
    }

    /** An app adds its own credential headers to the default ones; a name that isn't one is refused. */
    @Test
    fun anAppsOwnCredentialHeadersAreRedactedToo() {
        val line = "X-Signature: s3cretR, Cookie: sid=s3cretS"
        assertEquals("X-Signature: s3cretR, Cookie: …", MpvRedactor.DEFAULT.redact(line))
        assertEquals("X-Signature: …, Cookie: …", MpvRedactor(MpvRedactor.CREDENTIAL_HEADERS + "X-Signature").redact(line))
        assertFailsWith<IllegalArgumentException> { MpvRedactor(setOf("X Signature")) }
    }

    @Test
    fun ordinaryTextIsKept() {
        val text = "Loaded 49 items in 120 ms: tt0111161 S01E02 " +
            "Example.Film.1994.UHD.BluRay.2160p.DTS-HD.MA.5.1.DV.HEVC.HYBRID.REMUX-NOVA.mkv 54.33 GB " +
            "videoHash 8e245d9679d31e12, group a|4k|BluRay REMUX|hevc|DV"
        assertEquals(text, MpvRedactor.DEFAULT.redact(text))
    }

    @Test
    fun anEngineLogHandsItsLoggerOnlyRedactedLines() {
        val lines = mutableListOf<String>()
        EngineLog({ _, _, message, _ -> lines += message }).w("test") { "Failed to open https://cdn.example/a.mkv?api_key=s3cr3t" }
        assertEquals(listOf("Failed to open https://cdn.example/…"), lines)
    }

    /** A logger that throws costs the line its app logger, never the engine thread that logged it. */
    @Test
    fun aThrowingLoggerDoesNotThrowIntoTheEngine() {
        var calls = 0
        val log = EngineLog({ _, _, _, _ ->
            calls++
            error("the app's logger broke")
        })
        log.e("test") { "first" }
        log.i("test") { "second" }
        assertEquals(2, calls)
    }

    /** A redactor that throws costs the line the app's redaction, never the redaction or the engine thread. */
    @Test
    fun aThrowingRedactorFallsBackToTheDefault() {
        val lines = mutableListOf<String>()
        val log = EngineLog({ _, _, message, _ -> lines += message }, redact = { error("the app's redactor broke") })
        log.w("test") { "Cookie: sid=s3cretT" }
        assertEquals(listOf("Cookie: …"), lines)
        assertEquals("Failed to open https://cdn.example/…", log.redact("Failed to open https://cdn.example/a.mkv"))
    }

    /** The logger gets a redacted copy of a throwable: its message and its causes' lose their credentials. */
    @Test
    fun anEngineLogHandsItsLoggerOnlyRedactedThrowables() {
        val errors = mutableListOf<Throwable?>()
        val cause = IllegalArgumentException("Cookie: sid=s3cretU")
        val thrown = IllegalStateException("Failed to open https://cdn.example/a.mkv?token=s3cretV", cause)
        EngineLog({ _, _, _, error -> errors += error }).e("test", thrown) { "load failed" }

        val logged = errors.single()!!
        assertNotSame(thrown, logged)
        assertEquals("Failed to open https://cdn.example/…", logged.message)
        assertEquals("Cookie: …", logged.cause?.message)
        val trace = logged.stackTraceToString()
        assertFalse("s3cret" in trace, trace)
        assertTrue(logged.toString().endsWith("IllegalStateException: Failed to open https://cdn.example/…"), logged.toString())
        assertTrue("IllegalArgumentException: Cookie: …" in trace, trace)
    }
}
