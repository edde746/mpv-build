package com.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** All keys below are made up; they only have the shape of real ones. */
class MpvRedactorTest {
    private val accountToken = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
    private val uuidKey = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJwbGF5ZXIifQ.c2lnbmF0dXJlLW5vdC1yZWFs"

    @Test
    fun urlsKeepOnlyTheirOrigin() {
        assertEquals(
            "GET https://addon.example/… failed",
            MpvRedactor.redact("GET https://addon.example/key=$accountToken|sort=size/stream/movie/tt0111161.json failed"),
        )
        assertEquals("see https://example.com/… and http://127.0.0.1:11470/…", MpvRedactor.redact("see https://user:pass@example.com and http://127.0.0.1:11470/x?token=1"))
        assertEquals("(https://download.example.com/…)", MpvRedactor.redact("(https://download.example.com/d/ABC/file.mkv#t=1)"))
        assertEquals("https://media.example and https://media.example/", MpvRedactor.redact("https://media.example and https://media.example/"))
        assertEquals("magnet:…", MpvRedactor.redact("magnet:?xt=example"))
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
        for ((line, redacted) in named) assertEquals(redacted, MpvRedactor.redact(line))

        val notHomes = listOf(
            "GET /api/v2/home/users/switch",
            "/Users/Shared/Player/cache",
            "/storage/emulated/0/Movies/Player/a.mkv",
        )
        for (line in notHomes) assertEquals(line, MpvRedactor.redact(line))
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
        for ((line, redacted) in lines) assertEquals(redacted, MpvRedactor.redact(line))
    }

    @Test
    fun keyShapesAreRemovedFromFreeText() {
        assertEquals("account …, uuid …, jwt …", MpvRedactor.redact("account $accountToken, uuid $uuidKey, jwt $jwt"))
        assertEquals("key=…|sort=size, apikey: …, \"token\":\"…\"", MpvRedactor.redact("key=abc123|sort=size, apikey: s3cr3t, \"token\":\"xyz\""))
        assertEquals("Authorization: Bearer …", MpvRedactor.redact("Authorization: Bearer abc.def-ghi"))
        assertEquals("hash …", MpvRedactor.redact("hash 0123456789abcdef0123456789abcdef01234567"))
        assertEquals("token …", MpvRedactor.redact("token Zx9Qm2Lp8Rt4Vw6Yb1Nc3Hd5Jf7Kg0Ms"))
    }

    @Test
    fun ordinaryTextIsKept() {
        val text = "Loaded 49 items in 120 ms: tt0111161 S01E02 " +
            "Example.Film.1994.UHD.BluRay.2160p.DTS-HD.MA.5.1.DV.HEVC.HYBRID.REMUX-NOVA.mkv 54.33 GB " +
            "videoHash 8e245d9679d31e12, group a|4k|BluRay REMUX|hevc|DV"
        assertEquals(text, MpvRedactor.redact(text))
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
}
