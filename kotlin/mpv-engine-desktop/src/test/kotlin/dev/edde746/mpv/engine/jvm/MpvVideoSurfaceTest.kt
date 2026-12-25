package dev.edde746.mpv.engine.jvm

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import dev.composedcomp.DirectCompositionWindowScope
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.jvm.core.MpvCore
import dev.edde746.mpv.engine.jvm.video.VideoHost
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class MpvVideoSurfaceTest {
    /** A window that is only an identity: the hosts here never touch it. */
    private val window = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DirectCompositionWindowScope::class.java)) { proxy, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args[0]
            "toString" -> "window"
            else -> error("the window's ${method.name} in a test")
        }
    } as DirectCompositionWindowScope

    /** Counts what the engine and the composition do to it; starts no mpv (it never calls onReady). */
    private class RecordingHost : VideoHost {
        var attached = 0
        var shown = 0
        var disposed = 0
        /** What [released] answers: done at once unless a test holds it. */
        var letGo: CompletableFuture<Boolean> = CompletableFuture.completedFuture(true)
        override val hardwareDecoder = HardwareDecoder.LINUX

        override fun attach(window: DirectCompositionWindowScope, onReady: () -> Unit) {
            attached++
        }

        override fun options(): Map<String, String> = emptyMap()

        override fun bind(core: MpvCore, onMpvThread: (block: () -> Unit) -> Unit, onVideoReady: (error: String?) -> Unit) = Unit

        override fun unbind(core: MpvCore) = Unit

        override fun awaitUnbound() = true

        override fun close() = true

        override fun released() = letGo

        @Composable
        override fun Content(window: DirectCompositionWindowScope, modifier: Modifier) {
            DisposableEffect(Unit) {
                shown++
                onDispose { disposed++ }
            }
        }
    }

    private val engines = mutableListOf<MpvPlayerEngine>()

    private fun engine(host: VideoHost) = MpvPlayerEngine(MpvEngineOptions.DEFAULT, host).also { engines += it }

    @AfterTest
    fun release() {
        for (e in engines) {
            e.release()
            e.awaitReleased(5.seconds)
        }
    }

    /** Once release began, the host makes nothing on the window, however late the video surface attaches. */
    @Test
    fun anAttachAfterReleaseMakesNothing() {
        val host = RecordingHost()
        val engine = engine(host)
        engine.release()
        engine.attach(window)
        assertEquals(0, host.attached)
    }

    /**
     * A release ends only once the host let go of the window (on Windows, a child window being made is waited for and
     * one to destroy is destroyed): until then the app must not destroy the window.
     */
    @Test
    fun releaseEndsOnlyOnceTheHostLetGoOfTheWindow() {
        val host = RecordingHost().apply { letGo = CompletableFuture() }
        val engine = engine(host)
        engine.attach(window)
        engine.release()
        assertEquals(ReleaseOutcome.PENDING, engine.awaitReleased(300.milliseconds))
        host.letGo.complete(true)
        assertEquals(ReleaseOutcome.RELEASED, engine.awaitReleased(5.seconds))
    }

    /** Another engine at the same place is another video: the last one's content goes, the new one's attaches and shows. */
    @Test
    fun anotherEngineAtTheSamePlaceReplacesTheVideoWhole() {
        val first = RecordingHost()
        val second = RecordingHost()
        val firstEngine = engine(first)
        val secondEngine = engine(second)
        var current by mutableStateOf(firstEngine)
        runBlocking {
            val clock = BroadcastFrameClock()
            withContext(clock) {
                val recomposer = Recomposer(coroutineContext)
                val running = launch { recomposer.runRecomposeAndApplyChanges() }
                val composition = Composition(UnitApplier, recomposer)
                composition.setContent { MpvVideoSurface(current, window) }
                suspend fun frames() = repeat(5) {
                    yield()
                    clock.sendFrame(System.nanoTime())
                    yield()
                }
                frames()
                assertEquals(1, first.attached)
                assertEquals(1, first.shown)

                current = secondEngine
                Snapshot.sendApplyNotifications()
                frames()
                assertEquals(1, first.disposed)
                assertEquals(1, second.shown)
                assertEquals(1, second.attached)

                composition.dispose()
                recomposer.cancel()
                running.join()
            }
        }
    }

    private object UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}
