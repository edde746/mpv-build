package dev.edde746.mpv.engine

import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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

    /**
     * A redactor that throws, with the text it was given in its message, fails closed: a credential header only it
     * knows reaches neither the line, nor the throwable's copy, nor the platform's log, which gets one line naming
     * only the class of what it threw.
     */
    @Test
    fun aThrowingRedactorLeaksNothingAndIsReportedOnceALine() {
        val lines = mutableListOf<String>()
        val copies = mutableListOf<Throwable?>()
        val log = EngineLog({ _, _, message, error ->
            lines += message
            copies += error
        }, redact = { throw IllegalArgumentException("can't redact: $it") })
        val thrown = IllegalStateException("X-Device-Secret: s3cr3t", java.io.IOException("sent X-Device-Secret: s3cr3t"))
        log.e("test", thrown) { "load failed: X-Device-Secret: s3cr3t" }

        assertEquals(listOf(MpvRedactor.MARK), lines)
        val copy = assertNotNull(copies.single())
        assertEquals(listOf(MpvRedactor.MARK, MpvRedactor.MARK), generateSequence(copy) { it.cause }.map { it.message }.toList())
        assertFalse("s3cr3t" in copy.stackTraceToString(), copy.stackTraceToString())
        val reported = errors.single()
        assertEquals("the app's redactor threw java.lang.IllegalArgumentException; the text was left out", reported.message)
        assertNull(reported.thrown)

        log.redact("X-Device-Secret: s3cr3t")
        assertEquals(2, errors.size, "one for the next text it redacts")
        assertFalse(errors.any { "s3cr3t" in it.message }, errors.joinToString { it.message })
    }
}
