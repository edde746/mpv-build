package com.edde746.mpv.engine.android

import kotlin.test.Test
import kotlin.test.assertEquals

class OsdPlaneOptionsTest {
    private val delay = mapOf("vo-mediacodec-osd-vsync-delay" to "1")

    @Test
    fun amlogicAndMediatekTvBoxesPresentTheSubtitlePlaneARefreshLate() {
        // The SEI Box R 4K Plus (S905X4, API 34) as it reports itself: ro.soc.manufacturer, ro.hardware.
        assertEquals(delay, osdPlaneOptions("Amlogic", "amlogic", tv = true))
        // A Google TV Streamer (MT8696, API 34).
        assertEquals(delay, osdPlaneOptions("Mediatek", "mt8696", tv = true))
        assertEquals(delay, osdPlaneOptions("MediaTek", "mt8696", tv = true))
    }

    @Test
    fun beforeApi31TheHardwareNamesTheChip() {
        // The Fire TV Stick 4K (MT8696) runs API 30: no SoC vendor, its part as the hardware.
        assertEquals(delay, osdPlaneOptions(null, "mt8696", tv = true))
        assertEquals(delay, osdPlaneOptions(null, "mt8695d", tv = true))
        assertEquals(delay, osdPlaneOptions(null, "amlogic", tv = true))
        assertEquals(delay, osdPlaneOptions(null, "meson8", tv = true))
    }

    @Test
    fun phonesOtherSocsAndUnknownChipsKeepThePlaneOnTheVideoTimestamp() {
        // The Shield (Tegra X1, API 28) shows both planes on one refresh.
        assertEquals(emptyMap(), osdPlaneOptions(null, "darcy", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("NVIDIA", "tegra", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Realtek", "realtek", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions(null, "mtk", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Mediatek", "mt6893", tv = false))
        assertEquals(emptyMap(), osdPlaneOptions(null, "mt8696", tv = false))
        assertEquals(emptyMap(), osdPlaneOptions("Amlogic", "amlogic", tv = false))
    }
}
