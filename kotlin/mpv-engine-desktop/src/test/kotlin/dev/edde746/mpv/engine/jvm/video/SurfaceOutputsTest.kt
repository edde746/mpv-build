package dev.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SurfaceOutputsTest {
    private val outputs = SurfaceOutputs()

    /** A window dragged partly onto a second screen and back never leaves the first, so no new enter names it. */
    @Test
    fun aSurfaceBackFromASecondOutputHasTheFirstOnesRateAgain() {
        outputs.mode(1, 144_000)
        outputs.mode(2, 60_000)
        outputs.enter(1)
        outputs.enter(2)
        assertEquals(60_000, outputs.refreshMilliHz)
        outputs.leave(2)
        assertEquals(144_000, outputs.refreshMilliHz)
    }

    @Test
    fun aNewModeOfTheSurfacesOutputCountsAndAnotherOutputsDoesNot() {
        outputs.mode(1, 60_000)
        outputs.mode(2, 75_000)
        outputs.enter(1)
        outputs.mode(1, 120_000)
        outputs.mode(2, 50_000)
        assertEquals(120_000, outputs.refreshMilliHz)
    }

    /** Hidden, a surface is on no output: the rate stays its last one's until it shows on another. */
    @Test
    fun aSurfaceOnNoOutputKeepsTheLastOnesRate() {
        assertNull(outputs.refreshMilliHz)
        outputs.mode(1, 60_000)
        outputs.mode(2, 144_000)
        assertEquals(60_000, outputs.refreshMilliHz, "before it is on any")
        outputs.enter(2)
        outputs.leave(2)
        assertEquals(144_000, outputs.refreshMilliHz)
        outputs.enter(1)
        assertEquals(60_000, outputs.refreshMilliHz)
    }
}
