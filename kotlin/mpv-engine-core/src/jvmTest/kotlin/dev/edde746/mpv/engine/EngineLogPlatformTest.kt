package dev.edde746.mpv.engine

import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What an [EngineLog] tells the platform's log (`System.Logger`, here java.util.logging) about the app's code. */
class EngineLogPlatformTest {
    private val platform = Logger.getLogger("EngineLog")
    private val errors = mutableListOf<LogRecord>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            if (record.level == Level.SEVERE) errors += record
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    @BeforeTest
    fun listen() = platform.addHandler(handler)

    @AfterTest
    fun stop() = platform.removeHandler(handler)

    /** A redactor that throws on every text is one platform error a line: not one for the line and each message. */
    @Test
    fun aThrowingRedactorIsReportedOnceALine() {
        val lines = mutableListOf<String>()
        val log = EngineLog({ _, _, message, _ -> lines += message }, redact = { error("the app's redactor broke") })
        val thrown = IllegalStateException("Cookie: sid=s3cretA", IllegalArgumentException("token=s3cretB"))
        log.e("test", thrown) { "load failed: Cookie: sid=s3cretC" }
        assertEquals(listOf("load failed: Cookie: …"), lines)
        assertEquals(1, errors.size, errors.joinToString { it.message })
        assertEquals("the app's redactor broke", errors.single().thrown.message)

        log.redact("Failed to open https://cdn.example/a.mkv")
        assertEquals(2, errors.size, "one for the next text it redacts")
    }
}
