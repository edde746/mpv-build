package dev.edde746.mpv.engine.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoOutputTest {
    /** The view leaves the Surface whole for a GL vo, and sizes it to the picture for the plane. */
    @Test
    fun theFirstOfMpvsOutputsSaysWhoLaysThePictureOut() {
        for (vo in listOf("gpu", "gpu-next", "gpu,mediacodec")) assertTrue(MpvPlayerEngine.drawsWithGl(vo), vo)
        for (vo in listOf("mediacodec", "mediacodec,gpu", "mediacodec_embed", "null")) assertFalse(MpvPlayerEngine.drawsWithGl(vo), vo)
    }
}
