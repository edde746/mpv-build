package dev.edde746.mpv.engine.android

import android.content.ComponentCallbacks2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemuxerBudgetTest {
    private val mib = 1024L * 1024L
    private val automatic = DemuxerBudget(150 * mib, 50 * mib)

    @Test
    fun aDeviceWithLittleMemoryHoldsLessThanAutomaticsDefault() {
        // What a 1 GB stick, a 2 GB box (the Fire TV Stick 4K: 1.7 GiB) and a 3 GB box report, about.
        assertEquals(DemuxerBudget(32 * mib, 16 * mib), DemuxerBudget.forDeviceMemory(900 * mib))
        assertEquals(DemuxerBudget(64 * mib, 32 * mib), DemuxerBudget.forDeviceMemory(1740 * mib))
        assertNull(DemuxerBudget.forDeviceMemory(2970 * mib))
        assertNull(DemuxerBudget.forDeviceMemory(0))
    }

    @Test
    fun theStreamRingIsCappedByTheMemoryTier() {
        assertEquals(32 * mib, DemuxerBudget.streamRingCapBytes(900 * mib))
        assertEquals(64 * mib, DemuxerBudget.streamRingCapBytes(1740 * mib))
        assertEquals(128 * mib, DemuxerBudget.streamRingCapBytes(2970 * mib))
        assertEquals(64 * mib, DemuxerBudget.streamRingCapBytes(0), "unknown memory")
    }

    @Test
    fun runningLowFreesTheBackCacheAndLeavesReadAheadAlone() {
        for (steady in listOf(DemuxerBudget(32 * mib, 16 * mib), DemuxerBudget(64 * mib, 32 * mib), automatic)) {
            assertEquals(steady.copy(backBytes = 0), DemuxerBudget.forTrimLevel(steady, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        }
    }

    @Test
    fun criticalPressureKeepsSixSecondsOfTheStreamAndAtLeast32MiB() {
        val remux = DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 10_000_000L)
        assertEquals(DemuxerBudget(60_000_000L, 0), remux)
        val episode = DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 2_000_000L)
        assertEquals(DemuxerBudget(32 * mib, 0), episode)
        val unmeasured = DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        assertEquals(DemuxerBudget(32 * mib, 0), unmeasured)
        val small = DemuxerBudget.forTrimLevel(DemuxerBudget(64 * mib, 32 * mib), ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 100_000_000L)
        assertEquals(DemuxerBudget(64 * mib, 0), small, "never above the steady read-ahead")
    }

    /** From API 34 Android tells a foreground app nothing: the engine reads the pressure from the memory itself. */
    @Test
    fun aDeviceLowOnMemoryGivesUpTheBackCacheFirstAndReadAheadBelowTheThreshold() {
        fun held(availMib: Long, low: Boolean) =
            DemuxerBudget.pressureLevel(availMib * mib, thresholdBytes = 200 * mib, lowMemory = low)?.let { DemuxerBudget.forTrimLevel(automatic, it) }
        assertNull(held(availMib = 600, low = false))
        assertEquals(DemuxerBudget(150 * mib, 0), held(availMib = 250, low = true))
        assertEquals(DemuxerBudget(32 * mib, 0), held(availMib = 150, low = true))
    }

    @Test
    fun aLevelThatIsNoMemoryPressureAsksForNothing() {
        assertNull(DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        @Suppress("DEPRECATION")
        assertNull(DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
    }

    @Test
    fun aMilderLevelAfterAHarsherOneCannotGrowTheBudget() {
        val critical = DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)!!
        val low = DemuxerBudget.forTrimLevel(automatic, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)!!
        assertEquals(critical, automatic.narrowedTo(critical).narrowedTo(low))
    }

    @Test
    fun theByteRateIsTheFasterOfTheCachedSpanAndTheFileAverage() {
        assertEquals(10_000_000L, DemuxerBudget.streamByteRate(33_500_000L, 3.35, 45_000_000_000L, 6250.0))
        assertEquals(7_200_000L, DemuxerBudget.streamByteRate(2_000_000L, 0.2, 7_200_000_000L, 1000.0))
        assertEquals(0L, DemuxerBudget.streamByteRate(0L, 0.0, 0L, 0.0))
        assertEquals(0L, DemuxerBudget.streamByteRate(5_000_000L, 0.0, 5_000_000L, 0.0))
    }

    @Test
    fun theWayBackClimbsReadAheadARungAtATimeAndRestoresTheBackCacheLast() {
        val critical = DemuxerBudget(32 * mib, 0)
        assertEquals(
            listOf(
                critical, DemuxerBudget(64 * mib, 0), DemuxerBudget(100 * mib, 0), DemuxerBudget(150 * mib, 0), automatic,
            ),
            generateSequence(critical) { it.widenedToward(automatic) }.toList(),
        )
        assertEquals(DemuxerBudget(64 * mib, 0), DemuxerBudget(60 * mib, 0).widenedToward(automatic))
        assertEquals(DemuxerBudget(64 * mib, 32 * mib), DemuxerBudget(64 * mib, 0).widenedToward(DemuxerBudget(64 * mib, 32 * mib)))
        assertNull(automatic.widenedToward(automatic))
    }

    @Test
    fun theWayBackNeverPassesASteadyBudgetOffTheLadder() {
        val steady = DemuxerBudget(50 * mib, 20 * mib)
        val ahead = DemuxerBudget(32 * mib, 0).widenedToward(steady)!!
        assertEquals(DemuxerBudget(50 * mib, 0), ahead)
        assertEquals(steady, ahead.widenedToward(steady))
        assertEquals(DemuxerBudget(150 * mib, 0), DemuxerBudget(100 * mib, 0).widenedToward(automatic))
    }

    @Test
    fun wideningNeedsFourTimesTheStepAboveTheKillerThresholdAndNeverUnderLowMemory() {
        val current = DemuxerBudget(32 * mib, 0)
        val next = DemuxerBudget(64 * mib, 0)
        val threshold = 200 * mib
        val needed = 4 * 32 * mib
        assertTrue(current.canWiden(next, threshold + needed, threshold, lowMemory = false))
        assertFalse(current.canWiden(next, threshold + needed - 1, threshold, lowMemory = false))
        assertFalse(current.canWiden(next, threshold + 10 * needed, threshold, lowMemory = true))
        val unknownThreshold = 256 * mib
        assertTrue(current.canWiden(next, unknownThreshold + needed, 0, lowMemory = false))
        assertFalse(current.canWiden(next, unknownThreshold + needed - 1, -1, lowMemory = false))
    }
}
