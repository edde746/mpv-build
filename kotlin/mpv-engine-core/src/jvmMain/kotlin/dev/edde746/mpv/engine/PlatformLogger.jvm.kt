package dev.edde746.mpv.engine

/** `System.Logger`, one logger per tag. */
internal actual fun platformLogger(): EngineLogger = EngineLogger { level, tag, message, error ->
    val logger = System.getLogger(tag)
    val jvmLevel = when (level) {
        EngineLogger.Level.DEBUG -> System.Logger.Level.DEBUG
        EngineLogger.Level.INFO -> System.Logger.Level.INFO
        EngineLogger.Level.WARN -> System.Logger.Level.WARNING
        EngineLogger.Level.ERROR -> System.Logger.Level.ERROR
    }
    if (error != null) logger.log(jvmLevel, message, error) else logger.log(jvmLevel, message)
}

internal actual fun Throwable.takeStackTraceOf(original: Throwable) {
    stackTrace = original.stackTrace
}
