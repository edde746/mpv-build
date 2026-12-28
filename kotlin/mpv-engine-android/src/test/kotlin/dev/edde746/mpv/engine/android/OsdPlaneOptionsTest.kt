package dev.edde746.mpv.engine.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OsdPlaneOptionsTest {
    private val delay = "vo-mediacodec-osd-vsync-delay" to "1"
    private val noFill = "vo-mediacodec-letterbox-fill" to "no"
    private val noRepeat = "vo-mediacodec-osd-repeat" to "no"

    @Test
    fun amlogicAndMediatekTvBoxesPresentTheSubtitlePlaneARefreshLate() {
        // The SEI Box R 4K Plus (S905X4, API 34) as it reports itself: ro.soc.manufacturer, ro.hardware.
        assertEquals(mapOf(delay, noFill), osdPlaneOptions("Amlogic", "amlogic", "SEI", tv = true))
        // A Google TV Streamer (MT8696, API 34).
        assertEquals(mapOf(delay, noRepeat), osdPlaneOptions("Mediatek", "mt8696", "Google", tv = true))
        assertEquals(mapOf(delay, noRepeat), osdPlaneOptions("MediaTek", "mt8696", "Amazon", tv = true))
    }

    @Test
    fun mediatekKeepsTheDelayWithoutRepeatingTheUnchangedPlaneAndAmlogicRepeatsIt() {
        // A Hisense TV (MT9676, API 31): its video lost frames to a swap per video frame (plezy#3431).
        assertEquals(mapOf(delay, noRepeat), osdPlaneOptions("Mediatek", "mt9676", "Hisense", tv = true))
        // The SEI Box keeps the repeats: without them the delayed plane put a judder pair into its video at most updates.
        assertNull(osdPlaneOptions("Amlogic", "amlogic", "SEI", tv = true)["vo-mediacodec-osd-repeat"])
        // No delay, no repeats to turn off.
        assertEquals(emptyMap(), osdPlaneOptions("Mediatek", "mt6893", "Xiaomi", tv = false))
    }

    @Test
    fun beforeApi31TheHardwareNamesTheChip() {
        // The Fire TV Stick 4K (MT8696) runs API 30: no SoC vendor, its part as the hardware.
        assertEquals(mapOf(delay, noRepeat), osdPlaneOptions(null, "mt8696", "Amazon", tv = true))
        assertEquals(mapOf(delay, noRepeat), osdPlaneOptions(null, "mt8695d", "Amazon", tv = true))
        assertEquals(mapOf(delay, noFill), osdPlaneOptions(null, "amlogic", "Xiaomi", tv = true))
        assertEquals(mapOf(delay, noFill), osdPlaneOptions(null, "meson8", "Xiaomi", tv = true))
    }

    @Test
    fun phonesOtherSocsAndUnknownChipsKeepThePlaneOnTheVideoTimestamp() {
        // The Shield (Tegra X1, API 28) shows both planes on one refresh.
        assertEquals(emptyMap(), osdPlaneOptions(null, "darcy", "NVIDIA", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("NVIDIA", "tegra", "NVIDIA", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Realtek", "realtek", "Xiaomi", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions(null, "mtk", "Xiaomi", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Mediatek", "mt6893", "Xiaomi", tv = false))
        assertEquals(emptyMap(), osdPlaneOptions(null, "mt8696", "Amazon", tv = false))
        assertEquals(mapOf(noFill), osdPlaneOptions("Amlogic", "amlogic", "Xiaomi", tv = false))
    }

    @Test
    fun amlogicDevicesButAmazonsLeaveTheLetterboxTransparent() {
        assertEquals(mapOf(delay, noFill), osdPlaneOptions("amlogic", "amlogic", "onn.", tv = true))
        // The Amlogic Fire TV Cube needs the opaque fill, as MediaTek boxes do.
        assertEquals(mapOf(delay), osdPlaneOptions("Amlogic", "amlogic", "Amazon", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions(null, "qcom", "Xiaomi", tv = false))
    }

    @Test
    fun sonyTvsLeaveTheLetterboxTransparent() {
        // A BRAVIA (MT5891), before API 31.
        assertEquals(mapOf(delay, noRepeat, noFill), osdPlaneOptions(null, "mt5891", "Sony", tv = true))
        assertEquals(mapOf(delay, noRepeat, noFill), osdPlaneOptions("Mediatek", "mt5895", "Sony", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Qualcomm", "qcom", "Sony", tv = false))
    }

    @Test
    fun fullResolutionLeavesThePlaneFollowingItsView() {
        assertNull(osdPlaneFixedSize(1920, 1080, 1.0))
    }

    @Test
    fun aFractionShrinksBothSidesByTheSameScale() {
        assertEquals(PlaneSize(1440, 810), osdPlaneFixedSize(1920, 1080, 0.75))
        assertEquals(PlaneSize(960, 540), osdPlaneFixedSize(1920, 1080, 0.5))
        assertEquals(PlaneSize(480, 270), osdPlaneFixedSize(1920, 1080, 0.25))
    }

    @Test
    fun anOddSideRoundsDownToEvenAndNeverBelowTwo() {
        assertEquals(PlaneSize(332, 250), osdPlaneFixedSize(1000, 750, 1.0 / 3))
        assertEquals(PlaneSize(2, 2), osdPlaneFixedSize(3, 3, 0.25))
    }

    @Test
    fun aViewNotLaidOutOrAScaleOutOfRangeKeepsTheView() {
        assertNull(osdPlaneFixedSize(0, 0, 0.5))
        assertNull(osdPlaneFixedSize(1920, 1080, 0.0))
        assertNull(osdPlaneFixedSize(1920, 1080, 1.5))
    }
}
