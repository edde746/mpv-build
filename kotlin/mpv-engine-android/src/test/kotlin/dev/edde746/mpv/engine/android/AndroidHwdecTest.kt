package dev.edde746.mpv.engine.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AndroidHwdecTest {

    @Test
    fun `automatic values take the engine list`() {
        for (value in listOf("auto", "auto-safe", "yes", "")) assertEquals("mediacodec,mediacodec-copy", androidHwdec(value), value)
    }

    @Test
    fun `a value written since the automatic one stays`() {
        assertNull(remapHwdec("no", held = false))
        assertNull(remapHwdec("mediacodec-copy", held = true))
    }

    @Test
    fun `an automatic value during a hold parks the engine list and keeps no`() {
        assertEquals(HwdecRemap("no", "mediacodec,mediacodec-copy"), remapHwdec("auto", held = true))
        assertEquals(HwdecRemap("mediacodec,mediacodec-copy", null), remapHwdec("auto", held = false))
    }

    @Test
    fun `other values stay as written`() {
        for (value in listOf("no", "auto-copy", "auto-copy-safe", "auto-unsafe", "mediacodec", "mediacodec-copy", "vulkan")) {
            assertEquals(value, androidHwdec(value))
        }
    }
}
