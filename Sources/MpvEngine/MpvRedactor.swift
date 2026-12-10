import Foundation

/// Removes secrets from free text: mpv's log lines and the core's error descriptions (`MpvCore`'s `redact`). It errs
/// towards removing too much: a line without a harmless id is better than a leaked key.
///
/// - **Credential headers keep only their name.** The whole value of a header in `credentialHeaders` becomes `mark` in a
///   `Name: value` line (FFmpeg's trace of a request, a header a line) and in mpv's echo of `http-header-fields`
///   (`Set property: http-header-fields="Authorization: …,Cookie: …" -> 1`, `Setting option 'http-header-fields' = '…'
///   (flags = 16)`, a `loadfile`'s `options="…"]`, JSON's `"Authorization":"…"`). A value runs, past its own commas and
///   quotes (`Digest username="u", response="…`), to the end of the line, to an unescaped comma that starts the next
///   header of a list (`,X-Device:`, `","Accept":`), or to an unescaped closing quote that ends mpv's echo (followed by
///   `->`, `(`, `]`, `}` or the end of the line); the quotes around it stay. The Kotlin engines' `MpvRedactor` has
///   the same rules.
/// - **Every URL is a secret beyond its origin.** Stream URLs are signed or keyed, in their paths and queries. A URL
///   keeps its scheme and host; userinfo, path, query and fragment become `mark`: `https://media.example/…`. A URL runs
///   to the next space, `"`, `<`, `>` or `\`, or to the next item of a header list it is one of (`,Name: `): an
///   apostrophe is part of it (file names carry them) unless it ends it, as in mpv's and FFmpeg's quoted `'<url>'`. A
///   peer-to-peer link keeps only its scheme.
/// - **Home directories name the OS account**, so each becomes `~`: `/Users/<name>`, `/home/<name>` and
///   `/var/home/<name>`, and `C:\Users\<name>` on any drive, with either slash and in any case. macOS's `/Users/Shared`
///   isn't a home.
/// - **Key shapes in any text**: `key=value` pairs whose name marks a credential (`apikey`, `token`, `account_key`, a
///   credential header's name, …; the value ends at a space or any of `"'&|,;}]`, so a query parameter such as
///   `?X-Plex-Token=…&x=1` keeps the rest of its line), a `name=value` pair whose value has an API key's shape (16 or
///   more letters and digits, with both), bearer and basic authorization values, JWTs, UUIDs, 52-character
///   capitals-and-digits API keys, long hex strings and other long letter-and-digit tokens.
public struct MpvRedactor: Sendable {
    /// What replaces a secret.
    public static let mark = "…"

    /// The headers whose values are credentials by default, case-insensitive: HTTP's authorizations and cookies, and
    /// every `X-` header named for a token, a key or an authorization. `*` stands for any run, empty too, of letters,
    /// digits and `-` (`X-*Token`: `X-Token`, `X-Plex-Token`, `X-Emby-Token`, `X-MediaBrowser-Token`; `X-*Key`:
    /// `X-Api-Key`; `X-*Authorization`: `X-Emby-Authorization`).
    public static let credentialHeaders: Set<String> = [
        "Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "X-*Token", "X-*Key", "X-*Authorization",
    ]

    /// The redactor with `credentialHeaders`.
    public static let standard = MpvRedactor()

    /// `Name: value` with a credential header's name, and `name=value` with a credential's.
    private let headerField: Pattern
    private let credentialPair: Pattern

    /// A redactor whose credential headers are `credentialHeaders`, names of letters, digits, `-` and `*`:
    /// `MpvRedactor.credentialHeaders.union(…)` extends the default set.
    public init(credentialHeaders: Set<String> = MpvRedactor.credentialHeaders) {
        precondition(
            !credentialHeaders.isEmpty && credentialHeaders.allSatisfy(Self.isHeaderName),
            "MpvRedactor: credentialHeaders must be header names of letters, digits, '-' and '*', not \(credentialHeaders)"
        )
        let names = credentialHeaders.sorted().map { $0.replacingOccurrences(of: "*", with: "[A-Za-z0-9-]*") }
            .joined(separator: "|")
        headerField = Pattern(
            #"(?i)(["']?(?<![A-Za-z0-9-])(?:"# + names + #")(?![A-Za-z0-9-])["']?\s*:\s*["']?)[^\r\n]+?"#
                + #"(?=[\r\n]|$|"# + Self.echoClose + "|" + Self.nextItem + ")"
        )
        credentialPair = Pattern(
            #"(?i)(["']?\b(?:"# + Self.credentialNames + "|" + names + #")\b["']?\s*[:=]\s*["']?)([^\s"'&|,;}\]]+)"#
        )
    }

    public func redact(_ text: String) -> String {
        var out = headerField.replace(text) { $0[1] + Self.mark }
        out = Self.url.replace(out) { Self.redactURL(scheme: $0[1], match: $0[2]) }
        out = Self.peerToPeerLink.replace(out) { _ in "magnet:" + Self.mark }
        out = Self.home.replace(out) { _ in "~" }
        out = Self.authorization.replace(out) { $0[1] + " " + Self.mark }
        out = credentialPair.replace(out) { $0[1] + Self.mark }
        out = Self.keyedPair.replace(out) { $0[1] + Self.mark }
        for shape in [Self.jwt, Self.uuid, Self.capitalsToken, Self.longHex, Self.longToken] {
            out = shape.replace(out) { _ in Self.mark }
        }
        return out
    }

    // MARK: Rules

    private static func isHeaderName(_ name: String) -> Bool {
        guard let first = name.unicodeScalars.first, first != "-" else { return false }
        return name.unicodeScalars.allSatisfy { $0.isASCII && (CharacterSet.alphanumerics.contains($0) || $0 == "-" || $0 == "*") }
    }

    /// An unescaped quote that closes mpv's echo of a value: ` -> 1`, ` (flags = 16)`, `]`, `}` or the line's end.
    private static let echoClose = #"(?<!\\)["']\s*(?:->|\(|\]|\}|[\r\n]|$)"#
    /// The next item of a header list: an unescaped `,` (after a closing quote, in JSON) before another `Name:`.
    private static let nextItem = #"(?:(?<!\\)["'])?(?<!\\),\s*["']?[A-Za-z][A-Za-z0-9-]*["']?\s*:"#

    /// A URL, up to the next item of a header list it is one of (`,Name: `).
    private static let url = Pattern(#"\b([A-Za-z][A-Za-z0-9+.\-]*)://((?:(?!,\s*[A-Za-z][A-Za-z0-9-]*:\s)[^\s"<>\\])*)"#)
    private static let peerToPeerLink = Pattern(#"(?i)\bmagnet:\?[^\s"'<>]*"#)
    private static let home = Pattern(
        #"(?i)\b[A-Z]\\?:[\\/]+Users[\\/]+[^\\/\r\n"<>|:*?]+|"#
            + #"(?<![\w.~/-])(?:/var)?/(?:Users|home)/(?!Shared(?:[/\s"'<>]|$))[^/\s"'<>\\]+"#
    )

    /// The names whose `name=value`, `name: value` or `"name":"value"` value is replaced, besides the headers'.
    private static let credentialNames =
        "api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|secret|password|passwd|pass|"
            + "key|auth|session|sid|[a-z0-9]+[_-](?:key|token)"

    /// `name=value` whose value has an API key's shape: 16 or more letters and digits, with at least one of each.
    private static let keyedPair = Pattern(#"(\b[A-Za-z][A-Za-z0-9_\-]*=)(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{16,}\b"#)
    private static let authorization = Pattern(#"(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/\-]+=*"#)

    private static let jwt = Pattern(#"\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}"#)
    private static let uuid = Pattern(#"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"#)
    private static let capitalsToken = Pattern(#"\b[A-Z0-9]{52}\b"#)
    private static let longHex = Pattern(#"\b[0-9a-fA-F]{32,}\b"#)
    private static let longToken = Pattern(#"\b(?=[A-Za-z0-9_\-]*[0-9])(?=[A-Za-z0-9_\-]*[A-Z])(?=[A-Za-z0-9_\-]*[a-z])[A-Za-z0-9_\-]{28,}\b"#)

    /// Keeps prose punctuation and a closing quote that follow a URL (`(see https://x/y).`, `'https://x/y'`) outside
    /// the redacted part.
    private static func redactURL(scheme: String, match: String) -> String {
        var rest = Substring(match)
        while let last = rest.last, trailingPunctuation.contains(last) { rest.removeLast() }
        let authorityEnd = rest.firstIndex { "/?#".contains($0) } ?? rest.endIndex
        let authority = rest[..<authorityEnd]
        let host = authority.lastIndex(of: "@").map { authority[authority.index(after: $0)...] } ?? authority
        let path = rest[authorityEnd...]
        let hidden = !path.isEmpty && path != "/" || authority.contains("@")
        return "\(scheme)://\(host)" + (hidden ? "/\(mark)" : path) + match.dropFirst(rest.count)
    }

    private static let trailingPunctuation: Set<Character> = [")", ".", ",", ";", ":", "!", "?", "]", "}", "'"]
}

/// A compiled pattern whose matches are replaced by what a function makes of their groups (0: the whole match; a
/// group that took no part reads as empty).
private struct Pattern: @unchecked Sendable {
    // NSRegularExpression is immutable and safe to use from any thread.
    private let regex: NSRegularExpression

    init(_ pattern: String) {
        do {
            regex = try NSRegularExpression(pattern: pattern)
        } catch {
            preconditionFailure("MpvRedactor: \(pattern): \(error)")
        }
    }

    func replace(_ text: String, _ transform: ([String]) -> String) -> String {
        let source = text as NSString
        let matches = regex.matches(in: text, range: NSRange(location: 0, length: source.length))
        guard !matches.isEmpty else { return text }
        var out = ""
        var end = 0
        for match in matches {
            out += source.substring(with: NSRange(location: end, length: match.range.location - end))
            let groups = (0..<match.numberOfRanges).map { index in
                let range = match.range(at: index)
                return range.location == NSNotFound ? "" : source.substring(with: range)
            }
            out += transform(groups)
            end = match.range.location + match.range.length
        }
        return out + source.substring(from: end)
    }
}
