package dev.edde746.mpv.engine

import platform.Foundation.NSLog

/**
 * `NSLog`, which goes to the unified log. The line is the format itself, its `%` escaped: a Kotlin string passed as a
 * variadic argument becomes a C string, which `%@` would read as an object.
 */
internal actual fun platformLogger(): EngineLogger = EngineLogger { level, tag, message, error ->
    val trace = if (error != null) "\n" + error.stackTraceToString() else ""
    NSLog("${level.name[0]}/$tag: $message$trace".replace("%", "%%"))
}

/** Kotlin/Native sets a throwable's trace where it is made, and only there. */
internal actual fun Throwable.takeStackTraceOf(original: Throwable) = Unit
