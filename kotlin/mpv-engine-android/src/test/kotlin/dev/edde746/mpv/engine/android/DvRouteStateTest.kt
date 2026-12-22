package dev.edde746.mpv.engine.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DvRouteStateTest {
    @Test
    fun `native and p81 routes report active dolby vision decoder`() {
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute("dv-decoder", current = false))
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute("dv-decoder-p81", current = false))
    }

    @Test
    fun `base layer and none routes clear dolby vision decoder`() {
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute("base-layer", current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute("none", current = true))
    }

    @Test
    fun `unavailable route keeps pre-open estimate until decoder reports a route`() {
        assertTrue(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, current = true))
        assertFalse(MpvPlayerEngine.dolbyVisionDecoderForRoute(null, current = false))
    }
}
