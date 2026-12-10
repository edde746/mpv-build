package com.edde746.mpv.engine

import platform.Foundation.NSLog

/** `NSLog`, which goes to the unified log. */
internal actual fun platformLogger(): EngineLogger = EngineLogger { level, tag, message, error ->
    val trace = if (error != null) "\n" + error.stackTraceToString() else ""
    NSLog("%@", "${level.name[0]}/$tag: $message$trace")
}
