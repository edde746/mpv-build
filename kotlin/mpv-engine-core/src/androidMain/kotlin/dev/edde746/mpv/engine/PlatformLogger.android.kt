package dev.edde746.mpv.engine

import android.util.Log

/** Logcat. */
internal actual fun platformLogger(): EngineLogger = EngineLogger { level, tag, message, error ->
    val priority = when (level) {
        EngineLogger.Level.DEBUG -> Log.DEBUG
        EngineLogger.Level.INFO -> Log.INFO
        EngineLogger.Level.WARN -> Log.WARN
        EngineLogger.Level.ERROR -> Log.ERROR
    }
    Log.println(priority, tag, if (error != null) message + "\n" + Log.getStackTraceString(error) else message)
}

internal actual fun Throwable.takeStackTraceOf(original: Throwable) {
    stackTrace = original.stackTrace
}
