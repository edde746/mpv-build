package dev.edde746.mpv.engine.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DvRouteStateTest {
    @Test
    fun `native and p81 routes report active dolby vision decoder`() {
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute("dv-decoder", "mediacodec", current = false))
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute("dv-decoder-p81", "mediacodec", current = false))
    }

    @Test
    fun `base layer route clears dolby vision decoder after fallback`() {
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute("base-layer", "mediacodec", current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute("base-layer", null, current = true))
    }

    @Test
    fun `unavailable route keeps pre-open estimate until decoder settles then clears`() {
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, null, current = true))
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, "", current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, "no", current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, "mediacodec", current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, "mediacodec-copy", current = true))
    }
}
