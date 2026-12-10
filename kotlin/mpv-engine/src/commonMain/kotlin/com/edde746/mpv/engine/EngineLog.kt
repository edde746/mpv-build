package com.edde746.mpv.engine

import kotlin.concurrent.Volatile

/**
 * Where the engine's own lines go, and how it cuts secrets out of mpv's text: mpv names the URLs it opens in its log
 * lines and error strings, and stream URLs carry credentials. The engine keeps such text (in [EngineError.message]) and
 * logs it only through [redact].
 */
interface EngineLogger {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    /** Logs the line [message] builds at [level] under [tag], with [error]'s trace when there is one. */
    fun log(level: Level, tag: String, error: Throwable?, message: () -> String)

    /** [text] with its secrets cut out: URLs past their origin, keys and tokens. */
    fun redact(text: String): String
}

/**
 * The engine's logger: the app installs its own ([logger]) before the first engine starts. Until then lines go to
 * standard output and nothing is redacted.
 */
object EngineLog {
    @Volatile
    var logger: EngineLogger = Console

    fun d(tag: String, error: Throwable? = null, message: () -> String) = logger.log(EngineLogger.Level.DEBUG, tag, error, message)
    fun i(tag: String, error: Throwable? = null, message: () -> String) = logger.log(EngineLogger.Level.INFO, tag, error, message)
    fun w(tag: String, error: Throwable? = null, message: () -> String) = logger.log(EngineLogger.Level.WARN, tag, error, message)
    fun e(tag: String, error: Throwable? = null, message: () -> String) = logger.log(EngineLogger.Level.ERROR, tag, error, message)

    /** [text] as [logger] redacts it ([EngineLogger.redact]). */
    fun redact(text: String): String = logger.redact(text)

    private object Console : EngineLogger {
        override fun log(level: EngineLogger.Level, tag: String, error: Throwable?, message: () -> String) {
            println("${level.name[0]}/$tag: ${message()}" + if (error != null) "\n${error.stackTraceToString()}" else "")
        }

        override fun redact(text: String): String = text
    }
}
