package com.edde746.mpv.engine.jvm.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Win32VideoHostTest {
    /**
     * Windows hands mpv the black level the display reports, and libplacebo now renders PQ black at it: a TV that
     * reports a floor above what it shows lifts every video's blacks. The Windows output keeps black absolute, whether
     * or not HDR is on.
     */
    @Test
    fun videoBlackStaysAbsoluteBlack() {
        assertEquals("inf", Win32VideoHost().options(child = 42)["target-contrast"])
    }

    /**
     * On an Adreno each tone-mapping LUT rebuild costs tens of milliseconds, so both per-frame inputs that rebuild it
     * are silenced there (peak detection, HDR10+ metadata); every other GPU keeps them.
     */
    @Test
    fun onlyAQualcommGpuTonemapsOnStaticMetadata() {
        val other = Win32VideoHost().options(child = 42)
        assertEquals("auto", other["hdr-compute-peak"])
        assertNull(other["vf"])
        val qualcomm = Win32VideoHost().options(child = 42, qualcomm = true)
        assertEquals("no", qualcomm["hdr-compute-peak"])
        assertEquals("format:hdr10plus=no", qualcomm["vf"])
        assertEquals("auto", qualcomm["tone-mapping"])
    }
}
