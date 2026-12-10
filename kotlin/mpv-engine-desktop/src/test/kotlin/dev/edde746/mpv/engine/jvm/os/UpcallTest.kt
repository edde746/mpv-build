package dev.edde746.mpv.engine.jvm.os

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineLogger
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class UpcallTest {
    /**
     * A real upcall whose handler throws, and whose failure report throws too (the app's redactor, before the logger's
     * own guard): native code gets the upcall's fallback, and the JVM lives on, where an escaping exception aborts it.
     */
    @Test
    fun anUpcallWhoseFailureReportThrowsStillAnswersNativeCodeWithItsFallback() {
        Arena.ofConfined().use { arena ->
            val stub = linker.upcallStub(
                MethodHandles.lookup().findStatic(UpcallTest::class.java, "event", MethodType.methodType(Int::class.java, Int::class.java)),
                FunctionDescriptor.of(I32, I32),
                arena,
            )
            val native = linker.downcallHandle(stub, FunctionDescriptor.of(I32, I32))
            assertEquals(-1, native.invokeWithArguments(7) as Int)
            assertEquals(1, reports.get(), "the failure was reported")
        }
    }

    companion object {
        private val reports = AtomicInteger()
        private val log = EngineLog(EngineLogger { _, _, _, _ -> }, redact = { throw IllegalStateException("the app's redactor failed") })

        @JvmStatic
        fun event(opcode: Int): Int = upcall(-1, { t ->
            reports.incrementAndGet()
            log.e("test", t) { "event $opcode failed" }
        }) {
            error("the handler failed")
        }
    }
}
