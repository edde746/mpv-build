package dev.edde746.mpv.engine

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VideoLayoutTest {
    @Test
    fun eachFitIsMpvsPanscanOrAspectOverrideWithTheZoomOnTop() {
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "no", "video-zoom" to "0", "sub-ass-force-margins" to "no"),
            VideoLayout.DEFAULT.properties(surfaceAspect = 16.0 / 9),
        )
        assertEquals(
            mapOf("panscan" to "1", "video-aspect-override" to "no", "video-zoom" to "0", "sub-ass-force-margins" to "yes"),
            VideoLayout(VideoFit.COVER).properties(surfaceAspect = 16.0 / 9),
        )
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "2.1667", "video-zoom" to "0.585", "sub-ass-force-margins" to "yes"),
            VideoLayout(VideoFit.FILL, zoom = 1.5).properties(surfaceAspect = 2340.0 / 1080),
        )
        assertEquals("no", VideoLayout(VideoFit.FILL).properties(surfaceAspect = null)["video-aspect-override"], "a fill waits for the surface's size")
        assertEquals(
            mapOf("panscan" to "0", "video-aspect-override" to "no", "video-zoom" to "-1", "sub-ass-force-margins" to "no"),
            VideoLayout(zoom = 0.5).properties(surfaceAspect = 1.0),
        )
    }

    /** mpv gives a picture its aspect before it turns it: a phone's upright video fills by the surface's shape on its side. */
    @Test
    fun aFillOfAPictureMpvTurnsByAQuarterTakesTheSurfacesShapeOnItsSide() {
        fun override(rotate: Int, fit: VideoFit = VideoFit.FILL): String? {
            val params = """{"pixelformat":"yuv420p","w":1920,"h":1080,"dw":1920,"dh":1080,"rotate":$rotate}"""
            val picture = assertNotNull(MpvState.shownPicture(params))
            return VideoLayout(fit).properties(surfaceAspect = 1.6, picture.sideways, picture.crop)["video-aspect-override"]
        }
        assertEquals("0.625", override(90))
        assertEquals("0.625", override(270))
        assertEquals("1.6", override(0))
        assertEquals("1.6", override(180))
        assertEquals("no", override(90, VideoFit.CONTAIN))
    }

    /**
     * mpv gives the whole coded frame the aspect, then shows the crop of it: whatever the frame, its pixel aspect, the crop
     * and the turn, a fill's crop has the surface's shape, and the same layout without a fill keeps the picture's own.
     */
    @Test
    fun aFillOfACroppedPictureGivesTheCropTheSurfacesShape() {
        fun shown(surface: Double, w: Int, h: Int, cropW: Int, cropH: Int, rotate: Int): Double {
            val params = """{"w":$w,"h":$h,"dw":$cropW,"dh":$cropH,"crop-x":0,"crop-y":0,"crop-w":$cropW,"crop-h":$cropH,"rotate":$rotate}"""
            val picture = assertNotNull(MpvState.shownPicture(params))
            val override = VideoLayout(VideoFit.FILL).properties(surface, picture.sideways, picture.crop).getValue("video-aspect-override").toDouble()
            // mpv's own sum (mp_image_params_set_dsize, mp_image_params_get_dsize): the frame's pixel aspect, then the crop's size.
            val pixelAspect = override / (w.toDouble() / h)
            val aspect = cropW * pixelAspect / cropH
            return if (rotate % 180 == 90) 1 / aspect else aspect
        }
        for (surface in listOf(16.0 / 9, 20.0 / 9, 9.0 / 16)) for (rotate in listOf(0, 90)) {
            for ((frame, crop) in listOf(
                (1920 to 1080) to (1920 to 800),
                (1920 to 1080) to (1440 to 1080),
                (3840 to 2160) to (3600 to 1760),
                (720 to 576) to (720 to 432),
                (1920 to 1080) to (1920 to 1080),
            )) {
                val aspect = shown(surface, frame.first, frame.second, crop.first, crop.second, rotate)
                assertTrue(abs(aspect / surface - 1) < 2e-4, "$frame cropped to $crop, turned $rotate, shows as $aspect on $surface")
            }
        }
        val crop = PictureCrop(1920, 1080, 0, 140, 1920, 800)
        assertEquals("no", VideoLayout.DEFAULT.properties(16.0 / 9, sideways = false, crop)["video-aspect-override"])
        assertEquals("no", VideoLayout(VideoFit.COVER).properties(16.0 / 9, sideways = false, crop)["video-aspect-override"])
    }

    @Test
    fun theZoomKeepsToWholePercentWithinItsRange() {
        assertEquals(1.0, VideoLayout.normalizeZoom(1.004))
        assertEquals(1.24, VideoLayout.normalizeZoom(1.236))
        assertEquals(2.0, VideoLayout.normalizeZoom(3.0))
        assertEquals(0.5, VideoLayout.normalizeZoom(0.0))
        assertEquals(1.0, VideoLayout.normalizeZoom(Double.NaN))
    }
}
