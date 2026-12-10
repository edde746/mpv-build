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
 * One engine's log: [logger] gets each line through [redact] ([MpvRedactor.redact] by default; an app that redacts
 * its whole log may pass its own, never a no-op it hasn't meant). A [logger] that throws doesn't take the engine's
 * thread with it: the line and what the logger threw go to [EngineLogger.PLATFORM] instead.
 */
public class EngineLog(
    private val logger: EngineLogger = EngineLogger.PLATFORM,
    private val redact: (String) -> String = MpvRedactor::redact,
) {
    public fun d(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.DEBUG, tag, error, message)
    public fun i(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.INFO, tag, error, message)
    public fun w(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.WARN, tag, error, message)
    public fun e(tag: String, error: Throwable? = null, message: () -> String): Unit = log(EngineLogger.Level.ERROR, tag, error, message)

    /** Logs [message]'s line at [level], redacted. */
    public fun log(level: EngineLogger.Level, tag: String, error: Throwable?, message: () -> String) {
        val line = redact(message())
        try {
            logger.log(level, tag, line, error)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (logger === EngineLogger.PLATFORM) throw t
            EngineLogger.PLATFORM.log(level, tag, line, error)
            EngineLogger.PLATFORM.log(EngineLogger.Level.ERROR, TAG, "the app's logger threw", t)
        }
    }

    /** [text] as this log redacts it: for text the engine keeps or hands on (an [EngineError.message]). */
    public fun redact(text: String): String = redact.invoke(text)

    private companion object {
        const val TAG = "EngineLog"
    }
}

/**
 * Removes secrets from free text: mpv's log lines and error strings, a [LoadRequest]'s [LoadRequest.toString]. It
 * errs towards removing too much: a line without a harmless id is better than a leaked key.
 *
 * - **Every URL is a secret beyond its origin.** Stream URLs are signed or keyed, in their paths and queries. A URL
 *   keeps its scheme and host; userinfo, path, query and fragment become [MARK]: `https://media.example/…`. A URL runs
 *   to the next space, `"`, `<`, `>` or `\`: an apostrophe is part of it (file names carry them) unless it ends it, as
 *   in mpv's and FFmpeg's quoted `'<url>'`. A peer-to-peer link keeps only its scheme.
 * - **Home directories name the OS account**, so each becomes `~`: `/Users/<name>`, `/home/<name>` and
 *   `/var/home/<name>`, and `C:\Users\<name>` on any drive (mpv's `C\:` echo too), with either slash and in any case.
 *   macOS's `/Users/Shared` isn't a home.
 * - **Key shapes in any text**: `key=value` pairs whose name marks a credential (`apikey`, `token`, `account_key`,
 *   …), a `name=value` pair whose value has an API key's shape (16 or more letters and digits, with both), bearer/basic
 *   authorization values, JWTs, UUIDs, 52-character capitals-and-digits API keys, long hex strings and other long
 *   letter-and-digit tokens.
 */
public object MpvRedactor {
    /** What replaces a secret. */
    public const val MARK: String = "…"

    private val URL = Regex("""\b([A-Za-z][A-Za-z0-9+.\-]*)://([^\s"<>\\]*)""")
    private val PEER_TO_PEER_LINK = Regex("""\bmagnet:\?[^\s"'<>]*""", RegexOption.IGNORE_CASE)
    private val HOME = Regex(
        """(?i)\b[A-Z]\\?:[\\/]+Users[\\/]+[^\\/\r\n"<>|:*?]+|""" +
            """(?<![\w.~/-])(?:/var)?/(?:Users|home)/(?!Shared(?:[/\s"'<>]|$))[^/\s"'<>\\]+""",
    )

    private const val CREDENTIAL_NAMES =
        "api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|secret|password|passwd|pass|" +
            "key|auth|session|sid|[a-z0-9]+[_-](?:key|token)"

    /** `name=value` / `name: value` / `"name":"value"` with a credential-like name; the value is replaced. */
    private val CREDENTIAL_PAIR = Regex("""(?i)(["']?\b(?:$CREDENTIAL_NAMES)\b["']?\s*[:=]\s*["']?)([^\s"'&|,;}\]]+)""")

    /** `name=value` whose value has an API key's shape: 16 or more letters and digits, with at least one of each. */
    private val KEYED_PAIR = Regex("""(\b[A-Za-z][A-Za-z0-9_\-]*=)(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{16,}\b""")

    private val AUTHORIZATION = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/\-]+=*""")

    private val JWT = Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}""")
    private val UUID = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
    private val CAPITALS_TOKEN = Regex("""\b[A-Z0-9]{52}\b""")
    private val LONG_HEX = Regex("""\b[0-9a-fA-F]{32,}\b""")
    private val LONG_TOKEN =
        Regex("""\b(?=[A-Za-z0-9_\-]*[0-9])(?=[A-Za-z0-9_\-]*[A-Z])(?=[A-Za-z0-9_\-]*[a-z])[A-Za-z0-9_\-]{28,}\b""")

    public fun redact(text: String): String {
        var out = URL.replace(text) { m -> redactUrl(m.groupValues[1], m.groupValues[2]) }
        out = PEER_TO_PEER_LINK.replace(out, "magnet:$MARK")
        out = HOME.replace(out, "~")
        out = AUTHORIZATION.replace(out) { m -> m.groupValues[1] + " " + MARK }
        out = CREDENTIAL_PAIR.replace(out) { m -> m.groupValues[1] + MARK }
        out = KEYED_PAIR.replace(out) { m -> m.groupValues[1] + MARK }
        for (shape in listOf(JWT, UUID, CAPITALS_TOKEN, LONG_HEX, LONG_TOKEN)) out = shape.replace(out, MARK)
        return out
    }

    /**
     * Keeps prose punctuation and a closing quote that follow a URL (`(see https://x/y).`, `'https://x/y'`) outside
     * the redacted part.
     */
    private fun redactUrl(scheme: String, match: String): String {
        val rest = match.trimEnd { it in TRAILING_PUNCTUATION }
        return redactUrlParts(scheme, rest) + match.substring(rest.length)
    }

    private const val TRAILING_PUNCTUATION = ").,;:!?]}'"

    private fun redactUrlParts(scheme: String, rest: String): String {
        val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
        val host = rest.substring(0, authorityEnd).substringAfterLast('@')
        val hidden = authorityEnd < rest.length && rest.substring(authorityEnd) != "/" ||
            '@' in rest.substring(0, authorityEnd)
        return "$scheme://$host" + if (hidden) "/$MARK" else rest.substring(authorityEnd)
    }
}
