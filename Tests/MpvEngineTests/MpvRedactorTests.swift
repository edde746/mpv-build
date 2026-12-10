import MpvEngine
import XCTest

/// All keys below are made up; they only have the shape of real ones.
final class MpvRedactorTests: XCTestCase {
    private let redactor = MpvRedactor.standard

    /// Credential headers in every form mpv's and FFmpeg's lines carry them.
    func testCredentialHeadersKeepOnlyTheirName() {
        let table = [
            // mpv's echo of a property write (`v`), escaped quotes in a value, the list's commas between headers.
            #"Set property: http-header-fields="Authorization: MediaBrowser Token=\"s3cr3t\",Cookie: sid=s3cr3t; theme=dark,X-Plex-Token: s3cr3t" -> 1"#:
                #"Set property: http-header-fields="Authorization: …,Cookie: …,X-Plex-Token: …" -> 1"#,
            // The option's echo, with a header that carries its own unescaped commas and quotes.
            #"Setting option 'http-header-fields' = 'X-Device: TV,X-Emby-Authorization: MediaBrowser Client="a", Token="s3cr3t"' (flags = 16)"#:
                #"Setting option 'http-header-fields' = 'X-Device: TV,X-Emby-Authorization: …' (flags = 16)"#,
            // A loadfile's per-file options.
            #"Run command: loadfile, flags=64, args=[flags="replace", index="-1", options="http-header-fields=Proxy-Authorization: Basic s3cr3t"]"#:
                #"Run command: loadfile, flags=64, args=[flags="replace", index="-1", options="http-header-fields=Proxy-Authorization: …"]"#,
            // FFmpeg's trace: one header a line. A closing quote at the end of the line stays.
            #"Authorization: Digest username="u", realm="r", response="s3cr3t""#: #"Authorization: …""#,
            "cookie: sid=s3cr3t": "cookie: …",
            "http: header='Set-Cookie: sid=s3cr3t; Path=/; HttpOnly'": "http: header='Set-Cookie: …'",
            "X-Token: s3cr3t\nX-Device: TV": "X-Token: …\nX-Device: TV",
            "x-api-key:s3cr3t": "x-api-key:…",
            "X-MediaBrowser-Token: s3cr3t": "X-MediaBrowser-Token: …",
            // The header rule runs before the URL rule, whose URL runs on over the comma into the next header's name.
            #"Set property: http-header-fields="Referer: https://a.example/p,Cookie: sid=s3cr3t" -> 1"#:
                #"Set property: http-header-fields="Referer: https://a.example/…: …" -> 1"#,
            // JSON.
            #"{"X-Emby-Token":"s3cr3t","Accept":"text/html"}"#: #"{"X-Emby-Token":…,"Accept":"text/html"}"#,
            // A query parameter keeps the rest of its line (FFmpeg's request line).
            "GET /a.mkv?X-Plex-Token=s3cr3t&x=1 HTTP/1.1": "GET /a.mkv?X-Plex-Token=…&x=1 HTTP/1.1",
        ]
        for (line, redacted) in table { XCTAssertEqual(redactor.redact(line), redacted, line) }
    }

    func testOtherHeadersAndProseStay() {
        for line in ["X-Device: TV", "Accept: text/html, */*", "Authorization failed: 401", "Cookies are off"] {
            XCTAssertEqual(redactor.redact(line), line)
        }
    }

    func testAnAppExtendsTheHeaders() {
        let line = "Private-Header: plain"
        XCTAssertEqual(redactor.redact(line), line)
        XCTAssertEqual(
            MpvRedactor(credentialHeaders: MpvRedactor.credentialHeaders + ["Private-Header"]).redact(line),
            "Private-Header: …"
        )
    }

    func testUrlsKeepOnlyTheirOrigin() {
        let table = [
            "GET https://addon.example/key=ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST/stream.json failed":
                "GET https://addon.example/… failed",
            "see https://user:pass@example.com and http://127.0.0.1:11470/x?token=1":
                "see https://example.com/… and http://127.0.0.1:11470/…",
            "(https://download.example.com/d/ABC/file.mkv#t=1)": "(https://download.example.com/…)",
            "https://media.example and https://media.example/": "https://media.example and https://media.example/",
            "Opening 'https://cdn.example.com/Bob's.Film/fakeAccountKey42/seg0.ts' for reading":
                "Opening 'https://cdn.example.com/…' for reading",
            "magnet:?xt=example": "magnet:…",
        ]
        for (line, redacted) in table { XCTAssertEqual(redactor.redact(line), redacted, line) }
    }

    func testHomeDirectoriesLoseTheAccountName() {
        let table = [
            "Deleted subtitles: /Users/jane/Movies/Player/subs": "Deleted subtitles: ~/Movies/Player/subs",
            "Opening failed: '/Users/jane.doe/Downloads/a.mkv'": "Opening failed: '~/Downloads/a.mkv'",
            "config at /var/home/jane/.config/mpv/mpv.conf": "config at ~/.config/mpv/mpv.conf",
            #"reading C:\Users\Jane Doe\AppData\Roaming\mpv\mpv.conf"#: #"reading ~\AppData\Roaming\mpv\mpv.conf"#,
            "/Users/Shared/Player/cache": "/Users/Shared/Player/cache",
        ]
        for (line, redacted) in table { XCTAssertEqual(redactor.redact(line), redacted, line) }
    }

    func testKeyShapesAreRemovedFromFreeText() {
        let table = [
            "uuid 0f8fad5b-d9cb-469f-a165-70867728950e, jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJwbGF5ZXIifQ.c2lnbmF0dXJlLW5vdC1yZWFs":
                "uuid …, jwt …",
            #"key=abc123|sort=size, apikey: s3cr3t, "token":"xyz""#: #"key=…|sort=size, apikey: …, "token":"…""#,
            "Bearer abc.def-ghi": "Bearer …",
            "hash 0123456789abcdef0123456789abcdef01234567": "hash …",
        ]
        for (line, redacted) in table { XCTAssertEqual(redactor.redact(line), redacted, line) }
    }

    func testOrdinaryTextIsKept() {
        let text = "Loaded 49 items in 120 ms: tt0111161 S01E02 "
            + "Example.Film.1994.UHD.BluRay.2160p.DTS-HD.MA.5.1.DV.HEVC.HYBRID.REMUX-NOVA.mkv 54.33 GB "
            + "videoHash 8e245d9679d31e12, group a|4k|BluRay REMUX|hevc|DV"
        XCTAssertEqual(redactor.redact(text), text)
    }
}
