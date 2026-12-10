package dev.edde746.mpv.engine.jvm.video

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.MpvUserConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Win32VideoHostTest {
    private fun host() = Win32VideoHost("MpvVideoHost", EngineLog())

    /**
     * Windows hands mpv the black level the display reports, and libplacebo now renders PQ black at it: a TV that
     * reports a floor above what it shows lifts every video's blacks. The Windows output keeps black absolute, whether
     * or not HDR is on.
     */
    @Test
    fun videoBlackStaysAbsoluteBlack() {
        assertEquals("inf", host().options(child = 42)["target-contrast"])
    }

    /**
     * On an Adreno each tone-mapping LUT rebuild costs tens of milliseconds, so both per-frame inputs that rebuild it
     * are silenced there (peak detection, HDR10+ metadata); every other GPU keeps them.
     */
    @Test
    fun onlyAQualcommGpuTonemapsOnStaticMetadata() {
        val other = host().options(child = 42)
        assertEquals("auto", other["hdr-compute-peak"])
        assertNull(other["vf"])
        val qualcomm = host().options(child = 42, qualcomm = true)
        assertEquals("no", qualcomm["hdr-compute-peak"])
        assertEquals("format:hdr10plus=no", qualcomm["vf"])
        assertEquals("auto", qualcomm["tone-mapping"])
    }

    /** The app's media session answers the media keys: mpv's own hook would act on each key a second time. */
    @Test
    fun mpvLeavesTheMediaKeysToTheApp() {
        assertEquals("no", host().options(child = 42)["input-media-keys"])
    }

    /**
     * The video output stays the host's: a user's mpv.conf line choosing another output, window or graphics API is
     * skipped (it would draw outside the app), and the output's tuning (here `target-contrast`) still goes to mpv.
     */
    @Test
    fun aUsersMpvConfKeepsItsHandsOffTheVideoOutput() {
        val config = MpvUserConfig.of("vo=gpu\nwid=7\ngpu-api=vulkan\ngpu-context=winvk\ntarget-contrast=1000\n")
            .reserving(host().reservedOptions)
        assertEquals(setOf("target-contrast"), config.keys)
        for (name in listOf("wid", "vo", "gpu-api", "gpu-context")) assertNull(config[name], name)
    }
}
