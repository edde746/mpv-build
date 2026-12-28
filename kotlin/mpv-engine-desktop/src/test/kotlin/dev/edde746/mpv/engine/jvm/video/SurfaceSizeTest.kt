package dev.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertEquals

class SurfaceSizeTest {
    /** A driver that takes the next frame's buffer as the surface is made current, or drawn in, and keeps it until a present. */
    private class Driver {
        private var window = 0 to 0
        private var buffer: Pair<Int, Int>? = null
        var opened = 0
            private set

        fun open(width: Int, height: Int) {
            window = width to height
            buffer = window
            opened++
        }

        fun resize(width: Int, height: Int) {
            window = width to height
        }

        /** The size of the buffer a frame drawn now is in. */
        fun draw(): Pair<Int, Int> = buffer ?: window.also { buffer = it }

        fun present() {
            buffer = null
        }
    }

    private val driver = Driver()
    private val size = SurfaceSize(driver::open, driver::resize)

    private fun present(width: Int, height: Int): Pair<Int, Int> {
        size.set(width, height)
        return driver.draw().also {
            driver.present()
            size.presented()
        }
    }

    /** The surface is made before the plane is laid out: a film that opens paused has only this one frame. */
    @Test
    fun theFirstFrameHasItsOwnSizeWhateverTheSurfaceWasMadeAt() {
        size.set(1, 1)
        assertEquals(1280 to 720, present(1280, 720))
    }

    @Test
    fun aSurfaceMadeAtTheFirstFramesSizeIsKept() {
        size.set(1280, 720)
        assertEquals(1280 to 720, present(1280, 720))
        assertEquals(1, driver.opened)
    }

    /** The buffers of a surface on screen stay: only its window is resized. */
    @Test
    fun aSurfaceThatPresentedItsLastFrameIsResized() {
        present(1280, 720)
        assertEquals(1920 to 1080, present(1920, 1080))
        assertEquals(1, driver.opened)
    }

    /** The plane was hidden as the frame was drawn, and is shown again at another size. */
    @Test
    fun theFrameAfterOneDrawnButNotPresentedHasItsOwnSize() {
        present(1280, 720)
        size.set(1280, 720)
        driver.draw()
        assertEquals(800 to 450, present(800, 450))
    }
}
