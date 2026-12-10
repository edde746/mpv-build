import MpvEngine
import XCTest

/// All keys below are made up; they only have the shape of real ones.
final class MpvRedactorTests: XCTestCase {
    private let redactor = MpvRedactor.standard

    /// Credential headers in every form mpv's and FFmpeg's lines carry them: the Kotlin engines' table.
    func testCredentialHeadersLoseTheirWholeValue() {
        let table: KeyValuePairs = [
            "Cookie: sid=s3cretA; theme=dark": "Cookie: …",
            "http: header='Set-Cookie: sid=s3cretB; Path=/; HttpOnly'": "http: header='Set-Cookie: …'",
            #"Authorization: Digest username="u", realm="media", nonce="s3cretC", uri="/a.mkv", response="s3cretD""#:
                #"Authorization: …""#,
            "Proxy-Authorization: Negotiate s3cretE": "Proxy-Authorization: …",
            "X-Plex-Token: s3cretF": "X-Plex-Token: …",
            "x-mediabrowser-token: s3cretG": "x-mediabrowser-token: …",
            "X-Api-Key: s3cretH\nnext line": "X-Api-Key: …\nnext line",
            "GET /library/parts/1/file.mkv?X-Plex-Token=s3cretI&download=1 HTTP/1.1":
                "GET /library/parts/1/file.mkv?X-Plex-Token=…&download=1 HTTP/1.1",
            "Failed to open https://plex.example:32400/library/parts/1/file.mkv?X-Plex-Token=s3cretJ.":
                "Failed to open https://plex.example:32400/….",
            #"Set property: http-header-fields="User-Agent: Player/1,Referer: https://media.example/a,Authorization: Digest username=\"u\"\, response=\"s3cretK\",Cookie: sid=s3cretL,X-Plex-Token: s3cretM" -> 1"#:
                #"Set property: http-header-fields="User-Agent: Player/1,Referer: https://media.example/…,Authorization: …,Cookie: …,X-Plex-Token: …" -> 1"#,
            #"Setting option 'http-header-fields' = 'X-Emby-Authorization: MediaBrowser Client="Player"\, Token="s3cretN",X-Device: Mac17\,9' (flags = 16)"#:
                #"Setting option 'http-header-fields' = 'X-Emby-Authorization: …",X-Device: Mac17\,9' (flags = 16)"#,
            #"Run command: loadfile, flags=64, args=[url="https://media.example/a.mkv", flags="replace", index="-1", options="http-header-fields=Cookie: sid=s3cretO"]"#:
                #"Run command: loadfile, flags=64, args=[url="https://media.example/…", flags="replace", index="-1", options="http-header-fields=Cookie: …"]"#,
            "--http-header-fields=X-Api-Key: s3cretP,Accept: */*": "--http-header-fields=X-Api-Key: …,Accept: */*",
            #"{"Authorization":"Basic s3cretQ","Accept":"*/*"}"#: #"{"Authorization":"…","Accept":"*/*"}"#,
        ]
        for (line, redacted) in table { XCTAssertEqual(redactor.redact(line), redacted, line) }

        for line in ["User-Agent: Player/1.0 (Mac17,9)", "X-Device: Mac", "the cookie jar is empty", "Authorization failed"] {
            XCTAssertEqual(redactor.redact(line), line)
        }
    }

    func testAnAppsOwnCredentialHeadersAreRedactedToo() {
        let line = "X-Signature: s3cretR, Cookie: sid=s3cretS"
        XCTAssertEqual(redactor.redact(line), "X-Signature: s3cretR, Cookie: …")
        XCTAssertEqual(
            MpvRedactor(credentialHeaders: MpvRedactor.credentialHeaders.union(["X-Signature"])).redact(line),
            "X-Signature: …, Cookie: …"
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
