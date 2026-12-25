package dev.edde746.mpv.engine.jvm

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope
import dev.edde746.mpv.engine.EngineError
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.LoadRequest
import dev.edde746.mpv.engine.PlaybackOptions
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.video.VideoHost
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MpvPlayerEngineLoadFailureTest {
    /**
     * This JVM's libmpv doesn't load (none is selected, or MpvNativesTest's empty files are): each engine is made, and
     * its load fails with why, the second engine's as the first's.
     */
    @Test
    fun aLibmpvThatDoesntLoadFailsEveryEnginesLoadWithTheReason() {
        val first = loadError()
        assertTrue("libmpv" in first.message, first.message)
        assertEquals(first, loadError())
    }

    private fun loadError(): EngineError {
        val engine = MpvPlayerEngine(MpvEngineOptions.DEFAULT, NoVideoHost)
        try {
            val errors = LinkedBlockingQueue<EngineError>()
            engine.setListener { state -> state.error?.let(errors::add) }
            engine.startWithoutWindow()
            engine.load(LoadRequest("http://127.0.0.1:9/none.mkv", PlaybackOptions.of(hardwareDecoding = false, cacheMegabytes = null, decoder = HardwareDecoder.LINUX)))
            return assertNotNull(errors.poll(10, TimeUnit.SECONDS), "the load never failed")
        } finally {
            engine.release()
            engine.awaitReleased(10.seconds)
        }
    }

    /** A host without video: mpv never starts here, as its library doesn't load. */
    private object NoVideoHost : VideoHost {
        override val hardwareDecoder = HardwareDecoder.LINUX

        override fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit) = onReady()

        override fun options(): Map<String, String> = mapOf("vo" to "null")

        override fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit) =
            onVideoReady("no video in this test")

        override fun unbind(core: MpvCore) = Unit

        override fun awaitUnbound() = true

        override fun close() = true

        @Composable
        override fun Content(window: DirectCompositionWindowScope, modifier: Modifier) = Unit
    }
}
