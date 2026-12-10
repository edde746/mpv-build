package dev.edde746.mpv.engine

import kotlin.coroutines.cancellation.CancellationException

/**
 * Where an engine's lines go: the app's log. It gets every line already redacted ([EngineLog]): mpv names the URLs it
 * opens in its log lines and error strings, and stream URLs carry credentials. An engine takes its logger as it is made
 * (each engine's options); [PLATFORM] is the default.
 */
public fun interface EngineLogger {
    public enum class Level { DEBUG, INFO, WARN, ERROR }

    /** Logs [message] at [level] under [tag], with [error]'s trace when there is one. */
    public fun log(level: Level, tag: String, message: String, error: Throwable?)

    public companion object {
        /**
         * The platform's own log: `System.Logger` on the JVM, `android.util.Log` (logcat) on Android, `NSLog` on Apple's
         * platforms.
         */
        public val PLATFORM: EngineLogger = platformLogger()
    }
}

internal expect fun platformLogger(): EngineLogger

/**
 * One engine's log: [logger] gets each line through [redact] ([MpvRedactor.DEFAULT] by default; an app that redacts
 * its whole log may pass its own, never a no-op it hasn't meant, and one that sends its own credential headers passes
 * an [MpvRedactor] that knows their names). A [logger] that throws doesn't take the engine's thread with it: the line
 * and what the logger threw go to [EngineLogger.PLATFORM] instead. Nor does a [redact] that throws, and it fails
 * closed: the text it threw on, and every text of that line after it (a throwable's message and its causes'), becomes
 * [MpvRedactor.MARK], since no other redaction knows what the app's would have removed. [EngineLogger.PLATFORM] gets
 * one line for it, naming only the class of what [redact] threw: its message may hold the text it was given.
 *
 * A sink never gets a [Throwable] as it was thrown, whose message or a cause's may carry a URL or a header: it gets a
 * copy whose message and every cause's are redacted. Each copy reads as its original in a trace (`java.io.IOException:
 * <redacted message>`), with the original's stack trace on the JVM and Android; on Apple's platforms, where a trace
 * can't be carried over, with the trace of where the line was logged. Suppressed throwables are left out.
 */
public class EngineLog(
    private val logger: EngineLogger = EngineLogger.PLATFORM,
    private val redact: (String) -> String = MpvRedactor.DEFAULT::redact,
) {
    public fun d(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.DEBUG, tag, error, message)
    public fun i(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.INFO, tag, error, message)
    public fun w(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.WARN, tag, error, message)
    public fun e(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.ERROR, tag, error, message)

    /** Logs [message]'s line at [level], redacted, with [error] redacted. */
    public fun log(level: EngineLogger.Level, tag: String, error: Throwable?, message: () -> String) {
        val redactor = LineRedactor()
        try {
            val line = redactor(message())
            val redactedError = error?.let { redacted(it, redactor) }
            try {
                logger.log(level, tag, line, redactedError)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (logger === EngineLogger.PLATFORM) throw t
                EngineLogger.PLATFORM.log(level, tag, line, redactedError)
                EngineLogger.PLATFORM.log(EngineLogger.Level.ERROR, TAG, "the app's logger threw", redacted(t, redactor))
            }
        } finally {
            redactor.report()
        }
    }

    /** [text] as this log redacts it: for text the engine keeps or hands on (an [EngineError.message]). */
    public fun redact(text: String): String {
        val redactor = LineRedactor()
        return try {
            redactor(text)
        } finally {
            redactor.report()
        }
    }

    /**
     * [redact] for the texts of one line, failing closed: the text it throws on and every later one become
     * [MpvRedactor.MARK], and the first throwable's class is kept for [report].
     */
    private inner class LineRedactor : (String) -> String {
        private var failure: Throwable? = null

        override fun invoke(text: String): String {
            if (failure != null) return MpvRedactor.MARK
            return try {
                redact.invoke(text)
            } catch (t: Throwable) {
                failure = t
                MpvRedactor.MARK
            }
        }

        /** Tells [EngineLogger.PLATFORM] the class of what the app's redactor threw for this line, if it threw. */
        fun report() {
            val t = failure ?: return
            failure = null
            val name = t::class.qualifiedName ?: t::class.simpleName ?: "Throwable"
            EngineLogger.PLATFORM.log(EngineLogger.Level.ERROR, TAG, "the app's redactor threw $name; the text was left out", null)
        }
    }

    private companion object {
        const val TAG = "EngineLog"
    }
}

/** [error]'s copy with [redact]'s messages, its causes' too; a cause chain that loops ends where it comes back. */
private fun redacted(error: Throwable, redact: (String) -> String): Throwable {
    val chain = mutableListOf(error)
    while (true) {
        val cause = chain.last().cause ?: break
        if (chain.any { it === cause }) break
        chain += cause
    }
    var copy: Throwable? = null
    for (original in chain.asReversed()) copy = RedactedThrowable(original, original.message?.let(redact), copy)
    return copy!!
}

/** A throwable's redacted copy ([EngineLog]): it reads as the original, under the original's class name. */
private class RedactedThrowable(original: Throwable, message: String?, cause: Throwable?) : Throwable(message, cause) {
    private val originalClass = original::class.qualifiedName ?: original::class.simpleName ?: "Throwable"

    init {
        takeStackTraceOf(original)
    }

    override fun toString(): String = message?.let { "$originalClass: $it" } ?: originalClass
}

/** Gives this throwable [original]'s stack trace where the platform lets a trace be set (the JVM, Android). */
internal expect fun Throwable.takeStackTraceOf(original: Throwable)

/**
 * Removes secrets from free text: mpv's log lines and error strings, a [LoadRequest]'s [LoadRequest.toString]. It
 * errs towards removing too much: a line without a harmless id is better than a leaked key. [DEFAULT] knows the
 * credential headers in [CREDENTIAL_HEADERS]; an app whose own headers carry credentials adds their names:
 * `MpvRedactor(MpvRedactor.CREDENTIAL_HEADERS + "X-Device-Secret")`, passed to its engines' [EngineLog].
 *
 * - **A credential header's whole value goes**, whatever its scheme or shape, in every form a line carries it: a
 *   header line (`Cookie: …`, FFmpeg's and curl's request trace, `http: header='Set-Cookie: …'` for a response), an
 *   item of mpv's `http-header-fields` list as mpv echoes it (`Set property: http-header-fields="…,X-Plex-Token: …"
 *   -> 1`, `Setting option 'http-header-fields' = '…' (flags = 16)`, a loadfile's `options="http-header-fields=…"]`,
 *   `--http-header-fields=…`) and a JSON member (`"Cookie":"…"`). The value runs to the end of the line, to the next
 *   list item (an unescaped `,` before another `Name:`), or to an unescaped quote that closes an echo (followed by
 *   `->`, `(`, `]`, `}` or the line's end): the commas and quotes inside a Digest or a `MediaBrowser` authorization
 *   don't end it. As `name=value` (a query parameter, `X-Plex-Token=…`) the name is a credential name (below).
 * - **Every URL is a secret beyond its origin.** Stream URLs are signed or keyed, in their paths and queries. A URL
 *   keeps its scheme and host; userinfo, path, query and fragment become [MARK]: `https://media.example/…`. A URL runs
 *   to the next space, `"`, `<`, `>` or `\`, or to the next item of a header list (`,Name: `): an apostrophe is part
 *   of it (file names carry them) unless it ends it, as in mpv's and FFmpeg's quoted `'<url>'`. A peer-to-peer link
 *   keeps only its scheme.
 * - **Home directories name the OS account**, so each becomes `~`: `/Users/<name>`, `/home/<name>` and
 *   `/var/home/<name>`, and `C:\Users\<name>` on any drive (mpv's `C\:` echo too), with either slash and in any case.
 *   macOS's `/Users/Shared` isn't a home.
 * - **Key shapes in any text**: `key=value` pairs whose name marks a credential (`apikey`, `token`, `account_key`,
 *   a credential header's name, …), a `name=value` pair whose value has an API key's shape (16 or more letters and
 *   digits, with both), bearer/basic authorization values, JWTs, UUIDs, 52-character capitals-and-digits API keys,
 *   long hex strings and other long letter-and-digit tokens.
 *
 * @param credentialHeaders the names of the headers whose values are credentials, in any case; `*` stands for any run
 *   of letters, digits and `-` (`X-*Token`). Each is letters, digits, `-` and `*`.
 */
public class MpvRedactor(credentialHeaders: Set<String> = CREDENTIAL_HEADERS) {
    private val headerNames: String
    private val headerField: Regex
    private val credentialPair: Regex

    init {
        require(credentialHeaders.isNotEmpty() && credentialHeaders.all { HEADER_NAME.matches(it) }) {
            "credentialHeaders must be header names of letters, digits, '-' and '*', not $credentialHeaders"
        }
        headerNames = credentialHeaders.joinToString("|") { it.replace("*", "[A-Za-z0-9-]*") }
        headerField = Regex(
            """(?i)(["']?(?<![A-Za-z0-9-])(?:$headerNames)(?![A-Za-z0-9-])["']?\s*:\s*["']?)[^\r\n]+?""" +
                """(?=[\r\n]|$|$ECHO_CLOSE|$NEXT_ITEM)""",
        )
        credentialPair = Regex("""(?i)(["']?\b(?:$CREDENTIAL_NAMES|$headerNames)\b["']?\s*[:=]\s*["']?)([^\s"'&|,;}\]]+)""")
    }

    public fun redact(text: String): String {
        var out = headerField.replace(text) { m -> m.groupValues[1] + MARK }
        out = URL.replace(out) { m -> redactUrl(m.groupValues[1], m.groupValues[2]) }
        out = PEER_TO_PEER_LINK.replace(out, "magnet:$MARK")
        out = HOME.replace(out, "~")
        out = AUTHORIZATION.replace(out) { m -> m.groupValues[1] + " " + MARK }
        out = credentialPair.replace(out) { m -> m.groupValues[1] + MARK }
        out = KEYED_PAIR.replace(out) { m -> m.groupValues[1] + MARK }
        for (shape in listOf(JWT, UUID, CAPITALS_TOKEN, LONG_HEX, LONG_TOKEN)) out = shape.replace(out, MARK)
        return out
    }

    public companion object {
        /** What replaces a secret. */
        public const val MARK: String = "…"

        /**
         * The headers whose values are credentials by default: HTTP's authorizations and cookies, and every `X-`
         * header named for a token, a key or an authorization (`X-Api-Key`, `X-Plex-Token`, `X-Emby-Token`,
         * `X-MediaBrowser-Token`, `X-Emby-Authorization`).
         */
        public val CREDENTIAL_HEADERS: Set<String> =
            setOf("Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "X-*Token", "X-*Key", "X-*Authorization")

        private val HEADER_NAME = Regex("""[A-Za-z0-9*][A-Za-z0-9*-]*""")

        /**
         * An unescaped quote that closes mpv's echo of a value: ` -> 1`, ` (flags = 16)`, `]`, `}` or the line's end.
         * `]` and `}` are escaped: Android's regex engine (ICU) refuses the pattern with them bare.
         */
        private const val ECHO_CLOSE = """(?<!\\)["']\s*(?:->|\(|\]|\}|[\r\n]|$)"""

        /** The next item of a header list: an unescaped `,` (after a closing quote, in JSON) before another `Name:`. */
        private const val NEXT_ITEM = """(?:(?<!\\)["'])?(?<!\\),\s*["']?[A-Za-z][A-Za-z0-9-]*["']?\s*:"""

        /** A URL, up to the next item of a header list it is one of (`,Name: `). */
        private val URL = Regex("""\b([A-Za-z][A-Za-z0-9+.\-]*)://((?:(?!,\s*[A-Za-z][A-Za-z0-9-]*:\s)[^\s"<>\\])*)""")
        private val PEER_TO_PEER_LINK = Regex("""\bmagnet:\?[^\s"'<>]*""", RegexOption.IGNORE_CASE)
        private val HOME = Regex(
            """(?i)\b[A-Z]\\?:[\\/]+Users[\\/]+[^\\/\r\n"<>|:*?]+|""" +
                """(?<![\w.~/-])(?:/var)?/(?:Users|home)/(?!Shared(?:[/\s"'<>]|$))[^/\s"'<>\\]+""",
        )

        private const val CREDENTIAL_NAMES =
            "api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|secret|password|passwd|pass|" +
                "key|auth|session|sid|[a-z0-9]+[_-](?:key|token)"

        /** `name=value` whose value has an API key's shape: 16 or more letters and digits, with at least one of each. */
        private val KEYED_PAIR = Regex("""(\b[A-Za-z][A-Za-z0-9_\-]*=)(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{16,}\b""")

        private val AUTHORIZATION = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/\-]+=*""")

        private val JWT = Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}""")
        private val UUID = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
        private val CAPITALS_TOKEN = Regex("""\b[A-Z0-9]{52}\b""")
        private val LONG_HEX = Regex("""\b[0-9a-fA-F]{32,}\b""")
        private val LONG_TOKEN =
            Regex("""\b(?=[A-Za-z0-9_\-]*[0-9])(?=[A-Za-z0-9_\-]*[A-Z])(?=[A-Za-z0-9_\-]*[a-z])[A-Za-z0-9_\-]{28,}\b""")

        private const val TRAILING_PUNCTUATION = ").,;:!?]}'"

        // Last: it is made of the patterns above.
        /** The redactor of [CREDENTIAL_HEADERS]: an [EngineLog]'s by default, and [LoadRequest.toString]'s. */
        public val DEFAULT: MpvRedactor = MpvRedactor()
    }

    /**
     * Keeps prose punctuation and a closing quote that follow a URL (`(see https://x/y).`, `'https://x/y'`) outside
     * the redacted part.
     */
    private fun redactUrl(scheme: String, match: String): String {
        val rest = match.trimEnd { it in TRAILING_PUNCTUATION }
        return redactUrlParts(scheme, rest) + match.substring(rest.length)
    }

    private fun redactUrlParts(scheme: String, rest: String): String {
        val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
        val host = rest.substring(0, authorityEnd).substringAfterLast('@')
        val hidden = authorityEnd < rest.length && rest.substring(authorityEnd) != "/" ||
            '@' in rest.substring(0, authorityEnd)
        return "$scheme://$host" + if (hidden) "/$MARK" else rest.substring(authorityEnd)
    }
}
