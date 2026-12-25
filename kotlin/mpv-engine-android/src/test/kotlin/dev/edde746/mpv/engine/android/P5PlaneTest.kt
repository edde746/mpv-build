package dev.edde746.mpv.engine.android

import com.edde746.mpv.GpuVoPolicy
import com.edde746.mpv.GpuVoPolicy.DvDecoderCandidate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class P5PlaneTest {
    private val shaders = GpuVoPolicy.REASON_SHADERS
    private val ambient = MpvPlayerEngine.REASON_AMBIENT_LIGHTING
    private val toneMap = GpuVoPolicy.REASON_TONE_MAP

    private val decoder = DvDecoderCandidate(
        "c2.amlogic.dolby-vision.dvhe.decoder",
        GpuVoPolicy.DV_MIME,
        listOf(GpuVoPolicy.DV_PROFILE_DVHE_STN, GpuVoPolicy.DV_PROFILE_DVHE_ST),
        isSoftwareOnly = false,
    )

    @Test
    fun aP5FileOnItsDecoderStaysOnThePlaneAndTheNextFileHasItsEffectsAgain() {
        for (reasons in listOf(setOf(shaders), setOf(ambient), setOf(shaders, ambient), setOf(toneMap), setOf(shaders, ambient, toneMap))) {
            assertNull(MpvPlayerEngine.gpuVoTarget(reasons, p5NeedsPlane = true), "$reasons on P5")
            assertEquals("gpu", MpvPlayerEngine.gpuVoTarget(reasons, p5NeedsPlane = false), "$reasons on the next file")
        }
    }

    @Test
    fun whatThePlaneCannotShowTakesAP5FileToTheGlOutputs() {
        val effects = setOf(shaders, ambient, toneMap)
        for (reason in listOf(GpuVoPolicy.REASON_SW_DECODE, GpuVoPolicy.REASON_HWDEC_OFF, GpuVoPolicy.REASON_FORMAT_REJECTED)) {
            assertEquals("gpu", MpvPlayerEngine.gpuVoTarget(effects + reason, p5NeedsPlane = true), reason)
        }
        assertEquals("gpu-next", MpvPlayerEngine.gpuVoTarget(effects + GpuVoPolicy.REASON_DV_RESHAPE, p5NeedsPlane = true))
    }

    @Test
    fun theLastDolbyVisionOptionSaysWhetherTheDecoderOpens() {
        val candidates = listOf(decoder)
        assertTrue(MpvPlayerEngine.opensDvDecoder(5, "priority=0,dolby_vision=1,dv_p7_mode=strip", candidates))
        assertFalse(MpvPlayerEngine.opensDvDecoder(5, "dolby_vision=1,dv_p7_mode=strip,dolby_vision=0", candidates))
        assertTrue(MpvPlayerEngine.opensDvDecoder(8, "dolby_vision=0,dv_p7_mode=strip,dolby_vision=1", candidates))
        assertFalse(MpvPlayerEngine.opensDvDecoder(8, "dolby_vision=0,dv_p7_mode=strip", candidates))
        assertFalse(MpvPlayerEngine.opensDvDecoder(7, "dolby_vision=1,dv_p7_mode=auto", candidates))
        assertFalse(MpvPlayerEngine.opensDvDecoder(null, "dolby_vision=1", candidates))
        assertFalse(MpvPlayerEngine.opensDvDecoder(5, "dolby_vision=1", emptyList()))
    }
}
